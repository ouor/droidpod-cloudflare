package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.TextView;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowAccessibilityService;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class BlackScreenTest {
    public static class Service extends PhoneAccessibilityService {
        int captured = -1;
        boolean dismissDuringCapture;
        int regionChecks;
        boolean neverReady;
        Runnable duringWait;

        // Robolectric does not publish the ViewRoot touch region to accessibility.
        @Override boolean hasCurtainRegion(Region expected) {
            regionChecks++;
            if (regionChecks == 1 && duringWait != null) duringWait.run();
            return !neverReady && regionChecks >= 2 && !expected.contains(10, 30) && expected.contains(11, 30);
        }

        @Override public void takeScreenshot(int display, Executor executor, TakeScreenshotCallback cb) {
            fail("Must never take a display screenshot under the curtain");
        }

        @Override public void takeScreenshotOfWindow(int window, Executor executor, TakeScreenshotCallback cb) {
            assertNotNull(blackScreen);
            captured = window;
            if (dismissDuringCapture) dismissBlackScreen(blackScreen);
            cb.onSuccess(null);
        }

        @Override android.graphics.Bitmap screenshotBitmap(ScreenshotResult result, Screenshot shot) {
            return android.graphics.Bitmap.createBitmap(320, 470, android.graphics.Bitmap.Config.ARGB_8888);
        }
    }

    private Service service;
    private A11y windows;

    @Before public void connect() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.private.app")
                .putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        BridgeState.update(e -> e.serviceRunning = true);
        windows = new A11y();
        windows.app("App", Node.of("com.example.app", "View", 0, 0, 320, 470));
        service = Robolectric.buildService(Service.class).create().get();
        shadowOf(service).setWindows(windows.service.getWindows());
        shadowOf(service).setRootInActiveWindow(windows.service.getRootInActiveWindow());
        service.onServiceConnected();
    }

    @After public void disconnect() {
        service.onDestroy();
        shadowOf(Looper.getMainLooper()).idle();
    }

    private BlackScreen start() {
        assertTrue(service.startBlackScreen());
        shadowOf(Looper.getMainLooper()).idle();
        return service.blackScreen;
    }

    @Test public void settingsOnlyAndNoAutomaticStart() {
        Screen screen = Screen.launch(new Transcript());
        assertFalse(screen.canTap("Start"));
        screen.tap("Settings");
        assertTrue(screen.canTap("Start"));
        assertNull(service.blackScreen);
        InputPauseGuard.setPaused(service, true);
        screen.tap("Start");
        assertNull(service.blackScreen);
        InputPauseGuard.setPaused(service, false);
        assertNull(service.blackScreen);
        screen.tap("Start");
        assertNotNull(service.blackScreen);
    }

    private void tap(BlackScreen screen, long t, int device) {
        for (int action : new int[]{ MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP }) {
            MotionEvent event = MotionEvent.obtain(t, t + action * 20, action, 100, 120, 1, 1, 0, 1, 1, device, 0);
            assertTrue(screen.onTouchEvent(event));
            event.recycle();
        }
    }

    @Test public void consumesTouchesAndOnlyLocalDoubleTapExitsWithoutPausing() {
        BlackScreen screen = start();
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) screen.getLayoutParams();
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, lp.type);
        assertEquals(0, lp.flags & (WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
        long now = SystemClock.uptimeMillis();
        tap(screen, now, -1);
        tap(screen, now + 150, -1);
        assertSame(screen, service.blackScreen);
        tap(screen, now + 600, 3);
        assertSame(screen, service.blackScreen);
        tap(screen, now + 750, 3);
        assertNull(service.blackScreen);
        assertFalse(Prefs.isPaused(service));
        assertFalse(Prefs.hardwarePauseEnabled(service));
        pressTwice();
        assertFalse(Prefs.isPaused(service));
    }

    private void pressTwice() {
        press(1000);
        press(1200);
    }

    private void press(long t) {
        service.onKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_DOWN, 0));
        service.onKeyEvent(new KeyEvent(t, t + 30, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_VOLUME_DOWN, 0));
    }

    @Test public void globalShortcutSurvivesSessionChanges() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":true,\"client_count\":0}")) {
            Prefs.setHardwarePause(service, true);
            press(1000);
            service.dismissBlackScreen(start());
            press(1200);
            assertTrue(Prefs.isPaused(service));
            TestApp.settle();
        }
    }

    @Test public void sessionOnlyShortcutCannotSpanTwoSessions() {
        BlackScreen screen = start();
        press(1000);
        service.dismissBlackScreen(screen);
        start();
        press(1200);
        assertFalse(Prefs.isPaused(service));
    }

    @Test public void hardwareShortcutPausesEvenWithGlobalShortcutOff() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().status("{\"paused\":true,\"client_count\":0}")) {
            start();
            pressTwice();
            assertNull(service.blackScreen);
            assertTrue(Prefs.isPaused(service));
            assertFalse(Prefs.hardwarePauseEnabled(service));
            TestApp.settle();
        }
    }

    @Test public void shiftsAndTracksControlEvenWithIndicatorOff() {
        Prefs.setShowOverlay(service, false);
        BlackScreen screen = start();
        TextView status = ReflectionHelpers.getField(screen, "status");
        View label = screen.getChildAt(0);
        String idle = status.getText().toString();
        float y = label.getTranslationY();
        service.overlayActionStart("Example", "click");
        shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Example is controlling", status.getText().toString());
        service.endControl();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(31));
        assertEquals(idle, status.getText().toString());
        assertNotEquals(y, label.getTranslationY(), 0.01f);
        assertSame(screen, service.blackScreen);
    }

    @Test public void refusedAppLaunchDoesNotUncoverTheCurrentApp() throws Exception {
        BlackScreen screen = start();
        JSONObject reply = new RpcDispatcher(service).dispatch("open_app",
                new JSONObject().put("app", "com.private.app"), SystemClock.uptimeMillis() + 5000, "Agent", 0);
        assertEquals("blocked_app", reply.optString("error_code"));
        shadowOf(Looper.getMainLooper()).idle();
        assertSame(screen, service.blackScreen);
    }

    @Test public void lockAndSecondaryProtectedWindowStopSession() {
        start();
        KeyguardManager keyguard = service.getSystemService(KeyguardManager.class);
        shadowOf(keyguard).setKeyguardLocked(true);
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED));
        assertNull(service.blackScreen);
        assertFalse(service.startBlackScreen());
        shadowOf(keyguard).setKeyguardLocked(false);
        start();
        windows.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Other", new Rect(0, 0, 80, 100),
                Node.of("com.private.app", "View", 0, 0, 80, 100));
        shadowOf(service).setWindows(windows.service.getWindows());
        service.onAccessibilityEvent(AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED));
        assertNull(service.blackScreen);
        assertFalse(service.startBlackScreen());
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) public void onlyDownPixelsPassThrough() {
        Region region = BlackScreen.touchRegion(320, 470, 123, 50, 319, 469);
        assertTrue(region.contains(0, 0));
        assertTrue(region.contains(122, 50));
        assertFalse(region.contains(123, 50));
        assertTrue(region.contains(124, 50));
        assertFalse(region.contains(319, 469));
    }

    @Test public void unbindingEndsTheSessionBeforeDestruction() {
        start();
        service.onUnbind(new android.content.Intent());
        assertNull(service.blackScreen);
        assertNull(PhoneAccessibilityService.instance);
        service.onServiceConnected();
        assertNull(service.blackScreen);
    }

    @Test public void closingAnOlderSessionDoesNotDismissANewOne() {
        BlackScreen old = start();
        service.onInterrupt();
        assertNull(service.blackScreen);
        BlackScreen current = start();
        service.dismissBlackScreen(old);
        assertSame(current, service.blackScreen);
        service.hideOverlay();
        assertNull(service.blackScreen);
    }

    private FutureTask<BlackScreen.Pass> prepareGesture(BlackScreen screen) {
        return runGesture(() -> screen.allow(10, 30), null);
    }

    private <T> FutureTask<T> runGesture(java.util.concurrent.Callable<T> action, Runnable duringHold) {
        FutureTask<T> task = new FutureTask<>(action);
        Thread worker = new Thread(task);
        worker.start();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (!task.isDone() && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(24));
            if (duringHold != null && !shadowOf(service).getGesturesDispatched().isEmpty()) {
                ShadowAccessibilityService.GestureDispatch hold = shadowOf(service).getGesturesDispatched().get(0);
                duringHold.run();
                duringHold = null;
                hold.callback().onCompleted(hold.description());
            }
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(3));
        }
        return task;
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void replacementWindowDuringRoutingRejectsTapBeforeDispatch() throws Exception {
        assertChangeRejectsTap(() -> {
            windows.clear().app("Dialog", Node.of("com.example.app", "Dialog", 0, 0, 320, 470));
            shadowOf(service).setWindows(windows.service.getWindows());
            shadowOf(service).setRootInActiveWindow(windows.service.getRootInActiveWindow());
        });
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void newOccluderDuringRoutingRejectsTapEvenWithSameActiveWindow() throws Exception {
        assertChangeRejectsTap(() -> {
            AccessibilityWindowInfo app = service.getWindows().get(0);
            AccessibilityWindowInfo popup = windows.window(AccessibilityWindowInfo.TYPE_SYSTEM,
                    "Popup", new Rect(0, 0, 80, 80), Node.of("com.android.systemui", "View", 0, 0, 80, 80));
            shadowOf(service).setWindows(java.util.Arrays.asList(popup, app));
        });
    }

    private void assertChangeRejectsTap(Runnable change) throws Exception {
        BlackScreen screen = start();
        service.duringWait = change;
        JSONObject reply = runGesture(() -> new RpcDispatcher(service).dispatch("click",
                new JSONObject().put("x", 10).put("y", 30).put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "Agent", 0), null).get(2, TimeUnit.SECONDS);
        assertTrue(reply.toString(), service.regionChecks >= 2);
        assertEquals(reply.toString(), "not_sent", reply.getString("outcome"));
        assertEquals("gesture_rejected", reply.getString("error_code"));
        assertTrue(shadowOf(service).getGesturesDispatched().isEmpty());
        shadowOf(Looper.getMainLooper()).idle();
        assertNull(ReflectionHelpers.getField(screen, "pass"));
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void rotationDuringHoldPreventsTheMoveStroke() throws Exception {
        BlackScreen screen = start();
        JSONObject reply = runGesture(() -> new RpcDispatcher(service).dispatch("drag",
                new JSONObject().put("x1", 10).put("y1", 30).put("x2", 100).put("y2", 250)
                        .put("hold_ms", 400).put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "Agent", 0),
                () -> screen.onSizeChanged(470, 320, 320, 470)).get(2, TimeUnit.SECONDS);
        assertEquals(reply.toString(), "unknown", reply.getString("outcome"));
        assertEquals("gesture_cancelled", reply.getString("error_code"));
        assertEquals(1, shadowOf(service).getGesturesDispatched().size());
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) public void refusesAnUnpublishedTouchRegion() {
        BlackScreen screen = start();
        service.neverReady = true;
        // Expire the region check on Android's clock even if the host runs too few frames
        // before runGesture stops pumping the paused looper and waits in real time.
        service.duringWait = () -> org.robolectric.shadows.ShadowSystemClock.advanceBy(Duration.ofMillis(501));
        FutureTask<BlackScreen.Pass> task = prepareGesture(screen);
        Exception e = assertThrows(java.util.concurrent.ExecutionException.class, () -> task.get(1, TimeUnit.SECONDS));
        assertEquals("gesture_rejected", ((BridgeException) e.getCause()).code);
        shadowOf(Looper.getMainLooper()).idle();
        assertNull(ReflectionHelpers.getField(screen, "pass"));
        assertSame(screen, service.blackScreen);
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE) public void rotationCancelsTheTemporaryTouchRegion() throws Exception {
        BlackScreen screen = start();
        try (BlackScreen.Pass pass = prepareGesture(screen).get(1, TimeUnit.SECONDS)) {
            assertTrue(service.regionChecks >= 2);
            assertFalse(pass.intercepted);
            screen.onSizeChanged(470, 320, 320, 470);
            assertTrue(pass.intercepted);
            assertNull(ReflectionHelpers.getField(screen, "pass"));
        }
    }

    @Test public void cannotCaptureBehindKeyboardOrDialog() {
        BlackScreen screen = start();
        windows.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard", new Rect(0, 250, 320, 470),
                Node.of("com.example.ime", "View", 0, 250, 320, 470));
        shadowOf(service).setWindows(windows.service.getWindows());
        BridgeException e = assertThrows(BridgeException.class, () -> service.takeScreenshotBase64(new JSONObject()));
        assertEquals("screenshot_failed", e.code);
        assertEquals(-1, service.captured);
        assertSame(screen, service.blackScreen);
    }

    @Test public void onlyCaptureCurrentFullScreenWindowAndRejectChanges() throws Exception {
        BlackScreen screen = start();
        service.takeScreenshotBase64(new JSONObject());
        assertSame(screen, service.blackScreen);
        assertEquals(1, service.captured);
        service.dismissDuringCapture = true;
        BridgeException e = assertThrows(BridgeException.class, () -> service.takeScreenshotBase64(new JSONObject()));
        assertEquals("stale_screenshot", e.code);
    }

    @Test @Config(sdk = {33, 35}) public void handoffDoesNotUncoverThePhone() throws Exception {
        BlackScreen screen = start();
        RpcDispatcher rpc = new RpcDispatcher(service);
        JSONObject viewer = new JSONObject().put("session", "viewer");
        long deadline = SystemClock.uptimeMillis() + 5000;
        for (String action : new String[]{"take_begin", "take_begin", "take_frame", "take_end"}) {
            JSONObject result = rpc.dispatch(action, viewer, deadline, "", 0);
            shadowOf(Looper.getMainLooper()).idle();
            assertSame(action, screen, service.blackScreen);
            if (!action.equals("take_frame")) {
                assertTrue(result.toString(), result.optBoolean("ok"));
            } else if (android.os.Build.VERSION.SDK_INT == 33) {
                assertEquals("screenshot_failed", result.optString("error_code"));
                assertEquals(-1, service.captured);
            } else {
                assertTrue(result.has("screenshot_id"));
                assertEquals(1, service.captured);
            }
        }
    }

    @Test @Config(sdk = 33) public void neverExposeDisplayOnAndroid13() {
        BlackScreen screen = start();
        BridgeException e = assertThrows(BridgeException.class, () -> service.takeScreenshotBase64(new JSONObject()));
        assertEquals("unsupported", e.code);
        assertSame(screen, service.blackScreen);
        assertEquals(-1, service.captured);
    }
}
