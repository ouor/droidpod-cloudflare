package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Rect;
import android.os.SystemClock;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowAccessibilityWindowInfo;
import org.robolectric.shadows.ShadowSystemClock;
import org.robolectric.util.ReflectionHelpers;

/**
 * Settle latency, structural stability under continuous content churn, settle
 * mode controls (normal / fast / none), open_url return_tree:false, and cursor
 * glide / recheckScreen invariants.
 */
@RunWith(RobolectricTestRunner.class)
public class SettleLatencyTest {
    private static final String APP = "com.example.live";
    private Thread ticker;
    private volatile boolean ticking;
    private volatile Runnable onTick;

    @Before
    public void freshInstall() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden").commit();
        A11y.reset();
        ShadowSystemClock.advanceBy(Duration.ofSeconds(5));
        onTick = null;
        // Keep ShadowSystemClock advancing 1:1 with wall time (matching a real
        // device) so Thread.sleep(ms) and SystemClock.uptimeMillis() agree.
        ticking = true;
        ticker = new Thread(() -> {
            long lastNs = System.nanoTime();
            while (ticking) {
                try {
                    Thread.sleep(10);
                } catch (InterruptedException e) {
                    return;
                }
                long nowNs = System.nanoTime();
                long deltaMs = (nowNs - lastNs) / 1_000_000L;
                if (deltaMs > 0) {
                    lastNs += deltaMs * 1_000_000L;
                    ShadowSystemClock.advanceBy(Duration.ofMillis(deltaMs));
                }
                Runnable hook = onTick;
                if (hook != null) hook.run();
            }
        });
        ticker.setDaemon(true);
        ticker.start();
    }

    @After
    public void stopTicker() throws Exception {
        onTick = null;
        ticking = false;
        ticker.join(1000);
    }

    private static Node buttonScreen(String label, int top) {
        Node btn = Node.of(APP, "android.widget.Button", 20, top, 200, top + 60).click().text(label);
        return Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn);
    }

    private static AccessibilityEvent contentEvent() {
        AccessibilityEvent ev = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        ev.setPackageName(APP);
        ev.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT);
        return ev;
    }

    private static AccessibilityEvent paneAppearedEvent() {
        AccessibilityEvent ev = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        ev.setPackageName(APP);
        ev.setContentChangeTypes(AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED);
        return ev;
    }

    @Test
    public void continuousContentChurnExitsAtStructuralStabilityInsteadOfFullBudget() throws Exception {
        A11y a = new A11y();
        a.app("Live", buttonScreen("Start", 100));
        // Emit content-only updates every 25ms (like a timer/spinner/live feed).
        onTick = () -> a.service.onAccessibilityEvent(contentEvent());

        long t0 = SystemClock.uptimeMillis();
        JSONObject out = new JSONObject();
        a.service.finishAction(out, a.service.snapshot(), t0, new JSONObject());
        long normalElapsed = SystemClock.uptimeMillis() - t0;
        assertTrue("normal mode returns screen", out.has("screen"));
        assertTrue("normal mode under churn should exit well below 1.4s (was " + normalElapsed + "ms)",
                normalElapsed < 900);

        long t1 = SystemClock.uptimeMillis();
        JSONObject fastOut = new JSONObject();
        a.service.finishAction(fastOut, a.service.snapshot(), t1, new JSONObject("{\"settle\":\"fast\"}"));
        long fastElapsed = SystemClock.uptimeMillis() - t1;
        assertTrue("fast mode returns screen", fastOut.has("screen"));
        assertTrue("fast mode under churn should exit quickly (was " + fastElapsed + "ms)",
                fastElapsed < 500);
        assertTrue("fast mode (" + fastElapsed + "ms) should be faster than normal (" + normalElapsed + "ms)",
                fastElapsed < normalElapsed);

        long t2 = SystemClock.uptimeMillis();
        JSONObject noneOut = new JSONObject();
        a.service.finishAction(noneOut, a.service.snapshot(), t2, new JSONObject("{\"settle\":\"none\"}"));
        long noneElapsed = SystemClock.uptimeMillis() - t2;
        assertTrue("none mode returns screen", noneOut.has("screen"));
        assertTrue("none mode should not wait (was " + noneElapsed + "ms)", noneElapsed < 100);
    }

    @Test
    public void steadyScreenUnderContentChurnDoesNotStallTo1600ms() throws Exception {
        A11y a = new A11y();
        a.app("Live", buttonScreen("Timer 00:01", 100));
        onTick = () -> a.service.onAccessibilityEvent(contentEvent());
        // Ensure at least one content event is already recent.
        a.service.onAccessibilityEvent(contentEvent());

        long t0 = SystemClock.uptimeMillis();
        JSONObject normal = a.service.getTree(new JSONObject());
        long normalElapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(normal.has("screen"));
        assertTrue("normal get_tree under content churn should not stall (was " + normalElapsed + "ms)",
                normalElapsed < 400);

        long t1 = SystemClock.uptimeMillis();
        JSONObject fast = a.service.getTree(new JSONObject("{\"settle\":\"fast\"}"));
        long fastElapsed = SystemClock.uptimeMillis() - t1;
        assertTrue(fast.has("screen"));
        assertTrue("fast get_tree ignores content-only churn (was " + fastElapsed + "ms)", fastElapsed < 100);

        long t2 = SystemClock.uptimeMillis();
        JSONObject none = a.service.getTree(new JSONObject("{\"settle\":\"none\"}"));
        long noneElapsed = SystemClock.uptimeMillis() - t2;
        assertTrue(none.has("screen"));
        assertTrue("none get_tree skips steadyScreen (was " + noneElapsed + "ms)", noneElapsed < 100);
    }

    @Test
    public void movingWindowAndPaneTransitionStillWaitUntilSettled() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Sheet", 100);
        // Start with the active window sliding in from off-screen (left = -40).
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        long startAt = SystemClock.uptimeMillis();
        AtomicBoolean settled = new AtomicBoolean(false);
        onTick = () -> {
            if (!settled.get() && SystemClock.uptimeMillis() - startAt >= 300) {
                shadowOf(win).setBoundsInScreen(new Rect(0, 0, 320, 470));
                a.service.onAccessibilityEvent(paneAppearedEvent());
                settled.set(true);
            }
        };

        JSONObject out = new JSONObject();
        a.service.finishAction(out, a.service.snapshot(), startAt, new JSONObject());
        long elapsed = SystemClock.uptimeMillis() - startAt;
        assertTrue("must wait until window finishes sliding in", settled.get());
        assertTrue("must wait past pane appearance quiet window (was " + elapsed + "ms)", elapsed >= 450);
        assertTrue(out.has("screen"));
    }

    @Test
    public void returnTreeFalseWithExplicitSettleWaitsWithoutCapturingTree() throws Exception {
        A11y a = new A11y();
        Node btn = Node.of(APP, "android.widget.Button", 20, 100, 200, 160).click().text("Next");
        shadowOf(btn.info).setOnPerformActionListener((action, args) -> action == AccessibilityNodeInfo.ACTION_CLICK);
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn));

        long t0 = SystemClock.uptimeMillis();
        JSONObject noSettle = a.service.click(new JSONObject("{\"text\":\"Next\",\"return_tree\":false}"));
        long noSettleMs = SystemClock.uptimeMillis() - t0;
        assertEquals(BridgeException.SENT, noSettle.getString("outcome"));
        assertFalse(noSettle.has("screen"));
        assertTrue("return_tree:false without settle returns immediately (was " + noSettleMs + "ms)",
                noSettleMs < 100);

        long t1 = SystemClock.uptimeMillis();
        JSONObject fastSettle = a.service.click(
                new JSONObject("{\"text\":\"Next\",\"return_tree\":false,\"settle\":\"fast\"}"));
        long fastSettleMs = SystemClock.uptimeMillis() - t1;
        assertEquals(BridgeException.SENT, fastSettle.getString("outcome"));
        assertFalse("explicit settle with return_tree:false still skips tree", fastSettle.has("screen"));
        assertTrue("explicit settle:fast waits at least quiet period (was " + fastSettleMs + "ms)",
                fastSettleMs >= 90);
        assertTrue("explicit settle:fast stays bounded (was " + fastSettleMs + "ms)", fastSettleMs < 500);
    }

    @Test
    public void openUrlWithReturnTreeFalseSkipsWaitForChange() throws Exception {
        // Register a browser handler for https:// so openUrl dispatches cleanly.
        ComponentName browser = new ComponentName("com.example.browser", "com.example.browser.Main");
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(browser);
        IntentFilter filter = new IntentFilter(Intent.ACTION_VIEW);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        filter.addCategory(Intent.CATEGORY_BROWSABLE);
        filter.addDataScheme("https");
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(browser, filter);

        A11y a = new A11y();
        a.app("Browser", Node.of("com.example.browser", "android.widget.FrameLayout", 0, 0, 320, 470));
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());

        long t0 = SystemClock.uptimeMillis();
        JSONObject r = rpc.dispatch("open_url",
                new JSONObject("{\"url\":\"https://example.com\",\"return_tree\":false}"),
                t0 + 10_000, "test", 0);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertEquals(r.toString(), BridgeException.SENT, r.optString("outcome"));
        assertFalse(r.has("screen"));
        assertTrue("open_url return_tree:false must not block 2.5s in waitForChange (was " + elapsed + "ms)",
                elapsed < 200);

        long t1 = SystemClock.uptimeMillis();
        JSONObject none = rpc.dispatch("open_url",
                new JSONObject("{\"url\":\"https://example.com\",\"settle\":\"none\"}"),
                t1 + 10_000, "test", 0);
        long noneElapsed = SystemClock.uptimeMillis() - t1;
        assertEquals(none.toString(), BridgeException.SENT, none.optString("outcome"));
        assertTrue("open_url settle:none still returns tree", none.has("screen"));
        assertTrue("open_url settle:none must skip waitForChange (was " + noneElapsed + "ms)",
                noneElapsed < 200);
    }

    private static final String BROWSER = "com.example.browser";
    private static final String CHAT = "com.example.chat";

    /** A phone whose https links open in a browser, with a chat app next to it that opens chat: links. */
    private RpcDispatcher linkPhone(A11y a) throws Exception {
        ComponentName browser = new ComponentName(BROWSER, BROWSER + ".Main");
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(browser);
        IntentFilter view = new IntentFilter(Intent.ACTION_VIEW);
        view.addCategory(Intent.CATEGORY_DEFAULT);
        view.addCategory(Intent.CATEGORY_BROWSABLE);
        view.addDataScheme("https");
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(browser, view);
        ComponentName chat = new ComponentName(CHAT, CHAT + ".Main");
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(chat);
        IntentFilter main = new IntentFilter(Intent.ACTION_MAIN);
        main.addCategory(Intent.CATEGORY_LAUNCHER);
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(chat, main);
        IntentFilter own = new IntentFilter(Intent.ACTION_VIEW);
        own.addCategory(Intent.CATEGORY_DEFAULT);
        own.addCategory(Intent.CATEGORY_BROWSABLE);
        own.addDataScheme("chat");
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(chat, own);
        PhoneAccessibilityService.instance = a.service;
        return new RpcDispatcher(TestApp.app());
    }

    /** Puts pkg in a window of its own on the screen, or nothing at all, as between two apps. */
    private static void show(A11y a, String pkg) {
        a.clear();
        if (pkg == null) return;
        a.app(pkg, Node.of(pkg, "android.widget.FrameLayout", 0, 0, 320, 470));
    }

    /** From now on, shows each package once its time (ms from now) has come. */
    private void timeline(A11y a, Object... steps) {
        long start = SystemClock.uptimeMillis();
        AtomicInteger next = new AtomicInteger();
        onTick = () -> {
            int i = next.get();
            if (i >= steps.length || SystemClock.uptimeMillis() - start < (Integer) steps[i]) return;
            show(a, (String) steps[i + 1]);
            next.set(i + 2);
        };
    }

    private static JSONObject send(RpcDispatcher rpc, String action, String params, long budgetMs) throws Exception {
        return rpc.dispatch(action, new JSONObject(params), SystemClock.uptimeMillis() + budgetMs, "test", 0);
    }

    @Test
    public void openUrlWaitsPastTheBrowserForTheAppTheLinkEndsIn() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String url = "\"url\":\"https://chat.example.com/room\"";

        show(a, APP);
        timeline(a, 150, BROWSER, 1800, CHAT);
        JSONObject plain = send(rpc, "open_url", "{" + url + "}", 15_000);
        assertEquals("without wait_package the browser is where it stops", BROWSER,
                plain.getJSONObject("screen").getString("package"));
        assertFalse(plain.has("launched"));

        show(a, APP);
        timeline(a, 150, BROWSER, 1800, CHAT);
        long t0 = SystemClock.uptimeMillis();
        JSONObject waited = send(rpc, "open_url", "{" + url + ",\"wait_package\":\"" + CHAT + "\"}", 15_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(waited.toString(), waited.getBoolean("launched"));
        assertEquals(CHAT, waited.getJSONObject("screen").getString("package"));
        assertTrue("ends soon after the app is there (was " + elapsed + "ms)", elapsed >= 1800 && elapsed < 3500);

        // The wait is the point of wait_package, so no tree and no settling leave it in place.
        show(a, APP);
        timeline(a, 150, BROWSER, 900, CHAT);
        JSONObject bare = send(rpc, "open_url",
                "{" + url + ",\"wait_package\":\"" + CHAT + "\",\"return_tree\":false,\"settle\":\"none\"}", 15_000);
        assertTrue(bare.toString(), bare.getBoolean("launched"));
        assertFalse(bare.has("screen"));
    }

    @Test
    public void openUrlFromTheAppItselfWaitsUntilTheBrowserIsGoneAgain() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        for (String rest : new String[] {"}", ",\"return_tree\":false}", ",\"settle\":\"none\"}"}) {
            show(a, CHAT);
            // Between two apps no app window is listed for a moment.
            timeline(a, 100, null, 400, BROWSER, 1200, null, 1300, CHAT);
            long t0 = SystemClock.uptimeMillis();
            JSONObject r = send(rpc, "open_url", link + rest, 15_000);
            long elapsed = SystemClock.uptimeMillis() - t0;
            assertTrue(r.toString(), r.getBoolean("launched"));
            if (r.has("screen")) assertEquals(CHAT, r.getJSONObject("screen").getString("package"));
            assertTrue(rest + " must not take the app it started from for the answer (was " + elapsed + "ms)",
                    elapsed >= 1300);
        }
    }

    @Test
    public void openUrlFromTheAppItselfWaitsForASlowBrowser() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        Object[][] slow = {
            // Nothing is listed until the browser is there at last.
            {100, null, 2600, BROWSER, 4000, CHAT},
            // The app stays in front for as long as the browser needs to start.
            {3000, BROWSER, 4000, CHAT},
        };
        for (Object[] steps : slow) {
            for (String rest : new String[] {"}", ",\"return_tree\":false}"}) {
                show(a, CHAT);
                timeline(a, steps);
                long t0 = SystemClock.uptimeMillis();
                JSONObject r = send(rpc, "open_url", link + rest, 15_000);
                long elapsed = SystemClock.uptimeMillis() - t0;
                assertTrue(r.toString(), r.getBoolean("launched"));
                if (r.has("screen")) assertEquals(CHAT, r.getJSONObject("screen").getString("package"));
                assertTrue("answered after " + elapsed + "ms", elapsed >= 4000);
            }
        }

        // The browser never showed up, so the link never got to the app.
        show(a, CHAT);
        onTick = null;
        JSONObject r = send(rpc, "open_url", link + ",\"timeout_ms\":600}", 15_000);
        assertFalse(r.toString(), r.getBoolean("launched"));
    }

    @Test
    public void openUrlFromTheAppItselfNoticesABrowserItNeverSaw() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, CHAT);
        timeline(a, 100, null, 400, CHAT);
        long t0 = SystemClock.uptimeMillis();
        JSONObject r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\""
                + CHAT + "\",\"return_tree\":false}", 15_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(r.toString(), r.getBoolean("launched"));
        assertTrue("took " + elapsed + "ms", elapsed >= 1100 && elapsed < 1900);
    }

    @Test
    public void openUrlWaitsAgainWhenTheAppIsCoveredWhileItSettles() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, APP);
        timeline(a, 150, BROWSER, 600, CHAT, 700, BROWSER, 2000, CHAT);
        JSONObject r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\""
                + CHAT + "\"}", 15_000);
        assertTrue(r.toString(), r.getBoolean("launched"));
        assertEquals(CHAT, r.getJSONObject("screen").getString("package"));

        // It is still covered when the time is up: launched goes with the screen.
        show(a, APP);
        timeline(a, 150, BROWSER, 600, CHAT, 700, BROWSER);
        r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\""
                + CHAT + "\",\"timeout_ms\":1500}", 15_000);
        assertFalse(r.toString(), r.getBoolean("launched"));
        assertEquals(BROWSER, r.getJSONObject("screen").getString("package"));
    }

    @Test
    public void aShortScriptStillWaitsForTheApp() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        String[][] calls = {
            {"open_app", "{\"app\":\"" + CHAT + "\",\"return_tree\":false}"},
            {"open_app", "{\"app\":\"" + CHAT + "\"}"},
            {"open_url", link + ",\"return_tree\":false}"},
            {"open_url", link + "}"},
        };
        for (String[] call : calls) {
            show(a, APP);
            timeline(a, 300, CHAT);
            long t0 = SystemClock.uptimeMillis();
            JSONObject r = send(rpc, call[0], call[1], 3000);
            long elapsed = SystemClock.uptimeMillis() - t0;
            assertTrue(call[1] + ": " + r, r.getBoolean("launched"));
            assertTrue(call[1] + " took " + elapsed + "ms", elapsed >= 300 && elapsed < 2000);
        }
    }

    @Test
    public void openUrlFromTheAppItselfEndsSoonWhenTheAppHandlesTheLink() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        String params = "{\"url\":\"chat://room\",\"allow_deep_link\":true,\"wait_package\":\"" + CHAT
                + "\",\"return_tree\":false}";
        show(a, CHAT);
        timeline(a, 150, CHAT);
        long t0 = SystemClock.uptimeMillis();
        JSONObject moved = send(rpc, "open_url", params, 15_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(moved.toString(), moved.getBoolean("launched"));
        assertTrue("another screen of the same app (was " + elapsed + "ms)", elapsed >= 150 && elapsed < 900);

        onTick = null;
        t0 = SystemClock.uptimeMillis();
        JSONObject still = send(rpc, "open_url", params, 15_000);
        elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(still.toString(), still.getBoolean("launched"));
        assertTrue("the very same screen (was " + elapsed + "ms)", elapsed >= 2400 && elapsed < 3000);
    }

    @Test
    public void openWaitsEndOnTimeoutAndBeforeTheDeadline() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, APP);
        String link = "{\"url\":\"https://chat.example.com/room\",\"wait_package\":\"" + CHAT + "\"";
        String[][] calls = {
            {"open_url", link + ",\"timeout_ms\":300,\"settle\":\"none\"}", "15000", "300"},
            {"open_app", "{\"app\":\"" + CHAT + "\",\"timeout_ms\":300,\"settle\":\"none\"}", "15000", "300"},
            // Little is left of the script this step runs in: reading the screen needs some of it.
            {"open_url", link + ",\"settle\":\"none\"}", "2400", "1200"},
            {"open_app", "{\"app\":\"" + CHAT + "\",\"settle\":\"none\"}", "2400", "1200"},
            {"open_app", "{\"app\":\"" + CHAT + "\",\"settle\":\"none\"}", "3600", "2100"},
        };
        for (String[] call : calls) {
            long t0 = SystemClock.uptimeMillis();
            JSONObject r = send(rpc, call[0], call[1], Long.parseLong(call[2]));
            long elapsed = SystemClock.uptimeMillis() - t0;
            assertEquals(call[1] + ": " + r, BridgeException.SENT, r.optString("outcome"));
            assertFalse(call[1], r.getBoolean("launched"));
            assertEquals(APP, r.getJSONObject("screen").getString("package"));
            long wait = Long.parseLong(call[3]);
            assertTrue(call[1] + " took " + elapsed + "ms", elapsed >= wait - 50 && elapsed < wait + 600);
        }
    }

    @Test
    public void openUrlRefusesAWaitItCannotKeepBeforeOpeningTheLink() throws Exception {
        A11y a = new A11y();
        RpcDispatcher rpc = linkPhone(a);
        show(a, APP);
        String[][] refused = {
            {"\"wait_package\":\"  \"", "invalid_args"},
            {"\"timeout_ms\":500", "invalid_args"},
            {"\"wait_package\":\"" + CHAT + "\",\"timeout_ms\":null", "invalid_args"},
            {"\"wait_package\":\"" + CHAT + "\",\"timeout_ms\":10001", "invalid_args"},
            {"\"return_tree\":\"false\"", "invalid_args"},
            {"\"wait_package\":\"" + CHAT + "\",\"timeout_ms\":\"soon\"", "invalid_args"},
            {"\"wait_package\":\"com.example.missing\"", "app_not_found"},
            // Installed, but nothing phone_list_apps would show: the answer must not tell them apart.
            {"\"wait_package\":\"" + BROWSER + "\"", "app_not_found"},
            {"\"wait_package\":\"com.x8bit.bitwarden\"", "blocked_app"},
        };
        for (String[] c : refused) {
            JSONObject r = send(rpc, "open_url", "{\"url\":\"https://chat.example.com/room\"," + c[0] + "}", 15_000);
            assertEquals(c[0] + ": " + r, c[1], r.optString("error_code"));
            assertEquals(c[0] + ": " + r, BridgeException.NOT_SENT, r.optString("outcome"));
        }
        assertEquals("nothing was opened", null, shadowOf(TestApp.app()).getNextStartedActivity());
    }

    @Test
    public void scrollAlreadyFoundSkipsRedundantSettle() throws Exception {
        A11y a = new A11y();
        Node list = Node.of(APP, "android.widget.RecyclerView", 0, 0, 320, 470).scroll();
        list.add(Node.of(APP, "android.widget.TextView", 10, 40, 200, 80).text("Already Here"));
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(list));

        long t0 = SystemClock.uptimeMillis();
        JSONObject r = a.service.scroll(
                new JSONObject("{\"until_text\":\"Already Here\"}"), t0 + 10_000);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertEquals(0, r.getInt("scrolls"));
        assertTrue(r.getBoolean("found"));
        assertTrue(r.has("screen"));
        assertTrue("scroll with 0 scrolls should not pay settle wait (was " + elapsed + "ms)", elapsed < 100);
    }

    @Test
    public void invalidSettleRejectedBeforeSideEffect() throws Exception {
        A11y a = new A11y();
        AtomicInteger clicks = new AtomicInteger();
        Node btn = Node.of(APP, "android.widget.Button", 20, 100, 200, 160).click().text("Go");
        shadowOf(btn.info).setOnPerformActionListener((action, args) -> {
            clicks.incrementAndGet();
            return true;
        });
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn));
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());

        for (String action : new String[] {"click", "type", "scroll", "global_action", "open_app", "open_url", "read_list"}) {
            JSONObject p = new JSONObject().put("settle", "turbo");
            if ("click".equals(action)) p.put("text", "Go");
            if ("type".equals(action)) p.put("text", "hi");
            if ("global_action".equals(action)) p.put("action", "back");
            if ("open_app".equals(action)) p.put("app", "Shop");
            if ("open_url".equals(action)) p.put("url", "https://example.com");
            JSONObject r = rpc.dispatch(action, p, SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals(action + ": " + r, "invalid_args", r.optString("error_code"));
            assertEquals(action + ": " + r, BridgeException.NOT_SENT, r.optString("outcome"));
        }
        assertEquals("invalid settle must never send the click", 0, clicks.get());

        for (String action : new String[] {"get_tree", "find", "wait"}) {
            JSONObject p = new JSONObject().put("settle", 42);
            if ("find".equals(action) || "wait".equals(action)) p.put("text", "Go");
            JSONObject r = rpc.dispatch(action, p, SystemClock.uptimeMillis() + 5000, "test", 0);
            assertEquals(action + ": " + r, "invalid_args", r.optString("error_code"));
        }
    }

    @Test
    public void glideDurationCurveSnapsShortMovesAndStaysBelowCap() {
        assertEquals(0L, AgentOverlay.glideDurationMs(0f));
        assertEquals(0L, AgentOverlay.glideDurationMs(11.9f));
        assertEquals(65L, AgentOverlay.glideDurationMs(12f));
        assertEquals(65L, AgentOverlay.glideDurationMs(80f));
        long mid = AgentOverlay.glideDurationMs(300f);
        assertTrue("mid-distance glide should be ~98ms, got " + mid, mid >= 90L && mid <= 110L);
        assertEquals(175L, AgentOverlay.glideDurationMs(2000f));
        assertTrue("GLIDE_CAP_MS must stay within 300ms UI promise", AgentOverlay.GLIDE_CAP_MS <= 300L);
        assertTrue("max glide must stay within GLIDE_CAP_MS",
                AgentOverlay.glideDurationMs(5000f) <= AgentOverlay.GLIDE_CAP_MS);
    }

    @Test
    public void clickRechecksPauseAndGuardBeforeDispatchAcrossAllSettleModes() throws Exception {
        A11y a = new A11y();
        AtomicInteger clicks = new AtomicInteger();
        Node btn = Node.of(APP, "android.widget.Button", 20, 100, 200, 160).click().text("Pay");
        shadowOf(btn.info).setOnPerformActionListener((action, args) -> {
            clicks.incrementAndGet();
            return true;
        });
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn));

        // Simulate DroidPod being paused after initial RPC dispatch but before
        // input delivery: click() must refuse in normal, fast and none modes.
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        for (String mode : new String[] {"normal", "fast", "none"}) {
            try {
                a.service.click(new JSONObject().put("text", "Pay").put("settle", mode));
                fail("click(settle=" + mode + ") must refuse when paused before delivery");
            } catch (BridgeException e) {
                assertEquals(mode, "paused", e.code);
                assertEquals(mode, BridgeException.NOT_SENT, e.outcome);
            }
        }
        assertEquals("no click may be delivered while paused", 0, clicks.get());

        // Same when a protected app window appears before input delivery.
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false)
                .putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Vault", new Rect(0, 300, 320, 470),
                Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 300, 320, 470));
        for (String mode : new String[] {"normal", "fast", "none"}) {
            try {
                a.service.click(new JSONObject().put("text", "Pay").put("settle", mode));
                fail("click(settle=" + mode + ") must refuse when protected app is on screen");
            } catch (BridgeException e) {
                assertEquals(mode, "blocked_app", e.code);
                assertEquals(mode, BridgeException.NOT_SENT, e.outcome);
            }
        }
        assertEquals("no click may be delivered over a protected app", 0, clicks.get());
    }

    @Test
    public void scrollNoneDoesNotFalselyReportReachedEndWhenActionSucceeded() throws Exception {
        A11y a = new A11y();
        Node list = Node.of(APP, "android.widget.RecyclerView", 0, 0, 320, 470).scroll();
        list.info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
        list.add(Node.of(APP, "android.widget.TextView", 10, 40, 200, 80).text("Row 1"));
        // Action returns true (scroll accepted), but the list hasn't re-laid out yet on the same frame.
        shadowOf(list.info).setOnPerformActionListener((action, args) -> true);
        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(list));

        JSONObject r = a.service.scroll(
                new JSONObject("{\"direction\":\"down\",\"settle\":\"none\"}"),
                SystemClock.uptimeMillis() + 10_000);
        assertEquals(BridgeException.SENT, r.getString("outcome"));
        assertEquals(1, r.getInt("scrolls"));
        assertFalse("single scroll with settle:none must not infer reached_end from unsettled fingerprint",
                r.optBoolean("reached_end", false));
    }

    /**
     * A slow accessibility click (750 ms) whose pane arrives 50 ms after the click
     * finishes must still be waited for when a text-only event wakes the first
     * post-click wait early: that wake is not a 90 ms sampling interval.
     */
    @Test
    public void slowClickWithEarlyTextEventWaitsForDelayedPaneUpdate() throws Exception {
        for (int run = 0; run < 3; run++) {
            A11y a = new A11y();
            Node btn = Node.of(APP, "android.widget.Button", 20, 100, 200, 160).click().text("Refresh");
            AtomicBoolean updated = new AtomicBoolean(false);
            long[] doneAt = {0};
            Thread[] earlyText = {null};
            shadowOf(btn.info).setOnPerformActionListener((action, args) -> {
                if (action != AccessibilityNodeInfo.ACTION_CLICK) return false;
                try {
                    Thread.sleep(750);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                doneAt[0] = SystemClock.uptimeMillis();
                // A text-only event during the first post-click wait (~30 ms after the click).
                earlyText[0] = new Thread(() -> {
                    try {
                        Thread.sleep(30);
                    } catch (InterruptedException e) {
                        return;
                    }
                    a.service.onAccessibilityEvent(contentEvent());
                });
                earlyText[0].setDaemon(true);
                earlyText[0].start();
                onTick = () -> {
                    if (!updated.get() && SystemClock.uptimeMillis() - doneAt[0] >= 50) {
                        updated.set(true);
                        // The new pane appears 50 ms after the click completed.
                        a.clear();
                        a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470)
                                .add(Node.of(APP, "android.widget.TextView", 20, 100, 300, 160).text("Loaded")));
                    }
                };
                return true;
            });
            a.app("Live", Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470).add(btn));

            JSONObject r = a.service.click(new JSONObject("{\"text\":\"Refresh\"}"));
            long elapsed = SystemClock.uptimeMillis() - doneAt[0];
            String label = "run " + run;
            earlyText[0].join(1000);
            awaitFlag(updated);
            assertEquals(label + ": " + r, BridgeException.SENT, r.optString("outcome"));
            assertTrue(label + ": the pane updated", updated.get());
            assertTrue(label + ": returned " + elapsed + "ms after the click, before the pane update: " + r,
                    elapsed >= 50);
            assertTrue(label + ": updated screen: " + r,
                    r.getJSONObject("screen").optString("tree").contains("Loaded"));
        }
    }

    private static void awaitFlag(AtomicBoolean flag) throws InterruptedException {
        long until = System.currentTimeMillis() + 1500;
        while (!flag.get() && System.currentTimeMillis() < until) Thread.sleep(10);
    }

    /**
     * A silent phone.wait polls every 80 ms. Every check must clear the node cache,
     * as on main: a reuse window that spans the short wait would clear once and could
     * hand back cached nodes, hiding a silent update on the screen.
     */
    @Test
    public void silentWaitClearsNodeCacheOnEveryPoll() throws Exception {
        for (int run = 0; run < 3; run++) {
            A11y a = new A11y();
            a.app("Live", buttonScreen("Ready", 100));

            Diagnostics.RpcTrace trace = Diagnostics.beginRpc("wait", 15_000);
            JSONObject r;
            try {
                r = a.service.waitFor(new JSONObject(
                        "{\"text\":\"Never\",\"timeout_ms\":95,\"return_tree\":false}"),
                        SystemClock.uptimeMillis() + 15_000);
            } finally {
                trace.finish(TestApp.app());
            }
            String label = "run " + run + ": " + r;
            assertFalse(label, r.getBoolean("matched"));
            assertTrue(label + " — a 95 ms silent wait must clear the node cache on more than the first check (clears "
                    + trace.clearCacheCalls + ", root calls " + trace.rootCalls + ")", trace.clearCacheCalls >= 2);
        }
    }

    @Test
    public void slowActionInFastModeStillGetsPostActionLayoutConfirmation() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Menu", 100);
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        // Simulate an action that started 750ms ago (e.g. a 700ms long press) and
        // whose popup finishes sliding onto screen 100ms after the action finished.
        long finishedAt = SystemClock.uptimeMillis();
        long actionAt = finishedAt - 750;
        AtomicBoolean landed = new AtomicBoolean(false);
        onTick = () -> {
            if (!landed.get() && SystemClock.uptimeMillis() - finishedAt >= 100) {
                shadowOf(win).setBoundsInScreen(new Rect(0, 0, 320, 470));
                landed.set(true);
            }
        };

        JSONObject out = new JSONObject();
        a.service.finishAction(out, a.service.snapshot(), actionAt, new JSONObject("{\"settle\":\"fast\"}"));
        assertTrue("fast settle must still wait for post-action layout confirmation even when actionAt >= 700ms old",
                landed.get());
        assertTrue(out.has("screen"));
    }

    @Test
    public void waitRechecksTheConditionAndStillPollsWithoutEvents() throws Exception {
        A11y a = new A11y();
        Node label = Node.of(APP, "android.widget.TextView", 0, 0, 200, 80).text("Loading");
        a.app("Live", label);
        long start = SystemClock.uptimeMillis();
        onTick = () -> {
            long elapsed = SystemClock.uptimeMillis() - start;
            if (elapsed < 90) a.service.onAccessibilityEvent(contentEvent());
            if (elapsed >= 180) label.text("Done");
        };
        JSONObject r = a.service.waitFor(new JSONObject().put("text", "Done")
                .put("timeout_ms", 1000).put("return_tree", false), start + 5000);
        assertTrue(r.toString(), r.getBoolean("matched"));
        assertTrue(r.toString(), r.getLong("waited_ms") >= 180);
    }

    @Test
    public void waitDoesNotMistakeAMissingWindowForDisappearedText() throws Exception {
        A11y a = new A11y();
        a.clear();
        JSONObject r = a.service.waitFor(new JSONObject().put("text_gone", "Loading")
                .put("timeout_ms", 0).put("return_tree", false), SystemClock.uptimeMillis() + 5000);
        assertFalse(r.toString(), r.getBoolean("matched"));
    }

    @Test
    public void waitDoesNotConfirmDisappearanceFromAnUnfocusedStatusBar() throws Exception {
        A11y a = new A11y();
        a.clear();
        a.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Status bar", new Rect(0, 0, 320, 30),
                Node.of("com.android.systemui", "android.widget.TextView", 0, 0, 100, 30).text("12:00"));
        JSONObject r = a.service.waitFor(new JSONObject().put("text_gone", "Loading")
                .put("timeout_ms", 0).put("return_tree", false), SystemClock.uptimeMillis() + 5000);
        assertFalse(r.toString(), r.getBoolean("matched"));
    }

    @Test
    public void waitDoesNotConfirmDisappearanceFromAnotherSplitScreenApp() throws Exception {
        A11y a = new A11y();
        a.clear();
        AccessibilityWindowInfo focused = a.window(AccessibilityWindowInfo.TYPE_APPLICATION,
                "Loading app", new Rect(0, 0, 320, 235), null);
        shadowOf(focused).setFocused(true);
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Other", new Rect(0, 235, 320, 470),
                Node.of("other.app", "android.widget.TextView", 0, 240, 100, 280).text("Ready"));
        JSONObject r = a.service.waitFor(new JSONObject().put("text_gone", "Loading")
                .put("timeout_ms", 0).put("return_tree", false), SystemClock.uptimeMillis() + 5000);
        assertFalse(r.toString(), r.getBoolean("matched"));
    }

    @Test
    public void waitCoalescesContentEventsAndHonorsTheOriginalTimeout() throws Exception {
        A11y a = new A11y();
        a.app("Live", buttonScreen("Loading", 100));
        onTick = () -> a.service.onAccessibilityEvent(contentEvent());
        Diagnostics.RpcTrace trace = Diagnostics.beginRpc("wait", 5000);
        try {
            JSONObject r = a.service.waitFor(new JSONObject().put("text", "Done")
                    .put("timeout_ms", 400).put("return_tree", false), SystemClock.uptimeMillis() + 5000);
            assertFalse(r.toString(), r.getBoolean("matched"));
            assertTrue(r.toString(), r.getLong("waited_ms") >= 400);
            // Polling alone gives six scans. A scan on every tick would give about forty.
            assertTrue("scans: " + trace.clearCacheCalls, trace.clearCacheCalls > 6 && trace.clearCacheCalls <= 17);
        } finally {
            onTick = null;
            trace.finish(a.service);
        }
    }

    @Test
    public void waitForReturnTreeFalseWithExplicitSettleRunsSteadyScreen() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Done", 100);
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        long t0 = SystemClock.uptimeMillis();
        // Without explicit settle, return_tree:false skips steadyScreen and returns immediately.
        JSONObject plain = a.service.waitFor(
                new JSONObject("{\"text\":\"Done\",\"return_tree\":false}"), t0 + 10_000);
        long plainMs = SystemClock.uptimeMillis() - t0;
        assertTrue(plain.getBoolean("matched"));
        assertFalse(plain.has("screen"));
        assertTrue("return_tree:false without settle skips steadyScreen (was " + plainMs + "ms)", plainMs < 100);

        // With explicit settle:"fast", return_tree:false still waits for the sliding window to settle.
        long t1 = SystemClock.uptimeMillis();
        AtomicBoolean settled = new AtomicBoolean(false);
        onTick = () -> {
            if (!settled.get() && SystemClock.uptimeMillis() - t1 >= 120) {
                shadowOf(win).setBoundsInScreen(new Rect(0, 0, 320, 470));
                settled.set(true);
            }
        };
        JSONObject withSettle = a.service.waitFor(
                new JSONObject("{\"text\":\"Done\",\"return_tree\":false,\"settle\":\"fast\"}"), t1 + 10_000);
        assertTrue(withSettle.getBoolean("matched"));
        assertFalse("explicit settle with return_tree:false still omits screen", withSettle.has("screen"));
        assertTrue("explicit settle:fast must wait for sliding window to settle", settled.get());
    }

    @Test
    public void layoutSignatureCapsHugeInvisibleSubtreeUnderChurn() throws Exception {
        A11y a = new A11y();
        Node root = Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470);
        // Mirror a long GeckoView/WebView page: ~15 visible nodes followed by thousands of off-screen children.
        for (int i = 0; i < 15; i++) {
            root.add(Node.of(APP, "android.view.View", 0, i * 30, 320, (i + 1) * 30).click().text("Row " + i));
        }
        for (int i = 0; i < 2000; i++) {
            root.add(Node.of(APP, "android.view.View", 0, 0, 0, 0).click().text("Hidden " + i).invisible());
        }
        a.app("Browser", root);
        onTick = () -> a.service.onAccessibilityEvent(contentEvent());
        a.service.onAccessibilityEvent(contentEvent());

        Diagnostics.RpcTrace trace = Diagnostics.beginRpc("get_tree", 15_000);
        long t0 = SystemClock.uptimeMillis();
        JSONObject res;
        try {
            res = a.service.getTree(new JSONObject(), t0 + 15_000);
        } finally {
            trace.finish(TestApp.app());
        }
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(res.has("screen"));
        assertTrue("huge off-screen subtree must stay fast (was " + elapsed + "ms)", elapsed < 800);
        assertTrue("layoutSignature must hit inspection cap instead of walking all 2000 invisible children",
                trace.layoutCapped > 0);
        assertTrue("total layoutSignature child inspections must stay bounded (was " + trace.layoutInspected + ")",
                trace.layoutInspected <= 320 * 4);
    }

    @Test
    public void statusQueriesEachWindowRootOncePerPass() throws Exception {
        A11y a = new A11y();
        a.app("Live", buttonScreen("Start", 100));
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());

        Diagnostics.RpcTrace trace = Diagnostics.beginRpc("status", 15_000);
        JSONObject st;
        try {
            st = rpc.dispatch("status", new JSONObject(), SystemClock.uptimeMillis() + 15_000, "test", 0);
        } finally {
            trace.finish(TestApp.app());
        }
        assertEquals(APP, st.getString("foreground_package"));
        assertFalse(st.getBoolean("sensitive_app_active"));
        assertEquals("status must query each window root at most once per pass", 1, trace.rootCalls);

        // Protected app is still detected accurately in the same single pass.
        A11y b = new A11y();
        b.app("Vault", Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 0, 320, 470));
        PhoneAccessibilityService.instance = b.service;
        Diagnostics.RpcTrace guardedTrace = Diagnostics.beginRpc("status", 15_000);
        JSONObject guardedSt;
        try {
            guardedSt = rpc.dispatch("status", new JSONObject(), SystemClock.uptimeMillis() + 15_000, "test", 0);
        } finally {
            guardedTrace.finish(TestApp.app());
        }
        assertTrue(guardedSt.getBoolean("sensitive_app_active"));
        assertEquals(1, guardedTrace.rootCalls);
    }

    @Test
    public void getTreeRespectsTightRpcDeadline() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Loading", 100);
        // Active window stays off-screen (never settles on its own).
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        long t0 = SystemClock.uptimeMillis();
        JSONObject res = a.service.getTree(new JSONObject(), t0 + 200);
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue(res.has("screen"));
        assertTrue("getTree must respect tight RPC deadline (was " + elapsed + "ms)", elapsed < 250);
    }

    @Test
    public void layoutSignatureDetectsMovementAfterSampleCaps() {
        // Case 1: hitting LAYOUT_SAMPLE_NODES (80 visible children) must still hash the sampled children's bounds.
        A11y a = new A11y();
        Node rootA = Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470);
        Node movedA = Node.of(APP, "android.view.View", 0, 100, 320, 130).click().text("MoveA");
        rootA.add(movedA);
        for (int i = 1; i < 85; i++) {
            rootA.add(Node.of(APP, "android.view.View", 0, i * 5, 320, i * 5 + 4).text("Vis " + i));
        }
        a.app("CapVisible", rootA);
        String sig1 = ReflectionHelpers.callInstanceMethod(a.service, "layoutSignature");
        movedA.info.setBoundsInScreen(new Rect(0, 140, 320, 170));
        String sig2 = ReflectionHelpers.callInstanceMethod(a.service, "layoutSignature");
        assertNotEquals("moving a sampled visible child must change layoutSignature even when node cap is hit",
                sig1, sig2);

        // Case 2: hitting LAYOUT_MAX_INSPECT (320 children including invisible tail) must still hash visible children.
        A11y b = new A11y();
        Node rootB = Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470);
        Node movedB = Node.of(APP, "android.view.View", 0, 60, 320, 90).click().text("MoveB");
        rootB.add(movedB);
        for (int i = 1; i < 15; i++) {
            rootB.add(Node.of(APP, "android.view.View", 0, i * 30, 320, (i + 1) * 30).text("Row " + i));
        }
        for (int i = 0; i < 500; i++) {
            rootB.add(Node.of(APP, "android.view.View", 0, 0, 0, 0).text("Hidden " + i).invisible());
        }
        b.app("CapInspect", rootB);
        String sig3 = ReflectionHelpers.callInstanceMethod(b.service, "layoutSignature");
        movedB.info.setBoundsInScreen(new Rect(0, 80, 320, 110));
        String sig4 = ReflectionHelpers.callInstanceMethod(b.service, "layoutSignature");
        assertNotEquals("moving a visible child before invisible tail must change layoutSignature when inspect cap is hit",
                sig3, sig4);
    }

    @Test
    public void findRespectsTightDeadlineInsideLargeChildLoop() throws Exception {
        A11y a = new A11y();
        Node root = Node.of(APP, "android.widget.FrameLayout", 0, 0, 320, 470);
        root.add(Node.of(APP, "android.widget.Button", 0, 0, 200, 50).click().text("Top"));
        for (int i = 0; i < 4000; i++) {
            root.add(Node.of(APP, "android.view.View", 0, 0, 0, 0).text("Hidden " + i).invisible());
        }
        a.app("Browser", root);
        // Prime a generation so find() reuses it and jumps straight to collectMatches().
        a.service.captureScreen(new JSONObject());

        long t0 = SystemClock.uptimeMillis();
        // Tight deadline lets reusableGeneration succeed, then cuts the inner 4000-child loop cleanly.
        try {
            JSONObject found = a.service.find(new JSONObject("{\"text\":\"NeverMatches\"}"), t0 + 30);
            assertEquals(0, found.getInt("count"));
        } catch (BridgeException expected) {
            assertEquals("deadline_exceeded", expected.code);
        }
        long elapsed = SystemClock.uptimeMillis() - t0;
        assertTrue("find must stop promptly on tight deadline (was " + elapsed + "ms)", elapsed < 200);
    }

    @Test
    @Config(shadows = FlakyWindowShadow.class)
    public void expiredDeadlineSkipsWindowIpcAndFailsFindWithDeadlineExceeded() throws Exception {
        FlakyWindowShadow.stallMs = 0;
        FlakyWindowShadow.nullFirstCalls = 0;
        A11y a = new A11y();
        Node root = buttonScreen("Submit", 100);
        a.app("Live", root);
        a.window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "OtherOverlay", new Rect(0, 0, 50, 50), null);
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());

        long expired = SystemClock.uptimeMillis() - 1;
        FlakyWindowShadow.calls.set(0);
        JSONObject treeRes = a.service.getTree(new JSONObject(), expired);
        assertEquals("deadline_exceeded", treeRes.getJSONObject("screen").optString("error"));
        assertEquals("expired deadline must not start any window getRoot() IPCs", 0, FlakyWindowShadow.calls.get());

        // Through RpcDispatcher (including guardScreen before find), an expired deadline returns deadline_exceeded with 0 IPCs.
        FlakyWindowShadow.calls.set(0);
        JSONObject rpcFind = rpc.dispatch("find", new JSONObject("{\"text\":\"Submit\"}"), expired, "test", 0);
        assertEquals("deadline_exceeded", rpcFind.optString("error_code"));
        assertEquals("expired RPC find() must not start any window getRoot() IPCs in guardScreen",
                0, FlakyWindowShadow.calls.get());

        // Mid-flight expiration during reusableGeneration (after priming a generation) must throw deadline_exceeded, not count:0.
        a.service.captureScreen(new JSONObject());
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Second", new Rect(0, 200, 320, 470),
                Node.of("com.example.other", "android.widget.FrameLayout", 0, 200, 320, 470));
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.stallMs = 120;
        try {
            a.service.find(new JSONObject("{\"text\":\"Submit\"}"), SystemClock.uptimeMillis() + 60);
            fail("find() must throw deadline_exceeded when deadline expires during reusableGeneration");
        } catch (BridgeException expected) {
            assertEquals("deadline_exceeded", expected.code);
        } finally {
            FlakyWindowShadow.stallMs = 0;
        }
    }

    @Test
    public void waitForAndFailureCaptureRespectRpcDeadline() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Done", 100);
        // Active window stays off-screen so steadyScreen / captureAfterFailure would otherwise wait full settle.
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        long t0 = SystemClock.uptimeMillis();
        JSONObject waited = a.service.waitFor(new JSONObject("{\"text\":\"Done\"}"), t0 + 180);
        long waitMs = SystemClock.uptimeMillis() - t0;
        assertTrue(waited.getBoolean("matched"));
        assertTrue(waited.has("screen"));
        assertTrue("waitFor post-match steadyScreen must respect RPC deadline (was " + waitMs + "ms)", waitMs < 260);

        long t1 = SystemClock.uptimeMillis();
        JSONObject failedScreen = a.service.captureAfterFailure(new JSONObject(), t1 + 180);
        long failMs = SystemClock.uptimeMillis() - t1;
        assertTrue(failedScreen.has("package"));
        assertTrue("captureAfterFailure must respect RPC deadline (was " + failMs + "ms)", failMs < 260);
    }

    @Implements(AccessibilityWindowInfo.class)
    public static class FlakyWindowShadow extends ShadowAccessibilityWindowInfo {
        static volatile int nullFirstCalls;
        static volatile long stallMs;
        static final AtomicInteger calls = new AtomicInteger();

        @Implementation
        @Override
        public AccessibilityNodeInfo getRoot() {
            int n = calls.incrementAndGet();
            if (stallMs > 0) ShadowSystemClock.advanceBy(Duration.ofMillis(stallMs));
            if (n <= nullFirstCalls) return null;
            return super.getRoot();
        }
    }

    @Test
    @Config(shadows = FlakyWindowShadow.class)
    public void transientNullWindowRootDoesNotBypassGuardOrHideProtectedActiveRoot() throws Exception {
        FlakyWindowShadow.stallMs = 0;
        // 1. First w.getRoot() returns null, second returns Bitwarden: guardScreen(true) must still block.
        A11y a = new A11y();
        Node vault = Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 0, 320, 470)
                .add(Node.of("com.x8bit.bitwarden", "android.widget.TextView", 0, 0, 200, 40).text("Secret"));
        AccessibilityWindowInfo w = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Vault", new Rect(0, 0, 320, 470), vault);
        shadowOf(w).setActive(true);
        shadowOf(w).setFocused(true);
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 1;
        try {
            a.service.guardScreen(true);
            fail("transient null on first getRoot() must not let Bitwarden bypass guardScreen");
        } catch (BridgeException expected) {
            assertEquals("blocked_app", expected.code);
        }

        // 2. First w.getRoot() returns null, second returns DroidPod: guardScreen(true) must still refuse protected_ui.
        A11y own = new A11y();
        Node ownRoot = Node.of(BridgeService.PACKAGE, "android.widget.FrameLayout", 0, 0, 320, 470);
        AccessibilityWindowInfo ownWin = own.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "DroidPod", new Rect(0, 0, 320, 470), ownRoot);
        shadowOf(ownWin).setActive(true);
        shadowOf(ownWin).setFocused(true);
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 1;
        try {
            own.service.guardScreen(true);
            fail("transient null on first getRoot() must not let DroidPod own UI bypass guardScreen(true)");
        } catch (BridgeException expected) {
            assertEquals("protected_ui", expected.code);
        }

        // 3. Window getRoot() always null, but active root belongs to Bitwarden: capture() must still block & hide title.
        A11y activeOnly = new A11y();
        Node activeVault = Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 0, 320, 470)
                .add(Node.of("com.x8bit.bitwarden", "android.widget.TextView", 0, 0, 200, 40).text("Secret"));
        AccessibilityWindowInfo nullWin = activeOnly.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Vault Title", new Rect(0, 0, 320, 470), null);
        activeVault.into(nullWin);
        shadowOf(nullWin).setActive(true);
        shadowOf(nullWin).setFocused(true);
        shadowOf(activeOnly.service).setRootInActiveWindow(activeVault.info);
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 10;
        JSONObject screen = activeOnly.service.captureScreen(new JSONObject());
        assertEquals("blocked_app", screen.optString("error"));
        assertEquals("com.x8bit.bitwarden", screen.optString("blocked_package"));
        assertFalse("protected window title must be omitted when seeded from active root",
                screen.getJSONArray("windows").getJSONObject(0).has("title"));

        // 4. Slow Binder timeout returning null (>= 500ms) on app window: guardScreen(true) and guardPixels() fail closed.
        A11y stalled = new A11y();
        AccessibilityWindowInfo hungWin = stalled.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Secret Title", new Rect(0, 0, 320, 470), null);
        shadowOf(hungWin).setActive(true);
        shadowOf(hungWin).setFocused(true);
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 10;
        FlakyWindowShadow.stallMs = 600;
        try {
            stalled.service.guardScreen(true);
            fail("timed-out application window must fail closed in guardScreen(true)");
        } catch (BridgeException expected) {
            assertEquals("no_active_window", expected.code);
        }
        FlakyWindowShadow.calls.set(0);
        try {
            stalled.service.guardPixels();
            fail("timed-out application window must fail closed in guardPixels()");
        } catch (BridgeException expected) {
            assertEquals("screenshot_failed", expected.code);
        }
        FlakyWindowShadow.calls.set(0);
        JSONObject stalledScreen = stalled.service.captureScreen(new JSONObject());
        assertFalse("timed-out window title must be omitted while guard is enabled",
                stalledScreen.getJSONArray("windows").getJSONObject(0).has("title"));

        // 5. Inactive protected app window whose first getRoot() returns fast null and second returns Bitwarden:
        //    capture() and fillStatus() must still omit its title and report blocked_app / sensitive_app_active.
        FlakyWindowShadow.stallMs = 0;
        A11y split = new A11y();
        Node live = buttonScreen("Chat", 100);
        AccessibilityWindowInfo liveWin = split.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Live", new Rect(0, 0, 320, 235), live);
        shadowOf(liveWin).setActive(true);
        shadowOf(liveWin).setFocused(true);
        shadowOf(split.service).setRootInActiveWindow(live.info);
        Node splitVault = Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 235, 320, 470);
        split.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Secret Vault Title", new Rect(0, 235, 320, 470),
                splitVault);
        // Call 1 (liveWin during foregroundPackage -> seeded/cached in capture, or queried in fillStatus),
        // then splitVault returns null once on call 1 in capture (since liveWin is seeded!) and Bitwarden on call 2.
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 1;
        JSONObject splitCapture = split.service.captureScreen(new JSONObject());
        assertEquals("blocked_app", splitCapture.optString("error"));
        assertFalse("protected inactive window title must be omitted in capture() even after transient null",
                splitCapture.getJSONArray("windows").getJSONObject(1).has("title"));

        // Same transient-null sequence on fillStatus(): protected inactive window title must be omitted and active=true.
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 2; // Call 1 (liveWin fg)->null, Call 2 (liveWin ws)->null, Call 3 (splitVault ws)->Bitwarden
        JSONObject splitStatus = new JSONObject();
        boolean splitSensitive = split.service.fillStatus(splitStatus);
        assertTrue("fillStatus() must report sensitive_app_active when protected window resolves after transient null",
                splitSensitive);
        assertFalse("protected inactive window title must be omitted in fillStatus()",
                splitStatus.getJSONArray("windows").getJSONObject(1).has("title"));

        // 6. guardPixels() when sensitiveOnScreen saw fast null on a protected window,
        //    and then guardPixels()'s own fetchWindowRoot() returns Bitwarden: must still refuse blocked_app.
        A11y pix = new A11y();
        Node pixVault = Node.of("com.x8bit.bitwarden", "android.widget.FrameLayout", 0, 0, 320, 470);
        AccessibilityWindowInfo pixWin = pix.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Vault", new Rect(0, 0, 320, 470), pixVault);
        shadowOf(pixWin).setActive(true);
        shadowOf(pixWin).setFocused(true);
        // Call 1 (foregroundPackage in sensitiveOnScreen) -> null, Call 2 (ws loop in sensitiveOnScreen) -> null,
        // Call 3 (pkgs.of(w) in guardPixels) -> null, Call 4 (fetchWindowRoot(w) in guardPixels) -> pixVault!
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 3;
        try {
            pix.service.guardPixels();
            fail("guardPixels() must reject protected root returned directly by fetchWindowRoot()");
        } catch (BridgeException expected) {
            assertEquals("blocked_app", expected.code);
        }

        // 7. Fast repeated null on an app window while protected apps are configured must still omit its title.
        A11y unknown = new A11y();
        unknown.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Secret Bank", new Rect(0, 0, 320, 470), null);
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 10;
        JSONObject unknownScreen = unknown.service.captureScreen(new JSONObject());
        assertFalse("unverified app window title must be omitted when guard has protected apps",
                unknownScreen.getJSONArray("windows").getJSONObject(0).has("title"));

        // 8. guardPixels() must still detect a System UI protected notification when pkgs.of(w) returned
        //    transient null and only fetchWindowRoot(w) resolved the com.android.systemui root.
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts",
                java.util.Collections.singleton(GuardText.normalize("Your login code is 998877")));
        A11y shade = new A11y();
        Node sysRoot = Node.of(PhoneAccessibilityService.SYSTEM_UI, "android.widget.FrameLayout", 0, 0, 320, 470)
                .add(Node.of(PhoneAccessibilityService.SYSTEM_UI, "android.widget.TextView", 0, 0, 320, 40)
                        .text("Your login code is 998877"));
        shade.window(AccessibilityWindowInfo.TYPE_SYSTEM, "Notification shade", new Rect(0, 0, 320, 470), sysRoot);
        // Call 1 (sensitiveOnScreen ws loop)->null, Call 2 (guardPixels pkgs.of)->null, Call 3 (fetchWindowRoot)->sysRoot.
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 2;
        try {
            shade.service.guardPixels();
            fail("guardPixels() must use rootPkg when detecting System UI protected notifications");
        } catch (BridgeException expected) {
            assertEquals("blocked_notification", expected.code);
        } finally {
            ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts",
                    java.util.Collections.emptySet());
        }

        FlakyWindowShadow.stallMs = 0;
        FlakyWindowShadow.nullFirstCalls = 0;
    }

    @Test
    public void finishLinkKeepsReservedSettleWindowAfterWaitEnd() throws Exception {
        A11y a = new A11y();
        Node root = buttonScreen("Loaded", 100);
        AccessibilityWindowInfo win = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Target", new Rect(-40, 0, 280, 470), root);
        shadowOf(win).setActive(true);
        shadowOf(win).setFocused(true);
        shadowOf(a.service).setRootInActiveWindow(root.info);

        long t0 = SystemClock.uptimeMillis();
        AtomicBoolean settled = new AtomicBoolean(false);
        onTick = () -> {
            if (!settled.get() && SystemClock.uptimeMillis() - t0 >= 120) {
                shadowOf(win).setBoundsInScreen(new Rect(0, 0, 320, 470));
                settled.set(true);
            }
        };
        JSONObject out = new JSONObject();
        // wait end is already at t0 + 5ms, while RPC deadline still has 10s reserved for settle + capture.
        a.service.finishLink(out, a.service.snapshot(), new JSONObject("{\"settle\":\"fast\"}"),
                APP, true, t0 + 5, t0 + 10_000);
        assertTrue("finishLink must still run reserved post-appearance settle after wait end", settled.get());
        assertTrue(out.getBoolean("launched"));
        assertTrue(out.has("screen"));
    }

    @Test
    @Config(shadows = FlakyWindowShadow.class)
    public void getActiveRootFallbackDeduplicatesFocusedAppWindowAndStopsAtDeadline() {
        FlakyWindowShadow.stallMs = 0;
        A11y a = new A11y();
        AccessibilityWindowInfo focused = a.window(
                AccessibilityWindowInfo.TYPE_APPLICATION, "Focused", new Rect(0, 0, 320, 470), null);
        shadowOf(focused).setActive(true);
        shadowOf(focused).setFocused(true);
        a.window(AccessibilityWindowInfo.TYPE_APPLICATION, "Second", new Rect(0, 0, 320, 470), null);
        shadowOf(a.service).setRootInActiveWindow(null);

        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.nullFirstCalls = 10;
        ReflectionHelpers.callInstanceMethod(a.service, "getActiveRoot",
                ReflectionHelpers.ClassParameter.from(long.class, SystemClock.uptimeMillis() + 5_000));
        assertEquals("focused TYPE_APPLICATION window must not be queried twice in fallback",
                2, FlakyWindowShadow.calls.get());

        // When the first fallback call exhausts the deadline, the second window must not be queried.
        FlakyWindowShadow.calls.set(0);
        FlakyWindowShadow.stallMs = 300;
        ReflectionHelpers.callInstanceMethod(a.service, "getActiveRoot",
                ReflectionHelpers.ClassParameter.from(long.class, SystemClock.uptimeMillis() + 200));
        assertEquals("fallback must stop after deadline is exceeded", 1, FlakyWindowShadow.calls.get());
        FlakyWindowShadow.stallMs = 0;
        FlakyWindowShadow.nullFirstCalls = 0;
    }
}
