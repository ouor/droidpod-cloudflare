package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Intent;
import android.os.PowerManager;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowPendingIntent;
import org.robolectric.shadows.ShadowPowerManager;

@RunWith(RobolectricTestRunner.class)
public class NotificationActionsTest {
    private static final String PKG = "com.example.downloads";
    private NotificationBridgeService listener;
    private RpcDispatcher rpc;
    private PendingIntent open, other;
    private StatusBarNotification post;
    private A11y screen;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        TestApp.allow(true, false, true, true);
        screen = new A11y();
        PhoneAccessibilityService.instance = screen.service;
        listener = NotificationBridgeService.instance;
        rpc = new RpcDispatcher(TestApp.app());
        open = intent("test.OPEN");
        other = intent("test.OTHER");
        post = notification(PKG, button("Open", open));
        shadowOf(listener).addActiveNotification(post);
    }

    private PendingIntent intent(String action) {
        PendingIntent pi = PendingIntent.getBroadcast(TestApp.app(), 0, new Intent(action), PendingIntent.FLAG_IMMUTABLE);
        shadowOf(pi).setCreatorPackage(PKG);
        return pi;
    }

    private static Notification.Action button(String name, PendingIntent pi) {
        return new Notification.Action.Builder(null, name, pi).build();
    }

    private StatusBarNotification notification(String pkg, Notification.Action... buttons) {
        Notification n = new Notification.Builder(TestApp.app(), "files").setContentTitle("Download")
                .setContentText("Report.pdf").setActions(buttons).build();
        return new StatusBarNotification(pkg, pkg, 1, null, 10400, 1, 0, n,
                Process.myUserHandle(), System.currentTimeMillis());
    }

    private JSONObject call(String method, String client, JSONObject args) throws Exception {
        return rpc.dispatch(method, args.put(RpcDispatcher.PARAM_CALLER_ID, client),
                SystemClock.uptimeMillis() + 5000, "Driver", 30000);
    }

    private JSONArray list(String client) throws Exception {
        return call("get_notifications", client, new JSONObject()).getJSONArray("notifications");
    }

    private String key(String client) throws Exception {
        return list(client).getJSONObject(0).getJSONArray("actions").getJSONObject(0).getString("action_key");
    }

    private JSONObject send(String client, String key) throws Exception {
        return call("notification_action", client, new JSONObject().put("action_key", key));
    }

    private void refused(String code, JSONObject result) throws Exception {
        assertEquals(result.toString(), "not_sent", result.getString("outcome"));
        assertEquals(result.toString(), code, result.getString("error_code"));
    }

    private long broadcasts() {
        return shadowOf(TestApp.app()).getBroadcastIntents().stream()
                .filter(i -> i.getAction() != null && i.getAction().startsWith("test.")).count();
    }

    @Test public void onlyOrdinaryButtonsAndExistingReplyAreListed() throws Exception {
        PendingIntent foreign = intent("test.FOREIGN");
        shadowOf(foreign).setCreatorPackage(BridgeService.PACKAGE);
        post.getNotification().actions = new Notification.Action[] {
            new Notification.Action.Builder(null, "Reply", other)
                    .addRemoteInput(new RemoteInput.Builder("text").build()).build(),
            button("Open", open), button("Disabled", null), button("Foreign", foreign),
            new Notification.Action.Builder(null, "Authenticate", other).setAuthenticationRequired(true).build(),
            new Notification.Action.Builder(null, "Image", other).addRemoteInput(new RemoteInput.Builder("image")
                    .setAllowFreeFormInput(false).setAllowDataType("image/png", true).build()).build(),
            button(" ", other)
        };
        shadowOf(listener).addActiveNotification(notification(BridgeService.PACKAGE, button("Own", open)));
        JSONArray items = list("a");
        assertEquals(1, items.length());
        JSONObject item = items.getJSONObject(0);
        assertTrue(item.getBoolean("replyable"));
        assertTrue(item.has("reply_key"));
        JSONArray buttons = item.getJSONArray("actions");
        assertEquals(buttons.toString(), 1, buttons.length());
        assertEquals("Open", buttons.getJSONObject(0).getString("title"));
        assertEquals(1, buttons.getJSONObject(0).getInt("index"));
        refused("notification_gone", send("a", item.getString("reply_key")));
        assertEquals(0, broadcasts());
    }

    @Test @Config(sdk = {28, 33, 35}) public void dispatchOnceEvenWithMultipleReadersAndRedactedJournal() throws Exception {
        String first = key("a"), second = key("b");
        refused("notification_gone", send("b", first));
        JSONObject out = send("a", first);
        assertEquals(out.toString(), "sent", out.getString("outcome"));
        JSONObject repeat = send("a", first);
        assertTrue(repeat.getBoolean("duplicate_operation"));
        assertEquals("sent", repeat.getString("outcome"));
        refused("notification_gone", send("b", second));
        assertEquals(1, broadcasts());
        String journal = call("status", "a", new JSONObject()).getJSONArray("last_actions").toString();
        assertTrue(journal.contains("\"tool\":\"run\""));
        assertTrue(journal.contains("\"summary\":\"notification_action\""));
        assertFalse(journal.contains("Report.pdf") || journal.contains("Open") || journal.contains(first));
    }

    @Test public void liveRecheckRejectsReorderReplacementAndNewAuthenticationBeforeCallback() throws Exception {
        Notification n = post.getNotification();
        n.actions = new Notification.Action[] {button("Open", open), button("Open", other)};
        String token = key("a");
        n.actions = new Notification.Action[] {button("Open", other), button("Open", open)};
        refused("notification_changed", send("a", token));
        token = key("a");
        n.extras.putCharSequence(Notification.EXTRA_TEXT, "Other.pdf");
        refused("notification_changed", send("a", token));
        token = key("a");
        n.actions[0] = new Notification.Action.Builder(null, "Open", other).setAuthenticationRequired(true).build();
        refused("notification_changed", send("a", token));
        token = key("a");
        listener.onNotificationPosted(post);
        refused("notification_gone", send("a", token));
        token = key("a");
        listener.cancelNotification(post.getKey());
        refused("notification_gone", send("a", token));
        JSONArray history = list("a");
        assertTrue(history.length() > 0);
        for (int i = 0; i < history.length(); i++) assertFalse(history.getJSONObject(i).has("actions"));
        assertEquals(0, broadcasts());
    }

    @Test @Config(sdk = {28, 33, 35}) public void activityButtonLaunchesOnlyTheChosenIntent() throws Exception {
        PendingIntent view = PendingIntent.getActivity(TestApp.app(), 12, new Intent("test.VIEW"),
                PendingIntent.FLAG_IMMUTABLE);
        shadowOf(view).setCreatorPackage(PKG);
        post.getNotification().actions = new Notification.Action[] {button("Open", open), button("View", view)};
        String token = list("a").getJSONObject(0).getJSONArray("actions").getJSONObject(1).getString("action_key");
        JSONObject result = send("a", token);
        assertEquals(result.toString(), "sent", result.getString("outcome"));
        assertEquals("test.VIEW", shadowOf(TestApp.app()).getNextStartedActivity().getAction());
        assertEquals(0, broadcasts());
    }

    private static Notification.Action replyButton(PendingIntent intent) {
        return new Notification.Action.Builder(null, "Reply", intent)
                .addRemoteInput(new RemoteInput.Builder("text").build()).build();
    }

    @Test @Config(sdk = {31, 33, 35}) public void activityCannotReplaceAnInlineReply() throws Exception {
        PendingIntent view = PendingIntent.getActivity(TestApp.app(), 13, new Intent("test.REPLY"),
                PendingIntent.FLAG_MUTABLE);
        shadowOf(view).setCreatorPackage(PKG);
        Notification n = post.getNotification();
        n.actions = new Notification.Action[] {replyButton(view)};
        JSONObject item = list("a").getJSONObject(0);
        assertFalse(item.getBoolean("replyable"));
        assertFalse(item.has("reply_key"));
        assertFalse(item.has("actions"));

        n.actions = new Notification.Action[] {replyButton(other)};
        listener.onNotificationPosted(post);
        String token = list("a").getJSONObject(0).getString("reply_key");
        n.actions[0] = replyButton(view);
        JSONObject result = rpc.dispatch("reply_notification", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "a").put("reply_key", token).put("message", "OK"),
                SystemClock.uptimeMillis() + 5000, "Driver", 0);
        refused("not_replyable", result);
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        assertEquals(0, broadcasts());
    }

    @Test public void revokeOneAndAllDiscardOutstandingButtons() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            String first = key("a"), second = key("b");
            tsfunnel.answer("/control/revoke", 200, "{\"ok\":true}");
            assertTrue(ControlClient.revokeClient(TestApp.app(), "a"));
            refused("notification_gone", send("a", first));
            assertEquals("sent", send("b", second).getString("outcome"));
            second = key("b");
            tsfunnel.answer("/control/revoke_all", 200, "{\"ok\":true}");
            ControlClient.revokeAll(TestApp.app());
            refused("notification_gone", send("b", second));
            assertEquals(1, broadcasts());
        }
    }

    @Test public void pauseListenerAndGuardsStopDelivery() throws Exception {
        String token = key("a");
        InputPauseGuard.setPaused(TestApp.app(), true);
        refused("paused", send("a", token));
        InputPauseGuard.setPaused(TestApp.app(), false);
        TestApp.setListenerGranted(false);
        refused("notification_listener_disabled", send("a", token));
        TestApp.setListenerGranted(true);
        listener.onListenerDisconnected();
        listener.onListenerConnected();
        refused("notification_gone", send("a", token));
        token = key("a");
        screen.app("Own", Node.of(BridgeService.PACKAGE, "android.widget.FrameLayout", 0, 0, 320, 470));
        refused("protected_ui", send("a", token));
        screen.clear();
        Prefs.saveSensitiveApps(TestApp.app(), SensitiveApps.of(PKG));
        assertEquals(0, list("a").length());
        refused("blocked_app", send("a", token));
        assertEquals(0, broadcasts());
    }

    @Test @Config(sdk = {33, 35}) public void listingDoesNotWakeOrHoldTheDisplay() throws Exception {
        PowerManager power = TestApp.app().getSystemService(PowerManager.class);
        KeyguardManager keyguard = TestApp.app().getSystemService(KeyguardManager.class);
        BridgeState.update(e -> e.serviceRunning = true);
        for (boolean on : new boolean[]{false, true}) {
            shadowOf(power).setIsInteractive(on);
            shadowOf(keyguard).setKeyguardLocked(!on);
            shadowOf(keyguard).setIsDeviceLocked(!on);
            ShadowPowerManager.clearWakeLocks();
            // Even a caller forwarding a previous control's TTL cannot turn a read into a hold.
            assertEquals(1, list("a").length());
            assertNull(ShadowPowerManager.getLatestWakeLock());
            assertEquals(on, power.isInteractive());
            assertEquals(!on, keyguard.isDeviceLocked());
        }
    }

    @Test public void lockedDarkOrCancelledNeverDispatches() throws Exception {
        String token = key("a");
        KeyguardManager km = TestApp.app().getSystemService(KeyguardManager.class);
        shadowOf(km).setKeyguardLocked(true);
        refused("device_locked", send("a", token));
        shadowOf(km).setKeyguardLocked(false);
        shadowOf(km).setIsDeviceLocked(true);
        refused("device_locked", send("a", token));
        shadowOf(km).setIsDeviceLocked(false);
        PowerManager pm = TestApp.app().getSystemService(PowerManager.class);
        shadowOf(pm).setIsInteractive(false);
        refused("screen_off", send("a", token));
        shadowOf(pm).setIsInteractive(true);
        open.cancel();
        refused("notification_gone", send("a", token));
        assertEquals(0, broadcasts());
    }

    @Test public void invalidArgumentsHaveNoEffect() throws Exception {
        for (String args : new String[] {"{}", "{action_key:null}", "{action_key:1}", "{action_key:' '}",
                "{action_key:'x',action_index:0}", "{notification_key:'n',action_index:1}"}) {
            refused("invalid_args", call("notification_action", "a", new JSONObject(args)));
        }
        assertEquals(0, broadcasts());
    }

    public static class ChangingListener extends NotificationBridgeService {
        Runnable duringRead;

        @Override public StatusBarNotification[] getActiveNotifications() {
            StatusBarNotification[] snapshot = super.getActiveNotifications();
            runHook();
            return snapshot;
        }

        @Override public StatusBarNotification[] getActiveNotifications(String[] keys) {
            StatusBarNotification[] snapshot = super.getActiveNotifications(keys);
            runHook();
            return snapshot;
        }

        private void runHook() {
            Runnable action = duringRead;
            duringRead = null;
            if (action != null) action.run();
        }
    }

    private ChangingListener changingListener() {
        ChangingListener service = Robolectric.buildService(ChangingListener.class).create().get();
        NotificationBridgeService.instance = service;
        shadowOf(service).addActiveNotification(post);
        return service;
    }

    @Test public void ownScreenAppearingDuringLiveLookupBlocksDispatch() throws Exception {
        ChangingListener service = changingListener();
        String token = key("a");
        service.duringRead = () -> screen.app("Own",
                Node.of(BridgeService.PACKAGE, "android.widget.FrameLayout", 0, 0, 320, 470));
        refused("protected_ui", send("a", token));
        assertEquals(0, broadcasts());
    }

    @Test public void listingOnlyLosesChangedButtonsUnlessAccessWasCleared() throws Exception {
        ChangingListener service = changingListener();
        service.duringRead = () -> service.onNotificationPosted(notification("com.example.other"));
        String token = key("a");
        assertEquals("sent", send("a", token).getString("outcome"));
        service.duringRead = () -> service.onNotificationPosted(post);
        assertFalse(list("a").getJSONObject(0).has("actions"));
        service.duringRead = () -> NotificationBridgeService.clearActions(null);
        assertFalse(list("a").getJSONObject(0).has("actions"));
        assertEquals(1, broadcasts());
    }

    @Implements(PendingIntent.class)
    public static class LostBinderResponse extends ShadowPendingIntent {
        @Implementation protected void send() throws PendingIntent.CanceledException {
            super.send();
            throw new PendingIntent.CanceledException(new RemoteException("untrusted Binder detail"));
        }
    }

    @Test @Config(shadows = LostBinderResponse.class)
    public void wrappedBinderFailureAfterDeliveryIsUncertain() throws Exception {
        assertUnknownOnce();
    }

    @Implements(PendingIntent.class)
    public static class UncertainSend extends ShadowPendingIntent {
        @Implementation protected void send() throws PendingIntent.CanceledException {
            super.send();
            throw new IllegalStateException("untrusted app detail");
        }
    }

    @Test @Config(shadows = UncertainSend.class)
    public void uncertainDispatchIsRememberedWithoutLeakingOrSendingAgain() throws Exception {
        assertUnknownOnce();
    }

    private void assertUnknownOnce() throws Exception {
        String token = key("a");
        JSONObject first = send("a", token);
        assertEquals(first.toString(), "unknown", first.getString("outcome"));
        assertFalse(first.toString().contains("untrusted"));
        JSONObject again = send("a", token);
        assertEquals("unknown", again.getString("outcome"));
        assertTrue(again.getBoolean("duplicate_operation"));
        assertEquals(1, broadcasts());
    }
}
