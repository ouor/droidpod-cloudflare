package me.hyunseob.droidpod;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * The sealed loopback link between this app and its tsfunnel child: the app
 * calls tsfunnel's control API over it, tsfunnel calls the app's RPC server.
 * It is the Java half of tsfunnel/locallink.go; the two must change together.
 *
 * <p>A loopback port can be taken by any other app on the phone while its
 * real owner is not listening, so neither side may assume that whoever
 * answers on the port is its peer. The link never sends the shared secret,
 * and never sends a request to a peer that has not first proved it holds it:
 *
 * <pre>
 * key      = SHA-256("droidpod-local-link-v1\n" + secret), used with AES-256-GCM
 * sealed   = 12-byte nonce || GCM ciphertext and tag
 *
 * hello    POST /link/hello with X-Link-Nonce: random hex
 *          answer: sealed(aad "v1|hello|nonce", the receiver's instance id)
 * request  POST path with X-Link-Id, X-Link-Ts (Unix ms) and X-Link-Method
 *          body: sealed(aad "v1|req|instance|id|ts|method|path", payload)
 * answer   200 with X-Link-Status: the real status
 *          body: sealed(aad "v1|resp|instance|id|status", payload)
 * </pre>
 *
 * <p>The instance id is random per process, so a request captured from one
 * run of a receiver is useless against the next, and within a run every id is
 * accepted once. Anything that fails these checks gets a bare 401.
 *
 * <p>This class uses nothing from the Android SDK, so it is tested on a plain
 * JVM (android-app/test).
 */
final class LocalLink {
    static final String HELLO_PATH = "/link/hello";
    /** How far a request's timestamp may be from this side's clock. */
    static final long CLOCK_WINDOW_MS = 5 * 60 * 1000L;
    /** Requests are small JSON documents in both directions. */
    static final int MAX_REQUEST_BYTES = 1 << 20;
    /** Binary file uploads carry up to 8 MiB plus a small JSON header frame. */
    static final String FILE_UPLOAD_PATH = "/rpc/file-upload";
    static final String FILE_DOWNLOAD_PATH = "/rpc/file-download";
    static final int MAX_FILE_REQUEST_BYTES = (8 << 20) + (64 << 10);
    static final int MAX_FILE_META_BYTES = 64 << 10;
    /** Answers can carry a screenshot or downloaded file. */
    static final int MAX_ANSWER_BYTES = 32 << 20;

    static int maxRequestBytesFor(String path) {
        return FILE_UPLOAD_PATH.equals(path) ? MAX_FILE_REQUEST_BYTES : MAX_REQUEST_BYTES;
    }

    /** A decoded LocalLink binary file frame: JSON metadata + raw file bytes. */
    static final class FileFrame {
        final byte[] metaJson;
        final byte[] data;

        FileFrame(byte[] metaJson, byte[] data) {
            this.metaJson = metaJson;
            this.data = data;
        }
    }

    /** Packs [4-byte big-endian metaLen][metaJson][data] for LocalLink binary transfer. */
    static byte[] encodeFileFrame(byte[] metaJson, byte[] data) throws IOException {
        byte[] meta = metaJson == null ? new byte[0] : metaJson;
        byte[] bytes = data == null ? new byte[0] : data;
        if (meta.length > MAX_FILE_META_BYTES) {
            throw new IOException("file frame metadata too large");
        }
        byte[] out = new byte[4 + meta.length + bytes.length];
        out[0] = (byte) ((meta.length >>> 24) & 0xff);
        out[1] = (byte) ((meta.length >>> 16) & 0xff);
        out[2] = (byte) ((meta.length >>> 8) & 0xff);
        out[3] = (byte) (meta.length & 0xff);
        System.arraycopy(meta, 0, out, 4, meta.length);
        System.arraycopy(bytes, 0, out, 4 + meta.length, bytes.length);
        return out;
    }

    /** Unpacks a LocalLink binary file frame. */
    static FileFrame decodeFileFrame(byte[] frame) throws IOException {
        if (frame == null || frame.length < 4) {
            throw new IOException("truncated file frame");
        }
        int metaLen = ((frame[0] & 0xff) << 24)
                | ((frame[1] & 0xff) << 16)
                | ((frame[2] & 0xff) << 8)
                | (frame[3] & 0xff);
        if (metaLen < 0 || metaLen > MAX_FILE_META_BYTES || 4 + metaLen > frame.length) {
            throw new IOException("invalid file frame metadata length");
        }
        byte[] meta = new byte[metaLen];
        byte[] data = new byte[frame.length - 4 - metaLen];
        System.arraycopy(frame, 4, meta, 0, metaLen);
        System.arraycopy(frame, 4 + metaLen, data, 0, data.length);
        return new FileFrame(meta, data);
    }
    static final int MAX_SEEN = 1 << 16;

    private static final String KEY_LABEL = "droidpod-local-link-v1\n";
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int MAX_HEADER_BYTES = 32768;
    private static final SecureRandom RANDOM = new SecureRandom();

    /** What a handler behind the link answers: the status tsfunnel should see, and the payload. */
    static final class Answer {
        final int status;
        final byte[] body;

        Answer(int status, byte[] body) {
            this.status = status;
            this.body = body == null ? new byte[0] : body;
        }
    }

    /** Runs a request that passed the link's checks. */
    interface Handler {
        Answer handle(String method, String path, byte[] body) throws Exception;
    }

    /**
     * Told as each request on the connection begins to arrive, before its
     * header and body are read. A kept-alive connection carries requests from
     * different moments, so state that belongs to the arrival of a request
     * (such as the pause state) is captured here, not once per connection.
     */
    interface RequestArrival {
        void begin();
    }

    /** The peer could not be reached, did not prove itself, or sent something unreadable. */
    static final class LinkException extends IOException {
        /** False when the payload never left this process. */
        final boolean sent;

        LinkException(boolean sent, String message, Throwable cause) {
            super(message, cause);
            this.sent = sent;
        }
    }

    private final SecretKeySpec key; // null without a secret: every call and request is refused
    private final String instance = randomHex(16);
    private final Map<String, Long> seen = new HashMap<>();
    private final Map<String, String> peers = new ConcurrentHashMap<>();

    LocalLink(String secret) {
        SecretKeySpec k = null;
        if (secret != null && !secret.isEmpty()) {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                k = new SecretKeySpec(md.digest((KEY_LABEL + secret).getBytes(StandardCharsets.UTF_8)), "AES");
            } catch (GeneralSecurityException e) {
                k = null;
            }
        }
        key = k;
    }

    String instance() {
        return instance;
    }

    /**
     * The tag that marks a line of tsfunnel's output as an event from
     * tsfunnel itself rather than log text: the Java half of eventTagFor in
     * tsfunnel/events.go. Only the two processes that hold the secret can
     * compute it.
     */
    static String eventTag(String secret) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] sum = md.digest(("droidpod-event-tag-v1\n" + secret).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                sb.append(Character.forDigit((sum[i] >> 4) & 0xf, 16)).append(Character.forDigit(sum[i] & 0xf, 16));
            }
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (byte x : b) sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        return sb.toString();
    }

    /** A request id, nonce or instance id: 16 to 64 lower-case hex digits. */
    static boolean isToken(String s) {
        if (s == null || s.length() < 16 || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'f')) return false;
        }
        return true;
    }

    static String requestAad(String instance, String id, String ts, String method, String path) {
        return "v1|req|" + instance + "|" + id + "|" + ts + "|" + method + "|" + path;
    }

    static String answerAad(String instance, String id, int status) {
        return "v1|resp|" + instance + "|" + id + "|" + status;
    }

    byte[] seal(String aad, byte[] plaintext) throws GeneralSecurityException {
        if (key == null) throw new GeneralSecurityException("local link has no secret");
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(nonce);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, nonce));
        c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        byte[] ct = c.doFinal(plaintext == null ? new byte[0] : plaintext);
        byte[] out = new byte[NONCE_BYTES + ct.length];
        System.arraycopy(nonce, 0, out, 0, NONCE_BYTES);
        System.arraycopy(ct, 0, out, NONCE_BYTES, ct.length);
        return out;
    }

    byte[] open(String aad, byte[] sealed) throws GeneralSecurityException {
        if (key == null) throw new GeneralSecurityException("local link has no secret");
        if (sealed == null || sealed.length < NONCE_BYTES + TAG_BYTES) {
            throw new GeneralSecurityException("sealed message too short");
        }
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BYTES * 8, sealed, 0, NONCE_BYTES));
        c.updateAAD(aad.getBytes(StandardCharsets.UTF_8));
        return c.doFinal(sealed, NONCE_BYTES, sealed.length - NONCE_BYTES);
    }

    // ---- receiving -------------------------------------------------------------

    /**
     * Serves one connection: answers a hello, or checks a sealed request,
     * runs it through handler and seals the answer. The connection stays open
     * for further requests (HTTP/1.1 keep-alive) until the peer asks for
     * Connection: close, closes its end, or the idle socket times out.
     */
    void serve(Socket sock, Handler handler) throws IOException {
        serve(sock, handler, null);
    }

    /**
     * The same, calling onRequestArrival as each request on the connection
     * starts to arrive (before its header is read).
     */
    void serve(Socket sock, Handler handler, RequestArrival onRequestArrival) throws IOException {
        try (Socket s = sock) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(30_000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            while (true) {
                String headerBlock = readHeaderBlock(in, onRequestArrival);
                if (headerBlock == null || headerBlock.isEmpty()) return;
                String[] lines = headerBlock.split("\r\n");
                String[] requestLine = lines[0].split(" ");
                Map<String, String> headers = new HashMap<>();
                for (int i = 1; i < lines.length; i++) {
                    int idx = lines[i].indexOf(':');
                    if (idx > 0) {
                        headers.put(lines[i].substring(0, idx).trim().toLowerCase(java.util.Locale.ROOT),
                                lines[i].substring(idx + 1).trim());
                    }
                }
                String connection = headers.get("connection");
                String version = requestLine.length > 2 ? requestLine[2] : "HTTP/1.1";
                boolean keepAlive = !"close".equalsIgnoreCase(connection)
                        && (!"HTTP/1.0".equals(version) || "keep-alive".equalsIgnoreCase(connection));
                if (key == null || requestLine.length < 2 || !"POST".equals(requestLine[0])) {
                    writeAnswer(out, 401, null, null, false);
                    return;
                }
                String path = requestLine[1];

                if (HELLO_PATH.equals(path)) {
                    String nonce = headers.get("x-link-nonce");
                    if (!isToken(nonce)) {
                        writeAnswer(out, 401, null, null, false);
                        return;
                    }
                    writeAnswer(out, 200, null, sealOrNull("v1|hello|" + nonce, instance.getBytes(StandardCharsets.UTF_8)),
                            keepAlive);
                    if (!keepAlive) return;
                    continue;
                }

                String id = headers.get("x-link-id");
                String ts = headers.get("x-link-ts");
                String method = headers.get("x-link-method");
                long length = -1;
                try {
                    length = Long.parseLong(headers.getOrDefault("content-length", "-1"));
                } catch (NumberFormatException ignored) {
                }
                int maxReq = maxRequestBytesFor(path);
                // The size is checked before a byte of the body is read or stored.
                if (!isToken(id) || ts == null || !("GET".equals(method) || "POST".equals(method))
                        || length < NONCE_BYTES + TAG_BYTES || length > maxReq + NONCE_BYTES + TAG_BYTES) {
                    writeAnswer(out, 401, null, null, false);
                    return;
                }
                long tsMs;
                try {
                    tsMs = Long.parseLong(ts);
                } catch (NumberFormatException e) {
                    writeAnswer(out, 401, null, null, false);
                    return;
                }
                long nowMs = System.currentTimeMillis();
                if (Math.abs(nowMs - tsMs) > CLOCK_WINDOW_MS) {
                    writeAnswer(out, 401, null, null, false);
                    return;
                }
                byte[] sealed = readExact(in, (int) length);
                byte[] body;
                try {
                    body = open(requestAad(instance, id, ts, method, path), sealed);
                } catch (GeneralSecurityException e) {
                    writeAnswer(out, 401, null, null, false);
                    return;
                }
                // Only a request that proved the key gets to use up an id.
                if (!markSeen(id, tsMs, nowMs)) {
                    writeAnswer(out, 401, null, null, false);
                    return;
                }

                Answer answer;
                try {
                    answer = handler.handle(method, path, body);
                } catch (Exception e) {
                    answer = new Answer(500, null);
                }
                if (answer == null) answer = new Answer(500, null);
                byte[] sealedAnswer = sealOrNull(answerAad(instance, id, answer.status), answer.body);
                writeAnswer(out, 200, String.valueOf(answer.status), sealedAnswer, keepAlive);
                if (!keepAlive) return;
            }
        }
    }

    private byte[] sealOrNull(String aad, byte[] plaintext) {
        try {
            return seal(aad, plaintext);
        } catch (GeneralSecurityException e) {
            return null;
        }
    }

    boolean markSeen(String id, long tsMs, long nowMs) {
        synchronized (seen) {
            if (seen.containsKey(id)) return false;
            if (seen.size() >= MAX_SEEN / 2) {
                // An id whose timestamp has left the window can no longer be
                // replayed: the timestamp is sealed in, and the window check
                // refuses it.
                for (Iterator<Map.Entry<String, Long>> it = seen.entrySet().iterator(); it.hasNext();) {
                    if (nowMs - it.next().getValue() > 2 * CLOCK_WINDOW_MS) it.remove();
                }
                // Never forget an id that could still be replayed.
                if (seen.size() >= MAX_SEEN) return false;
            }
            seen.put(id, tsMs);
            return true;
        }
    }

    private static String readHeaderBlock(InputStream in, RequestArrival onRequestArrival) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int state = 0;
        int b;
        boolean arrived = false;
        while ((b = in.read()) != -1) {
            if (!arrived) {
                arrived = true;
                if (onRequestArrival != null) onRequestArrival.begin();
            }
            buf.write(b);
            if (state == 0 && b == '\r') state = 1;
            else if (state == 1 && b == '\n') state = 2;
            else if (state == 2 && b == '\r') state = 3;
            else if (state == 3 && b == '\n') break;
            else state = b == '\r' ? 1 : 0;
            if (buf.size() > MAX_HEADER_BYTES) throw new IOException("Header too large");
        }
        return buf.toString(StandardCharsets.UTF_8.name());
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n == -1) throw new IOException("request body cut short");
            off += n;
        }
        return buf;
    }

    private static void writeAnswer(OutputStream out, int httpStatus, String linkStatus, byte[] body,
            boolean keepAlive) throws IOException {
        if (body == null) {
            body = new byte[0];
            if (httpStatus == 200) httpStatus = 500;
        }
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(httpStatus).append(httpStatus == 200 ? " OK" : " Refused").append("\r\n");
        hdr.append("Content-Type: application/octet-stream\r\n");
        if (linkStatus != null) hdr.append("X-Link-Status: ").append(linkStatus).append("\r\n");
        hdr.append("Content-Length: ").append(body.length).append("\r\n");
        hdr.append("Connection: ").append(keepAlive ? "keep-alive" : "close").append("\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    // ---- sending ---------------------------------------------------------------

    /**
     * Sends one request to the peer at base (scheme://host:port) and returns
     * its status and payload. The request is sent only to a peer that proved
     * it holds the link secret.
     */
    Answer call(String base, String method, String path, byte[] body, int connectTimeoutMs, int readTimeoutMs)
            throws LinkException {
        if (key == null) throw new LinkException(false, "local link has no secret", null);
        for (int attempt = 0;; attempt++) {
            String peer = peers.get(base);
            boolean fresh = peer == null;
            if (fresh) {
                peer = hello(base, connectTimeoutMs, readTimeoutMs);
                peers.put(base, peer);
            }
            String id = randomHex(16);
            String ts = String.valueOf(System.currentTimeMillis());
            byte[] sealed;
            try {
                sealed = seal(requestAad(peer, id, ts, method, path), body);
            } catch (GeneralSecurityException e) {
                throw new LinkException(false, "could not seal the request", e);
            }
            Map<String, String> headers = new HashMap<>();
            headers.put("X-Link-Id", id);
            headers.put("X-Link-Ts", ts);
            headers.put("X-Link-Method", method);
            Raw raw;
            try {
                raw = post(base + path, headers, sealed, connectTimeoutMs, readTimeoutMs, MAX_ANSWER_BYTES);
            } catch (IOException e) {
                throw new LinkException(true, "local peer did not answer: " + e.getMessage(), e);
            }
            if (raw.status == 401) {
                // Refused before it ran. The peer may simply have restarted
                // and have a new instance id: prove it again and retry, once.
                peers.remove(base, peer);
                if (!fresh && attempt == 0) continue;
                throw new LinkException(false, "the local peer refused the request", null);
            }
            int status;
            try {
                status = Integer.parseInt(raw.linkStatus == null ? "" : raw.linkStatus);
            } catch (NumberFormatException e) {
                status = 0;
            }
            if (raw.status != 200 || status < 100) {
                throw new LinkException(true, "the local peer sent an unreadable answer", null);
            }
            try {
                return new Answer(status, open(answerAad(peer, id, status), raw.body));
            } catch (GeneralSecurityException e) {
                throw new LinkException(true, "the local peer sent an unreadable answer", e);
            }
        }
    }

    /** Asks whoever listens at base to prove it holds the link secret. Nothing of ours is sent. */
    private String hello(String base, int connectTimeoutMs, int readTimeoutMs) throws LinkException {
        String nonce = randomHex(16);
        Map<String, String> headers = new HashMap<>();
        headers.put("X-Link-Nonce", nonce);
        Raw raw;
        try {
            raw = post(base + HELLO_PATH, headers, new byte[0], connectTimeoutMs, readTimeoutMs, 4096);
        } catch (IOException e) {
            throw new LinkException(false, "local peer unreachable: " + e.getMessage(), e);
        }
        try {
            if (raw.status == 200) {
                String peer = new String(open("v1|hello|" + nonce, raw.body), StandardCharsets.UTF_8);
                if (isToken(peer)) return peer;
            }
        } catch (GeneralSecurityException ignored) {
        }
        throw new LinkException(false, "the local peer could not prove it holds the link secret", null);
    }

    private static final class Raw {
        int status;
        String linkStatus;
        byte[] body;
    }

    private static Raw post(String url, Map<String, String> headers, byte[] body, int connectTimeoutMs,
            int readTimeoutMs, int maxAnswer) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection(Proxy.NO_PROXY);
        try {
            c.setConnectTimeout(connectTimeoutMs);
            c.setReadTimeout(readTimeoutMs);
            c.setRequestMethod("POST");
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            // One connection per call from this side: HttpURLConnection's shared
            // keep-alive cache is keyed by host and port, so after tsfunnel
            // restarts it could hand back a socket to the old process. RPC
            // traffic (tsfunnel -> app) still uses keep-alive.
            c.setRequestProperty("Connection", "close");
            for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setDoOutput(true);
            // A fixed length also keeps the connection from resending a request by itself.
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream os = c.getOutputStream()) {
                os.write(body);
            }
            Raw raw = new Raw();
            raw.status = c.getResponseCode();
            raw.linkStatus = c.getHeaderField("X-Link-Status");
            InputStream in = raw.status < 400 ? c.getInputStream() : c.getErrorStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            if (in != null) {
                try (InputStream is = in) {
                    byte[] chunk = new byte[8192];
                    int n;
                    while ((n = is.read(chunk)) != -1) {
                        if (buf.size() + n > maxAnswer) throw new IOException("answer too large");
                        buf.write(chunk, 0, n);
                    }
                }
            }
            raw.body = buf.toByteArray();
            return raw;
        } finally {
            c.disconnect();
        }
    }
}
