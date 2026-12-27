package me.hyunseob.droidpod.browser;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.widget.Toast;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.R;

/** Chromium writes into private cache. Only a completed file becomes visible in Downloads (API 29+). */
final class BrowserDownloads {
    private record Pending(File file, String name, String type) {}
    private static final ExecutorService copies = Executors.newSingleThreadExecutor();
    private final Context app;
    private final Map<Integer, Pending> pending = new HashMap<>();

    BrowserDownloads(Context app) { this.app = app; }

    // Before the engine starts, no active tab can own one of these files.
    static void cleanCache(File cache) {
        File[] files = cache.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (file.isFile() && file.getName().matches(
                    "browser-[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}(?:\\.crdownload)?")) file.delete();
        }
    }

    String start(int id, String suggested, String type) {
        File file = new File(app.getCacheDir(), "browser-" + UUID.randomUUID());
        pending.put(id, new Pending(file, name(suggested), type));
        message(R.string.browser_downloading);
        return file.getAbsolutePath();
    }

    static String name(String suggested) {
        String safe = suggested == null ? "" : suggested.replaceAll("[\\\\/:*?\"<>|\\p{Cc}\\p{Cf}]", "_").trim();
        if (safe.isEmpty() || safe.startsWith(".") || safe.length() > 160) return "download";
        return safe;
    }

    void finish(int id, boolean complete) {
        Pending item = pending.remove(id);
        if (item == null) return;
        copies.execute(() -> {
            boolean ok = complete && publish(app.getContentResolver(), item.file, item.name, item.type);
            item.file.delete();
            message(ok ? R.string.browser_saved : R.string.browser_download_failed);
        });
    }

    void cancel() {
        for (int id : new java.util.ArrayList<>(pending.keySet())) finish(id, false);
    }

    static boolean publish(ContentResolver resolver, File file, String name, String type) {
        Uri destination = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
            values.put(MediaStore.MediaColumns.MIME_TYPE, type == null || type.isEmpty() ? "application/octet-stream" : type);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            destination = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (destination == null) return false;
            try (OutputStream stream = resolver.openOutputStream(destination)) {
                if (stream == null) throw new IOException();
                Files.copy(file.toPath(), stream);
            }
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(destination, values, null, null) != 1) throw new IOException();
            return true;
        } catch (IOException | RuntimeException failure) {
            if (destination != null) {
                try { resolver.delete(destination, null, null); } catch (RuntimeException ignored) {}
            }
            return false;
        }
    }

    private void message(int id) {
        new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(app, id, Toast.LENGTH_SHORT).show());
    }
}
