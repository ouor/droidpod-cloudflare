package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.SystemClock;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** Android 10+ lets an ordinary app read the clipboard only with window focus.
 * A read briefly opens a separate task. Writes never take focus. */
public final class ClipboardActivity extends Activity {
    private enum Purpose { READ, PHONE_PASTE, PAGE_PASTE }
    private static final int MAX_PAGE_BYTES = 64 * 1024;
    private static final int MAX_MS = 2000;
    private static final int CLOSE_MS = 500;
    private static final String REQUEST_ID = "clipboard_request";
    private static final String SENSITIVE = "android.content.extra.IS_SENSITIVE";
    private static final AtomicReference<Request> pending = new AtomicReference<>();

    private static final class Request {
        final String id = UUID.randomUUID().toString();
        final CountDownLatch done = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final long deadline;
        final Purpose purpose;
        volatile boolean cancelled;
        String result;
        BridgeException error;

        Request(long deadline, Purpose purpose) {
            this.deadline = deadline;
            this.purpose = purpose;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable close = this::finishAndRemoveTask;
    private Request request;
    private boolean handled;

    static JSONObject write(Context ctx, String text) throws Exception {
        ClipData clip = ClipData.newPlainText("DroidPod", text);
        try {
            ctx.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        } catch (RuntimeException e) {
            throw BridgeException.unknown("clipboard_unavailable", "Could not confirm clipboard write.");
        }
        return new JSONObject().put("outcome", "sent").put("action", "write");
    }

    static JSONObject read(Context ctx, long deadline) throws Exception {
        return readReceipt(inspect(ctx, deadline, Purpose.READ));
    }

    static void checkPaste(Context ctx, long deadline) throws Exception {
        inspect(ctx, deadline, Purpose.PHONE_PASTE);
    }

    // Only the page input path gets this value. Never put it in an RPC object or an intent.
    static String pagePaste(Context ctx, long deadline) throws Exception {
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null) throw AccessibilityMonitor.disconnected(ctx);
        ax.guardScreen(false, deadline);
        ax.guardInput(false);
        return inspect(ctx, deadline, Purpose.PAGE_PASTE);
    }

    private static String inspect(Context ctx, long deadline, Purpose purpose) throws Exception {
        // A background service may see no description until the activity has focus.
        if (Build.VERSION.SDK_INT < 29 || purpose != Purpose.READ
                && ctx.getSystemService(ClipboardManager.class).getPrimaryClipDescription() != null) {
            return inspectFocused(ctx, purpose);
        }
        Request r = new Request(Math.min(deadline, SystemClock.uptimeMillis() + MAX_MS), purpose);
        if (!pending.compareAndSet(null, r)) throw unavailable();
        try {
            ctx.startActivity(new Intent(ctx, ClipboardActivity.class)
                    .putExtra(REQUEST_ID, r.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS));
            if (r.done.await(r.deadline - SystemClock.uptimeMillis(), TimeUnit.MILLISECONDS)) {
                // Let the previous app regain focus, but keep a completed read even if destruction lags.
                r.closed.await(Math.min(CLOSE_MS, r.deadline - SystemClock.uptimeMillis()), TimeUnit.MILLISECONDS);
                if (r.error != null) throw r.error;
                if (r.result != null) return r.result;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            throw unavailable();
        } finally {
            r.cancelled = true;
            pending.compareAndSet(r, null);
        }
        throw unavailable();
    }

    private static BridgeException unavailable() {
        return BridgeException.notSent("clipboard_unavailable", "Could not read clipboard text.");
    }

    static JSONObject readFocused(Context ctx) throws Exception {
        return readReceipt(inspectFocused(ctx, Purpose.READ));
    }

    private static JSONObject readReceipt(String text) throws Exception {
        return new JSONObject().put("outcome", "sent").put("action", "read").put("text", text);
    }

    private static String inspectFocused(Context ctx, Purpose purpose) throws BridgeException {
        ClipData clip = ctx.getSystemService(ClipboardManager.class).getPrimaryClip();
        boolean page = purpose == Purpose.PAGE_PASTE;
        boolean paste = purpose != Purpose.READ;
        if (clip == null || clip.getItemCount() == 0) {
            if (page) throw BridgeException.notSent("clipboard_empty", "The clipboard is empty.");
            throw unavailable();
        }
        // Never coerce a URI or intent into text or open a content provider.
        ClipData.Item item = clip.getItemAt(0);
        CharSequence raw = item.getText();
        if (raw == null || paste && (clip.getItemCount() != 1 || item.getUri() != null || item.getIntent() != null)) {
            if (page) throw BridgeException.notSent("invalid_state", "Copy one text item before pasting.");
            throw unavailable();
        }
        String text = raw.toString();
        if (page && text.isEmpty()) throw BridgeException.notSent("clipboard_empty", "The clipboard is empty.");
        if (page && (text.length() > MAX_PAGE_BYTES || text.getBytes(StandardCharsets.UTF_8).length > MAX_PAGE_BYTES)) {
            throw BridgeException.notSent("invalid_state", "The clipboard item is too large to paste.");
        }
        PersistableBundle extras = clip.getDescription().getExtras();
        Prefs.getPairingCode(ctx);
        Prefs.webhookUrl(ctx);
        String authKey = ctx.getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).getString(Prefs.KEY_AUTHKEY, "");
        if (text.contains("tskey-") || (!authKey.isEmpty() && text.contains(authKey))
                || (extras != null && extras.getBoolean(SENSITIVE) && (!paste || Prefs.sensitiveGuardEnabled(ctx)))
                || !text.equals(Prefs.redactOwnSecrets(text))
                || (Prefs.sensitiveGuardEnabled(ctx) && GuardText.matches(text, NotificationBridgeService.protectedTexts()))) {
            throw BridgeException.guarded("clipboard_protected", "Protected clipboard content.");
        }
        return purpose == Purpose.PHONE_PASTE ? "" : text;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        // A delayed launch must never claim a newer call.
        Request r = pending.get();
        if (r == null || !r.id.equals(getIntent().getStringExtra(REQUEST_ID)) || !pending.compareAndSet(r, null)) {
            finishAndRemoveTask();
            return;
        }
        request = r;
        main.postAtTime(close, r.deadline);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || handled || request == null) return;
        handled = true;
        try {
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (request.cancelled || SystemClock.uptimeMillis() >= request.deadline) return;
            if (Prefs.isPaused(this)) throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
            if (ax == null) throw AccessibilityMonitor.disconnected(this);
            ax.guardScreen(false); // This activity itself is now in front.
            ax.guardInput(false);
            request.result = inspectFocused(this, request.purpose);
        } catch (BridgeException e) {
            request.error = e;
        } catch (Exception e) {
            request.error = unavailable();
        } finally {
            request.done.countDown();
            finishAndRemoveTask();
        }
    }

    @Override protected void onDestroy() {
        main.removeCallbacks(close);
        if (request != null) {
            request.closed.countDown();
            request.done.countDown();
        }
        super.onDestroy();
    }
}
