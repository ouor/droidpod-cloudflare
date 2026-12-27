package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.database.ContentObserver;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;

/** Owned by the bridge. Lifecycle callbacks and the delayed check run on the main thread. */
final class AccessibilityMonitor {
    private static final int ALERT_ID = 4;
    private static final long GRACE_MS = 15_000;
    private static final long RETRY_MS = 5_000;
    private static final int MAX_RETRIES = 2;
    private final Context ctx;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable check = this::warnIfStillUnbound;
    private final ContentObserver observer = new ContentObserver(handler) {
        @Override public void onChange(boolean selfChange) { refresh(); }
    };
    private boolean running;
    private boolean pending;
    private boolean posted;
    private int retriesLeft;

    AccessibilityMonitor(Context ctx) {
        this.ctx = ctx;
    }

    // The list can include unrelated services. Only return whether our exact component is in it.
    // A restricted settings provider must not prevent status, recovery or startup.
    static Boolean configured(Context ctx) {
        try {
            String list = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(list)) return false;
            ComponentName own = new ComponentName(ctx, PhoneAccessibilityService.class);
            TextUtils.SimpleStringSplitter entries = new TextUtils.SimpleStringSplitter(':');
            entries.setString(list);
            for (String entry : entries) {
                if (own.equals(ComponentName.unflattenFromString(entry))) return true;
            }
            return false;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    // Keep the existing tool error code. phone_status gives the more specific recovery steps.
    static BridgeException disconnected(Context ctx) {
        return BridgeException.notSent("accessibility_disabled", Boolean.FALSE.equals(configured(ctx))
                ? "The DroidPod accessibility service is not enabled on the phone."
                : "The DroidPod accessibility service is disconnected. Check status for recovery steps.");
    }

    void start() {
        running = true;
        try {
            ctx.getContentResolver().registerContentObserver(Settings.Secure.getUriFor(
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES), false, observer);
        } catch (RuntimeException ignored) {} // The service callbacks still work.
        refresh();
    }

    void stop() {
        running = false;
        try {
            ctx.getContentResolver().unregisterContentObserver(observer);
        } catch (RuntimeException ignored) {}
        reset();
    }

    void refresh() {
        if (!running) return;
        if (PhoneAccessibilityService.instance != null || Boolean.FALSE.equals(configured(ctx))) {
            reset();
        } else if (!pending && !posted) {
            // Changes to other services must neither restart the timer nor repeat a dismissed alert.
            retriesLeft = MAX_RETRIES;
            pending = handler.postDelayed(check, GRACE_MS);
        }
    }

    private void reset() {
        handler.removeCallbacks(check);
        pending = false;
        posted = false;
        try {
            ctx.getSystemService(NotificationManager.class).cancel(ALERT_ID);
        } catch (RuntimeException ignored) {}
    }

    private void warnIfStillUnbound() {
        pending = false;
        if (!running) return;
        Boolean enabled = configured(ctx);
        if (PhoneAccessibilityService.instance != null || Boolean.FALSE.equals(enabled)) {
            reset();
            return;
        }
        // An unreadable setting is neither permission to prompt nor evidence of a switch-off.
        if (Boolean.TRUE.equals(enabled) && post()) {
            posted = true;
        } else if (retriesLeft > 0) {
            retriesLeft--;
            pending = handler.postDelayed(check, RETRY_MS);
        }
    }

    private boolean post() {
        try {
            String body = ctx.getString(R.string.accessibility_unbound_desc);
            Notification alert = new Notification.Builder(ctx, BridgeService.ALERT_CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_droidpod)
                    .setContentTitle(ctx.getString(R.string.accessibility_unbound_title))
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setContentIntent(BridgeService.launchMainIntent(ctx))
                    .setOnlyAlertOnce(true)
                    .setAutoCancel(true)
                    .build();
            ctx.getSystemService(NotificationManager.class).notify(ALERT_ID, alert);
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }
}
