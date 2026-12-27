package me.hyunseob.droidpod;

import android.content.Context;
import android.util.Base64;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Handles {@code phone_files} RPC actions ({@code copy}, {@code write},
 * {@code list}, {@code get}) and the sealed LocalLink binary upload/download
 * paths ({@code /rpc/file-upload}, {@code /rpc/file-download}).
 */
final class PhoneFiles {
    private static final Set<String> COPY_KEYS = new HashSet<>(Arrays.asList(
            "action", "source", "destination", "filename", "operation_id"));
    private static final Set<String> WRITE_KEYS = new HashSet<>(Arrays.asList(
            "action", "filename", "mime_type", "destination", "data_base64", "operation_id", "sha256"));
    private static final Set<String> LIST_KEYS = new HashSet<>(Arrays.asList(
            "action", "location", "query", "limit"));
    private static final Set<String> GET_KEYS = new HashSet<>(Arrays.asList(
            "action", "file_id", "encoding"));

    private static final int DEFAULT_LIST_LIMIT = 20;
    private static final int MAX_LIST_LIMIT = 50;
    private static final int MAX_OPERATION_ID_LEN = 128;

    private PhoneFiles() {}

    static JSONObject dispatch(Context ctx, PhoneAccessibilityService ax, JSONObject p) throws Exception {
        String action = p.optString("action", "");
        String caller = p.optString(RpcDispatcher.PARAM_CALLER_ID, "");
        switch (action) {
            case "copy":
                return handleCopy(ctx, ax, caller, p);
            case "write":
                return handleWrite(ctx, caller, p);
            case "list":
                return handleList(ctx, ax, caller, p);
            case "get":
                return handleGet(ctx, ax, caller, p);
            default:
                throw BridgeException.notSent("invalid_args",
                        "action must be \"copy\", \"write\", \"list\", or \"get\".");
        }
    }

    private static JSONObject handleCopy(Context ctx, PhoneAccessibilityService ax, String caller,
            JSONObject p) throws Exception {
        PhoneAccessibilityService.validateOptions(p, COPY_KEYS, true, "files", null);
        Object sourceVal = p.opt("source");
        if (!(sourceVal instanceof String) || ((String) sourceVal).trim().isEmpty()) {
            throw BridgeException.notSent("invalid_args",
                    "source must be a non-blank file_id.");
        }
        String source = (String) sourceVal;
        if (!FileRules.isValidFileId(source)) {
            throw BridgeException.notSent("invalid_args", "source is not a valid file_id.");
        }
        String destination = p.optString("destination", "");
        if (!FileRules.isAllowedDestination(destination)) {
            throw BridgeException.notSent("invalid_args",
                    "destination must be \"gallery\" or \"downloads\".");
        }
        String filename = null;
        if (p.has("filename") && !p.isNull("filename")) {
            Object fnVal = p.opt("filename");
            if (!(fnVal instanceof String)) {
                throw BridgeException.notSent("invalid_args", "filename must be a string.");
            }
            String err = FileRules.validateFilename((String) fnVal);
            if (err != null) throw BridgeException.notSent("invalid_args", err);
            filename = (String) fnVal;
        }
        String operationId = optionalOperationId(p);

        final String finalFilename = filename;
        return FileTransferStore.shared().runCopyWithOperationId(
                caller, operationId, destination, source, finalFilename, () -> {
                    // Uploaded handles (POST /files) come from the agent itself, not the screen.
                    if (FileTransferStore.shared().find(caller, source) != null) {
                        return FileTransferStore.shared().copy(ctx, caller, source, destination, finalFilename);
                    }
                    // Screenshot handles live in PhoneAccessibilityService and follow Sensitive App Guard.
                    if (ax == null) throw ImageStore.notFound();
                    if (ax.sensitiveOnScreen() != null) throw ImageStore.notFound();
                    return ax.images.copyTo(ctx, caller, source, destination, finalFilename);
                });
    }

    private static JSONObject handleWrite(Context ctx, String caller, JSONObject p) throws Exception {
        PhoneAccessibilityService.validateOptions(p, WRITE_KEYS, true, "files", null);
        Object fnVal = p.opt("filename");
        if (!(fnVal instanceof String)) {
            throw BridgeException.notSent("invalid_args", "filename must be a string.");
        }
        String filename = (String) fnVal;
        String fnErr = FileRules.validateFilename(filename);
        if (fnErr != null) throw BridgeException.notSent("invalid_args", fnErr);

        Object destVal = p.opt("destination");
        if (!(destVal instanceof String) || !FileRules.isAllowedDestination((String) destVal)) {
            throw BridgeException.notSent("invalid_args",
                    "destination must be \"gallery\" or \"downloads\".");
        }
        String destination = (String) destVal;

        Object mimeVal = p.opt("mime_type");
        if (!(mimeVal instanceof String) || ((String) mimeVal).trim().isEmpty()) {
            throw BridgeException.notSent("invalid_args", "mime_type must be a string.");
        }
        String mimeType = FileRules.normalizeMime((String) mimeVal);
        if (!mimeType.equals(mimeVal)) {
            throw BridgeException.notSent("invalid_args", "Use the exact mime_type from the tool schema.");
        }
        if (!FileRules.isMimeAllowedForDestination(mimeType, destination)) {
            throw BridgeException.notSent("invalid_file_type",
                    "File type " + mimeType + " is not allowed for destination \"" + destination + "\".");
        }

        String operationId = requiredOperationId(p);

        Object b64Val = p.opt("data_base64");
        if (!(b64Val instanceof String) || ((String) b64Val).trim().isEmpty()) {
            throw BridgeException.notSent("invalid_args", "data_base64 must be a non-empty string.");
        }
        byte[] decoded;
        try {
            decoded = Base64.decode((String) b64Val, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw BridgeException.notSent("invalid_args", "data_base64 is not valid Base64.");
        }
        if (decoded == null || decoded.length == 0) {
            throw BridgeException.notSent("invalid_args", "File content must not be empty.");
        }
        if (decoded.length > FileRules.MAX_INLINE_BYTES) {
            JSONObject err = BridgeException.notSent("file_too_large",
                    "Inline file exceeds the " + FileRules.MAX_INLINE_BYTES
                            + " byte limit. Upload larger files via POST /files and call files with action copy.")
                    .toJson(true);
            err.put("size_bytes", decoded.length);
            err.put("max_bytes", FileRules.MAX_INLINE_BYTES);
            return err;
        }
        if (!FileRules.matchesMimeContent(mimeType, decoded)) {
            throw BridgeException.notSent("invalid_file_type",
                    "File content does not match declared mime_type " + mimeType + ".");
        }

        String actualSha = FileRules.sha256Hex(decoded);
        if (p.has("sha256") && !p.isNull("sha256")) {
            Object shaVal = p.opt("sha256");
            if (!(shaVal instanceof String) || !FileRules.isValidSha256Hex((String) shaVal)) {
                throw BridgeException.notSent("invalid_args",
                        "sha256 must be a 64-character lowercase hex string.");
            }
            if (!actualSha.equals(shaVal)) {
                throw BridgeException.notSent("checksum_mismatch",
                        "Decoded file SHA-256 does not match the provided sha256.");
            }
        }

        return FileTransferStore.shared().writeFile(
                ctx, caller, filename, mimeType, destination, decoded, actualSha, operationId);
    }

    private static JSONObject handleList(Context ctx, PhoneAccessibilityService ax, String caller,
            JSONObject p) throws Exception {
        PhoneAccessibilityService.validateOptions(p, LIST_KEYS, true, "files", null);
        String location = FileRules.LOC_INBOX;
        if (p.has("location") && !p.isNull("location")) {
            Object locVal = p.opt("location");
            if (!(locVal instanceof String) || !FileRules.isAllowedLocation((String) locVal)) {
                throw BridgeException.notSent("invalid_args",
                        "location must be \"inbox\" or \"handles\".");
            }
            location = (String) locVal;
        }
        String query = "";
        if (p.has("query") && !p.isNull("query")) {
            Object qVal = p.opt("query");
            if (!(qVal instanceof String)) {
                throw BridgeException.notSent("invalid_args", "query must be a string.");
            }
            query = (String) qVal;
        }
        int limit = DEFAULT_LIST_LIMIT;
        if (p.has("limit") && !p.isNull("limit")) {
            Object limVal = p.opt("limit");
            if (!(limVal instanceof Number)) {
                throw BridgeException.notSent("invalid_args", "limit must be an integer between 1 and 50.");
            }
            double d = ((Number) limVal).doubleValue();
            if (d != Math.floor(d) || d < 1 || d > MAX_LIST_LIMIT) {
                throw BridgeException.notSent("invalid_args", "limit must be an integer between 1 and 50.");
            }
            limit = (int) d;
        }

        JSONArray arr = new JSONArray();
        boolean truncated = false;
        if (FileRules.LOC_INBOX.equals(location)) {
            List<InboxStore.Entry> entries = InboxStore.list(ctx, query, limit + 1);
            if (entries.size() > limit) {
                truncated = true;
                entries = entries.subList(0, limit);
            }
            for (InboxStore.Entry e : entries) arr.put(e.toJson());
        } else {
            List<JSONObject> merged = new ArrayList<>();
            for (FileTransferStore.Entry e : FileTransferStore.shared().list(caller, query, 0)) {
                merged.add(e.metaJson());
            }
            if (ax != null && ax.sensitiveOnScreen() == null) {
                for (ImageStore.Entry e : ax.images.list(caller, query, 0)) {
                    JSONObject o = new JSONObject();
                    o.put("file_id", e.id);
                    o.put("filename", GallerySave.fileName(e.capturedAt));
                    o.put("mime_type", FileRules.MIME_JPEG);
                    o.put("size_bytes", e.jpeg.length);
                    o.put("sha256", FileRules.sha256Hex(e.jpeg));
                    o.put("created_at", e.capturedAt);
                    o.put("download_path", "/files/" + e.id);
                    merged.add(o);
                }
            }
            Collections.sort(merged, Comparator.comparingLong(
                    (JSONObject o) -> o.optLong("created_at", 0L)).reversed());
            if (merged.size() > limit) {
                truncated = true;
                merged = merged.subList(0, limit);
            }
            for (JSONObject o : merged) arr.put(o);
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("location", location);
        out.put("files", arr);
        out.put("count", arr.length());
        out.put("truncated", truncated);
        return out;
    }

    private static JSONObject handleGet(Context ctx, PhoneAccessibilityService ax, String caller,
            JSONObject p) throws Exception {
        PhoneAccessibilityService.validateOptions(p, GET_KEYS, true, "files", null);
        Object idVal = p.opt("file_id");
        if (!(idVal instanceof String) || !FileRules.isValidFileId((String) idVal)) {
            throw BridgeException.notSent("invalid_args", "file_id must be a valid handle.");
        }
        String fileId = (String) idVal;

        String encoding = "base64";
        if (p.has("encoding") && !p.isNull("encoding")) {
            Object encVal = p.opt("encoding");
            if (!(encVal instanceof String) || (!"base64".equals(encVal) && !"metadata".equals(encVal))) {
                throw BridgeException.notSent("invalid_args",
                        "encoding must be \"base64\" or \"metadata\".");
            }
            encoding = (String) encVal;
        }

        Resolved resolved = resolveReadable(ctx, ax, caller, fileId);
        if (resolved == null) throw ImageStore.notFound();

        if ("base64".equals(encoding) && resolved.bytes.length > FileRules.MAX_INLINE_BYTES) {
            JSONObject err = BridgeException.notSent("file_too_large",
                    "File is " + resolved.bytes.length + " bytes (inline limit "
                            + FileRules.MAX_INLINE_BYTES
                            + "). Download it via GET " + resolved.downloadPath
                            + " with your OAuth Bearer token, or call with encoding:\"metadata\".")
                    .toJson(true);
            err.put("file_id", resolved.fileId);
            err.put("filename", resolved.filename);
            err.put("mime_type", resolved.mimeType);
            err.put("size_bytes", resolved.bytes.length);
            err.put("max_bytes", FileRules.MAX_INLINE_BYTES);
            err.put("download_path", resolved.downloadPath);
            return err;
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("file_id", resolved.fileId);
        out.put("filename", resolved.filename);
        out.put("mime_type", resolved.mimeType);
        out.put("size_bytes", resolved.bytes.length);
        out.put("sha256", resolved.sha256);
        out.put("created_at", resolved.createdAt);
        if (resolved.expiresAt > 0L) out.put("expires_at", resolved.expiresAt);
        out.put("download_path", resolved.downloadPath);
        if ("base64".equals(encoding)) {
            out.put("data_base64", Base64.encodeToString(resolved.bytes, Base64.NO_WRAP));
        }
        return out;
    }

    /** Sealed LocalLink handler for {@code POST /rpc/file-upload}. */
    static LocalLink.Answer handleBinaryUpload(Context ctx, byte[] frame) {
        if (Prefs.isPaused(ctx)) {
            return jsonError(503, "paused", "DroidPod is paused on the phone.");
        }
        if (!TakeControl.enterAgent(ctx)) return jsonError(409, "owner_control", "The owner has control.");
        try {
            LocalLink.FileFrame parsed = LocalLink.decodeFileFrame(frame);
            JSONObject meta = new JSONObject(new String(parsed.metaJson, StandardCharsets.UTF_8));
            String caller = meta.optString("caller_id", "");
            String rawName = meta.optString("filename", "");
            String declaredMime = meta.optString("mime_type", "");
            String expectedSha = meta.optString("sha256", "");
            byte[] data = parsed.data;

            if (data == null || data.length == 0) {
                return jsonError(400, "invalid_args", "Uploaded file must not be empty.");
            }
            if (data.length > FileRules.MAX_HTTP_FILE_BYTES) {
                return jsonError(413, "file_too_large",
                        "Uploaded file exceeds the " + FileRules.MAX_HTTP_FILE_BYTES + " byte limit.");
            }
            String normMime = FileRules.normalizeMime(declaredMime);
            if (normMime.isEmpty() || "application/octet-stream".equals(normMime)) {
                normMime = FileRules.detectAllowedMime(declaredMime, rawName, data);
            }
            if (normMime.isEmpty() || !FileRules.isAllowedMime(normMime)
                    || !FileRules.matchesMimeContent(normMime, data)) {
                return jsonError(415, "invalid_file_type",
                        "Unsupported or mismatched file type.");
            }
            String actualSha = FileRules.sha256Hex(data);
            if (!expectedSha.isEmpty()) {
                if (!FileRules.isValidSha256Hex(expectedSha)) {
                    return jsonError(400, "invalid_args",
                            "sha256 must be a 64-character lowercase hex string.");
                }
                if (!actualSha.equals(expectedSha)) {
                    return jsonError(400, "checksum_mismatch",
                            "Uploaded file SHA-256 does not match X-Sha256.");
                }
            }
            long now = System.currentTimeMillis();
            String safeName = FileRules.ensureExtension(
                    FileRules.sanitizeFilename(rawName, normMime, "upload-" + (now / 1000L)),
                    normMime);
            FileTransferStore.Entry entry = FileTransferStore.shared().put(
                    caller, data, safeName, normMime, actualSha, now);
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("file_id", entry.id);
            resp.put("file_id_ttl_seconds", FileTransferStore.TTL_MS / 1000L);
            resp.put("filename", entry.filename);
            resp.put("mime_type", entry.mimeType);
            resp.put("size_bytes", entry.bytes.length);
            resp.put("sha256", entry.sha256);
            resp.put("download_path", "/files/" + entry.id);
            return new LocalLink.Answer(201, resp.toString().getBytes(StandardCharsets.UTF_8));
        } catch (BridgeException e) {
            int status = "file_too_large".equals(e.code) ? 413 : 400;
            return jsonError(status, e.code, e.getMessage());
        } catch (Exception e) {
            return jsonError(400, "bad_request", "Invalid upload frame.");
        } finally {
            TakeControl.exitAgent();
        }
    }

    /** Sealed LocalLink handler for {@code POST /rpc/file-download}. */
    static LocalLink.Answer handleBinaryDownload(Context ctx, PhoneAccessibilityService ax, byte[] body) {
        if (Prefs.isPaused(ctx)) {
            return jsonError(503, "paused", "DroidPod is paused on the phone.");
        }
        if (!TakeControl.enterAgent(ctx)) return jsonError(409, "owner_control", "The owner has control.");
        try {
            JSONObject req = new JSONObject(new String(body, StandardCharsets.UTF_8));
            String caller = req.optString("caller_id", "");
            String fileId = req.optString("file_id", "");
            if (!FileRules.isValidFileId(fileId)) {
                return jsonError(400, "invalid_args", "Invalid file_id.");
            }
            Resolved resolved = resolveReadable(ctx, ax, caller, fileId);
            if (resolved == null) {
                return jsonError(404, "file_id_not_found", "No usable file_id for this client.");
            }
            JSONObject meta = new JSONObject();
            meta.put("ok", true);
            meta.put("file_id", resolved.fileId);
            meta.put("filename", resolved.filename);
            meta.put("mime_type", resolved.mimeType);
            meta.put("size_bytes", resolved.bytes.length);
            meta.put("sha256", resolved.sha256);
            byte[] framed = LocalLink.encodeFileFrame(
                    meta.toString().getBytes(StandardCharsets.UTF_8), resolved.bytes);
            return new LocalLink.Answer(200, framed);
        } catch (IOException e) {
            return jsonError(500, "internal_error", "Could not encode file download.");
        } catch (Exception e) {
            return jsonError(400, "bad_request", "Invalid download request.");
        } finally {
            TakeControl.exitAgent();
        }
    }

    private static final class Resolved {
        final String fileId;
        final String filename;
        final String mimeType;
        final byte[] bytes;
        final String sha256;
        final long createdAt;
        final long expiresAt;
        final String downloadPath;

        Resolved(String fileId, String filename, String mimeType, byte[] bytes, String sha256,
                long createdAt, long expiresAt) {
            this.fileId = fileId;
            this.filename = filename;
            this.mimeType = mimeType;
            this.bytes = bytes;
            this.sha256 = sha256;
            this.createdAt = createdAt;
            this.expiresAt = expiresAt;
            this.downloadPath = "/files/" + fileId;
        }
    }

    private static Resolved resolveReadable(Context ctx, PhoneAccessibilityService ax,
            String caller, String fileId) {
        if (fileId.startsWith(InboxStore.PREFIX)) {
            InboxStore.Loaded loaded = InboxStore.get(ctx, fileId);
            if (loaded == null) return null;
            return new Resolved(loaded.entry.id, loaded.entry.filename, loaded.entry.mimeType,
                    loaded.bytes, loaded.entry.sha256, loaded.entry.createdAt, loaded.entry.expiresAt);
        }
        FileTransferStore.Entry uploaded = FileTransferStore.shared().find(caller, fileId);
        if (uploaded != null) {
            return new Resolved(uploaded.id, uploaded.filename, uploaded.mimeType,
                    uploaded.bytes, uploaded.sha256, uploaded.createdAt, 0L);
        }
        if (ax != null && ax.sensitiveOnScreen() == null) {
            ImageStore.Lookup shot = ax.images.find(caller, fileId);
            if (shot.entry != null) {
                return new Resolved(shot.entry.id, GallerySave.fileName(shot.entry.capturedAt),
                        FileRules.MIME_JPEG, shot.entry.jpeg, FileRules.sha256Hex(shot.entry.jpeg),
                        shot.entry.capturedAt, 0L);
            }
        }
        return null;
    }

    private static String requiredOperationId(JSONObject p) throws BridgeException {
        Object opVal = p.opt("operation_id");
        if (!(opVal instanceof String) || ((String) opVal).trim().isEmpty()) {
            throw BridgeException.notSent("invalid_args",
                    "operation_id is required for idempotent retries.");
        }
        String op = (String) opVal;
        if (op.codePointCount(0, op.length()) > MAX_OPERATION_ID_LEN) {
            throw BridgeException.notSent("invalid_args", "operation_id is too long.");
        }
        return op.trim();
    }

    private static String optionalOperationId(JSONObject p) throws BridgeException {
        if (!p.has("operation_id") || p.isNull("operation_id")) return null;
        Object opVal = p.opt("operation_id");
        if (!(opVal instanceof String) || ((String) opVal).trim().isEmpty()) {
            throw BridgeException.notSent("invalid_args", "operation_id must be a non-blank string.");
        }
        String op = (String) opVal;
        if (op.codePointCount(0, op.length()) > MAX_OPERATION_ID_LEN) {
            throw BridgeException.notSent("invalid_args", "operation_id is too long.");
        }
        return op.trim();
    }

    private static LocalLink.Answer jsonError(int status, String code, String msg) {
        JSONObject err = new JSONObject();
        try {
            err.put("ok", false);
            err.put("error_code", code);
            err.put("error", msg == null ? code : msg);
        } catch (Exception ignored) {
        }
        return new LocalLink.Answer(status, err.toString().getBytes(StandardCharsets.UTF_8));
    }
}
