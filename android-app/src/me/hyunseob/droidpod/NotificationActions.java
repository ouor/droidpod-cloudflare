package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.PendingIntent;
import android.os.Build;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Single-use references to buttons, scoped to a listener connection and the client that read them. */
final class NotificationActions {
    private static final class Button {
        final String client, key, pkg, title;
        final int index, semantic;
        final PendingIntent intent;
        final JSONObject item;

        Button(String client, StatusBarNotification sbn, JSONObject item, int index, Notification.Action a) {
            this.client = client;
            this.key = sbn.getKey();
            this.pkg = sbn.getPackageName();
            this.item = item;
            this.index = index;
            this.title = a.title.toString();
            this.semantic = a.getSemanticAction();
            this.intent = a.actionIntent;
        }

        boolean matches(StatusBarNotification sbn) {
            if (!NotificationBridgeService.sameContent(item, sbn)) return false;
            Notification.Action[] buttons = sbn.getNotification().actions;
            if (buttons == null || index >= buttons.length) return false;
            Notification.Action a = buttons[index];
            return eligible(sbn, a) && title.contentEquals(a.title) && semantic == a.getSemanticAction()
                    && intent.equals(a.actionIntent);
        }
    }

    private static boolean eligible(StatusBarNotification sbn, Notification.Action a) {
        if (a == null || a.actionIntent == null || a.title == null || Selector.blank(a.title.toString())
                || a.getSemanticAction() == Notification.Action.SEMANTIC_ACTION_REPLY
                || (Build.VERSION.SDK_INT >= 31 && a.isAuthenticationRequired())) return false;
        if ((a.getRemoteInputs() != null && a.getRemoteInputs().length != 0)
                || (a.getDataOnlyRemoteInputs() != null && a.getDataOnlyRemoteInputs().length != 0)) return false;
        // Never accept another package's delegated capability, including DroidPod's own.
        return !BridgeService.PACKAGE.equals(sbn.getPackageName())
                && sbn.getPackageName().equals(a.actionIntent.getCreatorPackage())
                && android.os.Process.myUserHandle().equals(sbn.getUser())
                && android.os.UserHandle.getUserHandleForUid(a.actionIntent.getCreatorUid()).equals(sbn.getUser());
    }

    private final Map<String, Button> pending = new LinkedHashMap<String, Button>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Button> eldest) {
            return size() > 1024;
        }
    };
    private final OperationLog attempts = new OperationLog(200);
    private long generation;
    private long invalidBefore;
    // Only reads that started before an evicted change might have missed it.
    private final Map<String, Long> lastChange = new LinkedHashMap<String, Long>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
            if (size() <= 1024) return false;
            invalidBefore = eldest.getValue();
            return true;
        }
    };

    synchronized long generation() {
        return generation;
    }

    synchronized void changed(String key) {
        lastChange.remove(key); // Keep entries in order of the latest change.
        lastChange.put(key, ++generation);
        pending.values().removeIf(b -> key.equals(b.key));
    }

    synchronized void clear(String client) {
        invalidBefore = ++generation;
        lastChange.clear();
        pending.values().removeIf(b -> client == null || client.equals(b.client));
    }

    // A callback or revoke during getActiveNotifications must not resurrect old buttons.
    synchronized void describe(long before, String client, StatusBarNotification sbn, JSONObject item,
            JSONObject out) throws Exception {
        if (client.isEmpty() || sbn == null || before < invalidBefore
                || before < lastChange.getOrDefault(sbn.getKey(), 0L)
                || !NotificationBridgeService.sameContent(item, sbn)) return;
        Notification.Action[] buttons = sbn.getNotification().actions;
        if (buttons == null) return;
        JSONArray list = new JSONArray();
        for (int i = 0; i < buttons.length; i++) {
            Notification.Action a = buttons[i];
            if (!eligible(sbn, a)) continue;
            String token = UUID.randomUUID().toString();
            Button button = new Button(client, sbn, item, i, a);
            pending.put(token, button);
            list.put(new JSONObject().put("index", i).put("title", button.title).put("action_key", token));
        }
        if (list.length() > 0) out.put("actions", list);
    }

    private static BridgeException gone() {
        return BridgeException.notSent("notification_gone", "This notification button is no longer available.");
    }

    JSONObject send(NotificationBridgeService service, PhoneAccessibilityService ax, JSONObject p,
            String client, long deadline) throws Exception {
        PhoneAccessibilityService.validateOptions(p, Collections.singleton("action_key"), true,
                "phone.notificationAction", null);
        if (!p.has("action_key")) throw BridgeException.notSent("invalid_args", "action_key is required.");
        String token = p.getString("action_key");
        OperationLog.Claim claim = attempts.begin(client, token, "");
        if (claim.state == OperationLog.DONE) return new JSONObject(claim.result).put("duplicate_operation", true);
        if (claim.state == OperationLog.IN_FLIGHT) throw BridgeException.unknown("in_flight",
                "The first call with this action_key is still running.");
        JSONObject result = null;
        try {
            Button b;
            synchronized (this) {
                b = pending.get(token);
                if (b == null || !b.client.equals(client)) throw gone();
            }
            if (ax == null) throw AccessibilityMonitor.disconnected(service);
            ax.guardInput(false);
            if (service.isProtected(b.pkg)) throw BridgeException.blockedApp(b.pkg);
            if (!NotificationBridgeService.isGranted(service)) {
                throw BridgeException.notSent("notification_listener_disabled", "Notification access was revoked.");
            }
            ax.guardScreen(true, deadline);
            StatusBarNotification[] live = service.getActiveNotifications(new String[] {b.key});
            if (live == null || live.length != 1 || live[0] == null
                    || TakeControl.hideNotification(service, live[0].getPostTime())) {
                changed(b.key);
                throw gone();
            }
            if (!b.matches(live[0])) {
                changed(b.key);
                throw BridgeException.notSent("notification_changed", "The notification or its button changed.");
            }
            // The foreground can change while Android looks up the live notification.
            ax.guardScreen(true, deadline);
            if (service.isProtected(b.pkg)) throw BridgeException.blockedApp(b.pkg);
            ax.guardInput(false);
            if (LockScreen.needsCredential(service)) throw LockScreen.refusal(service);
            if (SystemClock.uptimeMillis() >= deadline) {
                throw BridgeException.notSent("deadline_exceeded", "No time left to send the notification action.");
            }
            synchronized (this) {
                if (pending.get(token) != b || NotificationBridgeService.instance != service) throw gone();
                if (PhoneAccessibilityService.instance != ax) throw AccessibilityMonitor.disconnected(service);
                InputPauseGuard.beforeInput(service);
                // Retire all outstanding copies, including other clients' reads, before the handoff.
                changed(b.key);
            }
            try {
                // Send the exact capability seen at discovery. No fill-in extras or grant
                // of DroidPod's background activity launch privileges to the posting app.
                b.intent.send();
            } catch (PendingIntent.CanceledException | RuntimeException failure) {
                // Android also wraps a lost Binder response in CanceledException.
                // Only a plain cancellation tells us the action never went out.
                if (failure instanceof PendingIntent.CanceledException && failure.getCause() == null) throw gone();
                result = BridgeException.unknown("internal_error",
                        "Android did not confirm dispatch of the notification action.").toJson(true);
                return result;
            }
            result = new JSONObject().put("outcome", BridgeException.SENT);
            return result;
        } finally {
            attempts.finish(client, token, "", result == null ? null : result.toString());
        }
    }
}
