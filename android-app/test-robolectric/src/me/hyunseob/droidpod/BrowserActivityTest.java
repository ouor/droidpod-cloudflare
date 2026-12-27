package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.autofill.AutofillManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.FakeBrowserEngine;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.LocalFrameListener;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Key;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Phase;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.TextInput;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class BrowserActivityTest {
    private Context ctx;
    private FakeBrowserEngine engine;
    private BrowserRpc rpc;
    private FakeTsfunnel server;
    private ActivityController<BrowserActivity> activity;

    @Before public void setUp() throws Exception {
        TestApp.reset();
        ctx = TestApp.app();
        engine = new FakeBrowserEngine();
        engine.container = host -> new View((BrowserActivity) host);
        BrowserRpc.replace(rpc = new BrowserRpc(ctx, engine));
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(true);
        shadowOf(ctx.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        server = new FakeTsfunnel()
                .answer("/control/browser-local", 200, "{\"ok\":true}")
                .answer("/control/browser-ended", 200, "{\"ok\":true}");
    }

    @After public void tearDown() throws Exception {
        if (activity != null) {
            settle();
            activity.pause().stop().destroy();
        }
        TestApp.settle();
        server.close();
        BrowserRpc.replace(null);
    }

    private void settle() throws Exception {
        for (int i = 0; i < 200; i++) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20));
            if (!ReflectionHelpers.<Boolean>getField(activity.get(), "busy")) return;
            Thread.sleep(5);
        }
        fail("viewer command still busy");
    }

    private long until() { return SystemClock.uptimeMillis() + 5000; }

    private JSONObject call(String action, String json) throws Exception {
        JSONObject args = new JSONObject(json);
        if (!action.startsWith("browser_owner_")) {
            args.put("_caller_id", "agent");
            if (!action.equals("browser_open")) args.put("task_id", rpc.localView().status().task());
        }
        return rpc.dispatch(action, args, until());
    }

    private void open() throws Exception {
        assertTrue(call("browser_open", "{url:'https://example.org/path?private'}").getBoolean("ok"));
        TestApp.settle();
    }

    private BrowserActivity show() {
        Intent intent = BrowserDisplay.intent(ctx);
        assertNotNull(intent);
        activity = Robolectric.buildActivity(BrowserActivity.class, intent).setup();
        assertFalse(activity.get().isFinishing());
        assertTrue((activity.get().getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        return activity.get();
    }

    private void submit(BrowserActivity viewer, String url) throws Exception {
        EditText address = ReflectionHelpers.getField(viewer, "address");
        assertTrue(address.requestFocus());
        address.setText(url);
        address.onEditorAction(EditorInfo.IME_ACTION_GO);
        settle();
    }

    private void assertManualLaunch(Intent intent) {
        assertNotNull(intent);
        assertEquals(BrowserActivity.class.getName(), intent.getComponent().getClassName());
        assertTrue((intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
        assertNull(intent.getData());
        assertNull(intent.getExtras());
        assertNull(intent.getClipData());
    }

    @Test public void launcherDropsAllIncomingDataAndRespectsOwnerSettings() {
        Intent outside = new Intent(ctx, BrowserLauncherActivity.class)
                .setData(Uri.parse("https://example.org/untrusted"))
                .putExtra("auto", 42).putExtra("ts_hostname", "outside");
        try (var launcher = Robolectric.buildActivity(BrowserLauncherActivity.class, outside).create()) {
            assertTrue(launcher.get().isFinishing());
            assertManualLaunch(shadowOf(TestApp.app()).getNextStartedActivity());
        }
        Prefs.setBrowserEnabled(ctx, false);
        try (var launcher = Robolectric.buildActivity(BrowserLauncherActivity.class, outside).create()) {
            assertTrue(launcher.get().isFinishing());
            assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        }
        assertFalse(Prefs.browserEnabled(ctx));
    }

    @Test public void ongoingActionTracksBrowserSwitchAndPause() throws Exception {
        TestApp.running(TestApp.service());
        var notifications = shadowOf(ctx.getSystemService(NotificationManager.class));
        BridgeService.refreshOngoingNotification();
        Notification.Action action = notifications.getNotification(1).actions[0];
        assertEquals(ctx.getString(R.string.browser_open), action.title.toString());
        assertTrue((shadowOf(action.actionIntent).getFlags() & PendingIntent.FLAG_IMMUTABLE) != 0);
        assertManualLaunch(shadowOf(action.actionIntent).getSavedIntent());
        BrowserRpc.setEnabled(ctx, false, until());
        assertNull(notifications.getNotification(1).actions);
        BrowserRpc.setEnabled(ctx, true, until());
        assertEquals(1, notifications.getNotification(1).actions.length);
        InputPauseGuard.setPaused(ctx, true);
        BridgeService.refreshOngoingNotification();
        assertNull(notifications.getNotification(1).actions);
    }

    @Test public void onlyTheOmniboxOptsOutOfAutofill() throws Exception {
        BrowserActivity manual = show();
        submit(manual, "example.org");
        EditText address = ReflectionHelpers.getField(manual, "address");
        assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, address.getImportantForAutofill());
        View root = ReflectionHelpers.getField(manual, "root");
        View content = ReflectionHelpers.getField(manual, "content");
        View surface = ReflectionHelpers.getField(manual, "surface");
        assertNotNull(surface);
        assertSame(content, surface.getParent());
        assertFalse(surface.isSaveFromParentEnabled());
        for (View v = surface; ; v = (View) v.getParent()) {
            int importance = v.getImportantForAutofill();
            assertTrue(importance == View.IMPORTANT_FOR_AUTOFILL_AUTO || importance == View.IMPORTANT_FOR_AUTOFILL_YES);
            if (v == root) break;
        }
    }

    @Implements(AutofillManager.class)
    public static class Autofill {
        static Runnable cancelled;
        @Implementation protected void cancel() {
            if (cancelled != null) cancelled.run();
        }
    }

    @Test @Config(shadows = Autofill.class)
    public void returnCancelsAutofillBeforeRemovingThePage() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        BrowserActivity viewer = show();
        settle();
        viewer.openTab("https://example.org/owner");
        settle();
        var nativeTab = engine.last();
        assertTrue(nativeTab.surface());
        AtomicInteger cancellations = new AtomicInteger();
        Autofill.cancelled = () -> {
            if (nativeTab.visible && rpc.localOwner()) cancellations.incrementAndGet();
        };
        try {
            ReflectionHelpers.<View>getField(viewer, "primary").performClick();
            settle();
            assertEquals(1, cancellations.get());
            assertEquals(State.READY, rpc.localView().status().state());
        } finally {
            Autofill.cancelled = null;
        }
    }

    @Test public void withoutAccessibilityOnlyExplicitLaunchShowsTheViewer() throws Exception {
        open();
        assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
        BrowserActivity watch = show();
        assertTrue(BrowserDisplay.privateScreen());
        new RpcDispatcher(TestApp.service()).dispatch("get_tree", new JSONObject(), until(), "", 0);
        assertFalse(watch.isFinishing());
        assertEquals(State.READY, rpc.localView().status().state());
        activity.pause().stop();
        assertFalse(BrowserDisplay.privateScreen());
        activity.restart().start().resume();
    }

    @Test public void manualViewerSurvivesRelease() throws Exception {
        open();
        BrowserActivity watch = show();
        assertTrue(call("browser_release", "{}").getBoolean("ok"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertFalse(watch.isFinishing());
        assertEquals(State.IDLE, rpc.localView().status().state());
    }

    @Test public void reopeningKeepsLocalOwnerAfterPhoneUse() throws Exception {
        open();
        Intent intent = BrowserDisplay.intent(ctx);
        rpc.localTake(rpc.localView(), until());
        BrowserDisplay.phoneStarted();
        BrowserDisplay.phoneFinished();
        activity = Robolectric.buildActivity(BrowserActivity.class, intent).setup();
        assertFalse(activity.get().isFinishing());
        assertTrue(rpc.localOwner());
        settle();
        assertFalse(engine.last().surface());
        assertTrue(engine.last().visible);
        assertNotNull(engine.last().local);
        assertTrue(engine.last().interactive);
        rpc.localFinish(rpc.localView(), false, until());
    }

    @Test public void watchAndRemoteAreIndependent() throws Exception {
        open();
        AtomicInteger seen = new AtomicInteger();
        LocalFrameListener listener = (w,h,pixels) -> seen.incrementAndGet();
        rpc.attach(listener);
        var tab = engine.last();
        var old = tab.local;
        old.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(1, seen.get());
        assertNull(tab.frames);
        assertTrue(call("browser_owner_begin", "{session:'remote'}").getBoolean("ok"));
        old.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(1, seen.get());
        rpc.attach(listener);
        tab.local.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(2, seen.get());
        assertFalse(rpc.localView().controlling());
        assertThrows(BridgeException.class, () -> rpc.localTake(rpc.localView(), until()));
        var remote = tab.frames;
        rpc.detach(listener);
        assertNull(tab.local);
        assertSame(remote, tab.frames);
        tab.picture("remote");
        assertTrue(call("browser_owner_frame","{session:'remote',wait_ms:0}").has("base64"));
        call("browser_owner_disconnect","{session:'remote'}");
        rpc.attach(listener);
        tab.local.pixels(1,1,ByteBuffer.allocate(4));
        assertEquals(3, seen.get());
        rpc.detach(listener);
    }

    @Test public void failedLocalDrainRequiresFreshSnapshotAndAllowsRelease() throws Exception {
        open();
        engine.last().stuck = true;
        assertEquals("busy", assertThrows(BrowserException.class, () -> rpc.localTake(rpc.localView(), until())).code);
        engine.last().stuck = false;
        assertEquals(State.READY, rpc.localView().status().state());
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("snapshot_required", call("browser_evaluate", "{page:'p1',script:'1'}").getString("error_code"));
        assertTrue(call("browser_snapshot", "{page:'p1'}").getBoolean("ok"));
        assertTrue(call("browser_evaluate", "{page:'p1',script:'1'}").getBoolean("ok"));
        assertTrue(call("browser_release", "{}").getBoolean("ok"));
    }

    @Test public void failedLocalHoldRollsBackOnlyItsOwnWait() throws Exception {
        open();
        assertTrue(TakeControl.enterAgent(ctx));
        try {
            assertEquals("busy", assertThrows(BridgeException.class,
                    () -> rpc.localTake(rpc.localView(), SystemClock.uptimeMillis() + 50)).code);
        } finally {
            TakeControl.exitAgent();
        }
        assertEquals(State.READY, rpc.localView().status().state());
        assertTrue(call("browser_invite", "{page:'p1'}").getBoolean("ok"));
        engine.last().stuck = true;
        assertThrows(BrowserException.class, () -> rpc.localTake(rpc.localView(), until()));
        assertEquals(State.WAITING, rpc.localView().status().state());
    }

    @Test public void pendingTakeSurvivesHomeUntilReturn() throws Exception {
        open();
        BrowserActivity watch = show();
        call("browser_invite", "{page:'p1'}");
        assertEquals(State.WAITING, rpc.localView().status().state());
        rpc.localTake(rpc.localView(), until());
        var held = rpc.localView();
        assertTrue(held.controlling());
        assertTrue(TakeControl.browserHeld(ctx));
        assertTrue(Prefs.browser(ctx).locked());
        assertTrue(call("browser_owner_status","{}").getBoolean("local"));
        assertEquals("owner_control", call("browser_owner_begin", "{session:'remote'}").getString("error_code"));
        assertEquals("owner_control", call("browser_owner_end", "{session:'local-phone'}").getString("error_code"));
        assertEquals("owner_control", call("browser_screenshot", "{page:'p1'}").getString("error_code"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertTrue(BrowserDisplay.phoneStarted());
        BrowserDisplay.phoneFinished();
        assertFalse(watch.isFinishing());
        activity.pause().stop();
        assertNull(engine.last().local);
        assertTrue(rpc.localView().controlling());
        activity.restart().start().resume();
        settle();
        assertFalse(engine.last().surface());
        assertTrue(engine.last().visible);
        assertNotNull(engine.last().local);
        assertTrue(engine.last().interactive);
        assertNull(engine.last().frames);
        engine.last().url = "https://example.org/signed-in";
        rpc.localFinish(held, true, until());
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("https://example.org/signed-in", engine.last().url);
        assertFalse(engine.last().surface());
        assertEquals(State.READY, rpc.localView().status().state());
        String sent = server.takeRequests();
        assertTrue(sent.contains("claim") && sent.contains("return"));
        assertFalse(sent.contains("private") || sent.contains("안녕"));
        rpc.localTake(rpc.localView(), until());
        assertEquals("owner_control", assertThrows(BrowserException.class,
                () -> rpc.localFinish(held, false, until())).code);
        assertEquals("owner_control", assertThrows(BrowserException.class,
                () -> rpc.localNavigate(held, BrowserRpc.Navigation.RELOAD, "", until())).code);
        rpc.localFinish(rpc.localView(), false, until());
        assertEquals(State.IDLE, rpc.localView().status().state());
        assertTrue(server.takeRequests().contains("/control/browser-ended"));
    }

    @Test public void warningFollowsAgentUseAcrossReturnAndRelease() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        BrowserActivity viewer = show();
        settle();
        TextView warning = ReflectionHelpers.getField(viewer, "warning");
        assertEquals(TextView.VISIBLE, warning.getVisibility());
        rpc.newTab(rpc.localView(), viewer, until());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertEquals(TextView.GONE, warning.getVisibility());
        rpc.localFinish(rpc.localView(), true, until());
        assertTrue(call("browser_snapshot", "{page:'p2'}").getBoolean("ok"));
        assertTrue(call("browser_evaluate", "{page:'p2',script:'1'}").getBoolean("ok"));
        assertTrue(call("browser_release", "{}").getBoolean("ok"));
        rpc.localTake(rpc.localView(), until());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertEquals("p2", rpc.localView().page());
        assertEquals(TextView.VISIBLE, warning.getVisibility());
    }

    @Test public void retainedOwnerTabsRemainVisibleAfterAgentRelease() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        rpc.newTab(rpc.localView(), () -> true, until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, "https://example.org/new", until());
        rpc.localFinish(rpc.localView(), true, until());
        var kept = engine.last();
        call("browser_release", "{}");
        AtomicInteger count = new AtomicInteger();
        LocalFrameListener listener = (w, h, data) -> count.incrementAndGet();
        var view = rpc.attach(listener);
        assertEquals(State.OWNER_TABS, view.status().state());
        assertEquals("p2", view.page());
        kept.local.pixels(1, 1, ByteBuffer.allocate(4));
        assertEquals(1, count.get());
        assertNull(kept.frames);
        rpc.detach(listener);
    }

    @Test public void localReturnAndEndRetryWithoutControlPoll() throws Exception {
        open();
        for (boolean giveBack : new boolean[]{true, false}) {
            rpc.localTake(rpc.localView(), until());
            String path = giveBack ? "/control/browser-local" : "/control/browser-ended";
            server.answer(path, 503, "{}");
            server.takeRequests();
            rpc.localFinish(rpc.localView(), giveBack, until());
            String receipt = server.takeRequests();
            assertTrue(receipt.contains(path));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            TestApp.settle();
            assertEquals(receipt, server.takeRequests());
            server.answer(path, 200, "{\"ok\":true}");
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            TestApp.settle();
            assertTrue(server.takeRequests().isEmpty());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            TestApp.settle();
            assertEquals(receipt, server.takeRequests());
            BrowserRpc.retryLocalChange();
            assertTrue(server.takeRequests().isEmpty());
            assertFalse(BridgeState.get().takeBlocked);
        }
    }

    @Test public void expiredReturnNotifiesGoOfEndedTask() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        String task = rpc.localView().status().task();
        server.answer("/control/browser-local", 503, "{}");
        rpc.localFinish(rpc.localView(), true, until());
        server.takeRequests();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(11));
        TestApp.settle();
        assertEquals(State.IDLE, rpc.localView().status().state());
        BrowserRpc.retryLocalChange();
        String sent = server.takeRequests();
        assertTrue(sent.contains("/control/browser-ended") && sent.contains(task));
        assertFalse(BridgeState.get().takeBlocked);
    }

    @Test public void offlineClaimRetriesAndRevokeAllClosesViewer() throws Exception {
        open();
        BrowserActivity watch = show();
        server.answer("/control/browser-local", 503, "{}");
        rpc.localTake(rpc.localView(), until());
        assertTrue(TakeControl.blocked(ctx));
        server.takeRequests();
        server.answer("/control/browser-local", 200, "{\"ok\":true}");
        BrowserRpc.retryLocalChange();
        assertTrue(server.takeRequests().contains("claim"));
        TakeControl.freeze();
        BrowserRpc.revokedAll(ctx, 2);
        assertTrue(new RpcDispatcher(TestApp.service()).dispatch("take_end", new JSONObject(), until(), "", 0)
                .getBoolean("ok"));
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(watch.isFinishing());
        assertFalse(TakeControl.blocked(ctx));
        assertTrue(engine.last().closed);
    }

    @Test public void idleLaunchLeavesBothPhoneAndBrowserAvailableToAgents() throws Exception {
        BrowserActivity viewer = show();
        settle();
        assertEquals(State.IDLE, rpc.localView().status().state());
        assertTrue(engine.tabs.isEmpty());
        assertFalse(Prefs.browser(ctx).locked());
        assertFalse(TakeControl.blocked(ctx));
        assertFalse(server.takeRequests().contains("/control/browser-local"));
        assertTrue(TakeControl.enterAgent(ctx));
        TakeControl.exitAgent();
        open();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertEquals(State.READY, rpc.localView().status().state());
        assertFalse(ReflectionHelpers.<EditText>getField(viewer, "address").isEnabled());
        assertFalse(rpc.localOwner());
    }

    @Test public void soloBrowsingLeavesThePhoneAvailableAndCloseAllRequiresConsent() throws Exception {
        BrowserActivity viewer = show();
        settle();
        assertTrue(ReflectionHelpers.<EditText>getField(viewer, "address").isFocused());
        submit(viewer, "example.org");
        assertTrue(rpc.localOwner());
        assertFalse(Prefs.browser(ctx).locked());
        assertFalse(TakeControl.blocked(ctx));
        PhoneAccessibilityService.instance = Robolectric.buildService(CountingService.class).create().get();
        try {
            assertEquals("protected_ui", new RpcDispatcher(TestApp.service())
                    .dispatch("get_tree", new JSONObject(), until(), "", 0).getString("error_code"));
        } finally {
            PhoneAccessibilityService.instance = null;
        }
        activity.pause().stop();
        assertFalse(BrowserDisplay.privateScreen());
        activity.restart().start().resume();
        assertTrue(TakeControl.enterAgent(ctx));
        TakeControl.exitAgent();
        assertFalse(server.takeRequests().contains("/control/browser-local"));
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(viewer, "pill").getVisibility());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(viewer, "end").getVisibility());
        for (int answer : new int[] { -2, -1 }) {
            ReflectionHelpers.<ViewGroup>getField(viewer, "toolbar").getChildAt(2).performClick();
            ViewGroup sheet = ReflectionHelpers.getField(viewer, "sheet");
            ViewGroup panel = (ViewGroup) ((ViewGroup) sheet.getChildAt(0)).getChildAt(0);
            TextView close = (TextView) panel.getChildAt(5);
            assertEquals(viewer.getString(R.string.browser_close_all), close.getText());
            close.performClick();
            assertFalse(engine.last().closed);
            latest().getButton(answer).performClick();
            settle();
        }
        assertFalse(viewer.isFinishing());
        assertTrue(engine.last().closed);
        assertEquals(State.IDLE, rpc.localView().status().state());
    }

    private android.app.AlertDialog latest() {
        return org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
    }

    @Test public void manualBrowsingFromIdleAndPause() throws Exception {
        BrowserActivity manual = show();
        assertTrue(BrowserDisplay.phoneStarted());
        BrowserDisplay.phoneFinished();
        assertFalse(manual.isFinishing());
        submit(manual, "example.org");
        assertTrue(engine.last().surface());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(manual, "pill").getVisibility());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(manual, "tip").getVisibility());
        assertEquals("", rpc.localView().status().task());
        assertEquals("p1", rpc.localView().page());
        assertNull(engine.last().frames);
        assertEquals("https://example.org", BrowserActivity.address("example.org"));
        assertEquals("https://example.com:8443?x=1", BrowserActivity.address("example.com:8443?x=1"));
        assertEquals("https://example.com:8443#part", BrowserActivity.address("example.com:8443#part"));
        assertEquals("javascript:alert(1)", BrowserActivity.address("javascript:alert(1)"));
        BridgeState.update(bs -> bs.mcpUrl = "https://phone.tail1.ts.net/mcp");
        for (String bad : List.of("javascript:alert(1)", "phone.tail1.ts.net/take", "127.0.0.1")) {
            assertThrows(BrowserException.class, () ->
                    rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, BrowserActivity.address(bad), until()));
        }
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, BrowserActivity.address("example.org"), until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.FORWARD, "", until());
        assertTrue(engine.last().done.contains("forward"));
        assertTrue(Prefs.browser(ctx).used());
        for (int i = 0; i < 2; i++) rpc.newTab(rpc.localView(), manual, until());
        rpc.newTab(rpc.localView(), manual, until());
        assertEquals(4, rpc.localView().status().tabs().size());
        assertThrows(BrowserException.class, () -> rpc.localFinish(rpc.localView(), true, until()));
        InputPauseGuard.setPaused(ctx, true);
        TakeControl.freeze();
        shadowOf(Looper.getMainLooper()).idle();
        assertTrue(manual.isFinishing());
        assertEquals(State.OWNER, rpc.localView().status().state());
        assertFalse(TakeControl.blocked(ctx));
    }

    @Test public void pushStatePreservesPixelsAndZoomButLoadClearsThem() throws Exception {
        open();
        BrowserCanvasView canvas = ReflectionHelpers.getField(show(), "canvas");
        var tab = engine.last();
        canvas.layout(0, 0, 800, 600);
        tab.local.pixels(400, 300, ByteBuffer.allocate(400 * 300 * 4));
        Object image = ReflectionHelpers.getField(canvas, "image");
        assertNotNull(image);
        BrowserViewport viewport = ReflectionHelpers.getField(canvas, "viewport");
        viewport.transform(400, 300, 330, 240, 3);
        float left = viewport.left, top = viewport.top;
        tab.url += "#changed";
        tab.listener.onDocument(tab, false);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertSame(image, ReflectionHelpers.getField(canvas, "image"));
        assertEquals(left, viewport.left, 0);
        assertEquals(top, viewport.top, 0);
        tab.local.pixels(400, 300, ByteBuffer.allocate(400 * 300 * 4));
        assertEquals(left, viewport.left, 0);
        assertEquals(top, viewport.top, 0);
        tab.listener.onDocument(tab, true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertNull(ReflectionHelpers.getField(canvas, "image"));
    }

    public static class CountingService extends PhoneAccessibilityService {
        int checks;
        @Override public String sensitiveOnScreen() {
            checks++;
            return null;
        }
    }

    @Test public void watchChecksWindowsOncePerSecondAndYieldsToThePhoneLease() throws Exception {
        CountingService service = Robolectric.buildService(CountingService.class).create().get();
        PhoneAccessibilityService.instance = service;
        AgentOverlay overlay = new AgentOverlay(service);
        ReflectionHelpers.setField(service, "overlay", overlay);
        try {
            open();
            overlay.onActionStart("Phone agent", "click");
            overlay.onActionEnd(3000);
            shadowOf(Looper.getMainLooper()).idle();
            int before = service.checks;
            show();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900));
            assertEquals(before + 1, service.checks);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
            assertEquals(before + 2, service.checks);
            assertFalse(ReflectionHelpers.getField(overlay, "browser"));
            assertEquals("Phone agent", ReflectionHelpers.getField(overlay, "currentOwner"));
            activity.pause().stop();
            assertTrue(ReflectionHelpers.getField(overlay, "shownHint"));
            activity.restart().start().resume();
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(4));
            assertTrue(ReflectionHelpers.getField(overlay, "browser"));
        } finally {
            overlay.destroy();
            A11y.reset();
        }
    }

    @Test public void overlayAttachmentFailureBacksOff() {
        AgentOverlay overlay = new AgentOverlay(new A11y().service);
        AtomicInteger attempts = new AtomicInteger();
        WindowManager wm = (WindowManager) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{WindowManager.class}, (proxy, method, args) -> {
                    if (method.getName().equals("addView")) {
                        attempts.incrementAndGet();
                        throw new WindowManager.BadTokenException();
                    }
                    return null;
                });
        ReflectionHelpers.setField(overlay, "wm", wm);
        try {
            for (int i = 0; i < 20; i++) {
                overlay.showBrowser("Browser agent");
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150));
            }
            assertEquals(1, attempts.get());
            assertFalse(ReflectionHelpers.getField(overlay, "shownHint"));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            overlay.showBrowser("Browser agent");
            assertEquals(2, attempts.get());
        } finally {
            overlay.destroy();
        }
    }

    @Test public void manualWatchKeepsTheGlowBetweenActionsAndStopsOnPauseAndRelease() throws Exception {
        A11y ax = new A11y();
        PhoneAccessibilityService.instance = ax.service;
        AgentOverlay overlay = new AgentOverlay(ax.service);
        ReflectionHelpers.setField(ax.service, "overlay", overlay);
        try {
            Prefs.setBrowserShowOnPhone(ctx, false);
            open();
            BrowserActivity watch = show();
            assertSame(overlay, ReflectionHelpers.getField(watch, "overlay"));
            assertTrue(ReflectionHelpers.getField(overlay, "shownHint"));
            assertFalse(ReflectionHelpers.getField(overlay, "inFlight"));
            long start = ReflectionHelpers.getField(overlay, "shownAt");
            assertTrue(call("browser_snapshot", "{page:'p1'}").getBoolean("ok"));
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3));
            assertTrue(ReflectionHelpers.getField(overlay, "browser"));
            assertFalse(ReflectionHelpers.getField(overlay, "inFlight"));
            assertEquals(start, (long) ReflectionHelpers.getField(overlay, "shownAt"));
            assertEquals(0L, (long) ReflectionHelpers.getField(overlay, "fadeOutAt"));
            activity.pause().stop();
            assertFalse(ReflectionHelpers.getField(overlay, "shownHint"));
            activity.restart().start().resume();
            assertTrue(ReflectionHelpers.getField(overlay, "shownHint"));
            Prefs.setShowOverlay(ctx, false);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertNull(ReflectionHelpers.getField(watch, "overlay"));
            Prefs.setShowOverlay(ctx, true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertTrue(ReflectionHelpers.getField(overlay, "shownHint"));
            assertTrue(call("browser_release", "{}").getBoolean("ok"));
            shadowOf(Looper.getMainLooper()).idle();
            assertFalse(ReflectionHelpers.getField(overlay, "shownHint"));
        } finally {
            overlay.destroy();
            A11y.reset();
        }
    }

    @Test public void watchOverlayFollowsVisibleDocumentAndOwnerPreference() throws Exception {
        A11y ax = new A11y();
        PhoneAccessibilityService.instance = ax.service;
        AgentOverlay overlay = new AgentOverlay(ax.service);
        ReflectionHelpers.setField(ax.service, "overlay", overlay);
        try {
            open();
            Prefs.setShowOverlay(ctx, false);
            BrowserActivity watch = show();
            assertNull(ReflectionHelpers.getField(watch, "overlay"));
            Prefs.setShowOverlay(ctx, true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
            assertSame(overlay, ReflectionHelpers.getField(watch, "overlay"));
            assertTrue(ReflectionHelpers.getField(overlay, "browser"));
            BrowserCanvasView canvas = ReflectionHelpers.getField(watch, "canvas");
            canvas.layout(0, 0, 780, 1200);
            var tab = engine.last();
            tab.local.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
            Object cursor = ReflectionHelpers.getField(overlay, "view");
            for (String action : List.of("browser_click", "browser_type", "browser_scroll")) {
                int x = action.equals("browser_click") ? 100 : 155;
                int scroll = action.equals("browser_scroll") ? 1 : 0;
                int[] target = canvas.screen(x, 250);
                assertNotNull(target);
                tab.after = () -> tab.listener.onPointer(tab, x, 250, scroll);
                String params = switch (action) {
                    case "browser_click" -> "{page:'p1',target:{css:'button'}}";
                    case "browser_type" -> "{page:'p1',target:{css:'textbox'},text:'test'}";
                    default -> "{page:'p1',direction:'down'}";
                };
                // Click waits for popups against the Android clock, which stands still here.
                FutureTask<JSONObject> input = new FutureTask<>(() -> call(action, params));
                Thread worker = new Thread(input);
                worker.start();
                try {
                    for (int i = 0; i < 100 && !input.isDone(); i++) {
                        ShadowSystemClock.advanceBy(Duration.ofMillis(20));
                        Thread.sleep(5);
                    }
                    assertTrue(input.get(2, TimeUnit.SECONDS).getBoolean("ok"));
                } finally {
                    input.cancel(true);
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
                assertEquals(target[0], (float) ReflectionHelpers.getField(cursor, "curX"), 0f);
                assertEquals(target[1], (float) ReflectionHelpers.getField(cursor, "curY"), 0f);
                if (scroll == 0) {
                    assertTrue(ReflectionHelpers.getField(cursor, "burstOn"));
                    assertEquals(target[0], (float) ReflectionHelpers.getField(cursor, "burstX"), 0f);
                } else {
                    assertTrue((float) ReflectionHelpers.getField(cursor, "my1") > target[1]);
                }
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
            }
            watch.pointer("p2", rpc.localView().document(), 110, 255, 1);
            watch.pointer("p1", rpc.localView().document() + 1, 110, 255, 1);
            assertNull(ReflectionHelpers.getField(overlay, "browserArrival"));
            // Another point during a glide must still land the first click.
            int[] first = canvas.screen(80, 200);
            tab.listener.onPointer(tab, 80, 200, 0);
            tab.listener.onPointer(tab, 120, 150, 0);
            shadowOf(Looper.getMainLooper()).idle();
            assertEquals(first[0], (float) ReflectionHelpers.getField(cursor, "burstX"), 0f);
            ReflectionHelpers.<View>getField(watch, "primary").performClick();
            assertFalse(ReflectionHelpers.getField(overlay, "shownHint"));
            assertNull(ReflectionHelpers.getField(overlay, "browserArrival"));
            settle();
            assertFalse(ReflectionHelpers.getField(overlay, "browser"));
        } finally {
            overlay.destroy();
            A11y.reset();
        }
    }

    @Test public void remotePillIsReadOnly() throws Exception {
        open();
        assertTrue(call("browser_owner_begin", "{session:'remote'}").getBoolean("ok"));
        BrowserActivity watch = show();
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(watch, "primary").getVisibility());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(watch, "tip").getVisibility());
        assertEquals(watch.getString(R.string.browser_remote), ReflectionHelpers.<TextView>getField(watch, "agent").getText());
        assertFalse(engine.last().surface());
        assertNotNull(engine.last().frames);
    }

    @Test public void singleBarWatchRequiresExplicitClaimAndHidesOnReturn() throws Exception {
        open();
        BridgeState.update(e -> e.connectedClients = List.of(new BridgeState.ConnectedClient("agent", "Test Agent", 0)));
        BrowserActivity watch = show();
        float density = watch.getResources().getDisplayMetrics().density;
        LinearLayout toolbar = ReflectionHelpers.getField(watch, "toolbar");
        assertEquals(3, toolbar.getChildCount());
        assertEquals(Math.round(52 * density), toolbar.getLayoutParams().height);
        assertEquals(Math.round(48 * density), toolbar.getChildAt(1).getLayoutParams().width);
        EditText address = ReflectionHelpers.getField(watch, "address");
        assertEquals(2, ((ViewGroup) address.getParent()).getChildCount());
        assertEquals("example.org", address.getText().toString());
        TextView agent = ReflectionHelpers.getField(watch, "agent");
        assertEquals(watch.getString(R.string.overlay_controlling, "Test Agent"), agent.getText());
        assertEquals(AgentOverlay.LABEL_TEXT, agent.getCurrentTextColor());
        assertFalse(address.isEnabled());
        View tip = ReflectionHelpers.getField(watch, "tip");
        assertEquals(View.GONE, tip.getVisibility());
        BrowserCanvasView canvas = ReflectionHelpers.getField(watch, "canvas");
        canvas.layout(0, 0, 780, 1200);
        engine.last().local.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(0, 10, action, 100, 100, 0);
            assertTrue(canvas.onTouchEvent(event));
            event.recycle();
        }
        assertEquals(State.READY, rpc.localView().status().state());
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        TextView primary = ReflectionHelpers.getField(watch, "primary");
        assertEquals(watch.getString(R.string.browser_take), primary.getText().toString());
        assertEquals(AgentOverlay.LABEL_DOT, primary.getCurrentTextColor());
        primary.performClick();
        settle();
        assertTrue(rpc.localOwner());
        assertTrue(engine.last().visible);
        assertEquals(View.VISIBLE, canvas.getVisibility());
        assertTrue(canvas.onCheckIsTextEditor());
        assertEquals(watch.getString(R.string.browser_owner), agent.getText());
        assertEquals(watch.getString(R.string.browser_return), primary.getText());
        assertEquals(View.VISIBLE, ReflectionHelpers.<View>getField(watch, "end").getVisibility());
        assertEquals(View.VISIBLE, tip.getVisibility());
        ((ViewGroup) tip).getChildAt(2).performClick();
        assertEquals(View.GONE, tip.getVisibility());
        address.requestFocus();
        assertEquals("https://example.org/path?private", address.getText().toString());
        watch.onBackPressed();
        assertFalse(watch.isFinishing());
        primary.performClick();
        settle();
        assertEquals(State.READY, rpc.localView().status().state());
        assertFalse(engine.last().surface());
        assertNull(ReflectionHelpers.getField(watch, "surface"));
        assertEquals(View.VISIBLE, canvas.getVisibility());
    }

    private boolean touch(BrowserCanvasView canvas, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(0, 10, action, x, y, 0);
        try { return canvas.onTouchEvent(event); }
        finally { event.recycle(); }
    }

    private void pinch(BrowserCanvasView canvas, int action, int distance) {
        MotionEvent.PointerCoords[] points = {new MotionEvent.PointerCoords(), new MotionEvent.PointerCoords()};
        points[0].x = 195 - distance;
        points[1].x = 195 + distance;
        points[0].y = points[1].y = 422;
        MotionEvent e = MotionEvent.obtain(0, 20, action, 2, new int[]{0, 1}, points, 0, 1, 1, 0, 0, 0, 0);
        try { assertTrue(canvas.onTouchEvent(e)); }
        finally { e.recycle(); }
    }

    private void awaitInputs(FakeBrowserEngine.FakeTab tab, int count) throws Exception {
        for (int i = 0; i < 200 && tab.inputs.size() < count; i++) Thread.sleep(5);
        assertEquals(count, tab.inputs.size());
    }

    @Test public void liveCanvasKeepsPixelsAndDeliversOnlyLocalInput() throws Exception {
        open();
        var tab = engine.last();
        BrowserActivity viewer = show();
        BrowserCanvasView canvas = ReflectionHelpers.getField(viewer, "canvas");
        canvas.layout(0, 0, 390, 844);
        var watch = tab.local;
        watch.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
        Object image = ReflectionHelpers.getField(canvas, "image");
        assertNotNull(image);
        assertFalse(canvas.onCheckIsTextEditor());
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        watch.keyboard(TextInput.PASSWORD);
        assertFalse(canvas.isFocused());
        assertNull(viewer.prompts(canvas));
        touch(canvas, MotionEvent.ACTION_DOWN, 50, 50);
        touch(canvas, MotionEvent.ACTION_UP, 50, 50);
        assertTrue(tab.inputs.isEmpty());
        assertFalse(rpc.localOwner());

        View primary = ReflectionHelpers.getField(viewer, "primary");
        primary.performClick();
        settle();
        assertSame(image, ReflectionHelpers.getField(canvas, "image"));
        assertSame(viewer, tab.localHost);
        assertTrue(tab.interactive && canvas.onCheckIsTextEditor());
        canvas.layout(0, 0, 500, 844);
        assertFalse(touch(canvas, MotionEvent.ACTION_DOWN, 3, 50));
        assertTrue(touch(canvas, MotionEvent.ACTION_DOWN, 105.5f, 100));
        touch(canvas, MotionEvent.ACTION_MOVE, 120, 900);
        touch(canvas, MotionEvent.ACTION_UP, 120, 900);
        touch(canvas, MotionEvent.ACTION_DOWN, 195, 422);
        pinch(canvas, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 50);
        pinch(canvas, MotionEvent.ACTION_MOVE, 100);
        touch(canvas, MotionEvent.ACTION_UP, 195, 422);
        awaitInputs(tab, 5);
        assertEquals(List.of(OwnerInput.touch(Phase.DOWN, 50.5f, 100, 0),
                OwnerInput.touch(Phase.MOVE, 65, 843, 0), OwnerInput.touch(Phase.UP, 65, 843, 0),
                OwnerInput.touch(Phase.DOWN, 140, 422, 0), OwnerInput.touch(Phase.CANCEL, 140, 422, 0)), tab.inputs);
        assertEquals(2f, ReflectionHelpers.<BrowserViewport>getField(canvas, "viewport").scale(), .01f);
        watch.keyboard(TextInput.PASSWORD);
        assertEquals(TextInput.NONE, ReflectionHelpers.getField(canvas, "textInput"));
        LocalFrameListener active = tab.local;
        active.keyboard(TextInput.PASSWORD);
        EditorInfo info = new EditorInfo();
        var ime = canvas.onCreateInputConnection(info);
        assertEquals(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, info.inputType);
        int flags = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN;
        assertEquals(flags, info.imeOptions & flags);
        assertTrue(ime.setComposingText("하", 1));
        assertTrue(ime.commitText("한", 1));
        assertTrue(ime.deleteSurroundingText(1, 0));
        assertTrue(ime.deleteSurroundingTextInCodePoints(0, 1));
        assertTrue(ime.setComposingText("ㄱ", 1));
        assertTrue(ime.commitText("", 1));
        assertTrue(ime.setComposingText("글", 1));
        assertTrue(ime.performEditorAction(EditorInfo.IME_ACTION_NEXT));
        assertTrue(ime.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)));
        assertTrue(ime.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)));
        assertTrue(ime.commitText("\n", 1));
        assertTrue(ime.performEditorAction(EditorInfo.IME_ACTION_SEARCH));
        awaitInputs(tab, 18);
        assertEquals(List.of(OwnerInput.compose("하"), OwnerInput.commit("한"), OwnerInput.key(Key.BACKSPACE),
                OwnerInput.key(Key.DELETE), OwnerInput.compose("ㄱ"), OwnerInput.endComposing(false),
                OwnerInput.compose("글"), OwnerInput.endComposing(true), OwnerInput.key(Key.TAB),
                OwnerInput.key(Key.LEFT), OwnerInput.commit("a"), OwnerInput.key(Key.ENTER), OwnerInput.key(Key.ENTER)),
                tab.inputs.subList(5, 18));
        active.keyboard(TextInput.NONE);
        assertFalse(ime.commitText("late", 1));
        ReflectionHelpers.<ViewGroup>getField(viewer, "toolbar").getChildAt(2).performClick();
        ViewGroup menu = ReflectionHelpers.getField(viewer, "sheet");
        ViewGroup panel = (ViewGroup) ((ViewGroup) menu.getChildAt(0)).getChildAt(0);
        assertEquals(viewer.getString(R.string.browser_reset_zoom), ((TextView) panel.getChildAt(5)).getText());
        TextView keyboard = (TextView) panel.getChildAt(6);
        assertEquals(viewer.getString(R.string.browser_show_keyboard), keyboard.getText());
        keyboard.performClick();
        assertEquals(TextInput.TEXT, ReflectionHelpers.getField(canvas, "textInput"));
        primary.performClick();
        settle();
        assertSame(image, ReflectionHelpers.getField(canvas, "image"));
        assertFalse(canvas.onCheckIsTextEditor());
        active.keyboard(TextInput.TEXT);
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        assertNull(viewer.canvasPrompts());
        assertNull(tab.localHost);
        assertFalse(tab.interactive);
        assertFalse(tab.closed);
        assertEquals(1, engine.tabs.size());
        assertEquals(1, java.util.Collections.frequency(tab.done, "load"));
        assertTrue(tab.flushes > 0);
    }

    private void waitForInputWorker() throws Exception {
        CountDownLatch idle = new CountDownLatch(1);
        OsrInputQueue.WORKER.execute(idle::countDown);
        assertTrue(idle.await(2, TimeUnit.SECONDS));
        shadowOf(Looper.getMainLooper()).idle();
    }

    private static void hold(CountDownLatch entered, CountDownLatch release) {
        entered.countDown();
        try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
        catch (InterruptedException e) { throw new AssertionError(e); }
    }

    private BrowserCanvasView localCanvas() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        BrowserCanvasView canvas = ReflectionHelpers.getField(show(), "canvas");
        canvas.layout(0, 0, 390, 844);
        engine.last().local.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
        return canvas;
    }

    @Test public void selectIsPrivateAndCancelsOnPauseSwitchAndRevocation() throws Exception {
        localCanvas();
        BrowserActivity viewer = activity.get();
        var first = engine.last();
        List<int[]> results = new java.util.ArrayList<>();
        String[] options = {"one", "two"};
        viewer.canvasPrompts().select(options, 0, null, results::add);
        var dialog = latest();
        assertTrue((dialog.getWindow().getAttributes().flags & WindowManager.LayoutParams.FLAG_SECURE) != 0);
        assertEquals(R.id.browser_private, dialog.getWindow().getDecorView().getId());
        activity.pause().stop();
        assertFalse(dialog.isShowing());
        activity.restart().start().resume();
        viewer.canvasPrompts().select(options, -1, new boolean[] {false, true}, results::add);
        dialog = latest();
        first.popup("https://second.example");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertFalse(dialog.isShowing());
        viewer.canvasPrompts().select(options, 1, null, results::add);
        dialog = latest();
        BrowserRpc.revoked(ctx, "agent");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertFalse(dialog.isShowing());
        assertEquals(java.util.Arrays.asList(null, null, null), results);
    }

    @Test public void selectReturnsOnlyTheConfirmedRows() throws Exception {
        localCanvas();
        var ui = activity.get().canvasPrompts();
        List<int[]> results = new java.util.ArrayList<>();
        ui.select(new String[] {"one", "two"}, 0, null, results::add);
        shadowOf(latest()).clickOnItem(1);
        shadowOf(Looper.getMainLooper()).idle();
        ui.select(new String[] {"one", "two"}, -1, new boolean[] {true, false}, results::add);
        latest().getButton(-1).performClick();
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals(2, results.size());
        assertArrayEquals(new int[] {1}, results.get(0));
        assertArrayEquals(new int[] {0}, results.get(1));
    }

    @Test public void previousRendererCannotBorrowTheNewPresentationEvenWhenHideIsDelayed() throws Exception {
        localCanvas();
        var viewer = activity.get();
        var first = engine.last();
        var old = first.presentation;
        var ui = viewer.pagePrompts(old);
        List<String[]> files = new java.util.ArrayList<>();
        ui.choose(List.of(), false, files::add);
        int code = shadowOf(viewer).getNextStartedActivityForResult().requestCode;
        first.delayHide = true;
        var second = first.popup("https://second.example");
        assertNull(viewer.pagePrompts(old));
        viewer.onActivityResult(code, -1, new Intent().setData(Uri.parse("content://picker/late")));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertTrue(first.visible && second.visible);
        assertNotNull(viewer.pagePrompts(second.presentation));
        assertNull(viewer.pagePrompts(first.presentation));
        ui.choose(List.of(), false, files::add);
        assertNull(shadowOf(viewer).getNextStartedActivityForResult());
        assertEquals(java.util.Arrays.asList(null, null), files);
        List<int[]> results = new java.util.ArrayList<>();
        ui.select(new String[] {"old"}, 0, null, results::add);
        assertEquals(1, results.size());
        assertNull(results.get(0));
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.SELECT, "p1", until());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertNotSame(old, first.presentation);
        assertNull(viewer.pagePrompts(old));
        assertNotNull(viewer.pagePrompts(first.presentation));
    }

    @Test public void navigationRejectsPendingFileAndSelectResultsBeforeRefresh() throws Exception {
        localCanvas();
        var viewer = activity.get();
        var tab = engine.last();
        var ui = viewer.canvasPrompts();
        List<String[]> files = new java.util.ArrayList<>();
        ui.choose(List.of(), false, files::add);
        int code = shadowOf(viewer).getNextStartedActivityForResult().requestCode;
        List<int[]> rows = new java.util.ArrayList<>();
        ui.select(new String[] {"old"}, 0, null, rows::add);
        tab.listener.onDocument(tab, false);
        shadowOf(latest()).clickOnItem(0);
        viewer.onActivityResult(code, -1, new Intent().setData(Uri.parse("content://picker/late")));
        assertEquals(1, rows.size());
        assertNull(rows.get(0));
        assertEquals(1, files.size());
        assertNull(files.get(0));
    }

    @Test public void recreationCannotReattachDuringCookieFlush() throws Exception {
        localCanvas();
        var tab = engine.last();
        var seen = rpc.localView();
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        tab.whileFlushing = () -> hold(entered, release);
        FutureTask<Void> returning = new FutureTask<>(() -> {
            rpc.localFinish(seen, true, until());
            return null;
        });
        new Thread(returning).start();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            activity.recreate();
            var viewer = activity.get();
            BrowserCanvasView canvas = ReflectionHelpers.getField(viewer, "canvas");
            assertFalse(canvas.onCheckIsTextEditor());
            assertNull(canvas.onCreateInputConnection(new EditorInfo()));
            assertNull(viewer.canvasPrompts());
            assertNull(tab.local);
            assertTrue(rpc.localView().returning());
            assertTrue(call("browser_owner_status", "{}").getBoolean("local"));
            rpc.surface(viewer, seen);
            assertFalse(tab.visible);
            assertThrows(BrowserException.class, () -> rpc.ensureLocal(seen, viewer, until()));
            assertThrows(BrowserException.class, () -> rpc.localInput(seen, 1, OwnerInput.commit("x"), () -> true));
        } finally { release.countDown(); }
        returning.get(2, TimeUnit.SECONDS);
        assertEquals(State.READY, rpc.localView().status().state());
        assertTrue(tab.inputs.isEmpty());
    }

    @Test public void lockRejectsNewImeAndTouchAndAlreadyQueuedInputBeforePoll() throws Exception {
        var canvas = localCanvas();
        var tab = engine.last();
        var ime = canvas.onCreateInputConnection(new EditorInfo());
        var lock = shadowOf(ctx.getSystemService(KeyguardManager.class));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        tab.before = () -> hold(entered, release);
        try {
            assertTrue(ime.commitText("queued", 1));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            lock.setKeyguardLocked(true);
            assertTrue(BrowserDisplay.privateScreen());
            assertNull(canvas.onCreateInputConnection(new EditorInfo()));
            assertFalse(ime.commitText("late", 1));
            assertFalse(touch(canvas, MotionEvent.ACTION_DOWN, 40, 40));
        } finally { release.countDown(); }
        waitForInputWorker();
        assertTrue(tab.inputs.isEmpty());
        lock.setKeyguardLocked(false);
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(false);
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(true);
    }

    @Test public void pushStateKeepsImageButRequiresNewPixelsForTouch() throws Exception {
        var canvas = localCanvas();
        var tab = engine.last();
        var old = tab.local;
        Object image = ReflectionHelpers.getField(canvas, "image");
        tab.url = "https://example.org/new";
        tab.listener.onDocument(tab, false);
        assertFalse(touch(canvas, MotionEvent.ACTION_DOWN, 40, 40));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertSame(image, ReflectionHelpers.getField(canvas, "image"));
        old.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
        assertFalse(touch(canvas, MotionEvent.ACTION_DOWN, 40, 40));
        tab.local.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
        assertTrue(touch(canvas, MotionEvent.ACTION_DOWN, 40, 40));
        assertTrue(touch(canvas, MotionEvent.ACTION_UP, 40, 40));
        awaitInputs(tab, 2);
    }

    @Test public void sameTypeFocusAndResizeInvalidateOldCompositionAndQueuedEdits() throws Exception {
        var canvas = localCanvas();
        var tab = engine.last();
        tab.local.keyboard(TextInput.TEXT, 1);
        var first = canvas.onCreateInputConnection(new EditorInfo());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        tab.before = () -> hold(entered, release);
        try {
            assertTrue(first.setComposingText("ㅎ", 1));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            assertTrue(first.commitText("한", 1));
            tab.local.keyboard(TextInput.TEXT, 2);
            assertFalse(first.commitText("late", 1));
        } finally { release.countDown(); }
        waitForInputWorker();
        assertTrue(tab.inputs.isEmpty());
        var second = canvas.onCreateInputConnection(new EditorInfo());
        assertTrue(second.setComposingText("하", 1));
        awaitInputs(tab, 1);
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.MODE, "", until());
        assertFalse(second.commitText("late", 1));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertFalse(second.finishComposingText());
        var fresh = canvas.onCreateInputConnection(new EditorInfo());
        assertTrue(fresh.commitText("한", 1));
        awaitInputs(tab, 2);
    }

    @Test public void oversizedPasteAmbiguousUtf16AndSaturatedQueueAreRejected() throws Exception {
        var canvas = localCanvas();
        var tab = engine.last();
        var ime = canvas.onCreateInputConnection(new EditorInfo());
        assertFalse(ime.commitText("a".repeat(10001), 1));
        assertFalse(ime.setComposingText("a".repeat(10001), 1));
        assertTrue(ime.commitText("a😀", 1));
        assertFalse(ime.deleteSurroundingText(2, 0));
        assertTrue(ime.deleteSurroundingTextInCodePoints(1, 0));
        assertFalse(ime.deleteSurroundingTextInCodePoints(65, 0));
        waitForInputWorker();
        assertEquals(List.of(OwnerInput.commit("a😀"), OwnerInput.key(Key.BACKSPACE)), tab.inputs);
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        tab.before = () -> hold(entered, release);
        try {
            assertTrue(ime.setComposingText("ㄱ", 1));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            for (int i = 0; i < 253; i++) assertTrue(ime.commitText("a", 1));
            assertTrue(ime.setComposingText("가", 1));
            assertFalse(ime.commitText("overflow", 1));
            assertTrue(ime.finishComposingText());
        } finally { release.countDown(); }
        waitForInputWorker();
        assertEquals(OwnerInput.endComposing(true), tab.inputs.get(tab.inputs.size() - 1));
    }

    @Test public void failedDeliveryResetsTouchAndEditorWithoutReplaying() throws Exception {
        var canvas = localCanvas();
        var tab = engine.last();
        var ime = canvas.onCreateInputConnection(new EditorInfo());
        assertTrue(touch(canvas, MotionEvent.ACTION_DOWN, 40, 40));
        assertTrue(ime.setComposingText("ㄱ", 1));
        awaitInputs(tab, 2);
        tab.before = () -> ShadowSystemClock.advanceBy(Duration.ofSeconds(6));
        assertTrue(ime.commitText("가", 1));
        waitForInputWorker();
        assertEquals(1, tab.inputResets);
        assertEquals(-1, (int) ReflectionHelpers.<Integer>getField(canvas, "pointer"));
        assertFalse(ime.commitText("late", 1));
        assertEquals(2, tab.inputs.size());
        var fresh = canvas.onCreateInputConnection(new EditorInfo());
        assertTrue(fresh.commitText("next", 1));
        awaitInputs(tab, 3);
        assertEquals(OwnerInput.commit("next"), tab.inputs.get(2));
    }

    @Test public void queuedInputCoalescesWithoutBlockingOrCrossingDocuments() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        BrowserCanvasView canvas = ReflectionHelpers.getField(show(), "canvas");
        var tab = engine.last();
        canvas.layout(0, 0, 390, 844);
        tab.local.pixels(390, 844, ByteBuffer.allocate(390 * 844 * 4));
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        tab.before = () -> {
            entered.countDown();
            try { release.await(2, TimeUnit.SECONDS); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        };
        var ime = canvas.onCreateInputConnection(new EditorInfo());
        try {
            touch(canvas, MotionEvent.ACTION_DOWN, 95, 100);
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            for (int y = 0; y < 500; y++) touch(canvas, MotionEvent.ACTION_MOVE, 95, y);
            touch(canvas, MotionEvent.ACTION_UP, 95, 501);
            for (String s : List.of("ㅎ", "하", "한")) assertTrue(ime.setComposingText(s, 1));
            assertTrue(ime.finishComposingText());
            assertTrue(ime.commitText("글", 1));
        } finally { release.countDown(); }
        awaitInputs(tab, 6);
        assertEquals(List.of(OwnerInput.touch(Phase.DOWN, 95, 100, 0),
                OwnerInput.touch(Phase.MOVE, 95, 499, 0), OwnerInput.touch(Phase.UP, 95, 501, 0),
                OwnerInput.compose("한"), OwnerInput.endComposing(true), OwnerInput.commit("글")), tab.inputs);
        tab.before = () -> tab.listener.onDocument(tab, true);
        assertTrue(ime.commitText("stale", 1));
        for (int i = 0; i < 100 && tab.before != null; i++) Thread.sleep(5);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertFalse(ime.commitText("old connection", 1));
        var fresh = canvas.onCreateInputConnection(new EditorInfo());
        assertTrue(fresh.commitText("next", 1));
        awaitInputs(tab, 7);
        assertEquals(OwnerInput.commit("next"), tab.inputs.get(6));
        activity.recreate();
        canvas = ReflectionHelpers.getField(activity.get(), "canvas");
        assertTrue(canvas.onCreateInputConnection(new EditorInfo()).commitText("again", 1));
        awaitInputs(tab, 8);
        assertFalse(fresh.commitText("late", 1));
    }

    @Test public void returnDrainsLastEditAndRejectsLatePickerAndKeyboard() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        BrowserActivity viewer = show();
        BrowserCanvasView canvas = ReflectionHelpers.getField(viewer, "canvas");
        var tab = engine.last();
        List<String[]> files = new java.util.ArrayList<>();
        viewer.canvasPrompts().choose(List.of("image/jpeg"), false, files::add);
        var picker = shadowOf(viewer).getNextStartedActivityForResult();
        var ime = canvas.onCreateInputConnection(new EditorInfo());
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        tab.before = () -> {
            entered.countDown();
            try { release.await(2, TimeUnit.SECONDS); }
            catch (InterruptedException e) { throw new AssertionError(e); }
        };
        try {
            assertTrue(ime.setComposingText("ㅎ", 1));
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertTrue(ime.commitText("한", 1));
            ReflectionHelpers.<View>getField(viewer, "primary").performClick();
            assertFalse(ime.commitText("late", 1));
            assertNull(viewer.canvasPrompts());
            assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        } finally { release.countDown(); }
        settle();
        assertEquals(State.READY, rpc.localView().status().state());
        assertEquals(List.of(OwnerInput.compose("ㅎ"), OwnerInput.commit("한")), tab.inputs);
        viewer.onActivityResult(picker.requestCode, -1, new Intent().setData(Uri.parse("content://picker/late")));
        assertEquals(1, files.size());
        assertNull(files.get(0));
    }

    @Test public void foregroundOsrPromptsAndHybridSwitchesFollowSelection() throws Exception {
        open();
        BrowserActivity viewer = show();
        var first = engine.last();
        View primary = ReflectionHelpers.getField(viewer, "primary");
        primary.performClick();
        settle();
        BrowserCanvasView canvas = ReflectionHelpers.getField(viewer, "canvas");
        BrowserPrompts ui = viewer.prompts(canvas);
        assertNotNull(ui);
        assertNull(viewer.prompts(null));
        List<Boolean> answers = new java.util.ArrayList<>();
        new BrowserPrompts.Dialogs().script(ui, "", "Confirm", false, null, (ok, value) -> answers.add(ok));
        activity.pause().stop();
        assertEquals(List.of(false), answers);
        assertNull(viewer.canvasPrompts());
        assertFalse(first.closed || first.visible);
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        activity.restart().start().resume();
        assertNotNull(viewer.canvasPrompts());
        shadowOf(ctx.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        assertNull(viewer.canvasPrompts());
        shadowOf(ctx.getSystemService(KeyguardManager.class)).setKeyguardLocked(false);
        ui = viewer.canvasPrompts();
        ui.external("intent://x/#Intent;scheme=ispmobile;package=invalid.example.app;S.browser_fallback_url="
                + Uri.encode("https://fallback.example/page") + ";end");
        settle();
        assertEquals("https://fallback.example/page", first.url);
        first.progress = 42;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        int stops = first.stops;
        ReflectionHelpers.<View>getField(viewer, "stop").performClick();
        assertEquals(stops + 1, first.stops);
        viewer.openTab("https://second.example");
        settle();
        var second = engine.last();
        assertTrue(second.surface() && second.visible && !first.visible);
        assertNull(viewer.canvasPrompts());
        assertNull(canvas.onCreateInputConnection(new EditorInfo()));
        for (String page : List.of("p1", "p2", "p1")) {
            rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.SELECT, page, until());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
            assertEquals(page.equals("p1"), canvas.onCheckIsTextEditor());
            assertEquals(page.equals("p1"), first.visible);
            assertEquals(page.equals("p2"), second.visible);
            assertFalse(first.closed || second.closed);
            assertEquals(2, engine.tabs.size());
        }
        var popup = first.popup("https://oauth.example", true, true);
        assertNull(viewer.canvasPrompts());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertTrue(popup.visible && popup.interactive && !popup.surface());
        assertTrue(rpc.localView().agentUsed());
        assertEquals("p3", rpc.localView().page());
        viewer.onBackPressed();
        settle();
        assertEquals("p1", rpc.localView().page());
        primary.performClick();
        settle();
        assertFalse(first.closed);
        assertTrue(second.closed && second.flushes > 0);
        assertFalse(engine.last().surface());
        assertEquals("https://second.example", engine.last().url);
        assertNull(viewer.canvasPrompts());
    }

    @Test public void sheetNewTabPastThreeAndSystemBack() throws Exception {
        BrowserActivity manual = show();
        settle();
        TextView count = ReflectionHelpers.getField(manual, "count");
        for (int n = 0; n < 5; n++) {
            assertEquals(n > 0, rpc.localOwner());
            assertFalse(TakeControl.blocked(ctx));
            assertEquals(Integer.toString(n), count.getText().toString());
            ((View) count.getParent()).performClick();
            ViewGroup sheet = ReflectionHelpers.getField(manual, "sheet");
            ViewGroup panel = (ViewGroup) sheet.getChildAt(0);
            View add = ((ViewGroup) panel.getChildAt(1)).getChildAt(1);
            assertTrue(add.isEnabled());
            add.performClick();
            settle();
            assertFalse(rpc.localView().status().tabs().get(n).agentUsed());
            assertNull(ReflectionHelpers.getField(manual, "sheet"));
        }
        manual.onBackPressed(); // Leave the new tab's focused address bar first.
        engine.last().back = true;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        manual.onBackPressed();
        settle();
        assertTrue(engine.last().done.contains("back"));
        assertFalse(manual.isFinishing());
        engine.last().back = false;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        manual.onBackPressed();
        assertFalse(manual.isFinishing());
        assertTrue(rpc.localOwner());
    }

    @Test public void doubleBackDuringNavigationDoesNotCloseTheSurface() throws Exception {
        BrowserActivity manual = show();
        submit(manual, "example.org");
        var tab = engine.last();
        tab.back = true;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        manual.onBackPressed();
        assertTrue(ReflectionHelpers.getField(manual, "busy"));
        manual.onBackPressed();
        settle();
        assertFalse(manual.isFinishing());
        assertEquals(1, java.util.Collections.frequency(tab.done, "back"));
        assertTrue(tab.visible && !tab.closed);
    }

    @Test public void transientSurfaceFailureRetriesTheSameTarget() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        rpc.mount(rpc.localView(), () -> true, until());
        engine.last().close(); // Parked native tab needs a replacement on resume.
        engine.failLoad = BrowserException.failed("navigation_failed", "offline");
        BrowserActivity viewer = show();
        settle();
        assertEquals(4, engine.tabs.size());
        assertTrue(engine.tabs.get(2).parked());
        assertTrue(engine.last().visible);
        assertEquals("https://example.org/path?private", engine.last().url);
        assertNotNull(ReflectionHelpers.getField(viewer, "surface"));
    }

    @Test public void persistentMountFailureStopsAfterTwoRetries() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        rpc.mount(rpc.localView(), () -> true, until());
        engine.last().close(); // Parked native tab needs a replacement on resume.
        engine.duringLoad = new Runnable() {
            @Override public void run() {
                engine.failLoad = BrowserException.failed("navigation_failed", "offline");
                engine.duringLoad = this;
            }
        };
        show();
        settle();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertEquals(5, engine.tabs.size());
        assertTrue(rpc.localOwner());
        assertTrue(engine.last().parked());
        View retry = ReflectionHelpers.getField(activity.get(), "retry");
        assertEquals(View.VISIBLE, retry.getVisibility());
        engine.duringLoad = null;
        retry.performClick();
        settle();
        assertTrue(engine.last().visible);
        assertEquals(View.GONE, retry.getVisibility());
    }

    @Test public void slowPageDoesNotOwnTheCommandQueue() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        var tab = engine.last();
        tab.progress = 38;
        tab.back = true;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertFalse(ReflectionHelpers.getField(viewer, "busy"));
        var bar = ReflectionHelpers.<android.widget.ProgressBar>getField(viewer, "loading");
        assertEquals(View.VISIBLE, bar.getVisibility());
        assertEquals(38, bar.getProgress());
        tab.progress = 99;
        EditText field = ReflectionHelpers.getField(viewer, "address");
        field.requestFocus();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertTrue(bar.isIndeterminate());
        assertEquals(View.VISIBLE, ReflectionHelpers.<View>getField(viewer, "stop").getVisibility());
        viewer.onBackPressed();
        View count = ReflectionHelpers.getField(viewer, "count");
        ((View) count.getParent()).performClick();
        assertNotNull(ReflectionHelpers.getField(viewer, "sheet"));
        viewer.onBackPressed();
        assertNull(ReflectionHelpers.getField(viewer, "sheet"));
        assertFalse(tab.done.contains("back"));
        viewer.onBackPressed();
        settle();
        assertTrue(tab.done.contains("back"));
        submit(viewer, "other.example");
        assertEquals("https://other.example", tab.url);
        ReflectionHelpers.<View>getField(viewer, "stop").performClick();
        assertTrue(tab.stops > 0);
        tab.progress = 100;
        tab.url += "/spa?q=weather";
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertEquals(View.GONE, bar.getVisibility());
        assertEquals(tab.url, ReflectionHelpers.<EditText>getField(viewer, "address").getText().toString());
    }

    @Test public void timeoutNeedsManualRetryAndKeepsTheOwnerActions() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        rpc.mount(rpc.localView(), () -> true, until());
        engine.last().close(); // Parked native tab needs a replacement on resume.
        engine.failLoad = BrowserException.failed("navigation_timeout", "timeout");
        BrowserActivity viewer = show();
        settle();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertEquals(3, engine.tabs.size());
        View retry = ReflectionHelpers.getField(viewer, "retry");
        assertEquals(View.VISIBLE, retry.getVisibility());
        assertTrue(ReflectionHelpers.<View>getField(viewer, "primary").isEnabled());
        assertTrue(ReflectionHelpers.<View>getField(viewer, "end").isEnabled());
        retry.performClick();
        settle();
        assertTrue(engine.last().visible);
    }

    @Test public void manualViewerStaysPrivateAfterScreenOff() throws Exception {
        open();
        BrowserActivity viewer = show();
        activity.pause().stop();
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(false);
        shadowOf(ctx.getSystemService(PowerManager.class)).turnScreenOn(true);
        activity.restart().start().resume();
        assertFalse(viewer.isFinishing());
        BrowserDisplay.phoneStarted();
        BrowserDisplay.phoneFinished();
        assertFalse(viewer.isFinishing());
        assertTrue(BrowserDisplay.privateScreen());
    }

    @Test public void recoveryReopensAddressEvenIfOnlyThePhoneBlockSurvived() throws Exception {
        Prefs.saveBrowser(ctx, new me.hyunseob.droidpod.browser.BrowserSessionManager.Saved(1, true, false));
        TakeControl.holdForBrowser(ctx, until());
        BrowserRpc.replace(rpc = new BrowserRpc(ctx, engine));
        assertFalse(rpc.localView().status().locked());
        BrowserActivity viewer = show();
        View recover = ReflectionHelpers.getField(viewer, "recover");
        EditText field = ReflectionHelpers.getField(viewer, "address");
        assertFalse(field.isEnabled());
        assertEquals(View.VISIBLE, recover.getVisibility());
        recover.performClick();
        settle();
        assertFalse(TakeControl.browserHeld(ctx));
        assertEquals(View.GONE, recover.getVisibility());
        assertTrue(field.isEnabled());
    }

    @Test public void releaseWithAnOwnerTabKeepsViewerOpenWithoutHoldingPhone() throws Exception {
        open();
        BrowserActivity viewer = show();
        rpc.localTake(rpc.localView(), until());
        rpc.newTab(rpc.localView(), viewer, until());
        rpc.localNavigate(rpc.localView(), BrowserRpc.Navigation.GO, "https://keep.example", until());
        rpc.localFinish(rpc.localView(), true, until());
        assertTrue(call("browser_release", "{}").getBoolean("ok"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        settle();
        assertFalse(viewer.isFinishing());
        assertTrue(rpc.localOwner());
        assertEquals("https://keep.example", rpc.localView().url());
        assertEquals(1, rpc.localView().status().tabs().size());
        assertFalse(TakeControl.blocked(ctx));
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(viewer, "pill").getVisibility());
    }

    @Test public void invalidAddressStaysEditableAndRestartHoldCanBeEnded() throws Exception {
        Prefs.saveBrowser(ctx, new me.hyunseob.droidpod.browser.BrowserSessionManager.Saved(1, true, true));
        BrowserRpc.replace(rpc = new BrowserRpc(ctx, engine));
        BrowserActivity viewer = show();
        View recovery = ReflectionHelpers.getField(viewer, "recover");
        assertEquals(View.VISIBLE, recovery.getVisibility());
        recovery.performClick();
        settle();
        assertFalse(Prefs.browser(ctx).locked());
        EditText field = ReflectionHelpers.getField(viewer, "address");
        for (String text : List.of("file:///private", "localhost:3333", "javascript:1", "https://example.org:99999")) {
            submit(viewer, text);
            assertEquals(text, field.getText().toString());
            assertTrue(field.isFocused());
            assertTrue(engine.tabs.isEmpty());
        }
        submit(viewer, "서울 날씨");
        assertTrue(engine.last().url.startsWith("https://www.google.com/search?q="));
    }

    @Test public void popupAddressWaitsForTheActualDocument() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        EditText address = ReflectionHelpers.getField(viewer, "address");
        var child = engine.last().popup("https://bank.example/login", true, false);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertEquals("p2", rpc.localView().page());
        assertEquals("", address.getText().toString());
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(viewer, "empty").getVisibility());
        child.url = "https://redirect.example/";
        child.listener.onDocument(child, true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertEquals(child.url, address.getText().toString());
    }

    @Test public void popupBackFollowsOpenerAndRootKeepsRendererThroughRecreation() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        viewer.openTab("https://second.example");
        settle();
        var opener = engine.last();
        var child = opener.popup("https://popup.example");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        assertEquals("p3", rpc.localView().page());
        viewer.fullscreen(true);
        assertEquals(View.GONE, ReflectionHelpers.<View>getField(viewer, "toolbar").getVisibility());
        viewer.onBackPressed();
        assertEquals(1, child.fullscreenExits);
        assertFalse(child.closed);
        assertEquals(View.VISIBLE, ReflectionHelpers.<View>getField(viewer, "toolbar").getVisibility());
        viewer.onBackPressed();
        settle();
        assertTrue(child.closed);
        assertEquals("p2", rpc.localView().page());
        viewer.onBackPressed();
        assertFalse(viewer.isFinishing());
        activity.pause().stop().restart().start().resume();
        assertTrue(opener.visible);
        activity.recreate();
        settle();
        assertFalse(opener.closed);
        assertSame(activity.get(), opener.host);
    }

    @Test public void foregroundDialogsAnswerOnceAndPickerReturnsOnlySelectedContent() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        View source = ReflectionHelpers.getField(viewer, "surface");
        BrowserPrompts ui = viewer.prompts(source);
        assertNotNull(ui);
        List<String> answers = new java.util.ArrayList<>();
        var page = new BrowserPrompts.Dialogs();
        page.script(ui, "https://example.org", "Question", false, "value", (ok, result) -> answers.add(ok + result));
        assertEquals("https://example.org", shadowOf(latest()).getTitle());
        latest().getButton(-1).performClick();
        settle();
        assertEquals(List.of("truevalue"), answers);
        page.script(ui, "https://example.org", "Confirm", false, null, (ok, result) -> answers.add(ok + result));
        latest().cancel();
        settle();
        page.script(ui, "https://example.org", "Alert", true, null, (ok, result) -> answers.add(ok + result));
        activity.pause().stop();
        assertEquals(List.of("truevalue", "false", "false"), answers);
        assertNull(viewer.prompts(source));
        activity.restart().start().resume();
        List<String[]> files = new java.util.ArrayList<>();
        ui = viewer.prompts(source);
        ui.choose(List.of("image/png", "image/jpeg"), true, files::add);
        var request = shadowOf(viewer).getNextStartedActivityForResult();
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.getAction());
        assertTrue(request.intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
        assertArrayEquals(new String[] {"image/png", "image/jpeg"}, request.intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES));
        var data = android.content.ClipData.newRawUri("", Uri.parse("content://picker/1"));
        data.addItem(new android.content.ClipData.Item(Uri.parse("file:///private")));
        data.addItem(new android.content.ClipData.Item(Uri.parse("content://picker/2")));
        var picked = new Intent();
        picked.setClipData(data);
        activity.pause().stop();
        viewer.onActivityResult(request.requestCode, -1, picked);
        activity.restart().start().resume();
        assertArrayEquals(new String[] {"content://picker/1", "content://picker/2"}, files.get(0));
    }

    @Test public void staleBackFlagStillClosesPopupInsideTheOriginalCommand() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        var child = engine.last().popup("https://popup.example");
        child.back = child.noHistory = true;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(160));
        viewer.onBackPressed();
        settle();
        assertTrue(child.done.contains("back"));
        assertTrue(child.closed);
        assertEquals("p1", rpc.localView().page());
    }

    @Test public void unknownSenderNeverUsesAddressBarAndRepeatGuardResetsForNewDocument() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        BrowserPrompts ui = viewer.prompts(ReflectionHelpers.getField(viewer, "surface"));
        List<Boolean> answers = new java.util.ArrayList<>();
        var page = new BrowserPrompts.Dialogs();
        page.script(ui, "", "First", false, "value", (ok, result) -> answers.add(ok));
        assertEquals(viewer.getString(R.string.browser_embedded), shadowOf(latest()).getTitle());
        latest().cancel();
        settle();
        page.script(ui, "https://frame.example", "Second", true, null, (ok, result) -> answers.add(ok));
        assertEquals("https://frame.example", shadowOf(latest()).getTitle());
        LinearLayout controls = (LinearLayout) shadowOf(latest()).getView();
        ((android.widget.CheckBox) controls.getChildAt(0)).setChecked(true);
        latest().cancel();
        settle();
        page.script(ui, "", "Third", false, null, (ok, result) -> answers.add(ok));
        assertEquals(List.of(false, false, false), answers);
        new BrowserPrompts.Dialogs().script(ui, "", "New", true, null, (ok, result) -> answers.add(ok));
        latest().getButton(-1).performClick();
        settle();
        assertEquals(List.of(false, false, false, true), answers);
    }

    @Test public void sdkIntentIsRebuiltWithoutUntrustedFieldsOrDuplicateScheme() throws Exception {
        Intent parsed = Intent.parseUri("intent:kakaotalk://launch#Intent;scheme=kakaotalk;action=bad;"
                + "component=invalid.example/.Evil;launchFlags=0x10000003;S.untrusted=ignored;end",
                Intent.URI_INTENT_SCHEME);
        Intent clean = BrowserPrompts.externalView(BrowserPrompts.intentData(parsed), parsed.getPackage());
        assertEquals("kakaotalk://launch", clean.getDataString());
        assertEquals(Intent.ACTION_VIEW, clean.getAction());
        assertTrue(clean.hasCategory(Intent.CATEGORY_BROWSABLE));
        assertNull(clean.getComponent());
        assertNull(clean.getSelector());
        assertNull(clean.getExtras());
        assertNull(clean.getClipData());
        assertEquals(0, clean.getFlags());
    }

    @Test public void kakaoAndPaymentLinksKeepFallbackAndTargetChecks() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        BrowserPrompts ui = viewer.prompts(ReflectionHelpers.getField(viewer, "surface"));
        for (String target : List.of("ispmobile://TID=123", "kakaotalk://launch", "supertoss://pay", "tel:123"))
            assertTrue(target, ui.validTarget(Uri.parse(target)));
        for (String target : List.of("1bad://x", "javascript:alert(1)", "file:///x", "data:,x", "blob:a",
                "content://x", "about:blank", "intent:evil", "app://localhost", "app://TID=x@127.0.0.1"))
            assertFalse(target, ui.validTarget(Uri.parse(target)));
        int i = 0;
        for (String prefix : List.of("intent:#Intent;scheme=kakaotalk;", "intent:#Intent;",
                "intent:kakaotalk://launch#Intent;", "intent://TID=123#Intent;scheme=ispmobile;")) {
            String url = "https://fallback.example/" + ++i;
            ui.external(prefix + "package=invalid.example.app;S.browser_fallback_url=" + Uri.encode(url) + ";end");
            settle();
            assertEquals(url, engine.last().url);
            ui = viewer.prompts(ReflectionHelpers.getField(viewer, "surface"));
        }
        ui.external("intent:#Intent;package=" + viewer.getPackageName()
                + ";S.browser_fallback_url=https%3A%2F%2Fblocked.test;end");
        settle();
        assertEquals("https://fallback.example/4", engine.last().url);
        for (String url : List.of("blob:https://example.org/uuid", "data:text/plain,x")) {
            ui.external(url);
            assertEquals(viewer.getString(R.string.browser_memory_download),
                    org.robolectric.shadows.ShadowToast.getTextOfLatestToast());
        }
    }

    @Test public void intentFallbackNeverOpensLocalLinksAndContextMenuCanOpenATab() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        BrowserPrompts ui = viewer.prompts(ReflectionHelpers.getField(viewer, "surface"));
        String prefix = "intent://x/#Intent;scheme=example;package=invalid.example.app;S.browser_fallback_url=";
        ui.external(prefix + Uri.encode("http://127.0.0.1:18787") + ";end");
        settle();
        assertEquals("https://example.org", engine.last().url);
        ui.external(prefix + Uri.encode("https://fallback.example/page") + ";end");
        settle();
        assertEquals("https://fallback.example/page", engine.last().url);
        ui = viewer.prompts(ReflectionHelpers.getField(viewer, "surface"));
        ui.context("https://next.example", "https://example.org/image", url -> fail());
        assertEquals(4, shadowOf(latest()).getItems().length);
        shadowOf(latest()).clickOnItem(0);
        settle();
        assertEquals(2, rpc.localView().status().tabs().size());
        assertEquals("https://next.example", engine.last().url);
    }

    @Test @SuppressWarnings("deprecation")
    public void trimMemoryKeepsTheForegroundSurfaceAndAllLabels() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        for (int level : new int[] { android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND }) {
            for (int i = 0; i < 3; i++) rpc.newTab(rpc.localView(), viewer, until());
            var active = engine.last();
            var before = rpc.localView();
            assertEquals(4, engine.liveCount());
            TestApp.app().onTrimMemory(level);
            for (int i = 0; i < 200 && engine.liveCount() > 1; i++) Thread.sleep(5);
            assertEquals(1, engine.liveCount());
            assertFalse(active.closed);
            var after = rpc.localView().status().tabs();
            assertEquals(before.status().tabs().size(), after.size());
            for (int j = 0; j < after.size(); j++) {
                assertEquals(before.status().tabs().get(j).label(), after.get(j).label());
                assertEquals(!after.get(j).label().equals(before.page()), after.get(j).sleeping());
            }
        }
    }

    @Test public void largeSheetRecyclesRowsAndWakesTheSelectedTab() throws Exception {
        BrowserActivity viewer = show();
        submit(viewer, "example.org");
        var first = engine.last();
        for (int i = 1; i < 101; i++) rpc.newTab(rpc.localView(), viewer, until());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertTrue(first.closed);
        TextView count = ReflectionHelpers.getField(viewer, "count");
        assertEquals("99+", count.getText().toString());
        assertEquals(TextView.AUTO_SIZE_TEXT_TYPE_UNIFORM, count.getAutoSizeTextType());
        assertEquals(count.getLayoutParams().height, count.getLayoutParams().width);
        View badge = (View) count.getParent();
        assertEquals(viewer.getString(R.string.browser_tabs, 101), badge.getContentDescription());
        badge.performClick();
        ListView list = ReflectionHelpers.getField(viewer, "tabRows");
        assertEquals(101, list.getCount());
        list.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY));
        list.layout(0, 0, 800, 400);
        assertEquals(100, list.getLastVisiblePosition());
        assertTrue(list.getChildCount() < list.getCount());
        View row = list.getAdapter().getView(100, null, list);
        assertSame(row, list.getAdapter().getView(0, row, list));
        ViewGroup lines = (ViewGroup) ((ViewGroup) row).getChildAt(0);
        assertTrue(((TextView) lines.getChildAt(1)).getText().toString().contains(viewer.getString(R.string.browser_sleeping)));
        row.performClick();
        settle();
        assertEquals("p1", rpc.localView().page());
        assertTrue(engine.last().surface());
        assertEquals(1, engine.last().restored);
        assertEquals(first.url, engine.last().url);
        assertEquals(4, engine.peakLive);
    }

    @Test public void tabTitleRefreshKeepsTheOpenSheet() throws Exception {
        open();
        BrowserActivity viewer = show();
        TextView count = ReflectionHelpers.getField(viewer, "count");
        ((View) count.getParent()).performClick();
        View sheet = ReflectionHelpers.getField(viewer, "sheet");
        assertNotNull(sheet);
        ListView list = ReflectionHelpers.getField(viewer, "tabRows");
        list.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY));
        list.layout(0, 0, 800, 400);
        engine.last().url = "https://other.example.org/changed";
        engine.last().title = "New title";
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertSame(sheet, ReflectionHelpers.getField(viewer, "sheet"));
        ViewGroup lines = (ViewGroup) ((ViewGroup) list.getChildAt(0)).getChildAt(0);
        assertEquals("New title", ((TextView) lines.getChildAt(0)).getText().toString());
        assertTrue(((TextView) lines.getChildAt(1)).getText().toString().contains("other.example.org"));
        engine.last().popup("https://example.org/second");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertNull(ReflectionHelpers.getField(viewer, "sheet"));
    }

    @Test public void passwordFieldKeepsItsKeyboardTypeAcrossAddressFocusAndHide() throws Exception {
        open();
        rpc.localTake(rpc.localView(), until());
        BrowserActivity viewer = show();
        settle();
        var tab = engine.last();
        BrowserCanvasView canvas = ReflectionHelpers.getField(viewer, "canvas");
        tab.editor = new me.hyunseob.droidpod.browser.ManagedBrowserEngine.EditorFocus(
                me.hyunseob.droidpod.browser.ManagedBrowserEngine.TextInput.PASSWORD, 1);
        tab.local.keyboard(me.hyunseob.droidpod.browser.ManagedBrowserEngine.TextInput.PASSWORD, 1, true);
        EditText address = ReflectionHelpers.getField(viewer, "address");
        address.requestFocus();
        viewer.onBackPressed();
        canvas.toggleKeyboard(false);
        EditorInfo info = new EditorInfo();
        assertNotNull(canvas.onCreateInputConnection(info));
        assertEquals(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, info.inputType);
        activity.pause().stop().restart().start().resume();
        settle();
        canvas.toggleKeyboard(false);
        EditorInfo reopened = new EditorInfo();
        assertNotNull(canvas.onCreateInputConnection(reopened));
        assertEquals(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, reopened.inputType);
    }
}
