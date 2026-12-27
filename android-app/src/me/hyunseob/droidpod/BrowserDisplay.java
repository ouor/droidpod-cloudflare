package me.hyunseob.droidpod;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.lang.ref.WeakReference;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;

/** The explicit viewer and the floating preview share one read-only display listener. */
final class BrowserDisplay {
    private BrowserDisplay() { }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final int REMOVAL_MS = 40, RESHOW_MS = 1000;
    private static volatile long hiddenAtUptimeMs = -REMOVAL_MS;
    private static final Runnable restore = BrowserDisplay::refresh;
    private static int phoneCalls;
    private static long restoreAt;
    private static volatile WeakReference<BrowserActivity> current = new WeakReference<>(null);
    private static volatile WeakReference<BrowserActivity> last = current;
    private static volatile String task = "";
    private static String dismissed = "";
    private static int actions;

    static Intent intent(Context context) {
        return new Intent(context, BrowserActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION);
    }

    static int launchBlockReason(Context ctx) {
        if (Build.VERSION.SDK_INT < ManagedBrowserEngine.MIN_ANDROID_API) return R.string.browser_requires_android_10;
        if (!Prefs.browserEnabled(ctx)) return R.string.browser_disabled;
        if (Prefs.isPaused(ctx)) return R.string.status_paused;
        return BrowserRpc.glance(ctx).reason().isEmpty() ? 0 : R.string.browser_status_failed;
    }

    private static BrowserPipOverlay pip() {
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        return ax == null ? null : ax.browserPip;
    }

    /** Called under the manager lock. Never call back into it inline. */
    static void taskChanged(String id) {
        task = id;
        changed();
    }

    private static final Runnable update = BrowserDisplay::refresh;

    static void changed() {
        if (pip() != null && !main.hasCallbacks(update)) main.post(update);
    }

    static void guardChanged() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post(BrowserDisplay::guardChanged);
            return;
        }
        BrowserPipOverlay preview = pip();
        if (preview != null) preview.guardChanged();
    }

    static void refresh() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            changed();
            return;
        }
        BrowserPipOverlay preview = pip();
        if (preview != null) preview.refresh();
    }

    static String eligibleTask(PhoneAccessibilityService ax) {
        String id = task;
        if (id.isEmpty() || id.equals(dismissed) || current.get() != null || phoneBusy()
                || ax != PhoneAccessibilityService.instance || ax.blackScreen != null
                || Build.VERSION.SDK_INT < ManagedBrowserEngine.MIN_ANDROID_API
                || !Prefs.browserEnabled(ax) || !Prefs.browserShowOnPhone(ax) || Prefs.isPaused(ax)
                || TakeControl.blocked(ax) || TakeControl.pendingNotificationReturn(ax) != null
                || LegacyScreenCapture.consentPending() || !ax.isScreenOn()) return "";
        KeyguardManager keyguard = ax.getSystemService(KeyguardManager.class);
        return keyguard != null && !keyguard.isKeyguardLocked() ? id : "";
    }

    static void dismiss(String id) {
        dismissed = id;
        refresh();
    }

    static void resumed(BrowserActivity activity) {
        last = current = new WeakReference<>(activity);
        refresh();
    }

    static void paused(BrowserActivity activity) {
        if (current.get() == activity) current = new WeakReference<>(null);
        refresh();
    }

    static boolean acting() {
        return actions > 0;
    }

    static BrowserActivity actionStarted(String client, String id) {
        BrowserActivity watching = current.get();
        main.post(() -> {
            actions++;
            if (watching != null && current.get() == watching && !id.isEmpty()) watching.actionStarted(client, id);
            refresh();
        });
        return watching;
    }

    static void actionEnded(BrowserActivity watching) {
        main.post(() -> {
            actions--;
            if (watching != null && current.get() == watching) watching.actionEnded();
            refresh();
        });
    }

    static void pointer(String page, long document, int x, int y, int scroll) {
        BrowserActivity watching = current.get();
        BrowserPipOverlay preview = pip();
        main.post(() -> {
            if (watching != null && current.get() == watching) watching.pointer(page, document, x, y, scroll);
            else if (preview != null && pip() == preview) preview.pointer(page, document, x, y, scroll);
        });
    }

    static boolean privateScreen() {
        BrowserActivity screen = current.get();
        return screen != null && screen.foreground();
    }

    static void close() {
        task = "";
        refresh();
        BrowserActivity activity = last.get();
        if (activity != null) main.post(activity::finish);
    }

    // Window events, guard results and browser activity can all refresh during the quiet period.
    private static synchronized boolean phoneBusy() {
        return phoneCalls != 0 || SystemClock.uptimeMillis() < restoreAt;
    }

    static void removed() {
        hiddenAtUptimeMs = SystemClock.uptimeMillis();
    }

    /** Callers must pair even a failed start with phoneFinished. Never inject through a late window. */
    static boolean phoneStarted() {
        synchronized (BrowserDisplay.class) {
            phoneCalls++;
            main.removeCallbacks(restore);
        }
        BrowserPipOverlay preview = pip();
        try {
            if (preview != null && preview.showing()) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    if (!preview.hide()) return false;
                } else {
                    CountDownLatch gone = new CountDownLatch(1);
                    main.post(() -> {
                        synchronized (BrowserDisplay.class) {
                            if (phoneCalls == 0) return; // The caller already timed out.
                        }
                        if (preview.hide()) gone.countDown();
                    });
                    if (!gone.await(650, TimeUnit.MILLISECONDS)) return false;
                }
            }
            // Another call, a task close or even a disconnect may just have removed the layer.
            long left = hiddenAtUptimeMs + REMOVAL_MS - SystemClock.uptimeMillis();
            if (left > 0) Thread.sleep(left);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    static synchronized void phoneFinished() {
        if (--phoneCalls != 0) return;
        restoreAt = SystemClock.uptimeMillis() + RESHOW_MS;
        main.postAtTime(restore, restoreAt);
    }
}
