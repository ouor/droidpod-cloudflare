package me.hyunseob.droidpod;

import android.content.Context;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONObject;

/**
 * Short-lived handles ({@code file_id}) to the exact JPEG bytes DroidPod has
 * already delivered, kept in the app's memory only, never on disk.
 *
 * <p>A handle belongs to the client ({@code _caller_id}) a capture was
 * delivered to, expires {@link #TTL_MS} after the capture on the monotonic
 * clock, and is bounded: at most {@link #MAX_ENTRIES_PER_CLIENT} files and
 * {@link #MAX_BYTES_PER_CLIENT} bytes per client, and
 * {@link #MAX_BYTES_TOTAL} bytes across all clients. The least recently used
 * entry is evicted first. Storing is best-effort: {@link #put} returns null
 * when a handle cannot be kept, and the capture that produced the bytes is
 * not affected.
 *
 * <p>Clearing happens with the cached screenshot geometry ({@link #clear}):
 * pause, screen off, a revoked client, a protected app on screen, a change to
 * the protected-app list and service teardown all drop every handle.
 */
class ImageStore {
    private static final String TAG = "DroidPod";

    /** How long a handle stays usable after its capture. */
    static final long TTL_MS = 5L * 60L * 1000L;
    /** Files kept for one client at a time. */
    static final int MAX_ENTRIES_PER_CLIENT = 8;
    /** JPEG bytes kept for one client at a time. */
    static final long MAX_BYTES_PER_CLIENT = 8L * 1024L * 1024L;
    /** JPEG bytes kept across all clients at a time. */
    static final long MAX_BYTES_TOTAL = 32L * 1024L * 1024L;

    /** 192 random bits: more than the 128 the handle requires, nothing else encoded. */
    private static final int TOKEN_BYTES = 24;
    private static final String PREFIX = "file_";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** One delivered JPEG, with the successful copy result per destination. */
    static final class Entry {
        final String id;
        final String client;
        final byte[] jpeg;
        /** Wall-clock capture time, for the gallery file name and DATE_TAKEN. */
        final long capturedAt;
        /** Monotonic time the handle was issued; the TTL counts from here. */
        final long storedAt;
        /** destination -> the success result the first copy to it produced. */
        final Map<String, JSONObject> copies = new LinkedHashMap<>();

        Entry(String id, String client, byte[] jpeg, long capturedAt, long storedAt) {
            this.id = id;
            this.client = client;
            this.jpeg = jpeg;
            this.capturedAt = capturedAt;
            this.storedAt = storedAt;
        }
    }

    /** Why {@link #find} found nothing; kept for the phone log only. */
    static final class Lookup {
        final Entry entry;
        final String reason;

        Lookup(Entry entry, String reason) {
            this.entry = entry;
            this.reason = reason;
        }
    }

    private static final class ClientState {
        int count;
        long bytes;
    }

    private final Object lock = new Object();
    /** Access order: the eldest entry is the least recently used. */
    private final LinkedHashMap<String, Entry> entries =
            new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, ClientState> clients = new HashMap<>();
    private long totalBytes;

    /**
     * Keeps {@code jpeg} for {@code client} and returns its new {@code file_id},
     * or null when it cannot be kept (too large for the limits, or the store
     * failed). Never throws for a best-effort caller.
     */
    String put(String client, byte[] jpeg, long capturedAt) {
        if (jpeg == null || jpeg.length == 0) return null;
        if (jpeg.length > MAX_BYTES_PER_CLIENT || jpeg.length > MAX_BYTES_TOTAL) return null;
        String c = client == null ? "" : client;
        try {
            synchronized (lock) {
                long now = SystemClock.elapsedRealtime();
                purgeExpiredLocked(now);
                while (true) {
                    ClientState cs = clients.get(c);
                    int count = cs == null ? 0 : cs.count;
                    long bytes = cs == null ? 0 : cs.bytes;
                    if (count < MAX_ENTRIES_PER_CLIENT && bytes + jpeg.length <= MAX_BYTES_PER_CLIENT) {
                        break;
                    }
                    Entry victim = eldestForLocked(c);
                    if (victim == null) return null;
                    removeLocked(victim);
                }
                while (totalBytes + jpeg.length > MAX_BYTES_TOTAL) {
                    Entry victim = eldestLocked();
                    if (victim == null) return null;
                    removeLocked(victim);
                }
                String id = newIdLocked();
                Entry e = new Entry(id, c, jpeg, capturedAt, now);
                entries.put(id, e);
                ClientState cs = clients.get(c);
                if (cs == null) {
                    cs = new ClientState();
                    clients.put(c, cs);
                }
                cs.count++;
                cs.bytes += jpeg.length;
                totalBytes += jpeg.length;
                return id;
            }
        } catch (RuntimeException e) {
            // Best effort: a capture never fails because a handle could not be kept.
            Log.w(TAG, "file_id not issued: " + e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Looks a handle up for {@code client}. A missing, expired or other
     * client's handle gives a null entry and the internal reason.
     */
    Lookup find(String client, String fileId) {
        String c = client == null ? "" : client;
        String id = fileId == null ? "" : fileId;
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            Entry e = entries.get(id);
            if (e == null) return new Lookup(null, "unknown");
            if (now - e.storedAt >= TTL_MS) {
                removeLocked(e);
                return new Lookup(null, "expired");
            }
            if (!e.client.equals(c)) return new Lookup(null, "other_client");
            return new Lookup(e, "");
        }
    }

    /**
     * {@code phone_files} {@code copy} to the gallery: writes the JPEG behind
     * {@code fileId} to Pictures/DroidPod. The same destination on the same
     * handle returns the first success result again without writing a second
     * file; a failed write leaves the handle usable for a retry.
     */
    JSONObject copyToGallery(Context ctx, String client, String fileId) throws BridgeException {
        return copyTo(ctx, client, fileId, FileRules.DEST_GALLERY, null);
    }

    /**
     * Copies a screenshot JPEG handle to {@code gallery} or {@code downloads}.
     * The same {@code (destination, filename)} on the same handle returns the
     * first success result again without writing a second file.
     */
    JSONObject copyTo(Context ctx, String client, String fileId, String destination,
            String requestedFilename) throws BridgeException {
        Lookup look = find(client, fileId);
        if (look.entry == null) {
            Log.i(TAG, "phone_files copy: file_id " + mask(fileId) + " not usable (" + look.reason + ")");
            throw notFound();
        }
        Entry e = look.entry;
        String effectiveName = (requestedFilename != null && !requestedFilename.isEmpty())
                ? requestedFilename : GallerySave.fileName(e.capturedAt);
        String copyKey = destination + "\0" + effectiveName;
        synchronized (e) {
            // It can expire or be evicted while this call waited for the handle's lock.
            String gone = null;
            synchronized (lock) {
                if (entries.get(e.id) != e) {
                    gone = "evicted";
                } else if (SystemClock.elapsedRealtime() - e.storedAt >= TTL_MS) {
                    removeLocked(e);
                    gone = "expired";
                }
            }
            if (gone != null) {
                Log.i(TAG, "phone_files copy: file_id " + mask(fileId) + " not usable (" + gone + ")");
                throw notFound();
            }
            JSONObject cached = e.copies.get(copyKey);
            if (cached != null) return copyOf(cached);
            GallerySave.Saved saved = GallerySave.save(
                    ctx, destination, e.jpeg, effectiveName, FileRules.MIME_JPEG, e.capturedAt);
            JSONObject result = saved.toJson(destination);
            e.copies.put(copyKey, result);
            return copyOf(result);
        }
    }

    /** Active non-expired screenshot handles for {@code client}, newest first. */
    List<Entry> list(String client, String query, int limit) {
        String c = client == null ? "" : client;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.US);
        List<Entry> matched = new ArrayList<>();
        synchronized (lock) {
            long now = SystemClock.elapsedRealtime();
            purgeExpiredLocked(now);
            for (Entry e : entries.values()) {
                if (!e.client.equals(c)) continue;
                String name = GallerySave.fileName(e.capturedAt);
                if (!q.isEmpty() && !name.toLowerCase(Locale.US).contains(q)) continue;
                matched.add(e);
            }
        }
        Collections.reverse(matched);
        if (limit > 0 && matched.size() > limit) {
            return matched.subList(0, limit);
        }
        return matched;
    }

    private static JSONObject copyOf(JSONObject o) {
        try {
            return new JSONObject(o.toString());
        } catch (Exception e) {
            return o;
        }
    }

    static BridgeException notFound() {
        return BridgeException.notSent("file_id_not_found",
                "No usable file_id for this client. Call screenshot with target phone and use its file_id.");
    }

    /** Drops every handle and cached copy result. */
    void clear() {
        synchronized (lock) {
            entries.clear();
            clients.clear();
            totalBytes = 0;
        }
    }

    /** How many handles are held now. */
    int size() {
        synchronized (lock) {
            return entries.size();
        }
    }

    /** JPEG bytes held now, across all clients; for tests. */
    long bytes() {
        synchronized (lock) {
            return totalBytes;
        }
    }

    private void purgeExpiredLocked(long now) {
        Iterator<Entry> it = entries.values().iterator();
        while (it.hasNext()) {
            Entry e = it.next();
            if (now - e.storedAt >= TTL_MS) {
                untrackLocked(e);
                it.remove();
            }
        }
    }

    private Entry eldestLocked() {
        Iterator<Entry> it = entries.values().iterator();
        return it.hasNext() ? it.next() : null;
    }

    private Entry eldestForLocked(String client) {
        for (Entry e : entries.values()) {
            if (e.client.equals(client)) return e;
        }
        return null;
    }

    private void removeLocked(Entry e) {
        if (entries.remove(e.id) == null) return;
        untrackLocked(e);
    }

    private void untrackLocked(Entry e) {
        ClientState cs = clients.get(e.client);
        if (cs != null) {
            cs.count--;
            cs.bytes -= e.jpeg.length;
            if (cs.count <= 0) clients.remove(e.client);
        }
        totalBytes -= e.jpeg.length;
        if (totalBytes < 0) totalBytes = 0;
    }

    private String newIdLocked() {
        while (true) {
            byte[] token = new byte[TOKEN_BYTES];
            RANDOM.nextBytes(token);
            String id = PREFIX + Base64.encodeToString(token,
                    Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
            if (!entries.containsKey(id)) return id;
        }
    }

    /** A handle with its random part hidden, for logs. Never returns the token. */
    static String mask(String fileId) {
        if (fileId == null) return "(null)";
        int cut = fileId.indexOf('_');
        if (cut >= 0 && cut <= 8) return fileId.substring(0, cut + 1) + "…";
        return fileId.isEmpty() ? "(empty)" : "…";
    }
}
