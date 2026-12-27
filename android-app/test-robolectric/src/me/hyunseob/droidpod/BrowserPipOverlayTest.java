package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager.LayoutParams;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.FakeBrowserEngine;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class BrowserPipOverlayTest {
    public static class Service extends PhoneAccessibilityService {
        boolean capture, clicked;
        volatile int scans;
        volatile CountDownLatch entered, release;

        @Override boolean sendIdleHome() {
            assertFalse(browserPip.showing());
            return true;
        }

        @Override boolean safeForBrowserPip(long deadline) {
            assertNotSame(Looper.getMainLooper(), Looper.myLooper());
            scans++;
            boolean allowed = super.safeForBrowserPip(deadline);
            if (entered != null) {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            }
            return allowed;
        }

        @Override public JSONObject click(JSONObject params) throws Exception {
            clicked = true;
            assertFalse(browserPip.showing());
            BrowserDisplay.refresh();
            assertFalse(browserPip.showing());
            return new JSONObject().put("ok", true).put("outcome", "sent");
        }

        @Override public void takeScreenshot(int display, Executor executor, TakeScreenshotCallback cb) {
            capture = true;
            assertFalse(browserPip.showing());
            BrowserDisplay.refresh();
            assertFalse(browserPip.showing());
            cb.onFailure(ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR);
        }
    }

    private Service ax;
    private BrowserPipOverlay pip;
    private FakeBrowserEngine engine;
    private BrowserRpc rpc;
    private final Context app = TestApp.app();

    @Before public void connect() {
        TestApp.reset();
        A11y.reset();
        BridgeState.update(e -> e.serviceRunning = true);
        engine = new FakeBrowserEngine();
        BrowserRpc.replace(rpc = new BrowserRpc(app, engine));
        shadowOf(app.getSystemService(PowerManager.class)).turnScreenOn(true);
        shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        ax = Robolectric.buildService(Service.class).create().get();
        foreground("com.public");
        ax.onServiceConnected();
        pip = ax.browserPip;
    }

    @After public void disconnect() {
        if (PhoneAccessibilityService.instance == ax) ax.onDestroy();
        BrowserRpc.replace(null);
        idle();
    }

    private void idle() { TestApp.settlePreview(); }

    private void advance(long ms) {
        // Let a due worker finish before the paused clock jumps past its own deadline.
        while (ms > 0) {
            long step = Math.min(ms, 100);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step));
            idle();
            ms -= step;
        }
    }

    private JSONObject agent(String action, String json) throws Exception {
        JSONObject args = new JSONObject(json).put("_caller_id", "agent");
        String id = BrowserRpc.taskId(app);
        if (!id.isEmpty()) args.put("task_id", id);
        JSONObject result = rpc.dispatch(action, args, SystemClock.uptimeMillis() + 5000);
        assertTrue(result.optString("error_code"), result.optBoolean("ok"));
        idle();
        return result;
    }

    private void open() throws Exception {
        agent("browser_open", "{url:'https://watch.example/private-path?token=private-query'}");
    }

    private View card() { return ReflectionHelpers.getField(pip, "card"); }
    private LayoutParams params() { return ReflectionHelpers.getField(pip, "params"); }

    private void visible() {
        idle();
        assertTrue(pip.showing());
        assertTrue(card().isAttachedToWindow());
        assertEquals(View.VISIBLE, card().getVisibility());
        assertFalse(BrowserDisplay.privateScreen());
        assertFalse(rpc.localOwner());
        assertFalse(TakeControl.blocked(app));
    }

    private void hidden() {
        assertFalse(pip.showing());
        assertNull(card());
        assertFalse(ReflectionHelpers.<android.os.Handler>getField(pip, "main")
                .hasCallbacks(ReflectionHelpers.getField(pip, "poll")));
    }

    @Config(sdk = {30, 35})
    @Test public void cardIsBoundedSecureAndPassiveAndNeverLaunchesByItself() throws Exception {
        open();
        visible();
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        assertEquals(LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, params().type);
        assertEquals(BrowserPipOverlay.WINDOW_TITLE, params().getTitle());
        assertEquals(R.id.browser_private, card().getId());
        assertEquals(app.getString(R.string.browser_pip_expand), card().getContentDescription());
        assertTrue(params().height > params().width && params().width > 0);
        assertTrue((params().flags & LayoutParams.FLAG_NOT_FOCUSABLE) != 0);
        assertTrue((params().flags & LayoutParams.FLAG_SECURE) != 0);
        assertEquals(0, params().flags & LayoutParams.FLAG_NOT_TOUCHABLE);
        assertNotNull(engine.last().local);
        assertNull(engine.last().frames);
        agent("browser_open", "{url:'https://wide.example',mode:'desktop'}");
        assertTrue(params().width > params().height && params().height > 0);
        assertNull(engine.tabs.get(0).local);
        agent("browser_invite", "{page:'p1'}");
        assertEquals(State.WAITING, rpc.localView().status().state());
        visible();
        assertTrue(params().height > params().width);
    }

    @Test public void explicitTapOpensPrivateViewerAndBackRestoresPreview() throws Exception {
        open();
        View old = card();
        assertTrue(old.performClick());
        idle();
        Intent intent = shadowOf(TestApp.app()).getNextStartedActivity();
        assertEquals(BrowserActivity.class.getName(), intent.getComponent().getClassName());
        assertNull(intent.getExtras());
        assertNull(intent.getData());
        var viewer = Robolectric.buildActivity(BrowserActivity.class, intent).setup();
        hidden();
        assertFalse(old.isAttachedToWindow());
        assertTrue(BrowserDisplay.privateScreen());
        assertNotNull(engine.last().local);
        assertTrue(BrowserDisplay.phoneStarted());
        BrowserDisplay.phoneFinished();
        assertFalse(viewer.get().isFinishing());
        viewer.pause().stop().destroy();
        advance(1000);
        visible();
        assertNotNull(engine.last().local);
    }

    @Test public void closeButtonDismissesOnlyOneTask() throws Exception {
        open();
        String task = BrowserRpc.taskId(app);
        View close = ReflectionHelpers.getField(card(), "close");
        assertEquals(app.getString(R.string.browser_pip_hide), close.getContentDescription());
        assertTrue(close.performClick());
        hidden();
        assertNull(engine.last().local);
        assertEquals(task, BrowserRpc.taskId(app));
        assertTrue(Prefs.browserShowOnPhone(app));
        agent("browser_snapshot", "{page:'p1'}");
        Prefs.setBrowserShowOnPhone(app, false);
        Prefs.setBrowserShowOnPhone(app, true);
        hidden();
        agent("browser_release", "{}");
        open();
        assertNotEquals(task, BrowserRpc.taskId(app));
        visible();
        agent("browser_release", "{}");
        hidden();
    }

    @Test public void waitsForMainThreadRemovalAndRestoresOnlyAfterLastCall() throws Exception {
        open();
        View old = card();
        FutureTask<Boolean> started = new FutureTask<>(BrowserDisplay::phoneStarted);
        new Thread(started).start();
        for (int i = 0; i < 100 && !started.isDone(); i++) {
            idle();
            Thread.sleep(3);
        }
        assertTrue(started.get(1, TimeUnit.SECONDS));
        hidden();
        assertFalse(old.isAttachedToWindow());
        assertNull(engine.last().local);
        assertTrue(BrowserDisplay.phoneStarted());
        agent("browser_snapshot", "{page:'p1'}");
        BrowserDisplay.phoneFinished();
        hidden();
        BrowserDisplay.phoneFinished();
        advance(999);
        BrowserDisplay.refresh();
        hidden();
        assertTrue(BrowserDisplay.phoneStarted());
        advance(2);
        hidden();
        BrowserDisplay.phoneFinished();
        advance(999);
        agent("browser_snapshot", "{page:'p1'}");
        hidden();
        advance(1);
        visible();
        assertNotNull(engine.last().local);
    }

    @Test public void captureSuppressesEvenWithoutAnOuterPhoneCallAndRestoresOnFailure() throws Exception {
        open();
        BridgeException error = assertThrows(BridgeException.class, () -> ax.takeScreenshotBase64(new JSONObject()));
        assertTrue(ax.capture);
        assertEquals("screenshot_failed", error.code);
        hidden();
        advance(1000);
        visible();
        assertTrue(ax.startBlackScreen());
        hidden();
        BrowserDisplay.refresh();
        hidden();
        ax.dismissBlackScreen(ax.blackScreen);
        visible();
    }

    @Test public void phoneClickYieldsOnlyDuringTheCallEvenWithAnActiveLease() throws Exception {
        open();
        RpcDispatcher dispatcher = new RpcDispatcher(TestApp.service());
        JSONObject params = new JSONObject().put("x", 230).put("y", 150);
        JSONObject result = dispatcher.dispatch("click", params, SystemClock.uptimeMillis() + 5000, "Agent", 30000);
        assertEquals("sent", result.optString("outcome"));
        assertTrue(ax.clicked);
        hidden();
        advance(1000);
        visible();
        agent("browser_snapshot", "{page:'p1'}");
        visible();
    }

    @Test public void blockedUiThreadCannotSendATapThroughThePreview() throws Exception {
        open();
        View original = card();
        RpcDispatcher dispatcher = new RpcDispatcher(TestApp.service());
        FutureTask<JSONObject> worker = new FutureTask<>(() -> dispatcher.dispatch("click",
                new JSONObject().put("x", 230).put("y", 150), SystemClock.uptimeMillis() + 5000, "Agent", 0));
        new Thread(worker).start();
        JSONObject result = worker.get(2, TimeUnit.SECONDS); // Deliberately hold the main looper.
        assertEquals("busy", result.getString("error_code"));
        assertEquals("not_sent", result.getString("outcome"));
        assertFalse(ax.clicked);
        visible();
        assertSame(original, card());
    }

    @Test public void remotePhoneControlSuppressesUntilExplicitEnd() throws Exception {
        open();
        RpcDispatcher dispatcher = new RpcDispatcher(TestApp.service());
        JSONObject request = new JSONObject().put("session", "phone");
        long until = SystemClock.uptimeMillis() + 5000;
        assertTrue(dispatcher.dispatch("take_begin", request, until, "", 0).getBoolean("ok"));
        hidden();
        assertTrue(dispatcher.dispatch("take_end", request, until, "", 0).getBoolean("ok"));
        advance(1000);
        visible();
    }

    @Test public void idlePhoneReturnRestoresPreviewOnlyAfterSealedConfirmation() throws Exception {
        ComponentName name = new ComponentName("test.home", "test.home.Main");
        shadowOf(app.getPackageManager()).addActivityIfNotPresent(name);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_HOME);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        shadowOf(app.getPackageManager()).addIntentFilterForActivity(name, filter);
        open();
        String task = BrowserRpc.taskId(app);
        RpcDispatcher dispatcher = new RpcDispatcher(TestApp.service());
        JSONObject request = new JSONObject().put("session", "phone");
        long until = SystemClock.uptimeMillis() + 15000;
        assertTrue(dispatcher.dispatch("take_begin", request, until, "", 0).getBoolean("ok"));
        foreground("test.home");
        advance(1000);
        hidden();
        request.put("valid_until_ms", System.currentTimeMillis() + 30000);
        assertTrue(dispatcher.dispatch("take_idle_end", request, until, "", 0).getBoolean("ok"));
        try (FakeTsfunnel server = new FakeTsfunnel()) {
            server.status("{\"take_blocked\":true}");
            ControlClient.syncControl(app);
            BrowserDisplay.refresh();
            idle();
            hidden();
            server.status("{\"take_blocked\":false}");
            ControlClient.syncControl(app);
            visible();
            assertEquals(task, BrowserRpc.taskId(app));
        }
    }

    @Test public void localEndOfPhoneControlRestoresReadyAndWaitingTasks() throws Exception {
        open();
        String id = BrowserRpc.taskId(app);
        RpcDispatcher dispatcher = new RpcDispatcher(TestApp.service());
        for (State state : new State[]{State.READY, State.WAITING}) {
            if (state == State.WAITING) agent("browser_invite", "{page:'p1'}");
            long until = SystemClock.uptimeMillis() + 5000;
            JSONObject request = new JSONObject().put("session", "phone");
            assertTrue(dispatcher.dispatch("take_begin", request, until, "", 0).getBoolean("ok"));
            advance(1000);
            hidden();
            String path = "/control/take-end";
            try (FakeTsfunnel server = new FakeTsfunnel().answer(path, 200, "{\"ok\":true}").hold(path)) {
                FutureTask<Void> end = new FutureTask<>(() -> {
                    ControlClient.endTakeControl();
                    return null;
                });
                new Thread(end).start();
                server.awaitHeld();
                idle();
                hidden();
                // Go calls back with no session after the phone freezes the viewer.
                assertTrue(dispatcher.dispatch("take_end", new JSONObject(), until, "", 0).getBoolean("ok"));
                server.release();
                end.get(2, TimeUnit.SECONDS);
            }
            visible();
            assertEquals(state, rpc.localView().status().state());
            assertEquals(id, BrowserRpc.taskId(app));
        }
    }

    @Test public void taskCloseStillRequiresTheRemainingCompositorDelay() throws Exception {
        open();
        visible();
        BrowserDisplay.close();
        hidden();
        long removed = ReflectionHelpers.getStaticField(BrowserDisplay.class, "hiddenAtUptimeMs");
        assertEquals(SystemClock.uptimeMillis(), removed);
        // An interrupted worker cannot complete even a 1 ms wait. Probe the boundary
        // on the paused uptime clock without measuring wall time or scheduler latency.
        ShadowSystemClock.advanceBy(Duration.ofMillis(39));
        assertEquals(39, SystemClock.uptimeMillis() - removed);
        assertFalse(interruptedStart());
        ShadowSystemClock.advanceBy(Duration.ofMillis(1));
        assertEquals(40, SystemClock.uptimeMillis() - removed);
        assertTrue(interruptedStart());
    }

    private boolean interruptedStart() throws Exception {
        FutureTask<Boolean> call = new FutureTask<>(() -> {
            Thread.currentThread().interrupt();
            try {
                return BrowserDisplay.phoneStarted();
            } finally {
                BrowserDisplay.phoneFinished();
            }
        });
        new Thread(call).start();
        return call.get(2, TimeUnit.SECONDS);
    }

    @Test public void concurrentViewerReleaseNeedsNoSecondTakeEndCallback() throws Exception {
        open();
        try (FakeTsfunnel server = new FakeTsfunnel().answer("/control/take-end", 200, "{\"ok\":true}")) {
            ControlClient.endTakeControl();
        }
        visible();
    }

    @Test public void ownerTurnStopsLocalFramesUntilReturn() throws Exception {
        open();
        long until = SystemClock.uptimeMillis() + 5000;
        JSONObject owner = new JSONObject().put("session", "remote");
        assertTrue(rpc.dispatch("browser_owner_begin", owner, until).getBoolean("ok"));
        idle();
        hidden();
        assertNull(engine.last().local);
        assertTrue(rpc.dispatch("browser_owner_return", owner.put("page", "p1"), until).getBoolean("ok"));
        idle();
        visible();
    }

    @Test public void privateWindowsAndNodesAreExcludedFromTrees() throws Exception {
        open();
        A11y windows = new A11y();
        Node node = Node.of(BridgeService.PACKAGE, "View", 0, 0, 100, 100)
                .id(BridgeService.PACKAGE + ":id/browser_private").text("must-not-escape");
        assertTrue(PhoneAccessibilityService.isProtectedNode(node.info));
        windows.window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, BrowserPipOverlay.WINDOW_TITLE,
                new Rect(0, 0, 148, 270), Node.of("other", "View", 0, 0, 148, 270).text("must-not-escape"));
        windows.app("Visible", Node.of("com.example", "View", 0, 0, 320, 470).text("public text"));
        String tree = windows.capture("{}");
        assertTrue(tree.contains("public text"));
        assertFalse(tree.contains("must-not-escape"));
        assertFalse(tree.contains(BrowserPipOverlay.WINDOW_TITLE));
    }

    private void foreground(String pkg) {
        A11y windows = new A11y();
        windows.app("App", Node.of(pkg, "View", 0, 0, 320, 470));
        shadowOf(ax).setWindows(windows.service.getWindows());
        shadowOf(ax).setRootInActiveWindow(windows.service.getRootInActiveWindow());
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        event.setPackageName(pkg);
        ax.onAccessibilityEvent(event);
    }

    @Test public void protectedForegroundBeforeAndAfterOpening() throws Exception {
        Prefs.saveSensitiveApps(app, SensitiveApps.of("com.private"));
        foreground("com.private");
        open();
        hidden();
        foreground("com.public");
        visible();
        foreground("com.private");
        hidden();
        Prefs.setSensitiveGuard(app, false);
        visible();
        Prefs.setSensitiveGuard(app, true);
        hidden();
        foreground("com.public");
        visible();
    }

    @Test public void unknownSecondaryAppHidesAndRetriesEvenWithoutAnotherEvent() throws Exception {
        Prefs.saveSensitiveApps(app, SensitiveApps.of("com.private"));
        open();
        A11y windows = new A11y();
        windows.app("Public", Node.of("com.public", "View", 0, 0, 320, 470));
        AccessibilityWindowInfo other = windows.window(AccessibilityWindowInfo.TYPE_APPLICATION,
                "Changing", new Rect(0, 0, 100, 100), null);
        shadowOf(ax).setWindows(windows.service.getWindows());
        pip.windowsChanged(null);
        idle();
        hidden();
        shadowOf(other).setRoot(Node.of("com.private", "View", 0, 0, 100, 100).info);
        advance(250);
        hidden();
        shadowOf(other).setRoot(Node.of("com.public", "View", 0, 0, 100, 100).info);
        advance(500);
        visible();
    }

    @Test public void stalledScanCannotBlockTheUiOrExpandAndItsLateResultCannotReshow() throws Exception {
        open();
        int before = ax.scans;
        ax.entered = new CountDownLatch(1);
        ax.release = new CountDownLatch(1);
        try {
            assertTrue(card().performClick());
            assertTrue(ax.entered.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 30; i++) pip.windowsChanged(null);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
            hidden();
            assertEquals(before + 1, ax.scans);
            assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        } finally {
            ax.release.countDown();
        }
        idle();
        hidden();
        advance(250);
        visible();
        assertEquals(before + 2, ax.scans);
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
    }

    @Test public void eventsDuringScanRequireOneFreshPassBeforeShowing() throws Exception {
        Prefs.saveSensitiveApps(app, SensitiveApps.of("com.private"));
        open();
        int before = ax.scans;
        ax.entered = new CountDownLatch(1);
        ax.release = new CountDownLatch(1);
        try {
            pip.windowsChanged(null);
            assertTrue(ax.entered.await(2, TimeUnit.SECONDS));
            foreground("com.private");
            for (int i = 0; i < 30; i++) pip.windowsChanged(null);
            hidden();
        } finally {
            ax.release.countDown();
        }
        idle();
        hidden();
        assertEquals(before + 2, ax.scans);
        foreground("com.public");
        visible();
    }

    @Test public void disablingGuardWhileScanningCannotStrandThePreview() throws Exception {
        open();
        ax.entered = new CountDownLatch(1);
        ax.release = new CountDownLatch(1);
        try {
            pip.windowsChanged(null);
            assertTrue(ax.entered.await(2, TimeUnit.SECONDS));
            Prefs.setSensitiveGuard(app, false);
            Prefs.setBrowserShowOnPhone(app, false);
            Prefs.setBrowserShowOnPhone(app, true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
            assertTrue(pip.showing());
        } finally {
            ax.release.countDown();
        }
        visible();
    }

    @Test public void screenBroadcastsAndKeyguardStopPolling() throws Exception {
        BridgeService bridge = TestApp.service();
        ReflectionHelpers.callInstanceMethod(bridge, "registerPowerReceivers");
        BroadcastReceiver receiver = ReflectionHelpers.getField(bridge, "powerReceiver");
        try {
            open();
            shadowOf(app.getSystemService(PowerManager.class)).turnScreenOn(false);
            receiver.onReceive(bridge, new Intent(Intent.ACTION_SCREEN_OFF));
            hidden();
            assertNull(engine.last().local);
            shadowOf(app.getSystemService(PowerManager.class)).turnScreenOn(true);
            // A window change alone recovers from a missed SCREEN_ON.
            pip.windowsChanged(null);
            visible();
            shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
            receiver.onReceive(bridge, new Intent(Intent.ACTION_SCREEN_ON));
            hidden();
            shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
            receiver.onReceive(bridge, new Intent(Intent.ACTION_USER_PRESENT));
            visible();
            shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
            advance(5000);
            hidden();
        } finally {
            bridge.unregisterReceiver(receiver);
        }
    }

    @Test public void switchesPauseAndExplicitCloseCannotLeaveAQueuedWindow() throws Exception {
        open();
        Prefs.setBrowserShowOnPhone(app, false);
        hidden();
        Prefs.setBrowserShowOnPhone(app, true);
        visible();
        Prefs.setBrowserEnabled(app, false);
        hidden();
        Prefs.setBrowserEnabled(app, true);
        visible();
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":true,\"client_count\":0}")) {
            BridgeService.setPaused(app, true);
            hidden();
            TestApp.settle();
            server.status("{\"paused\":false,\"client_count\":0}");
            BridgeService.setPaused(app, false);
            TestApp.settle();
            visible();
        }
        BrowserDisplay.changed();
        BrowserDisplay.close();
        idle();
        hidden();
    }

    @Test public void revokeAllDetachesAndForgetsFrames() throws Exception {
        open();
        View old = card();
        BrowserRpc.revokedAll(app, 2);
        idle();
        hidden();
        assertFalse(old.isAttachedToWindow());
        assertTrue(engine.last().closed);
        assertNull(engine.last().local);
    }

    @Test public void destructionWhileActiveStopsPollAndReconnectRestores() throws Exception {
        open();
        View old = card();
        ax.onDestroy();
        hidden();
        assertFalse(old.isAttachedToWindow());
        assertNull(engine.last().local);
        ax = Robolectric.buildService(Service.class).create().get();
        foreground("com.public");
        ax.onServiceConnected();
        pip = ax.browserPip;
        visible();
    }

    @Test public void sleepingInvitationStaysAsleep() throws Exception {
        open();
        for (int i = 0; i < 4; i++) agent("browser_open", "{url:'https://another.example'}");
        assertTrue(engine.tabs.get(0).closed);
        agent("browser_invite", "{page:'p1'}");
        visible();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4));
        assertEquals(5, engine.tabs.size());
        assertTrue(rpc.localView().status().tabs().get(0).sleeping());
        assertNull(ReflectionHelpers.getField(card(), "image"));
        for (var tab : engine.tabs) assertNull(tab.local);
    }

    @Test public void framesAndPointerFollowOnlyTheSelectedDocumentWithoutLoggingPageData() throws Exception {
        open();
        var tab = engine.last();
        var listener = tab.local;
        tab.title = "private-title";
        assertEquals("watch.example", ReflectionHelpers.getField(card(), "host"));
        ByteBuffer pixels = ByteBuffer.allocate(390 * 844 * 4);
        listener.pixels(390, 844, pixels);
        assertNotNull(ReflectionHelpers.getField(card(), "image"));
        tab.listener.onPointer(tab, 195, 422, 0);
        idle();
        assertEquals(.5f, ReflectionHelpers.<Float>getField(card(), "toX"), 0);
        assertEquals(.5f, ReflectionHelpers.<Float>getField(card(), "toY"), 0);
        assertTrue(ReflectionHelpers.getField(card(), "click"));
        card().draw(new Canvas(Bitmap.createBitmap(params().width, params().height, Bitmap.Config.ARGB_8888)));
        tab.url = "https://new.example/other";
        tab.listener.onDocument(tab, true);
        idle();
        pixels.rewind();
        listener.pixels(390, 844, pixels);
        assertNull(ReflectionHelpers.getField(card(), "image"));
        assertEquals(0L, (long) ReflectionHelpers.getField(card(), "pointed"));
        var child = tab.popup("https://spoof.example/path", true, false);
        assertNotNull(child);
        agent("browser_invite", "{page:'p2'}");
        assertEquals("", ReflectionHelpers.getField(card(), "host"));
        child.url = "https://committed.example/ok";
        child.listener.onDocument(child, true);
        idle();
        assertEquals("committed.example", ReflectionHelpers.getField(card(), "host"));
        for (ShadowLog.LogItem line : ShadowLog.getLogs()) {
            String message = line.msg + " " + line.throwable;
            assertFalse(message.contains("private-") || message.contains("watch.example")
                    || message.contains("spoof.example") || message.contains("committed.example"));
        }
    }

    @Test public void oneRawFramePerRefreshWithFasterCadenceDuringActions() throws Exception {
        open();
        var first = engine.last().local;
        ByteBuffer pixels = ByteBuffer.allocate(390 * 844 * 4);
        first.pixels(390, 844, pixels);
        Object image = ReflectionHelpers.getField(card(), "image");
        assertNotNull(image);
        assertFalse(ReflectionHelpers.getField(card(), "requested"));
        advance(5000);
        assertSame(first, engine.last().local);
        assertFalse(ReflectionHelpers.getField(card(), "requested"));
        var watch = BrowserDisplay.actionStarted("agent", BrowserRpc.taskId(app));
        try {
            idle();
            assertTrue(BrowserDisplay.acting());
            var active = engine.last().local;
            pixels.rewind();
            active.pixels(390, 844, pixels);
            assertSame(image, ReflectionHelpers.getField(card(), "image"));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
            assertNotSame(active, engine.last().local);
        } finally {
            BrowserDisplay.actionEnded(watch);
            idle();
        }
        assertFalse(BrowserDisplay.acting());
        agent("browser_invite", "{page:'p1'}");
        var waiting = engine.last().local;
        pixels.rewind();
        waiting.pixels(390, 844, pixels);
        advance(5000);
        advance(5000);
        assertSame(waiting, engine.last().local);
        assertFalse(ReflectionHelpers.getField(card(), "requested"));
    }

    private void touch(int action, float x, float y, int device) {
        long now = SystemClock.uptimeMillis();
        MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 1, 1, 0, 1, 1, device, 0);
        card().dispatchTouchEvent(event);
        event.recycle();
    }

    @Test public void injectedTouchCannotMoveExpandOrDismissTheCard() throws Exception {
        open();
        int before = params().x;
        for (int x : new int[]{20, params().width - 5}) {
            touch(MotionEvent.ACTION_DOWN, x, 10, -1);
            touch(MotionEvent.ACTION_UP, x, 10, -1);
            visible();
            assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        }
        touch(MotionEvent.ACTION_DOWN, 20, 80, -1);
        touch(MotionEvent.ACTION_MOVE, -1000, 80, -1);
        touch(MotionEvent.ACTION_UP, -1000, 80, -1);
        advance(300);
        assertEquals(before, params().x);
    }

    @Test public void interruptedSnapStillLandsOnAnEdge() throws Exception {
        open();
        Rect safe = ReflectionHelpers.getField(pip, "safe");
        int right = safe.right - params().width;
        for (int interrupt = 0; interrupt < 3; interrupt++) {
            int distance = (right - safe.left) / 3;
            touch(MotionEvent.ACTION_DOWN, 50, 80, 0);
            touch(MotionEvent.ACTION_MOVE, 50 - distance, 80, 0);
            touch(MotionEvent.ACTION_UP, 50 - distance, 80, 0);
            assertTrue(params().x < right && params().x > safe.left);
            if (interrupt == 0) {
                pip.resize();
            } else if (interrupt == 1) {
                touch(MotionEvent.ACTION_DOWN, 50, 80, 0);
                touch(MotionEvent.ACTION_CANCEL, 50, 80, 0);
            } else {
                Prefs.setBrowserShowOnPhone(app, false);
                Prefs.setBrowserShowOnPhone(app, true);
                visible();
            }
            assertEquals(right, params().x);
        }
    }

    @Test public void dragClampsAndKeepsPositionAcrossSuppression() throws Exception {
        open();
        int before = params().x;
        long now = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP}) {
            float x = action == MotionEvent.ACTION_DOWN ? 50 : -2000;
            float y = action == MotionEvent.ACTION_DOWN ? 50 : 2000;
            MotionEvent event = MotionEvent.obtain(now, now, action, x, y, 0);
            card().dispatchTouchEvent(event);
            event.recycle();
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        Rect safe = ReflectionHelpers.getField(pip, "safe");
        assertTrue(before > params().x);
        assertEquals(safe.left, params().x);
        assertEquals(safe.bottom, params().y + params().height);
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        assertTrue(BrowserDisplay.phoneStarted());
        BrowserDisplay.phoneFinished();
        advance(1000);
        assertEquals(safe.left, params().x);
        assertEquals(safe.bottom, params().y + params().height);
    }

    @Test @Config(sdk = 29) public void androidTenConsentHidesPreview() throws Exception {
        open();
        visible();
        long gen = LegacyScreenCapture.beginConsent();
        hidden();
        LegacyScreenCapture.cancelConsent(gen);
        visible();
    }
}
