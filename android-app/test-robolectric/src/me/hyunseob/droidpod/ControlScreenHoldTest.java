package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class ControlScreenHoldTest {
    // Exercise the leased control dispatcher with synthetic inputs and windows.
    public static class TestService extends PhoneAccessibilityService {
        Runnable duringControl = () -> {};
        String failure;

        @Override
        public JSONObject performGlobal(JSONObject params) throws Exception {
            duringControl.run();
            if (failure != null) throw BridgeException.notSent(failure, "Input rejected.");
            return new JSONObject().put("outcome", BridgeException.SENT);
        }

        @Override
        public JSONObject getTree(JSONObject params) {
            return new JSONObject();
        }
    }

    private TestService service;
    private RpcDispatcher rpc;

    @Before
    public void connect() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        ShadowPowerManager.clearWakeLocks();
        service = Robolectric.buildService(TestService.class).create().get();
        PhoneAccessibilityService.instance = service;
        BridgeState.update(e -> e.serviceRunning = true);
        shadowOf(service.getSystemService(PowerManager.class)).setIsInteractive(true);
        Prefs.setShowOverlay(service, false);
        rpc = new RpcDispatcher(service);
    }

    @After
    public void disconnect() {
        service.onDestroy();
        ShadowPowerManager.clearWakeLocks();
    }

    private JSONObject release(String callerId) throws Exception {
        return rpc.dispatch("release", new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, callerId),
                SystemClock.uptimeMillis() + 3_000, "client", 0);
    }

    private void call(String action, long leaseMs) throws Exception {
        JSONObject params = new JSONObject().put("action", "home").put(RpcDispatcher.PARAM_CALLER_ID, "client_a");
        JSONObject result = rpc.dispatch(action, params, SystemClock.uptimeMillis() + 5_000, "client", leaseMs);
        if ("global_action".equals(action)) assertEquals(BridgeException.SENT, result.optString("outcome"));
    }

    private static boolean held() {
        PowerManager.WakeLock lock = ShadowPowerManager.getLatestWakeLock();
        return lock != null && lock.isHeld();
    }

    @Test
    public void onlyControlsRenewAndTheLeaseHasAHardLimit() throws Exception {
        call("get_tree", 30_000);
        call("global_action", 0);
        assertFalse(held());
        call("global_action", 30_000);
        assertTrue(held());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20));
        call("global_action", Long.MAX_VALUE);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15));
        assertTrue(held());
        call("get_tree", 30_000);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(16));
        assertFalse(held());
    }

    @Test
    public void aReleaseLetsTheDisplaySleepAndTheNextInputHoldsItAgain() throws Exception {
        call("global_action", 30_000);
        assertTrue(held());
        JSONObject result = release("client_a");
        assertTrue(result.toString(), result.getBoolean("released"));
        assertFalse(held());
        call("global_action", 30_000);
        assertTrue(held());
    }

    @Test
    public void aLateReleaseLeavesTheNextClientsDisplayAlone() throws Exception {
        call("global_action", 30_000);
        assertTrue(release("client_b").getBoolean("released"));
        assertTrue(held());
    }

    @Test
    public void theScreenIsNotReleasedWhileAnInputStillRuns() throws Exception {
        JSONObject[] during = new JSONObject[1];
        service.duringControl = () -> {
            Thread other = new Thread(() -> {
                try {
                    during[0] = release("client_a");
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            other.start();
            try {
                other.join();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        };
        call("global_action", 30_000);
        assertEquals(String.valueOf(during[0]), "busy", during[0].optString("error_code"));
        assertFalse(during[0].has("released"));
        assertTrue(held());
        assertTrue(release("client_a").getBoolean("released"));
        assertFalse(held());
    }

    @Test
    public void cancellationDuringAnInputCannotBeUndoneByItsCompletion() throws Exception {
        service.duringControl = () -> {
            assertTrue(held());
            Prefs.setKeepScreenOn(service, false);
            assertFalse(held());
            Prefs.setKeepScreenOn(service, true);
        };
        call("global_action", 30_000);
        assertFalse(held());
        service.duringControl = () -> {};
        call("global_action", 30_000);
        assertTrue(held());
        service.onInterrupt();
        assertFalse(held());
    }

    @Test
    public void pauseReleasesAnActiveControl() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel()) {
            server.status("{\"paused\":true,\"client_count\":0}");
            call("global_action", 30_000);
            assertTrue(held());
            BridgeService.setPaused(service, true);
            assertFalse(held());
            TestApp.settle();
        }
    }

    private void failControl(String code) throws Exception {
        service.failure = code;
        JSONObject result = rpc.dispatch("global_action", new JSONObject().put("action", "home"),
                SystemClock.uptimeMillis() + 5_000, "client", 30_000);
        service.failure = null;
        assertEquals(code, result.optString("error_code"));
    }

    @Test
    public void failedInputNeitherStartsNorExtendsAnIdleHold() throws Exception {
        failControl("stale_node");
        assertFalse(held());

        call("global_action", 30_000);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20));
        failControl("stale_node");
        assertTrue(held());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(11));
        assertFalse(held());
    }

    @Test
    public void failedInputCannotRestoreAnExpiredOrCancelledHold() throws Exception {
        call("global_action", 1_000);
        service.duringControl = () -> shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        failControl("stale_node");
        assertFalse(held());

        service.duringControl = () -> {};
        call("global_action", 30_000);
        service.duringControl = service::onInterrupt;
        failControl("stale_node");
        assertFalse(held());
    }

    @Test
    public void guardedFailuresDropTheHoldEvenIfTheDisplayIsEligibleAgain() throws Exception {
        for (String code : new String[] {"screen_off", "device_locked", "blocked_app", "protected_ui",
                "blocked_notification", "paused"}) {
            call("global_action", 30_000);
            assertTrue(held());
            failControl(code);
            assertFalse(code, held());
        }
    }

    @Test
    public void screenOffBroadcastReleasesAnActiveHold() throws Exception {
        BridgeService bridge = TestApp.service();
        ReflectionHelpers.callInstanceMethod(bridge, "registerPowerReceivers");
        BroadcastReceiver receiver = ReflectionHelpers.getField(bridge, "powerReceiver");
        try {
            call("global_action", 30_000);
            assertTrue(held());
            bridge.sendBroadcast(new Intent(Intent.ACTION_SCREEN_OFF));
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(held());
        } finally {
            bridge.unregisterReceiver(receiver);
        }
    }

    @Test
    public void revokingOneOrAllClientsReleasesTheHold() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel()) {
            server.answer("/control/revoke", 200, "{\"ok\":true}");
            server.answer("/control/revoke_all", 200, "{\"ok\":true,\"revoked_clients\":1}");
            call("global_action", 30_000);
            assertTrue(held());
            assertTrue(ControlClient.revokeClient(TestApp.app(), "other"));
            assertTrue(held());
            assertTrue(ControlClient.revokeClient(TestApp.app(), "client_a"));
            assertFalse(held());
            call("global_action", 30_000);
            assertTrue(held());
            assertEquals(1, ControlClient.revokeAll(TestApp.app()));
            assertFalse(held());
        }
    }

    @Test
    public void aProtectedSecondWindowReleasesTheHoldWithoutAPackageHint() throws Exception {
        A11y windows = new A11y();
        AccessibilityWindowInfo foreground = windows.app("Chat", Node.of("example.chat", "FrameLayout", 0, 0, 320, 235));
        AccessibilityWindowInfo protectedWindow = windows.window(AccessibilityWindowInfo.TYPE_APPLICATION,
                "Vault", new Rect(0, 235, 320, 470), Node.of("com.x8bit.bitwarden", "FrameLayout", 0, 235, 320, 470));
        for (int eventType : new int[] {AccessibilityEvent.TYPE_WINDOWS_CHANGED, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED}) {
            shadowOf(service).setWindows(java.util.Collections.singletonList(foreground));
            call("global_action", 30_000);
            assertTrue(held());
            AccessibilityEvent event = AccessibilityEvent.obtain(eventType);
            if (eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) event.setPackageName("example.chat");
            service.onAccessibilityEvent(event);
            assertTrue(held());
            shadowOf(service).setWindows(java.util.Arrays.asList(foreground, protectedWindow));
            service.onAccessibilityEvent(event);
            assertFalse(held());
        }
    }

    @Test
    public void noHoldWhileOffLockedOrOptedOut() throws Exception {
        PowerManager power = service.getSystemService(PowerManager.class);
        shadowOf(power).setIsInteractive(false);
        call("global_action", 30_000);
        assertFalse(held());
        shadowOf(power).setIsInteractive(true);
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        shadowOf(keyguard).setKeyguardLocked(true);
        call("global_action", 30_000);
        assertFalse(held());
        shadowOf(keyguard).setKeyguardLocked(false);
        Prefs.setKeepScreenOn(service, false);
        call("global_action", 30_000);
        assertFalse(held());
    }
}
