package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.app.Notification;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.service.notification.StatusBarNotification;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TakeControlTest {
    public static final class ViewerService extends PhoneAccessibilityService {
        boolean interrupt;
        int captures;
        int pixel;
        Runnable afterAction = () -> {};

        int homePresses;
        long homeReadyAt;

        @Override boolean onlyHomeVisible(String home, long deadline) {
            return SystemClock.uptimeMillis() >= homeReadyAt && super.onlyHomeVisible(home, deadline);
        }

        @Override boolean sendIdleHome() {
            homePresses++;
            afterAction.run();
            return true;
        }

        @Override public JSONObject performGlobal(JSONObject params) throws Exception {
            assertEquals("home", params.getString("action"));
            afterAction.run();
            return new JSONObject().put("outcome", BridgeException.SENT);
        }

        @Override Bitmap readScreenshot(ScreenshotResult screenshot, Screenshot shot, boolean scale) {
            if (screenshot.getHardwareBuffer() != null) screenshot.getHardwareBuffer().close();
            captures++;
            if (interrupt) TakeControl.freeze();
            Bitmap bitmap = Bitmap.createBitmap(shot.screenWidth, shot.screenHeight, Bitmap.Config.ARGB_8888);
            bitmap.setPixel(100, 200, pixel);
            return bitmap;
        }
    }

    private ViewerService service;
    private RpcDispatcher rpc;
    private Node field;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        service = Robolectric.buildService(ViewerService.class).create().get();
        PhoneAccessibilityService.instance = service;
        rpc = new RpcDispatcher(service);
        field = show("test.form");
    }

    private Node show(String pkg) {
        A11y window = new A11y();
        Node editor = Node.of(pkg, "EditText", 0, 0, 320, 100).edit().focus();
        Node root = Node.of(pkg, "View", 0, 0, 320, 470).add(editor);
        window.app("Form", root);
        ReflectionHelpers.callInstanceMethod(root.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        shadowOf(service).setWindows(window.service.getWindows());
        shadowOf(service).setRootInActiveWindow(window.service.getRootInActiveWindow());
        return editor;
    }

    private JSONObject call(String action, JSONObject p) {
        return rpc.dispatch(action, p, SystemClock.uptimeMillis() + 3000, "", 0);
    }

    private JSONObject viewer() throws Exception {
        return new JSONObject().put("session", "one");
    }

    private void begin() throws Exception {
        assertTrue(call("take_begin", viewer()).getBoolean("ok"));
    }

    private static void refusal(JSONObject result, String code) {
        assertEquals(result.toString(), code, result.optString("error_code"));
        assertFalse(result.has("base64") || result.has("screen") || result.has("package"));
    }

    private JSONObject idleViewer() throws Exception {
        return viewer().put("valid_until_ms", System.currentTimeMillis() + 30000);
    }

    private void installHome() throws Exception {
        ComponentName name = new ComponentName("test.home", "test.home.Main");
        shadowOf(service.getPackageManager()).addActivityIfNotPresent(name);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_HOME);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        shadowOf(service.getPackageManager()).addIntentFilterForActivity(name, filter);
        assertEquals("test.home", GuardAppList.homePackage(service));
    }

    @Test public void idleReturnRequiresTheSameViewerAndAConfirmedHome() throws Exception {
        installHome();
        begin();
        refusal(call("take_idle_end", new JSONObject()), "owner_control");
        refusal(call("take_idle_end", idleViewer().put("session", "old")), "owner_control");
        refusal(call("take_idle_end", idleViewer().put("_caller_id", "agent")), "owner_control");
        refusal(call("take_idle_end", idleViewer().put("valid_until_ms", 0)), "owner_control");
        assertEquals(0, service.homePresses);
        long start = SystemClock.uptimeMillis();
        refusal(rpc.dispatch("take_idle_end", idleViewer(), start + 15000, "", 0), "owner_control");
        assertEquals(1, service.homePresses);
        assertEquals(10000, SystemClock.uptimeMillis() - start);
        assertTrue(TakeControl.blocked(service));
    }

    @Test public void idleReturnKeepsPrivateNotificationsUntilCommitted() throws Exception {
        installHome();
        begin();
        service.afterAction = () -> show("test.home");
        long start = SystemClock.uptimeMillis();
        service.homeReadyAt = start + 9000;
        assertTrue(rpc.dispatch("take_idle_end", idleViewer(), start + 15000, "", 0).getBoolean("ok"));
        assertEquals(1, service.homePresses);
        assertFalse(TakeControl.blocked(service));
        long during = System.currentTimeMillis();
        Object old = TakeControl.pendingNotificationReturn(service);
        assertNotNull(old);
        try (FakeTsfunnel ts = new FakeTsfunnel()) {
            ts.status("{\"take_blocked\":true}");
            ControlClient.syncControl(service);
            assertTrue(TakeControl.hideNotification(service, during));
            begin();
            assertTrue(call("take_idle_end", idleViewer()).getBoolean("ok"));
            TakeControl.confirmNotificationReturn(service, old);
            assertTrue(TakeControl.hideNotification(service, during + 60000));
            ts.status("{\"take_blocked\":false}");
            ControlClient.syncControl(service);
            assertTrue(TakeControl.hideNotification(service, during));
            assertFalse(TakeControl.hideNotification(service, during + 60000));
        }
    }

    @Test public void idleReturnNeverEndsABrowserHold() throws Exception {
        installHome();
        begin();
        long until = SystemClock.uptimeMillis() + 15000;
        TakeControl.BrowserHold hold = TakeControl.holdForBrowser(service, until);
        try {
            refusal(call("take_idle_end", idleViewer()), "owner_control");
            assertEquals(0, service.homePresses);
            assertTrue(call("take_end", viewer()).getBoolean("ok"));
            assertTrue(TakeControl.browserHeld(service));
            assertTrue(TakeControl.hideNotification(service, System.currentTimeMillis() + 60000));
        } finally {
            TakeControl.undoBrowserHold(service, hold, until);
        }
        assertFalse(TakeControl.blocked(service));
        assertFalse(TakeControl.hideNotification(service, System.currentTimeMillis() + 60000));
    }

    private boolean homeWith(int type, String pkg, Rect bounds) {
        A11y windows = new A11y();
        windows.app("Home", Node.of("test.home", "View", 0, 0, 320, 470));
        windows.window(type, "Extra", bounds,
                Node.of(pkg, "View", bounds.left, bounds.top, bounds.right, bounds.bottom));
        shadowOf(service).setWindows(windows.service.getWindows());
        return service.onlyHomeVisible("test.home", Long.MAX_VALUE);
    }

    @Test public void idleReturnAllowsSystemBarsAndOffscreenWindowsOnly() {
        Screenshot.ScreenContext screen = service.screenContext();
        int w = screen.width, h = screen.height;
        int system = AccessibilityWindowInfo.TYPE_SYSTEM, ime = AccessibilityWindowInfo.TYPE_INPUT_METHOD;
        String ui = PhoneAccessibilityService.SYSTEM_UI;
        Rect handle = new Rect(w / 4, h - 8, w * 3 / 4, h);
        assertTrue(homeWith(system, ui, new Rect(0, 0, w, 20)));
        assertTrue(homeWith(system, ui, handle));
        assertTrue(homeWith(system, ui, new Rect(w - 8, h / 4, w, h * 3 / 4)));
        assertTrue(homeWith(ime, "test.keyboard", new Rect(0, h, w, h + 250)));
        assertFalse(homeWith(ime, "test.keyboard", new Rect(0, h - 1, w, h + 250)));
        assertFalse(homeWith(system, "test.overlay", handle));
        assertFalse(homeWith(system, ui, new Rect(0, h / 2, w, h / 2 + 20)));
        assertFalse(homeWith(system, ui, new Rect(0, h - 32, 32, h)));
        assertFalse(homeWith(AccessibilityWindowInfo.TYPE_APPLICATION, "test.app", handle));
    }

    @Test public void idleReturnCannotUnlockOrOutliveAnInterruption() throws Exception {
        installHome();
        begin();
        KeyguardManager km = service.getSystemService(KeyguardManager.class);
        shadowOf(km).setKeyguardLocked(true);
        service.afterAction = () -> fail("Home on a locked phone");
        refusal(call("take_idle_end", idleViewer()), "device_locked");
        shadowOf(km).setKeyguardLocked(false);
        service.afterAction = () -> { show("test.home"); TakeControl.freeze(); };
        refusal(call("take_idle_end", idleViewer()), "owner_control");
        assertTrue(TakeControl.blocked(service));
    }

    @Test public void isolationAndExplicitRelease() throws Exception {
        refusal(call("take_begin", viewer().put("_caller_id", "agent")), "owner_control");
        service.captureScreen(new JSONObject());
        begin();
        assertNull(ReflectionHelpers.getField(service, "current"));
        assertTrue(TakeControl.blocked(service));
        for (String action : new String[]{"screenshot", "get_tree", "click", "open_url", "files",
                "get_notifications", "reply_notification", "notification_action", "update", "release", "clipboard", "wait"}) {
            refusal(call(action, new JSONObject()), "owner_control");
        }
        assertEquals(1, call("status", new JSONObject()).length());
        assertTrue(call("status", new JSONObject()).getBoolean("take_blocked"));
        assertTrue(call("pairing_code", new JSONObject()).has("code"));
        rpc = new RpcDispatcher(service);
        TakeControl.freeze();
        refusal(call("take_frame", viewer()), "owner_control");
        refusal(call("find", new JSONObject()), "owner_control");
        assertTrue(call("take_begin", new JSONObject().put("session", "two")).getBoolean("ok"));
        refusal(call("take_frame", viewer()), "owner_control");
        refusal(call("take_end", viewer()), "owner_control");
        assertTrue(call("take_end", new JSONObject()).getBoolean("ok"));
        assertFalse(TakeControl.blocked(service));
        assertTrue(call("take_end", new JSONObject()).getBoolean("ok"));
        assertFalse(call("status", new JSONObject()).has("take_blocked"));
    }

    @Test public void binaryRoutesAreBlockedBeforeHandlingAnyPayload() throws Exception {
        begin();
        for (LocalLink.Answer answer : new LocalLink.Answer[]{
                PhoneFiles.handleBinaryUpload(service, new byte[0]),
                PhoneFiles.handleBinaryDownload(service, service, new byte[0])}) {
            assertEquals(409, answer.status);
            assertEquals("owner_control", new JSONObject(new String(answer.body,
                    java.nio.charset.StandardCharsets.UTF_8)).getString("error_code"));
        }
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertEquals(400, PhoneFiles.handleBinaryDownload(service, service, new byte[0]).status);
    }

    private static boolean held() {
        PowerManager.WakeLock lock = ShadowPowerManager.getLatestWakeLock();
        return lock != null && lock.isHeld();
    }

    private void home() throws Exception {
        JSONObject input = viewer().put("action", "home")
                .put("screenshot_id", frameID());
        assertEquals("sent", call("take_input", input).getString("outcome"));
    }

    @Test public void successfulInputAloneKeepsTheDisplayForFifteenSeconds() throws Exception {
        ShadowPowerManager.clearWakeLocks();
        BridgeState.update(e -> e.serviceRunning = true);
        Prefs.setKeepScreenOn(service, true);
        begin();
        assertTrue(call("take_frame", viewer()).has("base64"));
        assertFalse(held());
        home();
        assertTrue(held());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(10));
        assertTrue(call("take_frame", viewer()).has("base64"));
        assertTrue(held());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6));
        assertFalse(held());
        Prefs.setKeepScreenOn(service, false);
        home();
        assertFalse(held());
        Prefs.setKeepScreenOn(service, true);
        home();
        assertTrue(held());
        service.afterAction = TakeControl::freeze;
        home();
        assertFalse(held());
        begin();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        service.afterAction = () -> show("test.secret");
        home();
        service.screenHold.checkWindow("test.secret");
        assertTrue(held());
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertFalse(held());
        ShadowPowerManager.clearWakeLocks();
    }

    @Test public void pendingAgentMustDrainBeforeOwnerCanSeeAnything() throws Exception {
        assertTrue(TakeControl.enterAgent(service));
        FutureTask<JSONObject> claim = new FutureTask<>(() -> call("take_begin", viewer()));
        try {
            new Thread(claim).start();
            assertThrows(java.util.concurrent.TimeoutException.class, () -> claim.get(60, TimeUnit.MILLISECONDS));
            assertFalse(TakeControl.blocked(service));
        } finally {
            TakeControl.exitAgent();
        }
        assertTrue(claim.get(3, TimeUnit.SECONDS).getBoolean("ok"));
        assertTrue(TakeControl.blocked(service));
    }

    @Test public void lockAndPauseStillRefuseOwnerPixelsAndInput() throws Exception {
        begin();
        KeyguardManager km = (KeyguardManager) service.getSystemService(Context.KEYGUARD_SERVICE);
        shadowOf(km).setKeyguardLocked(true);
        shadowOf(km).setIsDeviceLocked(true);
        for (String op : new String[]{"take_frame", "take_input"}) refusal(call(op, viewer()), "device_locked");
        shadowOf(km).setKeyguardLocked(false);
        shadowOf(km).setIsDeviceLocked(false);
        assertEquals(0, service.captures);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        for (String op : new String[]{"take_frame", "take_input", "take_begin"}) refusal(call(op, viewer()), "paused");
        assertTrue(call("take_end", new JSONObject()).getBoolean("ok"));
    }

    @Test public void ownerFieldEditHonorsTheInputPauseEpoch() throws Exception {
        begin();
        JSONObject text = viewer().put("action", "text").put("text", "edit").put("screenshot_id", frameID());
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            fail("A queued edit reached the app after a pause");
            return false;
        });
        Runnable queued = InputPauseGuard.atArrival(service, () -> refusal(call("take_input", text), "paused"));
        InputPauseGuard.setPaused(service, true);
        InputPauseGuard.setPaused(service, false);
        queued.run();
    }

    @Test public void onlyActiveViewerCanOperateProtectedAppsAndDroidPod() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "test.secret").commit();
        long seq = 0;
        for (String pkg : new String[]{"test.secret", BridgeService.PACKAGE}) {
            field = show(pkg);
            String code = pkg.equals(BridgeService.PACKAGE) ? "protected_ui" : "blocked_app";
            assertEquals(code, assertThrows(BridgeException.class, () -> service.guardScreen(true)).code);
            begin();
            refusal(call("take_frame", viewer().put("session", "wrong")), "owner_control");
            refusal(call("take_frame", viewer().put("_caller_id", "agent")), "owner_control");
            refusal(call("screenshot", new JSONObject()), "owner_control");
            assertEquals("owner_control", assertThrows(BridgeException.class,
                    () -> service.ownerPress(1, 1, service.ownerLayout(), false)).code);
            JSONObject full = stream("");
            assertTrue(full.toString(), full.has("base64"));
            assertFalse(full.has("file_id") || full.has("package"));
            for (String action : new String[]{"tap", "long_press", "swipe"}) {
                gesture(tap(++seq).put("action", action).put("x2", 40).put("y2", 140));
            }
            shadowOf(field.info).setOnPerformActionListener((action, args) -> {
                if (action != AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
                field.text(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString());
                return true;
            });
            JSONObject text = viewer().put("action", "text").put("text", "owner edit").put("screenshot_id", frameID());
            assertEquals("sent", sendText(text).getString("outcome"));
            assertEquals("owner edit", field.info.getText().toString());
            home();
            assertTrue(call("take_end", viewer()).getBoolean("ok"));
            refusal(call("take_frame", viewer()), "owner_control");
            assertEquals(code, call("screenshot", new JSONObject()).optString("error_code"));
            assertEquals(code, call("click", new JSONObject().put("x", 1).put("y", 1)).optString("error_code"));
            assertEquals(0, service.images.size());
        }
    }

    @Test @Config(sdk = 29)
    public void legacyViewerRequiresLocalCaptureConsentAndRechecksTheSession() throws Exception {
        show(BridgeService.PACKAGE);
        begin();
        long consent = LegacyScreenCapture.beginConsent();
        try {
            refusal(call("take_frame", viewer()), "protected_ui");
            refusal(call("take_input", viewer()), "protected_ui");
        } finally {
            LegacyScreenCapture.cancelConsent(consent);
        }
        refusal(call("take_frame", viewer()), "screenshot_consent");
        Screenshot.ScreenContext screen = service.screenContext();
        try {
            LegacyScreenCapture.setBackendForTest(ctx ->
                    Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888));
            assertTrue(call("take_frame", viewer()).has("base64"));
            LegacyScreenCapture.setBackendForTest(ctx -> {
                TakeControl.freeze();
                return Bitmap.createBitmap(screen.width, screen.height, Bitmap.Config.ARGB_8888);
            });
            refusal(call("take_frame", viewer()), "owner_control");
        } finally {
            LegacyScreenCapture.setBackendForTest(null);
        }
    }

    @Test public void protectedNotificationIsVisibleOnlyToTheOwner() throws Exception {
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts",
                java.util.Collections.singleton("private notice"));
        A11y shade = new A11y();
        Node notice = Node.of("com.android.systemui", "TextView", 0, 0, 320, 100).text("Private notice");
        shade.window(android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM, "Shade",
                new android.graphics.Rect(0, 0, 320, 470), notice);
        shadowOf(service).setWindows(shade.service.getWindows());
        assertEquals("blocked_notification", assertThrows(BridgeException.class, service::guardPixels).code);
        begin();
        assertTrue(stream("").has("base64"));
        gesture(tap(1));
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertEquals("blocked_notification", assertThrows(BridgeException.class, service::guardPixels).code);
    }

    @Test public void ownerFrameIsNeverAnAgentImageAndInputConsumesGeometry() throws Exception {
        begin();
        JSONObject frame = call("take_frame", viewer());
        assertTrue(frame.toString(), frame.has("base64"));
        assertFalse(frame.has("file_id") || frame.has("package"));
        assertNull(ReflectionHelpers.callInstanceMethod(service, "lastScreenshotFor",
                ReflectionHelpers.ClassParameter.from(JSONObject.class, new JSONObject())));
        String id = frame.getString("screenshot_id");
        // One further capture during a tap must not invalidate the displayed frame.
        assertFalse(id.equals(frameID()));
        String text = "한글 입력";
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action != AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            field.text(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString());
            return true;
        });
        JSONObject p = viewer().put("screenshot_id", id).put("action", "text").put("text", text);
        JSONObject result = sendText(p);
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertEquals(1, result.length());
        assertEquals(text, field.info.getText());
        refusal(call("take_input", p), "stale_screenshot");
        p.put("screenshot_id", frameID());
        assertEquals("sent", sendText(p.put("text", "")).optString("outcome"));
        assertEquals("", field.info.getText().toString());
        p.put("screenshot_id", frameID());
        show("test.another");
        refusal(call("take_input", p), "stale_screenshot");
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        assertNull(ReflectionHelpers.getField(service, "current"));
        assertFalse(call("status", new JSONObject()).toString().contains(text));
    }

    private JSONObject sendText(JSONObject p) throws Exception {
        // The accessibility node returned to the service is a copy in Robolectric.
        // Let the bounded, asynchronous verification of its displayed text finish.
        FutureTask<JSONObject> type = new FutureTask<>(() -> call("take_input", p));
        new Thread(type).start();
        for (int i = 0; i < 100 && !type.isDone(); i++) {
            Thread.sleep(5);
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(25));
        }
        return type.get(1, TimeUnit.SECONDS);
    }

    private String frameID() throws Exception {
        JSONObject frame = call("take_frame", viewer());
        if (frame.has("retry_ms")) {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(frame.getLong("retry_ms")));
            frame = call("take_frame", viewer());
        }
        return frame.getString("screenshot_id");
    }

    private void gesture(JSONObject args) throws Exception {
        org.robolectric.shadows.ShadowAccessibilityService shadow = shadowOf(service);
        int count = shadow.getGesturesDispatched().size();
        FutureTask<JSONObject> task = new FutureTask<>(() -> call("take_input", args));
        new Thread(task).start();
        for (int i = 0; i < 200 && !task.isDone() && shadow.getGesturesDispatched().size() <= count; i++) {
            Thread.sleep(5);
        }
        if (shadow.getGesturesDispatched().size() > count) {
            org.robolectric.shadows.ShadowAccessibilityService.GestureDispatch d =
                    shadow.getGesturesDispatched().get(count);
            d.callback().onCompleted(d.description());
        }
        JSONObject result = task.get(2, TimeUnit.SECONDS);
        assertEquals(result.toString(), "sent", result.optString("outcome"));
        assertEquals(count + 1, shadow.getGesturesDispatched().size());
    }

    private JSONObject stream(String id) throws Exception {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(335));
        return call("take_frame", viewer().put("base_id", id));
    }

    @Test public void onlyAnImmediatelyPrecedingOwnerFrameCanSupplyThePatchBase() throws Exception {
        begin();
        JSONObject full = stream("");
        assertTrue(full.toString(), full.has("base64"));
        assertFalse(full.has("patch_height") || full.has("package"));
        String first = full.getString("screenshot_id");
        JSONObject same = stream(first);
        assertTrue(same.getBoolean("unchanged"));
        assertTrue(same.getBoolean("ok"));
        assertNotEquals(first, same.getString("screenshot_id"));
        assertFalse(same.has("base64") || same.has("patch_height"));
        JSONObject old = stream(first);
        assertTrue(old.has("base64"));
        show("test.another");
        JSONObject changed = stream(old.getString("screenshot_id"));
        assertTrue(changed.has("base64"));
        show(BridgeService.PACKAGE);
        String id = changed.getString("screenshot_id");
        JSONObject own = stream(id);
        assertTrue(own.has("base64"));
        assertFalse(own.has("patch_height") || own.has("unchanged"));
        show("test.another");
        assertTrue(stream(id).has("base64"));
    }

    @Test public void jpegPatchesCoverAllChangedBandsAndClampAtLastRow() throws Exception {
        Screenshot shot = Screenshot.create(320, 470, new JSONObject(), null);
        Bitmap pixels = Bitmap.createBitmap(320, 470, Bitmap.Config.ARGB_8888);
        try {
            OwnerFrameEncoder first = new OwnerFrameEncoder(null, false);
            JSONObject full = first.encode(pixels, shot, 60).result;
            assertFalse(full.has("patch_y"));
            pixels.setPixel(1, 77, android.graphics.Color.RED);
            pixels.setPixel(319, 226, android.graphics.Color.RED);
            OwnerFrameEncoder next = new OwnerFrameEncoder(first.hashes, false);
            JSONObject patch = next.encode(pixels, shot, 60).result;
            assertEquals(320, patch.getInt("image_width"));
            assertEquals(470, patch.getInt("image_height"));
            assertEquals(64, patch.getInt("patch_y"));
            assertEquals(192, patch.getInt("patch_height"));
            byte[] bytes = android.util.Base64.decode(patch.getString("base64"), android.util.Base64.NO_WRAP);
            Bitmap decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            assertEquals(320, decoded.getWidth());
            assertEquals(192, decoded.getHeight());
            decoded.recycle();
            pixels.setPixel(1, 469, android.graphics.Color.BLUE);
            JSONObject tail = new OwnerFrameEncoder(next.hashes, false).encode(pixels, shot, 60).result;
            assertEquals(448, tail.getInt("patch_y"));
            assertEquals(22, tail.getInt("patch_height"));
            assertFalse(tail.has("patch_x") || tail.has("patch_width"));
        } finally {
            pixels.recycle();
        }
    }

    @Test public void onlyAnOptedInStreamGetsNarrowPatches() throws Exception {
        begin();
        String full = stream("").getString("screenshot_id");
        service.pixel = android.graphics.Color.BLUE;
        JSONObject band = stream(full);
        assertTrue(band.has("patch_height"));
        assertFalse(band.has("patch_width") || band.has("patch_x"));
        service.pixel = android.graphics.Color.RED;
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(335));
        JSONObject tile = call("take_frame", viewer().put("base_id", band.getString("screenshot_id"))
                .put("crop", true));
        assertEquals(64, tile.getInt("patch_x"));
        assertEquals(64, tile.getInt("patch_width"));
        assertEquals(192, tile.getInt("patch_y"));
        assertEquals(64, tile.getInt("patch_height"));
        assertTrue(stream(tile.getString("screenshot_id")).getBoolean("unchanged"));
    }

    @Test public void narrowPatchesClampAtEdgesAndCanSpanTheFullHeight() throws Exception {
        Screenshot shot = Screenshot.create(317, 470, new JSONObject(), null);
        Bitmap pixels = Bitmap.createBitmap(317, 470, Bitmap.Config.ARGB_8888);
        try {
            OwnerFrameEncoder first = new OwnerFrameEncoder(null, true);
            JSONObject full = first.encode(pixels, shot, 60).result;
            assertFalse(full.has("patch_width") || full.has("patch_height"));
            pixels.setPixel(316, 469, android.graphics.Color.BLUE);
            OwnerFrameEncoder edge = new OwnerFrameEncoder(first.hashes, true);
            JSONObject tile = edge.encode(pixels, shot, 60).result;
            assertEquals(256, tile.getInt("patch_x"));
            assertEquals(448, tile.getInt("patch_y"));
            assertEquals(61, tile.getInt("patch_width"));
            assertEquals(22, tile.getInt("patch_height"));
            byte[] bytes = android.util.Base64.decode(tile.getString("base64"), android.util.Base64.NO_WRAP);
            Bitmap decoded = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            assertEquals(61, decoded.getWidth());
            assertEquals(22, decoded.getHeight());
            decoded.recycle();
            pixels.setPixel(129, 0, android.graphics.Color.RED);
            pixels.setPixel(316, 469, android.graphics.Color.GREEN);
            OwnerFrameEncoder column = new OwnerFrameEncoder(edge.hashes, true);
            JSONObject patch = column.encode(pixels, shot, 60).result;
            assertEquals(128, patch.getInt("patch_x"));
            assertEquals(189, patch.getInt("patch_width"));
            assertEquals(0, patch.getInt("patch_y"));
            assertEquals(470, patch.getInt("patch_height"));
            assertTrue(new OwnerFrameEncoder(column.hashes, true).encode(pixels, shot, 60)
                    .result.getBoolean("unchanged"));
        } finally {
            pixels.recycle();
        }
    }

    @Test public void earlyFrameDoesNotSleepOrConsumeInputGeometry() throws Exception {
        begin();
        String id = frameID();
        JSONObject early = call("take_frame", viewer());
        assertEquals(2, early.length());
        assertTrue(early.getBoolean("ok"));
        assertTrue(early.getInt("retry_ms") > 0 && early.getInt("retry_ms") <= 335);
        assertEquals(1, service.captures);
        gesture(viewer().put("action", "tap").put("x", 30).put("y", 50).put("screenshot_id", id));
        assertNotEquals(id, frameID());
        assertEquals(2, service.captures);
    }

    @Test public void onlyNewContentOrAWindowChangeSignalsTheOwnerCapture() throws Exception {
        AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_CLICKED);
        PhoneAccessibilityService.OwnerUpdate update = service.watchOwnerTap(event.getWindowId());
        event.setEventTime(update.since);
        service.onAccessibilityEvent(event);
        assertEquals(1, update.changed.getCount());
        event.setEventType(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        event.setEventTime(update.since - 1);
        service.onAccessibilityEvent(event);
        assertEquals(1, update.changed.getCount());
        event.setEventTime(update.since);
        service.onAccessibilityEvent(event);
        assertEquals(0, update.changed.getCount());

        update = service.watchOwnerTap(event.getWindowId() + 1);
        event.setEventTime(update.since);
        service.onAccessibilityEvent(event);
        assertEquals(1, update.changed.getCount());
        event.setEventType(AccessibilityEvent.TYPE_WINDOWS_CHANGED);
        service.onAccessibilityEvent(event);
        assertEquals(0, update.changed.getCount());
        service.awaitOwnerUpdate(SystemClock.uptimeMillis() + 100);
        assertNull(ReflectionHelpers.getField(service, "ownerUpdate"));
    }

    @Test public void tapWatchDoesNotDelayCooldownAndExpiresEvenForSilentApps() throws Exception {
        begin();
        JSONObject args = tap(1);
        gesture(args);
        PhoneAccessibilityService.OwnerUpdate update = ReflectionHelpers.getField(service, "ownerUpdate");
        assertNotNull(update);
        assertTrue(update.until > 0 && update.until <= SystemClock.uptimeMillis() + 40);
        String id = args.getString("screenshot_id");
        JSONObject pending = call("take_frame", viewer().put("base_id", id));
        assertTrue(pending.getInt("retry_ms") > 0);
        assertSame(update, ReflectionHelpers.getField(service, "ownerUpdate"));
        assertTrue(stream(id).has("screenshot_id"));
        assertNull(ReflectionHelpers.getField(service, "ownerUpdate"));
        gesture(tap(2));
        assertNotNull(ReflectionHelpers.getField(service, "ownerUpdate"));
        TakeControl.freeze();
        assertNull(ReflectionHelpers.getField(service, "ownerUpdate"));
    }

    @Test public void systemRateLimitIsTransientAndOtherFailuresStillBlock() throws Exception {
        begin();
        shadowOf(service).setTakeScreenshotErrorCode(ViewerService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT);
        JSONObject pending = call("take_frame", viewer());
        assertTrue(pending.getBoolean("ok"));
        assertTrue(pending.getInt("retry_ms") > 0);
        assertFalse(pending.has("base64"));
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(pending.getLong("retry_ms")));
        shadowOf(service).setTakeScreenshotErrorCode(ViewerService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR);
        refusal(call("take_frame", viewer()), "screenshot_failed");
    }

    private JSONObject tap(long seq) throws Exception {
        return viewer().put("action", "tap").put("x", 30).put("y", 50)
                .put("seq", seq).put("screenshot_id", frameID());
    }

    @Test public void burstNeedsFreshSequencesAndStableGeometry() throws Exception {
        begin();
        JSONObject args = tap(1);
        gesture(args);
        gesture(args.put("seq", 2).put("x", 55));
        refusal(call("take_input", args), "stale_input");
        args = tap(3);
        gesture(args);
        refusal(call("take_input", args.put("action", "home").put("seq", 4)), "stale_screenshot");
        args = tap(5);
        gesture(args);
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(1201));
        refusal(call("take_input", args.put("seq", 6)), "stale_screenshot");
        args = tap(7);
        gesture(args);
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED));
        refusal(call("take_input", args.put("seq", 8)), "stale_screenshot");
        assertEquals(5, shadowOf(service).getGesturesDispatched().size());
    }

    @Test public void lockInvalidatesPreexistingFramesEvenAfterUnlock() throws Exception {
        begin();
        JSONObject args = tap(1);
        gesture(args);
        KeyguardManager km = service.getSystemService(KeyguardManager.class);
        shadowOf(km).setKeyguardLocked(true);
        refusal(call("take_frame", viewer()), "device_locked");
        shadowOf(km).setKeyguardLocked(false);
        refusal(call("take_input", args.put("seq", 2)), "stale_screenshot");
        assertEquals(1, shadowOf(service).getGesturesDispatched().size());
    }

    @Test public void gesturesRequireCurrentInBoundsGeometryAndAreNeverReplayed() throws Exception {
        begin();
        JSONObject args = viewer().put("x", 30).put("y", 50).put("x2", 135).put("y2", 240);
        org.robolectric.shadows.ShadowAccessibilityService shadow = shadowOf(service);
        int count = 0;
        for (String action : new String[]{"tap", "long_press", "swipe"}) {
            args.put("action", action).put("screenshot_id", frameID());
            gesture(args);
            refusal(call("take_input", args), "stale_screenshot");
            assertEquals(++count, shadow.getGesturesDispatched().size());
        }
        args.put("screenshot_id", frameID());
        refusal(call("take_input", args.put("x", -1)), "out_of_bounds");
        assertEquals(3, shadow.getGesturesDispatched().size());
    }

    @Test public void revocationDuringCaptureDiscardsTheLateFrame() throws Exception {
        begin();
        service.interrupt = true;
        refusal(call("take_frame", viewer()), "owner_control");
        refusal(call("take_input", viewer()), "owner_control");
        assertTrue(TakeControl.blocked(service));
    }

    @Test public void privateNotificationIsNotReplayedOrSentOnReturn() throws Exception {
        NotificationBridgeService ns = Robolectric.buildService(NotificationBridgeService.class).create().get();
        long earlier = System.currentTimeMillis() - 60000;
        StatusBarNotification previous = new StatusBarNotification("test.form", "test.form", 2, null,
                10100, 1, 0, new Notification.Builder(service, "channel").setContentText("previous").build(),
                UserHandle.getUserHandleForUid(Process.myUid()), earlier);
        ns.onNotificationPosted(previous);
        begin();
        TestApp.prefs().edit().putString(Prefs.KEY_WEBHOOK_URL, "https://example.test/").commit();
        Notification notification = new Notification.Builder(service, "channel").setContentText("private").build();
        StatusBarNotification posted = new StatusBarNotification("test.form", "test.form", 1, null,
                10100, 1, 0, notification, UserHandle.getUserHandleForUid(Process.myUid()), System.currentTimeMillis());
        ns.onNotificationPosted(posted);
        assertFalse(Webhooks.dispatchNotificationWebhook(service, new JSONObject().put("package", "test.form")));
        assertTrue(call("take_end", viewer()).getBoolean("ok"));
        ns.onNotificationPosted(posted);
        assertFalse(TakeControl.hideNotification(service, earlier));
        assertFalse(TakeControl.hideNotification(service, System.currentTimeMillis() + 60000));
        JSONObject history = ns.getNotifications("", 20, false);
        assertEquals(1, history.getInt("count"));
        assertEquals("previous", history.getJSONArray("notifications").getJSONObject(0).getString("text"));
    }

    @Test public void passkeyOnlyAccountCanBeRevokedAndLocallyReleased() throws Exception {
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        try (FakeTsfunnel ts = new FakeTsfunnel()) {
            ts.status("{\"take_blocked\":true,\"passkey_count\":1,\"client_count\":0}");
            ControlClient.syncControl(TestApp.app());
            Screen s = Screen.launch(new Transcript(ts));
            String screen = ScreenDump.of(s.activity);
            assertTrue(screen.contains("Registered passkeys: 1"));
            assertTrue(screen.contains("End private session"));
            android.widget.Button revoke = ReflectionHelpers.getField(s.activity, "revokeButton");
            assertTrue(revoke.isEnabled());
            ts.answer("/control/take-end", 200, "{\"ok\":true}");
            ControlClient.endTakeControl();
            assertFalse(BridgeState.get().takeBlocked);
        }
    }
}
