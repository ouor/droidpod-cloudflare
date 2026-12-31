package me.hyunseob.droidpod;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.graphics.PathMeasure;
import android.graphics.Rect;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.SurroundingText;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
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
import org.robolectric.shadows.ShadowAccessibilityService;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class GesturesAndKeysTest {
    private static final String APP = "example.canvas";
    private A11y a;
    private RpcDispatcher rpc;

    private static final class KeyConnection implements ImeEditor.Connection {
        final List<KeyEvent> events = new ArrayList<>();
        int selectAlls;

        public SurroundingText read(int limit) { return new SurroundingText("abc", 3, 3, 0); }
        public void selectAll() { selectAlls++; }
        public void select(int start, int end) {}
        public void commit(String text) {}
        public void submit(int action) {}
        public void sendKey(KeyEvent event) { events.add(event); }
    }

    @Before public void setup() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        a = new A11y();
        PhoneAccessibilityService.instance = a.service;
        rpc = new RpcDispatcher(a.service);
    }

    /** Runs one RPC on a worker thread and completes each dispatched gesture on demand. */
    private JSONObject runWithGestures(String action, JSONObject params, int expectedDispatches,
            boolean failSecondDispatch) throws Exception {
        FutureTask<JSONObject> task = new FutureTask<>(
                () -> rpc.dispatch(action, params, SystemClock.uptimeMillis() + 5000, "test", 0));
        Thread t = new Thread(task);
        t.start();
        ShadowAccessibilityService shadow = shadowOf(a.service);
        int completed = 0;
        long end = System.currentTimeMillis() + 4000;
        while (completed < expectedDispatches && System.currentTimeMillis() < end) {
            List<ShadowAccessibilityService.GestureDispatch> list = shadow.getGesturesDispatched();
            if (list.size() > completed) {
                ShadowAccessibilityService.GestureDispatch d = list.get(completed);
                completed++;
                if (failSecondDispatch && completed == 1) {
                    shadow.setCanDispatchGestures(false);
                }
                if ("drag".equals(action) && d.description().getStroke(0).willContinue()) {
                    // Android can finish the stationary stroke as soon as DOWN lands.
                    long hold = d.description().getStroke(0).getDuration();
                    shadowOf(Looper.getMainLooper()).idleFor(hold / 2, TimeUnit.MILLISECONDS);
                    d.callback().onCompleted(d.description());
                    shadowOf(Looper.getMainLooper()).idleFor(hold - hold / 2 - 1, TimeUnit.MILLISECONDS);
                    assertEquals("Moved before hold_ms elapsed", 1, list.size());
                    shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.MILLISECONDS);
                } else {
                    d.callback().onCompleted(d.description());
                }
            } else {
                Thread.sleep(5);
            }
        }
        return task.get(5, TimeUnit.SECONDS);
    }

    private static float[] pathEnd(GestureDescription.StrokeDescription s, boolean end) {
        PathMeasure pm = new PathMeasure(s.getPath(), false);
        float[] pos = new float[2];
        if (pm.getLength() == 0f) {
            android.graphics.RectF bounds = new android.graphics.RectF();
            s.getPath().computeBounds(bounds, true);
            pos[0] = bounds.left;
            pos[1] = bounds.top;
            return pos;
        }
        pm.getPosTan(end ? pm.getLength() : 0f, pos, null);
        return pos;
    }

    private void refusedClick(JSONObject params, String code) throws Exception {
        JSONObject out = rpc.dispatch("click", params, SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(out.toString(), code, out.optString("error_code"));
        assertEquals("not_sent", out.getString("outcome"));
        assertTrue(shadowOf(a.service).getGesturesDispatched().isEmpty());
    }

    @Test @Config(sdk = 32)
    public void onlyExplicitRawTapReachesCoveredPoint() throws Exception {
        a.window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "Controls", new Rect(40, 100, 140, 160), null);
        a.app("Canvas", Node.of(APP, "View", 0, 0, 320, 470));
        JSONObject tap = new JSONObject().put("x", 90).put("y", 130).put("return_tree", false);
        refusedClick(tap, "obscured");
        refusedClick(tap.put("raw", false), "obscured");
        JSONObject out = runWithGestures("click", tap.put("raw", true), 1, false);
        assertEquals(out.toString(), "sent", out.optString("outcome"));
        GestureDescription gesture = shadowOf(a.service).getGesturesDispatched().get(0).description();
        assertEquals(1, gesture.getStrokeCount());
        assertArrayEquals(new float[] {90, 130}, pathEnd(gesture.getStroke(0), false), 0.01f);
    }

    @Test public void rawTapStillChecksArgumentsAndProtectedScreens() throws Exception {
        a.app("Canvas", Node.of(APP, "View", 0, 0, 320, 470));
        JSONObject tap = new JSONObject().put("x", 90).put("y", 130).put("raw", true);
        for (String key : new String[] {"long_click", "double_click"}) {
            refusedClick(new JSONObject(tap.toString()).put(key, true), "invalid_args");
        }
        refusedClick(new JSONObject().put("text", "Play").put("raw", true), "invalid_args");
        refusedClick(new JSONObject(tap.toString()).put("raw", "true"), "invalid_args");
        refusedClick(new JSONObject(tap.toString()).put("x", 100000), "out_of_bounds");
        shadowOf(a.service.getSystemService(android.app.KeyguardManager.class)).setKeyguardLocked(true);
        refusedClick(tap, "device_locked");
        shadowOf(a.service.getSystemService(android.app.KeyguardManager.class)).setKeyguardLocked(false);
        for (String pkg : new String[] {BridgeService.PACKAGE, "com.x8bit.bitwarden"}) {
            a.clear().window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "Controls", new Rect(40, 100, 140, 160), null);
            a.app("Protected", Node.of(pkg, "View", 0, 0, 320, 470));
            refusedClick(tap, pkg.equals(BridgeService.PACKAGE) ? "protected_ui" : "blocked_app");
        }
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        refusedClick(tap, "paused");
    }

    @Test public void doubleClickDispatchesTwoTimedStrokesAndRejectsLongClickConflict() throws Exception {
        Node btn = Node.of(APP, "Button", 40, 100, 140, 160).text("Photo").click();
        a.app("Gallery", Node.of(APP, "FrameLayout", 0, 0, 320, 470).add(btn));
        a.service.captureScreen(new JSONObject());

        JSONObject conflict = rpc.dispatch("click", new JSONObject()
                .put("x", 90).put("y", 130).put("long_click", true).put("double_click", true)
                .put("return_tree", false), SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("not_sent", conflict.getString("outcome"));
        assertEquals("invalid_args", conflict.getString("error_code"));

        JSONObject res = runWithGestures("click", new JSONObject()
                .put("text", "Photo").put("double_click", true).put("return_tree", false), 1, false);
        assertEquals(res.toString(), "sent", res.getString("outcome"));
        assertEquals("gesture_double_tap", res.getString("method"));
        assertEquals(90, res.getInt("x"));
        assertEquals(130, res.getInt("y"));

        List<ShadowAccessibilityService.GestureDispatch> list = shadowOf(a.service).getGesturesDispatched();
        assertEquals(1, list.size());
        GestureDescription gd = list.get(0).description();
        assertEquals(2, gd.getStrokeCount());
        GestureDescription.StrokeDescription s1 = gd.getStroke(0);
        GestureDescription.StrokeDescription s2 = gd.getStroke(1);
        assertEquals(0L, s1.getStartTime());
        assertEquals(60L, s1.getDuration());
        // Gap between stroke 1 up (60ms) and stroke 2 down (140ms) is 80ms: inside [40ms, 300ms].
        assertEquals(140L, s2.getStartTime());
        assertEquals(60L, s2.getDuration());
        assertEquals(90f, pathEnd(s1, false)[0], 0.5f);
        assertEquals(130f, pathEnd(s1, false)[1], 0.5f);
        assertEquals(90f, pathEnd(s2, false)[0], 0.5f);
        assertEquals(130f, pathEnd(s2, false)[1], 0.5f);
    }

    @Test public void dragImmediateAndLongPressContinuedStroke() throws Exception {
        Node item1 = Node.of(APP, "TextView", 20, 40, 280, 100).text("First");
        Node item2 = Node.of(APP, "TextView", 20, 220, 280, 280).text("Third");
        a.app("List", Node.of(APP, "RecyclerView", 0, 0, 320, 470).add(item1).add(item2));

        // 1. Immediate drag (hold_ms = 0): single stroke.
        JSONObject immediate = runWithGestures("drag", new JSONObject()
                .put("x1", 50).put("y1", 70).put("x2", 250).put("y2", 70)
                .put("hold_ms", 0).put("duration_ms", 250).put("return_tree", false), 1, false);
        assertEquals(immediate.toString(), "sent", immediate.getString("outcome"));
        assertEquals("gesture_drag", immediate.getString("method"));
        assertEquals(0, immediate.getInt("hold_ms"));
        List<ShadowAccessibilityService.GestureDispatch> list = shadowOf(a.service).getGesturesDispatched();
        assertEquals(1, list.size());
        GestureDescription.StrokeDescription moveOnly = list.get(0).description().getStroke(0);
        assertFalse(moveOnly.willContinue());
        assertEquals(250L, moveOnly.getDuration());
        assertEquals(50f, pathEnd(moveOnly, false)[0], 0.5f);
        assertEquals(250f, pathEnd(moveOnly, true)[0], 0.5f);

        // 2. Default long-press drag by selectors: two chained dispatches via continueStroke.
        shadowOf(a.service).getGesturesDispatched().clear();
        JSONObject longDrag = runWithGestures("drag", new JSONObject()
                .put("from", new JSONObject().put("text", "First"))
                .put("to", new JSONObject().put("text", "Third"))
                .put("return_tree", false), 2, false);
        assertEquals(longDrag.toString(), "sent", longDrag.getString("outcome"));
        assertEquals("gesture_long_drag", longDrag.getString("method"));
        assertEquals(150, longDrag.getInt("x1"));
        assertEquals(70, longDrag.getInt("y1"));
        assertEquals(150, longDrag.getInt("x2"));
        assertEquals(250, longDrag.getInt("y2"));
        list = shadowOf(a.service).getGesturesDispatched();
        assertEquals(2, list.size());
        GestureDescription.StrokeDescription hold = list.get(0).description().getStroke(0);
        GestureDescription.StrokeDescription move = list.get(1).description().getStroke(0);
        assertTrue(hold.willContinue());
        assertEquals(500L, hold.getDuration());
        assertFalse(move.willContinue());
        assertEquals(500L, move.getDuration());
        assertEquals(150f, pathEnd(move, false)[0], 0.5f);
        assertEquals(70f, pathEnd(move, false)[1], 0.5f);
        assertEquals(150f, pathEnd(move, true)[0], 0.5f);
        assertEquals(250f, pathEnd(move, true)[1], 0.5f);

        // 3. If the continued move stroke is refused after hold landed, outcome MUST be unknown.
        shadowOf(a.service).getGesturesDispatched().clear();
        JSONObject cancelled = runWithGestures("drag", new JSONObject()
                .put("x1", 50).put("y1", 70).put("x2", 50).put("y2", 250)
                .put("hold_ms", 400).put("return_tree", false), 1, true);
        assertEquals("unknown", cancelled.getString("outcome"));
        assertEquals("gesture_cancelled", cancelled.getString("error_code"));
    }

    @Test public void dragRejectsInvalidInputsAndProtectedScreens() throws Exception {
        a.app("Canvas", Node.of(APP, "View", 0, 0, 320, 470));
        // Same start and end point.
        JSONObject same = rpc.dispatch("drag", new JSONObject()
                .put("x1", 100).put("y1", 100).put("x2", 100).put("y2", 100)
                .put("return_tree", false), SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("not_sent", same.getString("outcome"));
        assertEquals("invalid_args", same.getString("error_code"));

        // Protected apps and DroidPod own UI are refused before gesture dispatch.
        for (String pkg : new String[] {BridgeService.PACKAGE, "com.x8bit.bitwarden"}) {
            a.clear().app("Protected", Node.of(pkg, "View", 0, 0, 320, 470));
            JSONObject blocked = rpc.dispatch("drag", new JSONObject()
                    .put("x1", 40).put("y1", 40).put("x2", 200).put("y2", 200)
                    .put("return_tree", false), SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals("not_sent", blocked.getString("outcome"));
            assertEquals(pkg.equals(BridgeService.PACKAGE) ? "protected_ui" : "blocked_app",
                    blocked.getString("error_code"));
        }
        assertTrue(shadowOf(a.service).getGesturesDispatched().isEmpty());
    }

    @Test public void pinchZoomInAndZoomOutDispatchTwoFingerStrokes() throws Exception {
        Node map = Node.of(APP, "MapView", 0, 0, 320, 470);
        a.app("Maps", map);

        // Zoom in (scale > 1): fingers move outward.
        JSONObject zoomIn = runWithGestures("pinch", new JSONObject()
                .put("scale", 2.0).put("return_tree", false), 1, false);
        assertEquals(zoomIn.toString(), "sent", zoomIn.getString("outcome"));
        assertEquals("zoom_in", zoomIn.getString("direction"));
        GestureDescription gdIn = shadowOf(a.service).getGesturesDispatched().get(0).description();
        assertEquals(2, gdIn.getStrokeCount());
        float[] f1s = pathEnd(gdIn.getStroke(0), false), f1e = pathEnd(gdIn.getStroke(0), true);
        float[] f2s = pathEnd(gdIn.getStroke(1), false), f2e = pathEnd(gdIn.getStroke(1), true);
        double startDist = Math.hypot(f2s[0] - f1s[0], f2s[1] - f1s[1]);
        double endDist = Math.hypot(f2e[0] - f1e[0], f2e[1] - f1e[1]);
        assertTrue("zoom_in should spread fingers: " + startDist + " -> " + endDist, endDist > startDist);

        // Zoom out (scale < 1): fingers move inward.
        shadowOf(a.service).getGesturesDispatched().clear();
        JSONObject zoomOut = runWithGestures("pinch", new JSONObject()
                .put("scale", 0.5).put("return_tree", false), 1, false);
        assertEquals(zoomOut.toString(), "sent", zoomOut.getString("outcome"));
        assertEquals("zoom_out", zoomOut.getString("direction"));
        GestureDescription gdOut = shadowOf(a.service).getGesturesDispatched().get(0).description();
        assertEquals(2, gdOut.getStrokeCount());
        f1s = pathEnd(gdOut.getStroke(0), false); f1e = pathEnd(gdOut.getStroke(0), true);
        f2s = pathEnd(gdOut.getStroke(1), false); f2e = pathEnd(gdOut.getStroke(1), true);
        assertTrue("zoom_out should pinch fingers together",
                Math.hypot(f2e[0] - f1e[0], f2e[1] - f1e[1]) < Math.hypot(f2s[0] - f1s[0], f2s[1] - f1s[1]));

        // scale == 1.0 is rejected, while small non-1.0 scales (1.02, 0.98) match the schema and succeed.
        JSONObject badScale = rpc.dispatch("pinch", new JSONObject()
                .put("scale", 1.0).put("return_tree", false), SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("invalid_args", badScale.getString("error_code"));
        shadowOf(a.service).getGesturesDispatched().clear();
        JSONObject smallIn = runWithGestures("pinch", new JSONObject()
                .put("scale", 1.02).put("return_tree", false), 1, false);
        assertEquals(smallIn.toString(), "sent", smallIn.getString("outcome"));
        assertEquals("zoom_in", smallIn.getString("direction"));
        shadowOf(a.service).getGesturesDispatched().clear();
        JSONObject smallOut = runWithGestures("pinch", new JSONObject()
                .put("scale", 0.98).put("return_tree", false), 1, false);
        assertEquals(smallOut.toString(), "sent", smallOut.getString("outcome"));
        assertEquals("zoom_out", smallOut.getString("direction"));
        JSONObject corner = rpc.dispatch("pinch", new JSONObject()
                .put("scale", 2.0).put("center_x", 5).put("center_y", 5).put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("no_pinch_area", corner.getString("error_code"));
    }

    @Test public void dragStopsBeforeMoveWhenPausedOrProtectedDuringHold() throws Exception {
        for (int scenario = 0; scenario < 3; scenario++) {
            boolean pauseCase = scenario != 0;
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false).commit();
            a.clear().app("Canvas", Node.of(APP, "View", 0, 0, 320, 470));
            shadowOf(a.service).getGesturesDispatched().clear();

            FutureTask<JSONObject> task = new FutureTask<>(() -> rpc.dispatch("drag", new JSONObject()
                    .put("x1", 50).put("y1", 70).put("x2", 50).put("y2", 250)
                    .put("hold_ms", 400).put("return_tree", false),
                    SystemClock.uptimeMillis() + 5000, "test", 0));
            Thread t = new Thread(task);
            t.start();
            ShadowAccessibilityService shadow = shadowOf(a.service);
            long end = System.currentTimeMillis() + 4000;
            while (shadow.getGesturesDispatched().isEmpty() && System.currentTimeMillis() < end) {
                Thread.sleep(5);
            }
            assertEquals(1, shadow.getGesturesDispatched().size());
            ShadowAccessibilityService.GestureDispatch hold = shadow.getGesturesDispatched().get(0);
            hold.callback().onCompleted(hold.description());
            if (pauseCase) {
                InputPauseGuard.setPaused(a.service, true);
                if (scenario == 2) InputPauseGuard.setPaused(a.service, false);
            } else {
                a.clear().app("Vault", Node.of("com.x8bit.bitwarden", "View", 0, 0, 320, 470));
            }
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS);

            JSONObject res = task.get(5, TimeUnit.SECONDS);
            assertEquals(res.toString(), "unknown", res.getString("outcome"));
            assertEquals(pauseCase ? "paused" : "blocked_app", res.getString("error_code"));
            // Second (move) stroke must NOT be dispatched.
            assertEquals(1, shadow.getGesturesDispatched().size());
        }
    }

    @Test public void pauseClearsCachedScreenshotsEvenWithoutInterveningRpc() throws Exception {
        Node view = Node.of("com.app.one", "View", 0, 0, 320, 470);
        a.app("AppOne", view);
        Screenshot.ScreenContext ctx1 = new Screenshot.ScreenContext(320, 470, 0, "com.app.one", 1);
        JSONObject pA = new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "clientA");
        Screenshot shotA = Screenshot.create(ctx1, pA, null);
        ReflectionHelpers.callInstanceMethod(a.service, "recordScreenshot",
                ReflectionHelpers.ClassParameter.from(JSONObject.class, pA),
                ReflectionHelpers.ClassParameter.from(Screenshot.class, shotA));

        BridgeService.setPaused(a.service, true);
        BridgeService.setPaused(a.service, false);

        JSONObject res = rpc.dispatch("click", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "clientA")
                .put("x", 100).put("y", 100)
                .put("coord_space", "screenshot").put("screenshot_id", shotA.id)
                .put("return_tree", false), SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("not_sent", res.getString("outcome"));
        assertEquals("no_screenshot", res.getString("error_code"));
    }

    @Test @Config(sdk = 33) public void screenshotRejectsContextChangeDuringAsyncCapture() throws Exception {
        // Subclass PhoneAccessibilityService to switch the active app while takeScreenshot is in flight.
        PhoneAccessibilityService svc = org.robolectric.Robolectric
                .buildService(MidCaptureSwitchService.class).create().get();
        MidCaptureSwitchService msvc = (MidCaptureSwitchService) svc;
        msvc.setupWindows("com.app.one", "com.app.two");
        PhoneAccessibilityService.instance = svc;
        RpcDispatcher localRpc = new RpcDispatcher(svc);

        JSONObject p = new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "c1");
        JSONObject res = localRpc.dispatch("screenshot", p, SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(res.toString(), "stale_screenshot", res.optString("error_code"));
        assertFalse(res.has("base64"));
        // Stale capture must not have been recorded in the caller's screenshot cache.
        assertNull(ReflectionHelpers.callInstanceMethod(svc, "lastScreenshotFor",
                ReflectionHelpers.ClassParameter.from(JSONObject.class, p)));
    }

    public static final class MidCaptureSwitchService extends PhoneAccessibilityService {
        private List<AccessibilityWindowInfo> afterWindows;
        private android.view.accessibility.AccessibilityNodeInfo afterRoot;

        void setupWindows(String beforePkg, String afterPkg) {
            A11y before = new A11y();
            before.app("Before", Node.of(beforePkg, "View", 0, 0, 320, 470));
            shadowOf(this).setWindows(before.service.getWindows());
            shadowOf(this).setRootInActiveWindow(before.service.getRootInActiveWindow());

            A11y after = new A11y();
            after.app("After", Node.of(afterPkg, "View", 0, 0, 320, 470));
            afterWindows = after.service.getWindows();
            afterRoot = after.service.getRootInActiveWindow();
        }

        @Override
        android.graphics.Bitmap screenshotBitmap(ScreenshotResult screenshot, Screenshot shot) {
            android.hardware.HardwareBuffer hb = screenshot.getHardwareBuffer();
            if (hb != null) hb.close();
            return android.graphics.Bitmap.createBitmap(320, 470, android.graphics.Bitmap.Config.ARGB_8888);
        }

        @Override
        public void takeScreenshot(int displayId, java.util.concurrent.Executor executor,
                TakeScreenshotCallback callback) {
            shadowOf(this).setWindows(afterWindows);
            shadowOf(this).setRootInActiveWindow(afterRoot);
            super.takeScreenshot(displayId, executor, callback);
        }
    }

    @Test public void perCallerScreenshotIsolationAndStaleAppCheck() throws Exception {
        Node view = Node.of("com.app.one", "View", 0, 0, 320, 470);
        a.app("AppOne", view);
        Screenshot.ScreenContext ctx1 = new Screenshot.ScreenContext(320, 470, 0, "com.app.one", 1);
        JSONObject pA = new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "clientA");
        JSONObject pB = new JSONObject().put(RpcDispatcher.PARAM_CALLER_ID, "clientB");
        Screenshot shotA = Screenshot.create(ctx1, pA, null);
        Screenshot shotB = Screenshot.create(ctx1, pB, null);
        ReflectionHelpers.callInstanceMethod(a.service, "recordScreenshot",
                ReflectionHelpers.ClassParameter.from(JSONObject.class, pA),
                ReflectionHelpers.ClassParameter.from(Screenshot.class, shotA));
        ReflectionHelpers.callInstanceMethod(a.service, "recordScreenshot",
                ReflectionHelpers.ClassParameter.from(JSONObject.class, pB),
                ReflectionHelpers.ClassParameter.from(Screenshot.class, shotB));

        // Client A's screenshot still works even after Client B captured its own.
        JSONObject clickA = runWithGestures("click", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "clientA")
                .put("x", 100).put("y", 100)
                .put("coord_space", "screenshot").put("screenshot_id", shotA.id)
                .put("return_tree", false), 1, false);
        assertEquals(clickA.toString(), "sent", clickA.getString("outcome"));

        // Switching foreground app invalidates Client A's screenshot.
        a.clear().app("AppTwo", Node.of("com.app.two", "View", 0, 0, 320, 470));
        JSONObject stale = rpc.dispatch("click", new JSONObject()
                .put(RpcDispatcher.PARAM_CALLER_ID, "clientA")
                .put("x", 100).put("y", 100)
                .put("coord_space", "screenshot").put("screenshot_id", shotA.id)
                .put("return_tree", false), SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("not_sent", stale.getString("outcome"));
        assertEquals("stale_screenshot", stale.getString("error_code"));
    }

    private void bindEditor(String pkg, int inputType, KeyConnection conn) {
        EditorInfo info = new EditorInfo();
        info.packageName = pkg;
        info.inputType = inputType;
        ReflectionHelpers.setField(a.service, "currentEditor", new ImeEditor(info, conn));
    }

    /** A canvas editor in one half of a split screen takes keys; a protected app in the other half stops them. */
    @Test @Config(sdk = {33, 35}) public void pressKeyBesideAnotherApp() throws Exception {
        String[][] halves = {{"com.example.other", null}, {"com.x8bit.bitwarden", "blocked_app"}};
        for (String[] half : halves) {
            KeyConnection conn = new KeyConnection();
            a.clear().window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                    new Rect(0, 300, 320, 470), Node.of("ime", "Keyboard", 0, 300, 320, 470));
            a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Other", new Rect(0, 0, 320, 150),
                    Node.of(half[0], "Canvas", 0, 0, 320, 150));
            Node canvas = Node.of(APP, "Canvas", 0, 150, 320, 300);
            a.app("Editor", canvas);
            ReflectionHelpers.callInstanceMethod(canvas.info, "setSealed",
                    ReflectionHelpers.ClassParameter.from(boolean.class, true));
            bindEditor(APP, InputType.TYPE_CLASS_TEXT, conn);

            JSONObject bs = rpc.dispatch("key", new JSONObject()
                    .put("key", "backspace").put("return_tree", false),
                    SystemClock.uptimeMillis() + 5000, "test", 0);
            if (half[1] == null) {
                assertEquals(bs.toString(), "sent", bs.getString("outcome"));
                assertEquals("ime_key", bs.getString("method"));
                assertEquals(2, conn.events.size());
            } else {
                assertEquals(bs.toString(), half[1], bs.getString("error_code"));
                assertEquals(0, conn.events.size());
            }
        }
    }

    public static class PauseDuringLookup extends PhoneAccessibilityService {
        @Override public AccessibilityNodeInfo findFocus(int focus) {
            InputPauseGuard.setPaused(this, true);
            InputPauseGuard.setPaused(this, false);
            return null;
        }
    }

    @Test @Config(sdk = 35) public void pauseDuringLookupStopsFirstDpadAndLock() throws Exception {
        PauseDuringLookup service = Robolectric.buildService(PauseDuringLookup.class).create().get();
        InputPauseGuard.begin(service);
        try {
            BridgeException key = assertThrows(BridgeException.class, () ->
                    service.pressKey(new JSONObject().put("key", "dpad_down"), SystemClock.uptimeMillis() + 5000));
            assertEquals("paused", key.code);
            assertEquals("not_sent", key.outcome);
            BridgeException lock = assertThrows(BridgeException.class, () ->
                    service.performGlobal(new JSONObject().put("action", "lock")));
            assertEquals("paused", lock.code);
            assertTrue(shadowOf(service).getGlobalActionsPerformed().isEmpty());
        } finally {
            InputPauseGuard.end();
        }
    }

    @Test @Config(sdk = {33, 35}) public void pressKeySendsEditorKeysAndGlobalDpad() throws Exception {
        KeyConnection conn = new KeyConnection();
        a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                new Rect(0, 300, 320, 470), Node.of("ime", "Keyboard", 0, 300, 320, 470));
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("hello");
        a.app("Editor", field);
        ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        bindEditor(APP, InputType.TYPE_CLASS_TEXT, conn);

        // Repeat backspace 3 times -> 6 KeyEvents (DOWN+UP x3).
        JSONObject bs = rpc.dispatch("key", new JSONObject()
                .put("key", "backspace").put("repeat", 3).put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(bs.toString(), "sent", bs.getString("outcome"));
        assertEquals("ime_key", bs.getString("method"));
        assertEquals(3, bs.getInt("sent_count"));
        assertEquals(6, conn.events.size());
        assertEquals(KeyEvent.KEYCODE_DEL, conn.events.get(0).getKeyCode());
        assertEquals(KeyEvent.ACTION_DOWN, conn.events.get(0).getAction());
        assertEquals(KeyEvent.ACTION_UP, conn.events.get(1).getAction());

        // select_all calls context menu action, rejects repeat > 1.
        JSONObject badRepeat = rpc.dispatch("key", new JSONObject()
                .put("key", "select_all").put("repeat", 2).put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("invalid_args", badRepeat.getString("error_code"));
        JSONObject selAll = rpc.dispatch("key", new JSONObject()
                .put("key", "select_all").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("sent", selAll.getString("outcome"));
        assertEquals("ime_context_action", selAll.getString("method"));
        assertEquals(1, conn.selectAlls);

        // Without an editor, dpad_down uses GLOBAL_ACTION_DPAD_DOWN, while backspace fails with no_focused_field.
        ReflectionHelpers.setField(a.service, "currentEditor", null);
        Node menu = Node.of(APP, "View", 0, 0, 320, 470);
        a.clear().app("Menu", menu);
        ReflectionHelpers.callInstanceMethod(menu.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        JSONObject noField = rpc.dispatch("key", new JSONObject()
                .put("key", "backspace").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("not_sent", noField.getString("outcome"));
        assertEquals("no_focused_field", noField.getString("error_code"));

        JSONObject dpad = rpc.dispatch("key", new JSONObject()
                .put("key", "dpad_down").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(dpad.toString(), "sent", dpad.getString("outcome"));
        assertEquals("global_dpad", dpad.getString("method"));
        assertTrue(shadowOf(a.service).getGlobalActionsPerformed()
                .contains(AccessibilityService.GLOBAL_ACTION_DPAD_DOWN));
    }

    @Test @Config(sdk = 33) public void pressKeyBlocksPasswordAndProtectedApps() throws Exception {
        KeyConnection conn = new KeyConnection();
        Node pw = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password();
        a.app("Login", pw);
        ReflectionHelpers.callInstanceMethod(pw.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        bindEditor(APP, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, conn);

        JSONObject pwRes = rpc.dispatch("key", new JSONObject()
                .put("key", "backspace").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("not_sent", pwRes.getString("outcome"));
        assertEquals("ime_password", pwRes.getString("error_code"));
        assertTrue(conn.events.isEmpty());

        // Custom password editor (no editable node in tree) must ALSO refuse D-pad keys.
        Node canvas = Node.of(APP, "Canvas", 0, 0, 320, 470);
        a.clear().app("CustomLogin", canvas);
        ReflectionHelpers.callInstanceMethod(canvas.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        bindEditor(APP, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, conn);
        for (String k : new String[] {"dpad_center", "dpad_down", "enter"}) {
            JSONObject dpadPw = rpc.dispatch("key", new JSONObject()
                    .put("key", k).put("return_tree", false),
                    SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals(k, "not_sent", dpadPw.getString("outcome"));
            assertEquals(k, "ime_password", dpadPw.getString("error_code"));
        }
        assertTrue(conn.events.isEmpty());
        assertTrue(shadowOf(a.service).getGlobalActionsPerformed().isEmpty());

        // D-pad keys are also refused on DroidPod's own UI and Sensitive Apps.
        ReflectionHelpers.setField(a.service, "currentEditor", null);
        for (String pkg : new String[] {BridgeService.PACKAGE, "com.x8bit.bitwarden"}) {
            a.clear().app("Protected", Node.of(pkg, "View", 0, 0, 320, 470));
            JSONObject blocked = rpc.dispatch("key", new JSONObject()
                    .put("key", "dpad_center").put("return_tree", false),
                    SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals("not_sent", blocked.getString("outcome"));
            assertEquals(pkg.equals(BridgeService.PACKAGE) ? "protected_ui" : "blocked_app",
                    blocked.getString("error_code"));
        }
        assertTrue(shadowOf(a.service).getGlobalActionsPerformed().isEmpty());
    }

    @Test @Config(sdk = 33) public void pressKeySeesAPasswordFieldInsideAComposeHolder() throws Exception {
        for (boolean password : new boolean[] {false, true}) {
            KeyConnection conn = new KeyConnection();
            Node field = Node.of(APP, "Canvas", 0, 0, 320, 100);
            if (password) field.password();
            Node root = Node.of(APP, "Canvas", 0, 0, 320, 470).add(
                    Node.of(APP, "androidx.compose.ui.viewinterop.ViewFactoryHolder", 0, 0, 320, 470).invisible()
                            .add(field));
            a.clear();
            a.window(AccessibilityWindowInfo.TYPE_INPUT_METHOD, "Keyboard",
                    new Rect(0, 300, 320, 470), Node.of("ime", "Keyboard", 0, 300, 320, 470));
            a.app("Login", root);
            ReflectionHelpers.callInstanceMethod(root.info, "setSealed",
                    ReflectionHelpers.ClassParameter.from(boolean.class, true));
            bindEditor(APP, InputType.TYPE_CLASS_TEXT, conn);
            JSONObject res = rpc.dispatch("key", new JSONObject()
                    .put("key", "backspace").put("return_tree", false),
                    SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals(res.toString(), password ? "not_sent" : "sent", res.getString("outcome"));
            assertEquals(password, conn.events.isEmpty());
        }
    }

    /**
     * A focused field sealed the way one from another app arrives, holding text and a cursor or
     * selection. Every ACTION_SET_TEXT the service performs is recorded as "text@start:end".
     */
    private Node sealedField(String text, int selectionStart, int selectionEnd, List<String> writes) {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text(text);
        if (selectionStart >= 0) field.info.setTextSelection(selectionStart, selectionEnd);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action != AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            writes.add(args.getCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE)
                    + "@" + args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT)
                    + ":" + args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT));
            return true;
        });
        ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        return field;
    }

    @Test @Config(sdk = {32, 33}) public void onlyPasteCanUseAPasswordFieldWithGuardOff() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password();
        List<Integer> calls = new ArrayList<>();
        shadowOf(field.info).setOnPerformActionListener((action, args) -> calls.add(action));
        setSealed(field.info, true);
        a.clear().app("Editor", field);
        var clip = android.content.ClipData.newPlainText("", "private-value");
        var extras = new android.os.PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        a.service.getSystemService(android.content.ClipboardManager.class).setPrimaryClip(clip);
        JSONObject p = new JSONObject().put("key", "paste").put("settle", "none");
        long deadline = SystemClock.uptimeMillis() + 5000;
        assertEquals("ime_password", rpc.dispatch("key", p, deadline, "test", 0).optString("error_code"));
        Prefs.setSensitiveGuard(a.service, false);
        JSONObject sent = rpc.dispatch("key", p, deadline, "test", 0);
        assertEquals("sent", sent.optString("outcome"));
        assertFalse(sent.has("screen") || sent.toString().contains("private-value"));
        for (String key : List.of("backspace", "enter")) {
            assertEquals("ime_password", rpc.dispatch("key", p.put("key", key), deadline, "test", 0)
                    .optString("error_code"));
        }
        assertEquals(List.of(AccessibilityNodeInfo.ACTION_PASTE), calls);
    }

    @Test public void pasteRespectsTheClipFlagAndNeverReturnsClipboardContents() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus();
        List<Integer> calls = new ArrayList<>();
        shadowOf(field.info).setOnPerformActionListener((action, args) -> calls.add(action));
        setSealed(field.info, true);
        a.clear().app("Editor", field);
        var clipboard = a.service.getSystemService(android.content.ClipboardManager.class);
        var clip = android.content.ClipData.newPlainText("clip", "private-value");
        clipboard.setPrimaryClip(clip);
        JSONObject p = new JSONObject().put("key", "paste").put("return_tree", true).put("settle", "none");
        long deadline = SystemClock.uptimeMillis() + 5000;
        JSONObject ok = rpc.dispatch("key", p, deadline, "test", 0);
        assertEquals(ok.toString(), "paste", ok.optString("method"));
        assertFalse(ok.has("screen") || ok.toString().contains("private-value"));
        var extras = new android.os.PersistableBundle();
        extras.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true);
        clip.getDescription().setExtras(extras);
        clipboard.setPrimaryClip(clip);
        assertEquals("clipboard_protected", rpc.dispatch("key", p, deadline, "test", 0).optString("error_code"));
        assertEquals(List.of(AccessibilityNodeInfo.ACTION_PASTE), calls);
        Prefs.setSensitiveGuard(a.service, false);
        assertEquals(1, rpc.dispatch("key", p, deadline, "test", 0).getInt("sent_count"));
        assertEquals(List.of(AccessibilityNodeInfo.ACTION_PASTE, AccessibilityNodeInfo.ACTION_PASTE), calls);
        assertEquals("invalid_args", rpc.dispatch("key", p.put("repeat", 2), deadline, "test", 0).optString("error_code"));
        assertThrows(BridgeException.class, () -> ClipboardActivity.readFocused(a.service));
    }

    @Test public void refusedPasteDoesNotAttachTheScreenAndOwnUiRemainsBlocked() throws Exception {
        Prefs.setSensitiveGuard(a.service, false);
        var clipboard = a.service.getSystemService(android.content.ClipboardManager.class);
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("", "private-value"));
        JSONObject p = new JSONObject().put("key", "paste").put("return_tree", true).put("settle", "none");
        for (String pkg : List.of(APP, BridgeService.PACKAGE)) {
            Node field = Node.of(pkg, "EditText", 0, 0, 320, 100).edit().focus().text("private-value");
            shadowOf(field.info).setOnPerformActionListener((action, args) -> false);
            setSealed(field.info, true);
            a.clear().app("Editor", field);
            JSONObject answer = rpc.dispatch("key", p, SystemClock.uptimeMillis() + 5000, "test", 0);
            assertFalse(answer.has("screen") || answer.toString().contains("private-value"));
            assertEquals(pkg.equals(APP) ? "ime_action_failed" : "protected_ui", answer.optString("error_code"));
        }
    }

    private JSONObject backspaceIn(Node field, int repeat) throws Exception {
        a.clear().app("Editor", field);
        return rpc.dispatch("key", new JSONObject()
                .put("key", "backspace").put("repeat", repeat).put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
    }

    private static void setSealed(AccessibilityNodeInfo info, boolean sealed) {
        ReflectionHelpers.callInstanceMethod(info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, sealed));
    }

    /**
     * A field that behaves like a stock EditText: ACTION_SET_TEXT replaces the text but puts
     * the cursor at the end, ignoring the selection in the bundle, and ACTION_SET_SELECTION is
     * the only way to move it. Every action is recorded as "set_text:<text>" or "select:s:e".
     */
    private Node standardEditText(String text, int selectionStart, int selectionEnd,
            List<String> actions, boolean acceptSelection) {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text(text);
        field.info.setTextSelection(selectionStart, selectionEnd);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                String next = String.valueOf(args.getCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE));
                actions.add("set_text:" + next);
                setSealed(field.info, false);
                field.info.setText(next);
                field.info.setTextSelection(next.length(), next.length());
                setSealed(field.info, true);
                return true;
            }
            if (action == AccessibilityNodeInfo.ACTION_SET_SELECTION) {
                int start = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, -1);
                int end = args.getInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, -1);
                actions.add("select:" + start + ":" + end);
                if (!acceptSelection) return false;
                setSealed(field.info, false);
                field.info.setTextSelection(start, end);
                setSealed(field.info, true);
                return true;
            }
            return false;
        });
        setSealed(field.info, true);
        return field;
    }

    @Test @Config(sdk = 32) public void pressKeyBackspaceRewritesTheFocusedTextBelowAndroid13() throws Exception {
        List<String> writes = new ArrayList<>();

        // Two presses remove the two code points before the cursor, not the end of the text.
        JSONObject twice = backspaceIn(sealedField("hello", 2, 2, writes), 2);
        assertEquals(twice.toString(), "sent", twice.getString("outcome"));
        assertEquals("set_text", twice.getString("method"));
        assertEquals(2, twice.getInt("sent_count"));
        assertEquals("llo@0:0", writes.get(0));

        // A selection goes first, and the cursor stays where the deletion ended.
        JSONObject selected = backspaceIn(sealedField("hello world", 6, 11, writes), 1);
        assertEquals(selected.toString(), "sent", selected.getString("outcome"));
        assertEquals("hello @6:6", writes.get(1));
        assertEquals(5, selected.getInt("sent_count"));

        // Further presses continue before the selection.
        backspaceIn(sealedField("hello world", 6, 11, writes), 2);
        assertEquals("hello@5:5", writes.get(2));

        // One press takes one code point, so an emoji goes whole.
        JSONObject emoji = backspaceIn(sealedField("a\uD83D\uDC4B", 3, 3, writes), 1);
        assertEquals("a@1:1", writes.get(3));
        assertEquals(1, emoji.getInt("sent_count"));

        // Nothing before the cursor: the field is left alone rather than rewritten.
        JSONObject atStart = backspaceIn(sealedField("abc", 0, 0, writes), 1);
        assertEquals(atStart.toString(), "sent", atStart.getString("outcome"));
        assertEquals(0, atStart.getInt("sent_count"));
        assertEquals(4, writes.size());
    }

    @Test @Config(sdk = 32) public void pressKeyBackspaceRefusesPasswordsAndIgnoresHintTextBelowAndroid13() throws Exception {
        List<String> writes = new ArrayList<>();
        Node password = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().password().text("hunter2");
        shadowOf(password.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) writes.add("password");
            return false;
        });
        ReflectionHelpers.callInstanceMethod(password.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        JSONObject refused = backspaceIn(password, 1);
        assertEquals(refused.toString(), "not_sent", refused.getString("outcome"));
        assertEquals("ime_password", refused.getString("error_code"));
        assertTrue(writes.isEmpty());

        // A field showing its hint holds no text: backspace must not delete the placeholder.
        Node hinted = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus()
                .text("Search").hint("Search").showingHint();
        hinted.info.setTextSelection(6, 6);
        shadowOf(hinted.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) writes.add("hint");
            return false;
        });
        ReflectionHelpers.callInstanceMethod(hinted.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        JSONObject hintOnly = backspaceIn(hinted, 1);
        assertEquals(hintOnly.toString(), "sent", hintOnly.getString("outcome"));
        assertEquals(0, hintOnly.getInt("sent_count"));
        assertTrue(writes.isEmpty());
    }

    @Test @Config(sdk = 32) public void pressKeyBackspaceRejectsAnUnknownSelectionOnNonEmptyText() throws Exception {
        List<String> writes = new ArrayList<>();
        // No usable selection (-1/-1, or past the end): writing would guess where the cursor is.
        int[][] badSelections = {{-1, -1}, {2, 9}, {-1, 2}};
        for (int[] selection : badSelections) {
            Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("abcd");
            field.info.setTextSelection(selection[0], selection[1]);
            shadowOf(field.info).setOnPerformActionListener((action, args) -> {
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) writes.add("set_text");
                return true;
            });
            setSealed(field.info, true);
            JSONObject res = backspaceIn(field, 1);
            assertEquals(Arrays.toString(selection) + " " + res, "not_sent", res.getString("outcome"));
            assertEquals("unknown_selection", res.getString("error_code"));
            assertTrue(writes.isEmpty());
            assertEquals("abcd", field.info.getText().toString());
        }

        // An empty field has nothing to delete, whichever way a missing cursor is read.
        Node empty = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("");
        empty.info.setTextSelection(-1, -1);
        shadowOf(empty.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) writes.add("empty");
            return true;
        });
        setSealed(empty.info, true);
        JSONObject none = backspaceIn(empty, 1);
        assertEquals(none.toString(), "sent", none.getString("outcome"));
        assertEquals(0, none.getInt("sent_count"));
        assertTrue(writes.isEmpty());
    }

    @Test @Config(sdk = 32) public void pressKeyBackspaceOnAStandardEditTextDeletesTwiceAtTheCursor() throws Exception {
        List<String> actions = new ArrayList<>();
        Node field = standardEditText("abcd", 2, 2, actions, true);

        // ab|cd -> a|cd: the stock EditText leaves the cursor at the end, so it is moved back.
        JSONObject first = backspaceIn(field, 1);
        assertEquals(first.toString(), "sent", first.getString("outcome"));
        assertEquals(1, first.getInt("sent_count"));
        assertTrue(first.getBoolean("caret_restored"));
        assertEquals("acd", field.info.getText().toString());
        assertEquals(1, field.info.getTextSelectionStart());
        assertEquals(1, field.info.getTextSelectionEnd());

        // a|cd -> |cd: a second call deletes the character before the restored cursor.
        JSONObject second = backspaceIn(field, 1);
        assertEquals(second.toString(), "sent", second.getString("outcome"));
        assertEquals(1, second.getInt("sent_count"));
        assertTrue(second.getBoolean("caret_restored"));
        assertEquals("cd", field.info.getText().toString());
        assertEquals(0, field.info.getTextSelectionStart());
        assertEquals(0, field.info.getTextSelectionEnd());
        assertEquals(Arrays.asList("set_text:acd", "select:1:1", "set_text:cd", "select:0:0"), actions);
    }

    @Test @Config(sdk = 32) public void pressKeyBackspaceSaysWhenTheCaretCouldNotBeRestored() throws Exception {
        List<String> actions = new ArrayList<>();
        Node field = standardEditText("abcd", 2, 2, actions, false);
        JSONObject res = backspaceIn(field, 1);
        // The text changed, so the call is sent; only the cursor is unverified.
        assertEquals(res.toString(), "sent", res.getString("outcome"));
        assertEquals(1, res.getInt("sent_count"));
        assertFalse(res.getBoolean("caret_restored"));
        assertTrue(res.getString("hint").contains("Inspect the field"));
        assertEquals("acd", field.info.getText().toString());
        assertEquals(3, field.info.getTextSelectionStart());
        assertEquals(Arrays.asList("set_text:acd", "select:1:1"), actions);
    }

    @Test @Config(sdk = 32) public void pressKeyRevalidatesTheFieldBeforeDispatch() throws Exception {
        // Focus left the field while the screen was snapshotted: nothing may be written.
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("abcd");
        field.info.setTextSelection(2, 2);
        List<String> actions = new ArrayList<>();
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) actions.add("set_text");
            return true;
        });
        setSealed(field.info, true);
        PreDispatchChangeService unfocus = Robolectric.buildService(PreDispatchChangeService.class).create().get();
        unfocus.changeOnFirstSnapshot(field.info, true, null, -1, -1);
        JSONObject lost = keyWithService(unfocus, field, new JSONObject()
                .put("key", "backspace").put("return_tree", false));
        assertTrue(unfocus.fired());
        assertEquals(lost.toString(), "not_sent", lost.getString("outcome"));
        assertEquals("field_changed", lost.getString("error_code"));
        assertTrue(actions.isEmpty());
        assertEquals("abcd", field.info.getText().toString());

        // The text or the selection changed while the snapshot was being taken: keep the newer edit.
        Object[][] changes = {{"abXcd", 2, 2}, {"abcd", 3, 3}};
        for (Object[] change : changes) {
            Node edited = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("abcd");
            edited.info.setTextSelection(2, 2);
            List<String> writes = new ArrayList<>();
            shadowOf(edited.info).setOnPerformActionListener((action, args) -> {
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) writes.add("set_text");
                return true;
            });
            setSealed(edited.info, true);
            PreDispatchChangeService changed = Robolectric.buildService(PreDispatchChangeService.class).create().get();
            changed.changeOnFirstSnapshot(edited.info, false, (String) change[0], (int) change[1], (int) change[2]);
            JSONObject res = keyWithService(changed, edited, new JSONObject()
                    .put("key", "backspace").put("return_tree", false));
            assertEquals(res.toString(), "not_sent", res.getString("outcome"));
            assertEquals("field_changed", res.getString("error_code"));
            assertTrue(writes.isEmpty());
            assertEquals(change[0], edited.info.getText().toString());
        }

        // enter is revalidated the same way: no submit after the field lost focus.
        Node submitField = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("order-42");
        submitField.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER);
        int[] enters = {0};
        shadowOf(submitField.info).setOnPerformActionListener((action, args) -> {
            if (action == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId()) {
                enters[0]++;
                return true;
            }
            return false;
        });
        setSealed(submitField.info, true);
        PreDispatchChangeService enterUnfocus = Robolectric.buildService(PreDispatchChangeService.class).create().get();
        enterUnfocus.changeOnFirstSnapshot(submitField.info, true, null, -1, -1);
        JSONObject noSubmit = keyWithService(enterUnfocus, submitField, new JSONObject()
                .put("key", "enter").put("return_tree", false));
        assertEquals(noSubmit.toString(), "not_sent", noSubmit.getString("outcome"));
        assertEquals("field_changed", noSubmit.getString("error_code"));
        assertEquals(0, enters[0]);
    }

    @Test @Config(sdk = 32) public void pressKeyBackspaceRefusesPastTheDeadline() throws Exception {
        List<String> writes = new ArrayList<>();
        Node field = sealedField("abcd", 2, 2, writes);
        a.clear().app("Editor", field);
        JSONObject res = rpc.dispatch("key", new JSONObject()
                .put("key", "backspace").put("return_tree", false),
                SystemClock.uptimeMillis() - 1, "test", 0);
        assertEquals(res.toString(), "not_sent", res.getString("outcome"));
        assertEquals("deadline_exceeded", res.getString("error_code"));
        assertTrue(writes.isEmpty());
    }

    @Test @Config(sdk = 32) public void pressKeyEnterUsesTheFieldsOwnImeActionBelowAndroid13() throws Exception {
        int[] enters = {0};
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("order-42");
        field.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER);
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action != AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId()) return false;
            enters[0]++;
            return true;
        });
        ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        a.clear().app("Browser", field);

        JSONObject ok = rpc.dispatch("key", new JSONObject()
                .put("key", "enter").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(ok.toString(), "sent", ok.getString("outcome"));
        assertEquals("ime_enter", ok.getString("method"));
        assertEquals(1, ok.getInt("sent_count"));
        assertEquals(1, enters[0]);

        // One press, one submit: a repeated enter is refused before anything is sent again.
        JSONObject repeated = rpc.dispatch("key", new JSONObject()
                .put("key", "enter").put("repeat", 2).put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(repeated.toString(), "invalid_args", repeated.getString("error_code"));
        assertEquals(1, enters[0]);

        // A field without the action has nothing an enter could do.
        Node plain = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("order-42");
        ReflectionHelpers.callInstanceMethod(plain.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        a.clear().app("Browser", plain);
        JSONObject none = rpc.dispatch("key", new JSONObject()
                .put("key", "enter").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(none.toString(), "not_sent", none.getString("outcome"));
        assertEquals("no_ime_action", none.getString("error_code"));
    }

    @Test @Config(sdk = 30) public void pressKeyEnterUsesTheImeActionOnApi30() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("order-42");
        field.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER);
        shadowOf(field.info).setOnPerformActionListener((action, args) ->
                action == AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        a.app("Browser", field);
        JSONObject res = rpc.dispatch("key", new JSONObject()
                .put("key", "enter").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(res.toString(), "sent", res.getString("outcome"));
        assertEquals("ime_enter", res.getString("method"));
    }

    @Test @Config(sdk = 29) public void pressKeyEnterNeedsAndroidElevenBelowAndroid13() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("order-42");
        ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        a.app("Browser", field);
        JSONObject res = rpc.dispatch("key", new JSONObject()
                .put("key", "enter").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(res.toString(), "not_sent", res.getString("outcome"));
        assertEquals("unsupported", res.getString("error_code"));
    }

    @Test @Config(sdk = 32) public void pressKeyOtherKeysStillNeedAndroid13() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("order-42");
        ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        a.app("Browser", field);
        for (String k : new String[] {"tab", "delete", "select_all", "dpad_center"}) {
            JSONObject res = rpc.dispatch("key", new JSONObject()
                    .put("key", k).put("return_tree", false),
                    SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals(k + " " + res, "not_sent", res.getString("outcome"));
            assertEquals(k, "unsupported", res.getString("error_code"));
        }
    }

    @Test @Config(sdk = 32) public void typeReachesTheOneFocusedFieldOnScreen() throws Exception {
        Node field = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("old");
        shadowOf(field.info).setOnPerformActionListener((action, args) -> {
            if (action != AccessibilityNodeInfo.ACTION_SET_TEXT) return false;
            // The app applies the text to its own view; stand in for it on the sealed node.
            ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                    ReflectionHelpers.ClassParameter.from(boolean.class, false));
            field.text(args.getCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE).toString());
            ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                    ReflectionHelpers.ClassParameter.from(boolean.class, true));
            return true;
        });
        ReflectionHelpers.callInstanceMethod(field.info, "setSealed",
                ReflectionHelpers.ClassParameter.from(boolean.class, true));
        a.app("Editor", field);
        JSONObject typed = rpc.dispatch("type", new JSONObject()
                .put("text", "new").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals(typed.toString(), "sent", typed.getString("outcome"));
        assertEquals("set_text", typed.getString("method"));
        assertEquals("new", typed.getString("value"));
    }

    @Test @Config(sdk = 32) public void theOneFocusedFieldOnScreenStandsInForMissingInputFocus() throws Exception {
        Node one = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("abc");
        a.clear().app("Editor", one);
        assertEquals(one.info, ReflectionHelpers.callInstanceMethod(a.service, "singleFocusedField",
                ReflectionHelpers.ClassParameter.from(boolean.class, false)));

        // Two focused fields: which one a key would reach is unknown, so neither is picked.
        Node first = Node.of(APP, "EditText", 0, 0, 320, 100).edit().focus().text("one");
        Node second = Node.of(APP, "EditText", 0, 120, 320, 220).edit().focus().text("two");
        a.clear().app("Form", Node.of(APP, "FrameLayout", 0, 0, 320, 470).add(first, second));
        assertNull(ReflectionHelpers.callInstanceMethod(a.service, "singleFocusedField",
                ReflectionHelpers.ClassParameter.from(boolean.class, false)));

        // An unfocused field is not a fallback for anything.
        Node unfocused = Node.of(APP, "EditText", 0, 0, 320, 100).edit().text("idle");
        a.clear().app("Editor", unfocused);
        assertNull(ReflectionHelpers.callInstanceMethod(a.service, "singleFocusedField",
                ReflectionHelpers.ClassParameter.from(boolean.class, false)));
    }

    @Test @Config(sdk = 33) public void globalActionsQuickSettingsAndDismissNotifications() throws Exception {
        a.app("Home", Node.of(APP, "View", 0, 0, 320, 470));
        JSONObject qs = rpc.dispatch("global_action", new JSONObject()
                .put("action", "quick_settings").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("sent", qs.getString("outcome"));
        JSONObject dismiss = rpc.dispatch("global_action", new JSONObject()
                .put("action", "dismiss_notifications").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("sent", dismiss.getString("outcome"));
        List<Integer> performed = shadowOf(a.service).getGlobalActionsPerformed();
        assertTrue(performed.contains(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS));
        assertTrue(performed.contains(AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE));
    }

    @Test @Config(sdk = 30) public void dismissNotificationsUnsupportedOnApi30() throws Exception {
        a.app("Home", Node.of(APP, "View", 0, 0, 320, 470));
        JSONObject dismiss = rpc.dispatch("global_action", new JSONObject()
                .put("action", "dismiss_notifications").put("return_tree", false),
                SystemClock.uptimeMillis() + 5000, "test", 0);
        assertEquals("not_sent", dismiss.getString("outcome"));
        assertEquals("unsupported", dismiss.getString("error_code"));
    }

    /** Runs phone_key on a service whose first snapshot() changes the field, as an app could before dispatch. */
    private JSONObject keyWithService(PhoneAccessibilityService svc, Node field, JSONObject params)
            throws Exception {
        A11y scratch = new A11y();
        scratch.app("Editor", field);
        shadowOf(svc).setWindows(scratch.service.getWindows());
        shadowOf(svc).setRootInActiveWindow(scratch.service.getRootInActiveWindow());
        PhoneAccessibilityService.instance = svc;
        return new RpcDispatcher(svc).dispatch("key", params,
                SystemClock.uptimeMillis() + 5000, "test", 0);
    }

    public static final class PreDispatchChangeService extends PhoneAccessibilityService {
        private AccessibilityNodeInfo target;
        private boolean unfocus;
        private String newText;
        private int newSelectionStart = -1;
        private int newSelectionEnd = -1;
        private boolean fired;

        void changeOnFirstSnapshot(AccessibilityNodeInfo target, boolean unfocus,
                String newText, int newSelectionStart, int newSelectionEnd) {
            this.target = target;
            this.unfocus = unfocus;
            this.newText = newText;
            this.newSelectionStart = newSelectionStart;
            this.newSelectionEnd = newSelectionEnd;
        }

        boolean fired() { return fired; }

        @Override public Snapshot snapshot() {
            Snapshot s = super.snapshot();
            if (!fired && target != null) {
                fired = true;
                setSealed(target, false);
                if (unfocus) target.setFocused(false);
                if (newText != null) {
                    target.setText(newText);
                    if (newSelectionStart >= 0) {
                        target.setTextSelection(newSelectionStart, newSelectionEnd);
                    }
                }
                setSealed(target, true);
            }
            return s;
        }
    }
}
