package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * MediaProjection screenshot fallback for Android 10 and older (SDK &lt; 30),
 * where the accessibility takeScreenshot API does not exist.
 *
 * <p>Isolated legacy facade: on SDK &gt;= 30 every entry point is a no-op or a
 * refusal, so the modern path never touches MediaProjection. Consent is
 * granted only by the user tapping the button in {@link MainActivity} —
 * a remote client can never trigger the system consent dialog. Until consent
 * exists, screenshots fail with the structured {@code screenshot_consent}
 * error telling the user to open DroidPod and enable screenshots.
 *
 * <p>Only the MediaProjection token is kept. Each capture creates its own
 * ImageReader + VirtualDisplay and releases both in {@code finally}, so
 * nothing mirrors the screen between screenshots. Guards run before and
 * after the frame is taken; a frame that fails the post-check is recycled
 * and never encoded.
 *
 * <p>Sessions are generation-tracked: every consent claim and every release
 * bumps the generation, so a cancelled consent result, a late
 * {@code MediaProjection.Callback.onStop()}, or a previous
 * {@link LegacyCaptureService} teardown cannot reactivate or tear down a
 * newer session. {@code LOCK} is held only for short state transitions —
 * service startup waits and frame polling happen outside it, so a
 * main-thread Pause/{@code onDestroy} calling {@link #release} never waits
 * behind them. Consent-pending is separate from projection release:
 * releasing the projection never clears a consent dialog still on screen.
 */
final class LegacyScreenCapture {
    /** Screen protections a capture must pass, supplied by the accessibility service. */
    interface Guards {
        void check() throws Exception;
    }

    /** Frame source, replaced by a fake in tests. */
    interface Backend {
        Bitmap captureOnce(Context ctx) throws Exception;
    }

    /** Intent extra carrying the session generation to {@link LegacyCaptureService}. */
    static final String EXTRA_GENERATION = "legacy_generation";

    private static final Object LOCK = new Object();
    private static MediaProjection projection;
    private static HandlerThread thread;
    /** Bumped on every consent claim and release; identifies the live session. */
    private static long generation;
    /** Generation that currently owns {@link #projection}, or 0 when none does. */
    private static long activeGeneration;
    /** Generation of the consent dialog currently showing, or 0 when none is.
     *  Separate from {@link #generation}: releasing the projection bumps the
     *  session generation but must not orphan a dialog still on screen. */
    private static long consentGeneration;
    private static volatile Backend backend;

    private LegacyScreenCapture() {}

    static boolean isLegacy() {
        return Build.VERSION.SDK_INT < 30;
    }

    static boolean consentPending() {
        return isLegacy() && BridgeState.get().legacyConsentPending;
    }

    static boolean ready() {
        return isLegacy() && BridgeState.get().legacyScreenshotReady;
    }

    static void setBackendForTest(Backend b) {
        backend = b;
    }

    /** Current session generation, for tests and the capture service. */
    static long generation() {
        synchronized (LOCK) {
            return generation;
        }
    }

    /**
     * Marks consent as pending; MainActivity then shows the system dialog.
     * Returns the consent generation, or 0 on modern SDKs. If showing the
     * dialog fails, the caller hands the generation to {@link #cancelConsent}
     * so the pending flag cannot stick.
     */
    static long beginConsent() {
        if (!isLegacy()) return 0;
        long gen;
        synchronized (LOCK) {
            gen = ++generation;
            consentGeneration = gen;
            // BridgeState moves in the same block as the session, so the UI
            // can never disagree with the real state (review item 3).
            BridgeState.update(bs -> bs.legacyConsentPending = true);
        }
        BrowserDisplay.refresh();
        return gen;
    }

    /** Clears a pending consent that never reached a result (dialog failed to show, activity torn down). */
    static void cancelConsent(long gen) {
        if (!isLegacy()) return;
        synchronized (LOCK) {
            if (gen != 0 && gen != consentGeneration) return;
            consentGeneration = 0;
            BridgeState.update(bs -> bs.legacyConsentPending = false);
        }
        BrowserDisplay.refresh();
    }

    /**
     * Handles the consent result handed back by MainActivity. On success the
     * mediaProjection foreground service is started first (required before
     * getMediaProjection on API 29) and awaited via its foreground latch —
     * no sleeps, and no lock held across the wait. Granting consent while
     * paused starts nothing. Returns true when screenshots are now usable.
     */
    static boolean onConsentResult(Context ctx, int resultCode, Intent data) {
        if (!isLegacy() || ctx == null) return false;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            consentGeneration = 0;
            BridgeState.update(bs -> bs.legacyConsentPending = false);
        }
        BrowserDisplay.refresh();
        if (resultCode != Activity.RESULT_OK || data == null || Prefs.isPaused(app)) {
            release(app);
            return false;
        }
        final long gen;
        synchronized (LOCK) {
            gen = ++generation;
            activeGeneration = gen;
        }
        try {
            // Drop any previous session first; its late callbacks carry an
            // older generation and cannot touch this one.
            stopProjectionAndService(app, gen);
            if (!isCurrent(gen)) return false;
            CountDownLatch foreground = LegacyCaptureService.expectForeground();
            Intent svc = new Intent(app, LegacyCaptureService.class)
                    .putExtra(EXTRA_GENERATION, gen);
            if (Build.VERSION.SDK_INT >= 26) {
                app.startForegroundService(svc);
            } else {
                app.startService(svc);
            }
            if (!foreground.await(10, TimeUnit.SECONDS)) {
                releaseSession(app, gen);
                return false;
            }
            if (!isCurrent(gen) || Prefs.isPaused(app)) {
                releaseSession(app, gen);
                return false;
            }
            MediaProjectionManager mgr = (MediaProjectionManager)
                    app.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            MediaProjection p = mgr == null ? null : mgr.getMediaProjection(resultCode, data);
            if (p == null) {
                releaseSession(app, gen);
                return false;
            }
            HandlerThread t = new HandlerThread("droidpod-legacy-capture");
            t.start();
            p.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    releaseSession(app, gen);
                }
            }, new Handler(t.getLooper()));
            synchronized (LOCK) {
                if (gen != generation || activeGeneration != gen) {
                    // Superseded while starting: drop only what we made.
                    try {
                        p.stop();
                    } catch (Exception ignored) {
                    }
                    t.quitSafely();
                    return false;
                }
                projection = p;
                thread = t;
                // Ready flips with the session, under the same lock. Pending
                // was cleared at the top; a newer dialog may own it by now,
                // so it is not cleared again here.
                BridgeState.update(bs -> bs.legacyScreenshotReady = true);
            }
            return true;
        } catch (Exception e) {
            releaseSession(app, gen);
            return false;
        }
    }

    private static boolean isCurrent(long gen) {
        synchronized (LOCK) {
            return gen == generation && activeGeneration == gen;
        }
    }

    /**
     * Captures one frame. Refuses with {@code screenshot_consent} when the
     * user has not enabled screenshots in the app; never asks remotely.
     * Frame polling runs outside {@code LOCK}; if the session was released
     * mid-capture the frame is recycled and the capture refused.
     */
    static Bitmap capture(Context ctx, Guards guards) throws Exception {
        if (!isLegacy()) {
            throw BridgeException.failed("screenshot_failed",
                    "Legacy capture is not used on this Android version.");
        }
        guards.check();
        final long gen;
        final MediaProjection p;
        final HandlerThread t;
        synchronized (LOCK) {
            gen = generation;
            p = projection;
            t = thread;
        }
        Bitmap frame;
        Backend b = backend;
        if (b != null) {
            frame = b.captureOnce(ctx);
        } else {
            if (p == null) {
                throw BridgeException.failed("screenshot_consent",
                        "Screenshots are not enabled on this phone yet. Open DroidPod "
                                + "on the phone and tap Enable screenshots, then retry.")
                        .put("action_required", "enable_screenshots_in_app");
            }
            frame = captureFrame(ctx, p, t);
        }
        try {
            guards.check();
            synchronized (LOCK) {
                if (gen != generation) {
                    throw BridgeException.guarded("protected_ui",
                            "Screenshot session ended while capturing.");
                }
            }
        } catch (Exception e) {
            frame.recycle();
            throw e;
        }
        return frame;
    }

    /** One on-demand mirror: reader + display exist only for this frame. */
    private static Bitmap captureFrame(Context ctx, MediaProjection p, HandlerThread t)
            throws Exception {
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        Display display0 = wm == null ? null : wm.getDefaultDisplay();
        if (display0 == null) {
            throw BridgeException.failed("screenshot_failed", "No default display");
        }
        DisplayMetrics metrics = new DisplayMetrics();
        display0.getRealMetrics(metrics);
        int width = metrics.widthPixels;
        int height = metrics.heightPixels;
        if (width <= 0 || height <= 0) {
            throw BridgeException.failed("screenshot_failed", "Display has no size");
        }
        ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2);
        VirtualDisplay display = null;
        try {
            display = p.createVirtualDisplay(
                    "droidpod-screenshot", width, height, metrics.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(), null,
                    t == null ? null : new Handler(t.getLooper()));
            if (display == null) {
                throw BridgeException.failed("screenshot_failed",
                        "createVirtualDisplay returned null");
            }
            Image image = null;
            long deadline = System.currentTimeMillis() + 4000;
            while (image == null && System.currentTimeMillis() < deadline) {
                image = reader.acquireLatestImage();
                if (image == null) Thread.sleep(120);
            }
            if (image == null) {
                throw BridgeException.failed("screenshot_failed",
                        "MediaProjection produced no frame");
            }
            try {
                return bitmapFrom(image, width, height);
            } finally {
                image.close();
            }
        } finally {
            if (display != null) display.release();
            reader.close();
        }
    }

    static Bitmap bitmapFrom(Image image, int width, int height) throws BridgeException {
        if (width <= 0 || height <= 0) {
            throw BridgeException.failed("screenshot_failed", "Captured frame has no size");
        }
        Image.Plane[] planes = image.getPlanes();
        if (planes == null || planes.length == 0) {
            throw BridgeException.failed("screenshot_failed", "Captured frame has no planes");
        }
        Image.Plane plane = planes[0];
        return bitmapFromPlane(plane.getBuffer(), plane.getPixelStride(),
                plane.getRowStride(), width, height);
    }

    /** Stride/padding core of {@link #bitmapFrom}, split out so tests can drive it directly. */
    static Bitmap bitmapFromPlane(ByteBuffer buffer, int pixelStride, int rowStride,
            int width, int height) throws BridgeException {
        if (width <= 0 || height <= 0) {
            throw BridgeException.failed("screenshot_failed", "Captured frame has no size");
        }
        if (pixelStride <= 0 || rowStride < pixelStride * width || buffer == null) {
            throw BridgeException.failed("screenshot_failed", "Captured frame has bad strides");
        }
        int rowPadding = rowStride - pixelStride * width;
        if (rowPadding % pixelStride != 0) {
            throw BridgeException.failed("screenshot_failed", "Captured frame row padding is unaligned");
        }
        if (buffer.remaining() < rowStride * (height - 1) + pixelStride * width) {
            throw BridgeException.failed("screenshot_failed", "Captured frame buffer is too small");
        }
        // The last row may carry no padding, so the buffer can be shorter
        // than rowStride * height and copyPixelsFromBuffer would throw.
        // Copy row by row into a tight bitmap instead.
        Bitmap out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            ByteBuffer rows = ByteBuffer.allocate(pixelStride * width * height);
            ByteBuffer src = buffer.duplicate();
            int base = src.position();
            for (int y = 0; y < height; y++) {
                src.limit(base + y * rowStride + pixelStride * width);
                src.position(base + y * rowStride);
                rows.put(src);
            }
            rows.rewind();
            out.copyPixelsFromBuffer(rows);
            Bitmap result = out;
            out = null;
            return result;
        } catch (RuntimeException e) {
            throw BridgeException.failed("screenshot_failed", "Captured frame could not be read");
        } finally {
            if (out != null) out.recycle();
        }
    }

    /**
     * Drops the projection and stops the capture service. Called on pause,
     * revoke, service/accessibility teardown and MediaProjection.onStop, so
     * consent never outlives the access it was granted for. Consent-pending
     * is deliberately untouched: a dialog still on screen stays pending.
     * A no-op on API 30+, which never starts the legacy service.
     */
    static void release(Context ctx) {
        if (!isLegacy()) return;
        final long gen;
        synchronized (LOCK) {
            gen = ++generation;
            activeGeneration = 0;
            BridgeState.update(bs -> bs.legacyScreenshotReady = false);
        }
        stopProjectionAndService(ctx, gen);
    }

    /** Releases only if {@code gen} is still the live session. */
    static void releaseSession(Context ctx, long gen) {
        if (!isLegacy() || gen == 0) return;
        synchronized (LOCK) {
            if (gen != generation) return;
            generation++;
            activeGeneration = 0;
            BridgeState.update(bs -> bs.legacyScreenshotReady = false);
        }
        stopProjectionAndService(ctx, gen);
    }

    /**
     * Stops the stored projection/thread/service outside {@code LOCK}. When
     * {@code forGen} is a consent claim still starting up, the service is
     * stopped so it can be restarted fresh for that generation; the caller
     * re-checks currency before starting it again.
     */
    private static void stopProjectionAndService(Context ctx, long forGen) {
        final MediaProjection p;
        final HandlerThread t;
        synchronized (LOCK) {
            p = projection;
            projection = null;
            t = thread;
            thread = null;
        }
        if (p != null) {
            try {
                p.stop();
            } catch (Exception ignored) {
            }
        }
        if (t != null) t.quitSafely();
        if (ctx != null) {
            try {
                ctx.getApplicationContext()
                        .stopService(new Intent(ctx, LegacyCaptureService.class));
            } catch (Exception ignored) {
            }
        }
    }
}
