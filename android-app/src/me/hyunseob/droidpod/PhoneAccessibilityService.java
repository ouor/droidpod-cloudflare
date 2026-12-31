package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.ScreenTree.boundsJson;
import static me.hyunseob.droidpod.ScreenTree.clip;
import static me.hyunseob.droidpod.ScreenTree.isPasswordNode;
import static me.hyunseob.droidpod.ScreenTree.realText;
import static me.hyunseob.droidpod.ScreenTree.shortResId;
import static me.hyunseob.droidpod.ScreenTree.str;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.accessibilityservice.InputMethod;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.Region;
import android.hardware.HardwareBuffer;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Surface;
import android.widget.Toast;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.inputmethod.EditorInfo;
import java.text.Normalizer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;

public class PhoneAccessibilityService extends AccessibilityService {
    private static final String TAG = "DroidPod";
    public static volatile PhoneAccessibilityService instance;
    /** Package of the last window-state event. Only a fallback; see {@link #foregroundPackage}. */
    public static volatile String lastPackage = "";

    private static final int SETTLE_QUIET_MS = 220;
    private static final int SETTLE_CHURN_MS = 450;
    private static final int SETTLE_MAX_MS = 1800;
    private static final int FAST_SETTLE_QUIET_MS = 100;
    private static final int FAST_SETTLE_CHURN_MS = 200;
    private static final int FAST_SETTLE_MAX_MS = 700;
    private static final int SCROLL_SETTLE_QUIET_MS = 150;
    private static final int SCROLL_SETTLE_CHURN_MS = 320;
    private static final int SCROLL_SETTLE_MAX_MS = 700;
    private static final int FAST_SCROLL_SETTLE_QUIET_MS = 80;
    private static final int FAST_SCROLL_SETTLE_CHURN_MS = 160;
    private static final int FAST_SCROLL_SETTLE_MAX_MS = 400;
    private static final int MIN_LOOP_SETTLE_QUIET_MS = 60;
    private static final int MIN_LOOP_SETTLE_CHURN_MS = 120;
    private static final int MIN_LOOP_SETTLE_MAX_MS = 250;
    private static final int LAYOUT_POLL_MS = 90;
    private static final int LAYOUT_SAMPLE_NODES = 80;
    /** Total child inspections per layout sample (visible + invisible), bounding huge WebView/GeckoView trees. */
    private static final int LAYOUT_MAX_INSPECT = 320;
    /** Wall-clock budget per layout sample so slow Binder IPCs cannot push settle past the RPC deadline. */
    private static final long LAYOUT_SAMPLE_BUDGET_MS = 250;
    /** A window root lookup returning null after this long is treated as a Binder timeout, not an empty window. */
    private static final long SLOW_ROOT_NULL_MS = 500;
    /** A performAction() that fails only after this long may still have been delivered. */
    private static final int SLOW_ACTION_MS = 2000;
    static final int MAX_VISIT = 2000;
    static final long CAPTURE_BUDGET_MS = 2500;
    /** Loops (wait, scroll-until) stop this long before the RPC deadline so a tree still fits. */
    private static final long TREE_RESERVE_MS = 1500;
    private static final long SCROLL_LOOP_BUDGET_MS = 12000;
    private static final int WAIT_MAX_MS = 10000;
    private static final int WAIT_EVENT_GAP_MS = 32;
    /** How long an app that was gone for a moment has to stay before it counts as where a link ended. */
    private static final long GIVE_WAY_MS = 700;

    private static final int IDS_PER_GEN = 1000;
    private static final int GEN_MOD = 100000;
    private static final int GEN_BLOCK = 500;
    private static final String KEY_GEN_BASE = "tree_gen_base";

    private static final int UI_EVENT_MASK = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED
            | AccessibilityEvent.TYPE_VIEW_SCROLLED
            | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
            | AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED
            | AccessibilityEvent.TYPE_VIEW_FOCUSED
            | AccessibilityEvent.TYPE_VIEW_CLICKED
            | AccessibilityEvent.TYPE_VIEW_SELECTED;

    /** Events that indicate a window, navigation, scroll, focus or selection transition. */
    private static final int STRUCTURAL_EVENT_MASK = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED
            | AccessibilityEvent.TYPE_VIEW_SCROLLED
            | AccessibilityEvent.TYPE_VIEW_FOCUSED
            | AccessibilityEvent.TYPE_VIEW_CLICKED
            | AccessibilityEvent.TYPE_VIEW_SELECTED;

    // Capture before scanning so an event between the scan and wait cannot be lost.
    private final Object uiChange = new Object();
    private volatile long uiRevision;
    private volatile long lastUiEventAt;
    private volatile long lastStructuralEventAt;
    /** Wakes settleLayout() early when an accessibility event arrives. */
    private final Object settleLock = new Object();
    // The accessibility thread is the only writer. A window can change
    // and come back between two viewer taps, even with the same package.
    private volatile long ownerLayout;

    private volatile String lastAppPackage = "";
    private volatile AgentOverlay overlay;
    volatile BrowserPipOverlay browserPip;
    volatile BlackScreen blackScreen;
    final ControlScreenHold screenHold = new ControlScreenHold(this);
    private final VolumePause volumePause = new VolumePause();

    /** Only MainActivity's local action starts this session. Never restore it on reconnect. */
    boolean startBlackScreen() {
        if (Build.VERSION.SDK_INT < 33 || blackScreen != null || overlay == null || !canCover()) return false;
        if (browserPip != null && !browserPip.hide()) return false;
        BlackScreen screen = new BlackScreen(this);
        try {
            screen.show();
        } catch (RuntimeException unavailable) {
            BrowserDisplay.refresh();
            return false;
        }
        blackScreen = screen;
        overlay.curtainChanged();
        updateHardwarePause();
        return true;
    }

    // The curtain is intentionally excluded from windowsSafe(). Inspect only its input region here.
    boolean hasCurtainRegion(Region expected) {
        Region actual = new Region();
        for (AccessibilityWindowInfo window : getWindows()) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
                    || !AgentOverlay.WINDOW_TITLE.equals(window.getTitle())) continue;
            window.getRegionInScreen(actual);
            if (expected.equals(actual)) return true;
        }
        return false;
    }

    private boolean canCover() {
        return instance == this && BridgeState.get().serviceRunning && !Prefs.isPaused(this)
                && isScreenOn() && !isLocked() && !LockScreen.needsCredential(this)
                && !LegacyScreenCapture.consentPending() && sensitiveOnScreen() == null;
    }

    void dismissBlackScreen(BlackScreen screen) {
        closeBlackScreen(screen, false);
    }

    void closeBlackScreen(BlackScreen screen, boolean restoreIndicator) {
        if (screen == null || screen != blackScreen) return;
        if (Looper.myLooper() != getMainLooper()) {
            new Handler(getMainLooper()).post(() -> closeBlackScreen(screen, restoreIndicator));
            return;
        }
        blackScreen = null;
        screen.remove();
        if (overlay != null) {
            if (restoreIndicator) overlay.curtainChanged();
            else overlay.hideNow();
        }
        updateHardwarePause();
        BrowserDisplay.refresh();
    }

    static void dismissBlackScreenNow() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.dismissBlackScreen(ax.blackScreen);
    }

    long ownerLayout() {
        return ownerLayout;
    }

    // A click alone does not mean the app has changed its contents. Listen
    // before dispatch so a fast app cannot beat the gesture completion callback.
    // No node, text, or accessibility event is retained.
    static final class OwnerUpdate {
        final int window;
        final long since = SystemClock.uptimeMillis();
        final CountDownLatch changed = new CountDownLatch(1);
        long until;

        OwnerUpdate(int window) {
            this.window = window;
        }

        void observe(AccessibilityEvent event, int type) {
            if (event.getEventTime() < since) return;
            if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                    || (event.getWindowId() == window && (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
                    || type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED || type == AccessibilityEvent.TYPE_VIEW_SCROLLED
                    || type == AccessibilityEvent.TYPE_VIEW_SELECTED))) {
                changed.countDown();
            }
        }
    }

    private volatile OwnerUpdate ownerUpdate;

    OwnerUpdate watchOwnerTap(int window) {
        return ownerUpdate = new OwnerUpdate(window);
    }

    void clearOwnerUpdate() {
        OwnerUpdate update = ownerUpdate;
        ownerUpdate = null;
        if (update != null) update.changed.countDown();
    }

    // Only a due stream capture waits. The input RPC and an outstanding
    // platform cooldown never wait for a UI event or restart this timeout.
    void awaitOwnerUpdate(long deadline) throws InterruptedException {
        OwnerUpdate update = ownerUpdate;
        if (update == null) return;
        try {
            long remaining = Math.min(update.until, deadline) - SystemClock.uptimeMillis();
            if (remaining > 0) update.changed.await(remaining, TimeUnit.MILLISECONDS);
        } finally {
            clearOwnerUpdate();
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        dismissBlackScreen(blackScreen);
        super.onServiceConnected();
        PhoneAccessibilityService previous = instance;
        if (previous != null) previous.removeBrowserPip();
        instance = this;
        Diagnostics.record(this, Diagnostics.Event.ACCESS_CONNECTED);
        BridgeService.accessibilityChanged();
        updateHardwarePause();
        overlay = new AgentOverlay(this);
        if (Build.VERSION.SDK_INT >= 29) {
            browserPip = new BrowserPipOverlay(this);
            browserPip.refresh();
        }
        // Loads the pairing code so it is redacted from the first tree on.
        Prefs.getPairingCode(this);
        // The system rebinds this service after boot, app updates and process
        // death, which makes it the most dependable place to bring the bridge back.
        if (!BridgeState.get().serviceRunning) {
            BridgeService.ensureStarted(this);
        }
    }

    void updateHardwarePause() {
        boolean enabled = blackScreen != null || Prefs.hardwarePauseEnabled(this);
        // A global shortcut can span either edge of the session.
        if (!enabled) volumePause.reset();
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) return;
        int flag = AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
        if (enabled == ((info.flags & flag) != 0)) return;
        info.flags = enabled ? info.flags | flag : info.flags & ~flag;
        setServiceInfo(info);
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        // Never consume a key. Ignore all other key codes without storing or logging them.
        if (event.getKeyCode() != KeyEvent.KEYCODE_VOLUME_DOWN
                || (blackScreen == null && !Prefs.hardwarePauseEnabled(this))) {
            return false;
        }
        int action = event.getAction();
        if (action != KeyEvent.ACTION_DOWN && action != KeyEvent.ACTION_UP) return false;
        if (volumePause.press(event.getDeviceId(), action == KeyEvent.ACTION_DOWN, event.getEventTime(),
                event.isCanceled() || event.getRepeatCount() != 0)) {
            BridgeService.setPaused(this, true);
            Toast.makeText(this, R.string.toast_hardware_paused, Toast.LENGTH_SHORT).show();
        }
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        OwnerUpdate update = ownerUpdate;
        if (update != null) update.observe(event, type);
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED
                || type == AccessibilityEvent.TYPE_VIEW_SCROLLED || isStructuralContentChange(type, event)) {
            ownerLayout++;
        }
        if ((type & UI_EVENT_MASK) != 0) {
            long t = SystemClock.uptimeMillis();
            lastUiEventAt = t;
            if ((type & STRUCTURAL_EVENT_MASK) != 0 || isStructuralContentChange(type, event)) {
                lastStructuralEventAt = t;
            }
            synchronized (settleLock) {
                settleLock.notifyAll();
            }
        }
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            String pkg = event.getPackageName() == null ? null : event.getPackageName().toString();
            // The activity that opens the lock screen is gone in a moment; it is not an app anybody is in.
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && pkg != null
                    && !LockScreenActivity.class.getName().equals(str(event.getClassName()))) {
                lastPackage = pkg;
            }
            // An app can appear and disappear between RPCs, even without a screen hold.
            if (images.size() > 0 && Prefs.sensitiveGuardEnabled(this)) {
                if (Prefs.sensitiveApps(this).covers(pkg)) {
                    clearScreenshots();
                } else if (type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || pkg == null) {
                    sensitiveOnScreen();
                }
            }
            // A protected secondary window can appear without changing the foreground package.
            screenHold.checkWindow(pkg);
            if (browserPip != null) browserPip.windowsChanged(pkg);
            if (blackScreen != null && (!canCover()
                    || (Prefs.sensitiveGuardEnabled(this) && Prefs.sensitiveApps(this).covers(pkg)))) {
                dismissBlackScreen(blackScreen);
            }
        }
        if ((type & UI_EVENT_MASK) != 0) {
            synchronized (uiChange) {
                uiRevision++;
                uiChange.notifyAll();
            }
        }
    }

    private static boolean isStructuralContentChange(int type, AccessibilityEvent event) {
        if (type != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || Build.VERSION.SDK_INT < 28) return false;
        int changes = event.getContentChangeTypes();
        return (changes & (AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_APPEARED
                | AccessibilityEvent.CONTENT_CHANGE_TYPE_PANE_DISAPPEARED)) != 0;
    }

    @Override
    public void onInterrupt() {
        dismissBlackScreen(blackScreen);
        screenHold.cancel();
        LegacyScreenCapture.release(this);
        volumePause.reset();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        if (browserPip != null) browserPip.resize();
    }

    private void removeBrowserPip() {
        if (browserPip != null) browserPip.hide();
        browserPip = null;
    }

    private void disconnected(Diagnostics.Event event) {
        removeBrowserPip();
        dismissBlackScreen(blackScreen);
        volumePause.reset();
        Diagnostics.record(this, event);
        // A late destroy of an old instance must not invalidate the new connection.
        if (instance != this) return;
        instance = null;
        BridgeService.accessibilityChanged();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        disconnected(Diagnostics.Event.ACCESS_UNBOUND);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        disconnected(Diagnostics.Event.ACCESS_DESTROYED);
        currentEditor = null;
        clearScreenshots();
        screenHold.cancel();
        LegacyScreenCapture.release(this);
        super.onDestroy();
        if (overlay != null) {
            overlay.destroy();
            overlay = null;
        }
    }

    // ---------------------------------------------------------------- overlay

    AgentOverlay browserOverlay() {
        return blackScreen == null && Prefs.showOverlayEnabled(this) && !LegacyScreenCapture.consentPending()
                && sensitiveOnScreen() == null ? overlay : null;
    }

    public void overlayActionStart(String callerName, String action) {
        AgentOverlay ov = overlay;
        if (ov != null && (blackScreen != null || Prefs.showOverlayEnabled(this))) {
            ov.onActionStart(callerName, action);
        }
    }

    public void overlayActionEnd(long leaseTtlMs) {
        AgentOverlay ov = overlay;
        if (ov != null) {
            ov.onActionEnd(leaseTtlMs);
        }
    }

    public void hideOverlay() {
        dismissBlackScreen(blackScreen);
        hideIndicator();
    }

    void hideIndicator() {
        AgentOverlay ov = overlay;
        if (ov != null) ov.hideNow();
    }

    /** The client gave the screen up: the indicator fades and the display may sleep again. */
    void endControl() {
        screenHold.cancel();
        overlayActionEnd(1);
    }

    static void releaseScreenHold() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.screenHold.cancel();
    }

    public static void hideOverlayNow() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.hideOverlay();
    }

    static void clearScreenshotsNow() {
        PhoneAccessibilityService ax = instance;
        if (ax != null) ax.clearScreenshots();
    }

    /**
     * Glides the agent cursor to a point and optionally waits for it to arrive,
     * so the input that follows lands as the pointer does. Adds at most
     * AgentOverlay.GLIDE_CAP_MS and nothing at all while the control indicator
     * is off, not showing, or when waitForArrival is false. Called on the RPC
     * thread with inputLock held; the wait is a bounded sleep that takes no
     * other lock.
     *
     * Always re-runs pause and sensitive-screen checks right before the input
     * goes out, even when the cursor did not block (e.g. fast/none settle or
     * selector lookup time).
     */
    private void aimCursor(int x, int y, boolean waitForArrival) throws BridgeException {
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) {
            if (waitForArrival) {
                ov.glideTo(x, y);
            } else {
                ov.moveTo(x, y);
            }
        }
        recheckScreen();
    }

    /** aimCursor for a whole node: its centre, or wherever in it the cursor already rests. */
    private void aimCursorAt(AccessibilityNodeInfo node, boolean keepIfInside, boolean waitForArrival)
            throws BridgeException {
        AgentOverlay ov = overlay;
        if (ov != null && node != null && Prefs.showOverlayEnabled(this)) {
            Rect r = visibleBounds(node);
            if (r != null) {
                if (waitForArrival) {
                    if (keepIfInside) ov.glideInto(r);
                    else ov.glideTo(r.centerX(), r.centerY());
                } else if (keepIfInside) {
                    ov.moveInto(r);
                } else {
                    ov.moveTo(r.centerX(), r.centerY());
                }
            }
        }
        recheckScreen();
    }

    private static boolean waitCursor(SettleMode mode) {
        return mode == SettleMode.NORMAL;
    }

    private void recheckScreen() throws BridgeException {
        if (Prefs.isPaused(this)) {
            clearScreenshots();
            throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
        }
        guardScreen(true);
    }

    /** The part of a node that is on screen, or null when there is too little to point at. */
    private Rect visibleBounds(AccessibilityNodeInfo node) {
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        int[] size = screenSize();
        if (!r.intersect(0, 0, size[0], size[1]) || r.width() < 4 || r.height() < 4) return null;
        return r;
    }

    /** The cursor presses at a point for as long as the real contact lasts. */
    private void cursorPress(int x, int y, long holdMs) {
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) ov.press(x, y, holdMs);
    }

    /** A click or long click delivered as a node action: press at the node's centre. */
    private void cursorPressNode(AccessibilityNodeInfo node, boolean longClick) {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r != null) ov.press(r.centerX(), r.centerY(), longClick ? AgentOverlay.NODE_LONG_HOLD_MS : TAP_MS);
    }

    private void cursorDrag(int x1, int y1, int x2, int y2, long durationMs) {
        AgentOverlay ov = overlay;
        if (ov != null && Prefs.showOverlayEnabled(this)) ov.drag(x1, y1, x2, y2, durationMs);
    }

    /** A scroll delivered as a node action has no finger path; the cursor nudges the way it went. */
    private void cursorNudgeNode(AccessibilityNodeInfo node, String dir) {
        AgentOverlay ov = overlay;
        if (ov == null || node == null || !Prefs.showOverlayEnabled(this)) return;
        Rect r = visibleBounds(node);
        if (r == null) return;
        int dx = "left".equals(dir) ? -1 : "right".equals(dir) ? 1 : 0;
        int dy = "up".equals(dir) ? -1 : "down".equals(dir) ? 1 : 0;
        ov.nudge(r.centerX(), r.centerY(), dx, dy);
    }

    // ---------------------------------------------------------------- small helpers

    private static long now() {
        return SystemClock.uptimeMillis();
    }

    // An event only brings the next guarded scan forward. Coalesce bursts and
    // keep the original polling deadline for apps that never send an event.
    private void awaitRescan(long revision, long earliest, long fallback) throws InterruptedException {
        synchronized (uiChange) {
            while (true) {
                long next = revision == uiRevision ? fallback : Math.min(earliest, fallback);
                long left = next - now();
                if (left <= 0) return;
                uiChange.wait(left);
            }
        }
    }

    private static void sleep(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** Waits up to ms, but wakes as soon as an accessibility event arrives. */
    private void awaitUi(long ms) {
        if (ms <= 0) return;
        synchronized (settleLock) {
            try {
                settleLock.wait(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static Set<String> keys(String... names) {
        return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(names)));
    }

    private static final Set<String> SELECTOR_BASE_KEYS = keys(
            "text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable");
    private static final Set<String> SELECTOR_KEYS = keys(
            "text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index");
    private static final Set<String> TYPE_SELECTOR_HINT_KEYS = keys(
            "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index");
    private static final Set<String> GET_TREE_KEYS = keys("format", "only_interactive", "max_nodes", "settle");
    private static final Set<String> READ_TEXT_KEYS = keys(
            "node_id", "text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable",
            "within", "index", "take", "max_text_len");
    private static final Set<String> FIND_KEYS = keys(
            "text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index", "max", "settle");
    private static final Set<String> CLICK_KEYS = keys(
            "node_id", "target", "text", "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within", "index",
            "x", "y", "coord_space", "screenshot_id", "raw", "long_click", "double_click",
            "return_screenshot", "return_tree", "settle");
    private static final Set<String> DRAG_KEYS = keys(
            "from_node_id", "from", "x1", "y1", "to_node_id", "to", "x2", "y2",
            "coord_space", "screenshot_id", "hold_ms", "duration_ms",
            "return_screenshot", "return_tree", "settle");
    private static final Set<String> PINCH_KEYS = keys(
            "scale", "node_id", "center_x", "center_y", "coord_space", "screenshot_id",
            "duration_ms", "return_screenshot", "return_tree", "settle");
    private static final Set<String> KEY_KEYS = keys("key", "repeat", "return_tree", "settle");
    private static final Set<String> TYPE_KEYS = keys(
            "text", "node_id", "target", "append", "ime_fallback", "submit", "return_tree", "settle");
    private static final Set<String> SCROLL_KEYS = keys(
            "direction", "node_id", "until_text", "exact", "max_scrolls",
            "x1", "y1", "x2", "y2", "duration_ms", "coord_space", "screenshot_id", "return_tree", "settle");
    private static final Set<String> WAIT_KEYS = keys(
            "text", "text_gone", "exact", "package", "desc", "hint", "text_regex", "res_id", "class",
            "editable", "clickable", "within", "timeout_ms", "return_tree", "settle");
    private static final Set<String> READ_LIST_KEYS = keys(
            "direction", "max_scrolls", "max_items", "within", "item_res_id",
            "stop_on_text", "exact", "stop_regex", "group_selector", "return_tree", "settle");
    private static final Set<String> GLOBAL_ACTION_KEYS = keys("action", "return_tree", "settle");

    static boolean hasValue(JSONObject p, String key) {
        return p != null && p.has(key) && !p.isNull(key);
    }

    // The public contract is enforced in Go before the lease or RPC. Check
    // the sealed request again before optString/optBoolean can coerce a value.
    private static void validateOption(JSONObject p, String key, boolean input, String context)
            throws BridgeException {
        Object v = p.opt(key);
        boolean valid;
        switch (key) {
            case "grid": case "only_interactive": case "editable": case "clickable":
            case "raw": case "long_click": case "double_click": case "return_tree": case "return_screenshot":
            case "append": case "ime_fallback": case "submit": case "exact": case "allow_deep_link":
            case "only_replyable": case "allow_duplicate":
                strictBool(p, key, input);
                return;
            case "node_id": case "from_node_id": case "to_node_id":
            case "width": case "height":
                valid = strictInt(p, key, input) > 0;
                break;
            case "index": case "x": case "y": case "x1": case "y1": case "x2": case "y2":
            case "center_x": case "center_y":
                valid = strictInt(p, key, input) >= 0;
                break;
            case "max_text_len": case "max_nodes": case "max": case "limit": case "max_scrolls": case "max_items":
            case "duration_ms": case "hold_ms": case "repeat": case "timeout_ms":
            case "max_width": case "quality": case "grid_step":
                strictInt(p, key, input);
                return;
            case "scale": case "zoom":
                valid = v instanceof Number;
                break;
            case "crop":
                valid = v instanceof JSONObject;
                break;
            case "target": case "from": case "to": case "within": case "group_selector":
                valid = v instanceof JSONObject || (v instanceof String && !Selector.blank((String) v));
                break;
            case "text":
                valid = v instanceof String && ("phone.type".equals(context) || "phone.clipboard".equals(context)
                        || !Selector.blank((String) v));
                break;
            case "query": case "package_filter": case "app":
                valid = v instanceof String;
                break;
            case "message": case "text_regex": case "stop_regex":
                valid = v instanceof String && !((String) v).isEmpty();
                break;
            case "res_id": case "item_res_id":
                valid = v instanceof String && !Selector.blank(((String) v).trim().replaceFirst("^#", ""));
                break;
            default:
                valid = v instanceof String && !Selector.blank((String) v);
        }
        if (!valid) {
            String msg = "Invalid " + context + "." + key + ".";
            throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
        }
    }

    static void validateOptions(JSONObject p, Set<String> allowed, boolean input, String context,
            Set<String> targetHintKeys) throws BridgeException {
        if (p == null) return;
        List<String> unknown = null;
        boolean hintTarget = false;
        java.util.Iterator<String> it = p.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (RpcDispatcher.PARAM_CALLER_ID.equals(k)) continue;
            if (allowed.contains(k)) {
                validateOption(p, k, input, context);
                continue;
            }
            if (unknown == null) unknown = new ArrayList<>();
            unknown.add(k);
            if (targetHintKeys != null && targetHintKeys.contains(k)) hintTarget = true;
        }
        if (unknown != null) {
            Collections.sort(unknown);
            StringBuilder msg = new StringBuilder("Unknown argument");
            if (unknown.size() > 1) msg.append('s');
            msg.append(" for ").append(context).append(": ");
            for (int i = 0; i < unknown.size(); i++) {
                if (i > 0) msg.append(", ");
                msg.append(unknown.get(i));
            }
            msg.append('.');
            if (hintTarget) msg.append(" Put selector keys inside target: {...}.");
            throw input ? BridgeException.notSent("invalid_args", msg.toString())
                    : BridgeException.failed("invalid_args", msg.toString());
        }
    }

    static Integer strictInt(JSONObject p, String key, boolean input) throws BridgeException {
        if (!p.has(key)) return null;
        Object v = p.opt(key);
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isFinite(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE && d == Math.rint(d)) {
                return (int) d;
            }
        }
        String msg = key + " must be an integer.";
        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
    }

    static Boolean strictBool(JSONObject p, String key, boolean input) throws BridgeException {
        if (p == null || !p.has(key)) return null;
        Object v = p.opt(key);
        if (v instanceof Boolean) return (Boolean) v;
        String msg = key + " must be a boolean.";
        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
    }

    private static String optStr(JSONObject p, String key) {
        if (!p.has(key) || p.isNull(key)) return null;
        String s = p.optString(key, "");
        return s.isEmpty() ? null : s;
    }

    /**
     * A text to look for (wait text, until_text, stop_on_text): null when
     * not given, invalid_args when it shows nothing (only spaces or
     * zero-width characters), since it would then match every text.
     */
    private static String optQuery(JSONObject p, String key, boolean input) throws BridgeException {
        String s = optStr(p, key);
        if (s == null || !Selector.blank(s)) return s;
        String msg = key + " is blank: give a text with at least one visible character.";
        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    enum SettleMode { NORMAL, FAST, NONE }

    static boolean hasExplicitSettle(JSONObject p) {
        return p != null && p.has("settle") && !p.isNull("settle");
    }

    static SettleMode parseSettle(JSONObject p, boolean input) throws BridgeException {
        if (!hasExplicitSettle(p)) return SettleMode.NORMAL;
        Object raw = p.opt("settle");
        if (!(raw instanceof String)) {
            String msg = "settle must be normal, fast or none.";
            throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
        }
        String s = (String) raw;
        switch (s) {
            case "normal":
                return SettleMode.NORMAL;
            case "fast":
                return SettleMode.FAST;
            case "none":
                return SettleMode.NONE;
            default:
                String msg = "settle must be normal, fast or none.";
                throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
        }
    }

    private void refreshCache() {
        // Without this the client-side node cache can still answer with the
        // pre-action state right after an input.
        if (Build.VERSION.SDK_INT >= 33) {
            Diagnostics.RpcTrace trace = Diagnostics.currentRpc();
            if (trace != null) trace.clearCacheCalls++;
            try {
                clearCache();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * Window ids and bounds, or null while an active/focused window is still
     * sliding onto the screen: mid-transition it reports bounds partly off
     * screen, and every node under it inherits the offset.
     */
    private String windowsSignature() {
        return windowsSignature(Long.MAX_VALUE);
    }

    private String windowsSignature(long deadline) {
        int[] size = screenSize();
        StringBuilder sb = new StringBuilder();
        Rect b = new Rect();
        for (AccessibilityWindowInfo w : windowsSafe(deadline)) {
            w.getBoundsInScreen(b);
            if ((w.isActive() || w.isFocused())
                    && (b.left < 0 || b.top < 0 || b.right > size[0] || b.bottom > size[1])) {
                return null;
            }
            sb.append(w.getId()).append(':').append(b.flattenToString()).append(';');
        }
        return sb.toString();
    }

    /**
     * Window bounds plus a BFS sample of visible node bounds and child counts
     * in the active window, paired with the last structural event timestamp.
     * Bottom sheets and modal dialogs often keep a full-screen Window while
     * animating an inner container's translationY; sampling the active tree
     * detects those slides even when no accessibility events fire during the
     * property animation. Continuous content-only churn (timers, progress bars,
     * live tickers) leaves the signature unchanged once geometry settles.
     */
    private String layoutSignature() {
        return layoutSignature(Long.MAX_VALUE);
    }

    private static int hashLayoutNode(int hash, AccessibilityNodeInfo n, Rect b) {
        n.getBoundsInScreen(b);
        hash = 31 * hash + b.left;
        hash = 31 * hash + b.top;
        hash = 31 * hash + b.right;
        hash = 31 * hash + b.bottom;
        return 31 * hash + n.getChildCount();
    }

    private String layoutSignature(long sampleDeadline) {
        long limit = Math.min(now() + LAYOUT_SAMPLE_BUDGET_MS, sampleDeadline);
        String winSig = windowsSignature(limit);
        if (winSig == null) return null;
        StringBuilder sb = new StringBuilder(winSig);
        AccessibilityNodeInfo root = now() < limit ? getActiveRoot(limit) : null;
        int inspected = 0;
        boolean capped = now() >= limit;
        if (root != null) {
            Rect b = new Rect();
            int hash = hashLayoutNode(17, root, b);
            int sampled = 1;
            // Nodes that are only passed through (Visibility), counted apart so that they never thin the sample.
            int opened = 0;
            ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
            q.add(root);
            while (!q.isEmpty() && sampled < LAYOUT_SAMPLE_NODES && inspected < LAYOUT_MAX_INSPECT && now() < limit) {
                AccessibilityNodeInfo n = q.poll();
                int cc = n.getChildCount();
                for (int i = 0; i < cc && sampled < LAYOUT_SAMPLE_NODES; i++) {
                    if (inspected >= LAYOUT_MAX_INSPECT || now() >= limit) {
                        capped = true;
                        break;
                    }
                    inspected++;
                    AccessibilityNodeInfo c = n.getChild(i);
                    if (c == null) continue;
                    if (c.isVisibleToUser()) {
                        sampled++;
                        hash = hashLayoutNode(hash, c, b);
                        q.add(c);
                    } else if (opened < LAYOUT_SAMPLE_NODES && Visibility.opens(n, c)) {
                        opened++;
                        q.add(c);
                    }
                }
            }
            sb.append("r:").append(root.getWindowId()).append(':').append(sampled).append(':').append(hash);
        }
        Diagnostics.RpcTrace trace = Diagnostics.currentRpc();
        if (trace != null) {
            trace.layoutInspected += inspected;
            if (capped) trace.layoutCapped++;
        }
        sb.append(":s").append(lastStructuralEventAt);
        return sb.toString();
    }

    /**
     * Waits for the screen to settle after an input (or when a read sees recent
     * activity), unifying event-quiet waiting with structural layout stability
     * so a static screen never pays a second wait and continuous content-only
     * updates (timers, spinners, live feeds) exit once structure stops moving.
     */
    private void settleLayout(long actionAt, int quietMs, int churnSettleMs, int maxMs, boolean checkLayout) {
        settleLayout(actionAt, quietMs, churnSettleMs, maxMs, checkLayout, Long.MAX_VALUE);
    }

    private void settleLayout(long actionAt, int quietMs, int churnSettleMs, int maxMs, boolean checkLayout,
            long rpcDeadline) {
        long start = now();
        int pollMs = quietMs > 0 ? Math.min(LAYOUT_POLL_MS, Math.max(40, quietMs / 2)) : LAYOUT_POLL_MS;
        long minEnd = checkLayout ? start + Math.max(quietMs, pollMs * 2L + 40L) : start;
        long end = Math.max(actionAt + maxMs, minEnd);
        if (rpcDeadline < Long.MAX_VALUE) {
            end = Math.min(end, Math.max(start, rpcDeadline));
        }
        String prevSig = null;
        long prevSampleAt = Long.MIN_VALUE;
        boolean layoutStable = !checkLayout;
        boolean refreshed = false;
        boolean sleptForLayout = false;

        try {
            while (true) {
                long t = now();
                long quietFor = t - Math.max(lastUiEventAt, actionAt);
                long structuralQuietFor = t - Math.max(lastStructuralEventAt, actionAt);
                boolean allQuiet = quietFor >= quietMs;
                boolean churnSettled = structuralQuietFor >= quietMs && (t - actionAt) >= churnSettleMs;

                boolean readyToSample = checkLayout && t < end
                        && (allQuiet || churnSettled || (t - actionAt) >= Math.max(0, quietMs - pollMs));
                if (readyToSample) {
                    boolean spaced = prevSampleAt == Long.MIN_VALUE
                            || (t - prevSampleAt) >= pollMs
                            || sleptForLayout;
                    if (spaced) {
                        refreshCache();
                        refreshed = true;
                        String sig = layoutSignature(end);
                        layoutStable = prevSampleAt != Long.MIN_VALUE && sig != null && sig.equals(prevSig);
                        prevSig = sig;
                        prevSampleAt = now();
                        sleptForLayout = false;
                    } else if ((allQuiet || churnSettled) && layoutStable) {
                        refreshCache();
                        refreshed = true;
                        String sig = layoutSignature(end);
                        if (sig == null || !sig.equals(prevSig)) {
                            layoutStable = false;
                            prevSig = sig;
                            prevSampleAt = now();
                        }
                    }
                }

                long after = now();
                if ((allQuiet || churnSettled) && layoutStable) {
                    if (!refreshed) refreshCache();
                    return;
                }
                if (after >= end) {
                    if (!refreshed) refreshCache();
                    return;
                }

                long sleepMs;
                boolean layoutWait;
                if (allQuiet || churnSettled) {
                    long sinceSample = prevSampleAt == Long.MIN_VALUE ? 0 : Math.max(0, after - prevSampleAt);
                    sleepMs = Math.max(15, pollMs - sinceSample);
                    layoutWait = true;
                } else {
                    long untilQuiet = quietMs - quietFor;
                    long untilChurn = Math.max(quietMs - structuralQuietFor, churnSettleMs - (after - actionAt));
                    long nextEventGoal = Math.min(untilQuiet, untilChurn);
                    long untilSampleStart = checkLayout && prevSampleAt == Long.MIN_VALUE
                            ? Math.max(0, quietMs - pollMs) - (after - actionAt)
                            : Long.MAX_VALUE;
                    long nextGoal = untilSampleStart > 0 ? Math.min(nextEventGoal, untilSampleStart) : nextEventGoal;
                    sleepMs = Math.min(45, Math.max(15, nextGoal));
                    layoutWait = false;
                }
                sleepMs = Math.min(sleepMs, Math.max(1, end - after));
                refreshed = false;
                long waitStart = now();
                awaitUi(sleepMs);
                // An accessibility event wakes awaitUi() early; only a wait that ran
                // its full interval earns a spaced sample, so a text-only wake cannot
                // count two back-to-back samples as one poll interval apart.
                sleptForLayout = layoutWait && (now() - waitStart) >= sleepMs;
            }
        } finally {
            Diagnostics.RpcTrace trace = Diagnostics.currentRpc();
            if (trace != null) trace.steadyMs += Math.max(0L, now() - start);
        }
    }

    private void settleForAction(long actionAt, SettleMode mode, boolean checkLayout) {
        settleForAction(actionAt, mode, checkLayout, Long.MAX_VALUE);
    }

    private void settleForAction(long actionAt, SettleMode mode, boolean checkLayout, long rpcDeadline) {
        if (mode == SettleMode.NONE) {
            if (checkLayout) refreshCache();
            return;
        }
        if (mode == SettleMode.FAST) {
            settleLayout(actionAt, FAST_SETTLE_QUIET_MS, FAST_SETTLE_CHURN_MS, FAST_SETTLE_MAX_MS, checkLayout, rpcDeadline);
        } else {
            settleLayout(actionAt, SETTLE_QUIET_MS, SETTLE_CHURN_MS, SETTLE_MAX_MS, checkLayout, rpcDeadline);
        }
    }

    private void settleScrollStep(long actionAt, SettleMode mode, boolean loop) {
        settleScrollStep(actionAt, mode, loop, Long.MAX_VALUE);
    }

    private void settleScrollStep(long actionAt, SettleMode mode, boolean loop, long rpcDeadline) {
        if (mode == SettleMode.NONE) {
            if (loop) {
                settleLayout(actionAt, MIN_LOOP_SETTLE_QUIET_MS, MIN_LOOP_SETTLE_CHURN_MS, MIN_LOOP_SETTLE_MAX_MS,
                        false, rpcDeadline);
            } else {
                refreshCache();
            }
            return;
        }
        if (mode == SettleMode.FAST) {
            settleLayout(actionAt, FAST_SCROLL_SETTLE_QUIET_MS, FAST_SCROLL_SETTLE_CHURN_MS, FAST_SCROLL_SETTLE_MAX_MS,
                    true, rpcDeadline);
        } else {
            settleLayout(actionAt, SCROLL_SETTLE_QUIET_MS, SCROLL_SETTLE_CHURN_MS, SCROLL_SETTLE_MAX_MS,
                    true, rpcDeadline);
        }
    }

    public boolean isScreenOn() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isInteractive();
    }

    public boolean isLocked() {
        return LockScreen.isShowing(this);
    }

    /**
     * Puts away a lock screen that asks for no credential; true when none is
     * left. Where a vendor's system does not let an app show over the lock
     * screen, Android is never asked, so this swipes it up as a person would.
     */
    boolean openLockScreen() throws BridgeException {
        if (LockScreen.dismiss(this)) return true;
        if (!canSwipeLockScreen()) return !LockScreen.isShowing(this);
        int[] size = screenSize();
        swipe(size[0] / 2, size[1] * 4 / 5, size[0] / 2, size[1] / 5, 250);
        return LockScreen.waitGone(this, 1000);
    }

    /**
     * Whether a swipe would reach a lock screen that asks for nothing, and
     * nothing else. Android calls the lock screen showing while an incoming
     * call or an alarm covers it, and a swipe could answer that one; only the
     * windows tell. It hides every other app window.
     */
    private boolean canSwipeLockScreen() {
        refreshCache();
        try {
            recheckScreen();
        } catch (BridgeException refused) {
            return false;
        }
        List<AccessibilityWindowInfo> ws = windowsSafe();
        for (AccessibilityWindowInfo w : ws) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) return false;
        }
        return !ws.isEmpty() && LockScreen.isShowing(this) && !LockScreen.needsCredential(this);
    }

    boolean sendIdleHome() {
        return performGlobalAction(GLOBAL_ACTION_HOME);
    }

    // A cached foreground package may outlive the window. Require a live,
    // focused launcher with no second app, keyboard or overlay above it.
    boolean onlyHomeVisible(String home, long deadline) {
        refreshCache();
        boolean found = false;
        WindowPackages packages = new WindowPackages(deadline);
        Rect bounds = new Rect();
        int[] size = screenSize();
        Rect display = new Rect(0, 0, size[0], size[1]);
        for (AccessibilityWindowInfo w : windowsSafe(deadline)) {
            w.getBoundsInScreen(bounds);
            // A dismissed keyboard can remain in the window list below the display.
            if (!bounds.isEmpty() && !Rect.intersects(display, bounds) && !w.isActive() && !w.isFocused()) continue;
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                if (found || !w.isActive() || !w.isFocused() || !home.equals(packages.of(w))
                        || !Rect.intersects(display, bounds)) return false;
                found = true;
            } else if (w.getType() != AccessibilityWindowInfo.TYPE_SYSTEM || w.isActive() || w.isFocused()
                    || !SYSTEM_UI.equals(packages.of(w)) || !isSystemBar(bounds, display)) {
                return false;
            }
        }
        return found && now() < deadline;
    }

    private static boolean isSystemBar(Rect bar, Rect display) {
        if (bar.isEmpty() || !display.contains(bar)) return false;
        // Status bars span the top. Gesture handles can be shorter and centered on an edge.
        if (bar.top == 0 && bar.width() == display.width()) return bar.height() <= display.height() / 8;
        if (bar.bottom == display.bottom && bar.width() > bar.height()) {
            return bar.height() <= display.height() / 8 && bar.contains(display.centerX(), bar.top);
        }
        return (bar.left == 0 || bar.right == display.right) && bar.height() > bar.width()
                && bar.width() <= display.width() / 8 && bar.contains(bar.left, display.centerY());
    }

    private int displayRotation() {
        try {
            DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display d = dmgr == null ? null : dmgr.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) return d.getRotation();
        } catch (Exception ignored) {
        }
        return Surface.ROTATION_0;
    }

    Screenshot.ScreenContext screenContext() {
        int[] size = screenSize();
        Snapshot snap = snapshot();
        return new Screenshot.ScreenContext(size[0], size[1], displayRotation(), snap.fgPkg, snap.windowId);
    }

    private int[] screenSize() {
        DisplayMetrics dm = new DisplayMetrics();
        try {
            DisplayManager dmgr = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
            Display d = dmgr == null ? null : dmgr.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                d.getRealMetrics(dm);
                if (dm.widthPixels > 0 && dm.heightPixels > 0) return new int[] {dm.widthPixels, dm.heightPixels};
            }
        } catch (Exception ignored) {
        }
        dm = getResources().getDisplayMetrics();
        return new int[] {dm.widthPixels, dm.heightPixels};
    }

    /**
     * Rejects UI input that cannot land: screen off, or the keyguard is up.
     * A keyguard that asks for no credential can still be swiped away, so
     * coordinate swipes pass allowInsecureKeyguard.
     */
    void guardInput(boolean allowInsecureKeyguard) throws BridgeException {
        if (!isScreenOn()) {
            throw BridgeException.notSent("screen_off", "The screen is off.");
        }
        if (LockScreen.isShowing(this)) {
            if (allowInsecureKeyguard && !LockScreen.needsCredential(this)) return;
            throw LockScreen.refusal(this);
        }
    }

    // ---------------------------------------------------------------- windows

    private static boolean isOwnOverlay(AccessibilityWindowInfo w, long deadline) {
        if (w.getType() != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return false;
        String title = str(w.getTitle());
        if (AgentOverlay.WINDOW_TITLE.equals(title) || BrowserPipOverlay.WINDOW_TITLE.equals(title)) return true;
        if (now() >= deadline) return true;
        return BridgeService.PACKAGE.equals(windowPackage(w));
    }

    private List<AccessibilityWindowInfo> windowsSafe() {
        return windowsSafe(Long.MAX_VALUE);
    }

    private List<AccessibilityWindowInfo> windowsSafe(long deadline) {
        if (now() >= deadline) return Collections.emptyList();
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            if (ws == null || ws.isEmpty()) return Collections.emptyList();
            List<AccessibilityWindowInfo> filtered = new ArrayList<>(ws.size());
            for (AccessibilityWindowInfo w : ws) {
                if (!isOwnOverlay(w, deadline)) filtered.add(w);
            }
            return filtered;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private AccessibilityNodeInfo getActiveRoot() {
        return getActiveRoot(Long.MAX_VALUE);
    }

    private AccessibilityNodeInfo getActiveRoot(long deadline) {
        return getActiveRoot(deadline, true);
    }

    private AccessibilityNodeInfo getActiveRoot(long deadline, boolean allowUnfocusedFallback) {
        if (now() >= deadline) return null;
        Diagnostics.RpcTrace trace = Diagnostics.currentRpc();
        if (trace != null) trace.rootCalls++;
        long activeStart = now();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null && trace != null) {
            trace.rootNulls++;
            if (now() - activeStart >= SLOW_ROOT_NULL_MS) trace.slowRootNulls++;
        }
        // A tap can briefly make one of our touchable overlays the active window.
        if (root != null && !BROWSER_PRIVATE_ID.equals(root.getViewIdResourceName())
                && (blackScreen == null || !BridgeService.PACKAGE.contentEquals(str(root.getPackageName())))) {
            return root;
        }
        if (now() >= deadline) return null;
        List<AccessibilityWindowInfo> windows = windowsSafe(deadline);
        Set<AccessibilityWindowInfo> tried = Collections.newSetFromMap(new IdentityHashMap<>());
        // 1. Focused window (covers dialogs/popups)
        for (AccessibilityWindowInfo w : windows) {
            if (now() >= deadline) return null;
            if (w.isFocused() && tried.add(w)) {
                AccessibilityNodeInfo r = fetchWindowRoot(w);
                if (r != null) return r;
            }
        }
        // An unrelated split-screen app or status bar cannot prove disappearance.
        if (!allowUnfocusedFallback) return null;
        // 2. Application windows
        for (AccessibilityWindowInfo w : windows) {
            if (now() >= deadline) return null;
            if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION && tried.add(w)) {
                AccessibilityNodeInfo r = fetchWindowRoot(w);
                if (r != null) return r;
            }
        }
        // 3. System / overlay windows fallback
        for (AccessibilityWindowInfo w : windows) {
            if (now() >= deadline) return null;
            if ((w.getType() == AccessibilityWindowInfo.TYPE_SYSTEM
                    || w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)
                    && tried.add(w)) {
                AccessibilityNodeInfo r = fetchWindowRoot(w);
                if (r != null) return r;
            }
        }
        return null;
    }

    /**
     * Per-pass cache of {@link AccessibilityWindowInfo#getRoot()} package lookups,
     * scoped strictly to one window snapshot. Non-null packages are always cached
     * for the pass; a null lookup is cached only when it actually timed out
     * ({@link #SLOW_ROOT_NULL_MS}), so transient nulls during app transitions are
     * retried by guard checks while hung windows never repeat a 5 s stall.
     */
    private static final class WindowPackages {
        private final long deadline;
        private final Map<AccessibilityWindowInfo, String> packages = new IdentityHashMap<>();
        private final Set<AccessibilityWindowInfo> slowNulls = Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean deadlineSkipped;

        WindowPackages() {
            this(Long.MAX_VALUE);
        }

        WindowPackages(long deadline) {
            this.deadline = deadline;
        }

        void seed(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root) {
            if (root == null || root.getPackageName() == null) return;
            String pkg = root.getPackageName().toString();
            if (pkg.isEmpty()) return;
            int id = root.getWindowId();
            if (id < 0) return;
            for (AccessibilityWindowInfo w : ws) {
                if (w.getId() == id && !packages.containsKey(w)) {
                    packages.put(w, pkg);
                    slowNulls.remove(w);
                }
            }
        }

        String of(AccessibilityWindowInfo w) {
            if (packages.containsKey(w)) return packages.get(w);
            if (now() >= deadline) {
                deadlineSkipped = true;
                return null;
            }
            long start = now();
            AccessibilityNodeInfo r = fetchWindowRoot(w);
            if (r != null && r.getPackageName() != null) {
                String pkg = r.getPackageName().toString();
                if (!pkg.isEmpty()) {
                    packages.put(w, pkg);
                    return pkg;
                }
            }
            if (now() - start >= SLOW_ROOT_NULL_MS) {
                slowNulls.add(w);
                packages.put(w, null);
            }
            return null;
        }

        boolean wasSlowNull(AccessibilityWindowInfo w) {
            return slowNulls.contains(w);
        }

        boolean hasUncheckedWindow() {
            return deadlineSkipped;
        }

        String peek(AccessibilityWindowInfo w) {
            return packages.get(w);
        }
    }

    private static AccessibilityNodeInfo fetchWindowRoot(AccessibilityWindowInfo w) {
        Diagnostics.RpcTrace trace = Diagnostics.currentRpc();
        if (trace != null) trace.rootCalls++;
        long start = now();
        try {
            AccessibilityNodeInfo r = w.getRoot();
            if (r == null && trace != null) {
                trace.rootNulls++;
                if (now() - start >= SLOW_ROOT_NULL_MS) trace.slowRootNulls++;
            }
            return r;
        } catch (Exception ignored) {
            if (trace != null) {
                trace.rootNulls++;
                if (now() - start >= SLOW_ROOT_NULL_MS) trace.slowRootNulls++;
            }
            return null;
        }
    }

    private static String fetchWindowPackage(AccessibilityWindowInfo w) {
        AccessibilityNodeInfo r = fetchWindowRoot(w);
        return r != null && r.getPackageName() != null ? r.getPackageName().toString() : null;
    }

    private static String windowPackage(AccessibilityWindowInfo w) {
        return fetchWindowPackage(w);
    }

    /**
     * The app the user is in: the active (else focused, else topmost) application
     * window. Raw event packages are useless for this, because system UI and the
     * keyboard emit events all the time.
     */
    private String foregroundPackage(List<AccessibilityWindowInfo> ws) {
        return foregroundPackage(ws, new WindowPackages());
    }

    private String foregroundPackage(List<AccessibilityWindowInfo> ws, WindowPackages pkgs) {
        String pkg = listedApp(ws, pkgs);
        if (pkg != null) {
            lastAppPackage = pkg;
            return pkg;
        }
        // The notification shade and the keyguard hide every app window; the
        // app underneath is still the one in the foreground.
        return !lastAppPackage.isEmpty() ? lastAppPackage : lastPackage;
    }

    /** The same from the windows alone: null while no app window is listed. */
    private static String listedApp(List<AccessibilityWindowInfo> ws) {
        return listedApp(ws, new WindowPackages());
    }

    private static String listedApp(List<AccessibilityWindowInfo> ws, WindowPackages pkgs) {
        for (int pass = 0; pass < 3; pass++) {
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (pass == 0 && !w.isActive()) continue;
                if (pass == 1 && !w.isFocused()) continue;
                String pkg = pkgs.of(w);
                if (pkg != null) return pkg;
            }
        }
        return null;
    }

    public String foregroundPackage() {
        return foregroundPackage(windowsSafe());
    }

    private static String windowTypeName(int type) {
        switch (type) {
            case AccessibilityWindowInfo.TYPE_APPLICATION:
                return "app";
            case AccessibilityWindowInfo.TYPE_INPUT_METHOD:
                return "ime";
            case AccessibilityWindowInfo.TYPE_SYSTEM:
                return "system";
            case AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY:
                return "overlay";
            case AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER:
                return "divider";
            default:
                return "other";
        }
    }

    /** @param guard leave out the title of a protected app's window, which the app chooses freely */
    private JSONObject windowJson(AccessibilityWindowInfo w, boolean guard, WindowPackages pkgs) throws Exception {
        JSONObject o = new JSONObject();
        o.put("type", windowTypeName(w.getType()));
        String pkg = pkgs.of(w);
        if (pkg != null) o.put("package", pkg);
        String title = str(w.getTitle());
        SensitiveApps apps = guard ? Prefs.sensitiveApps(this) : null;
        boolean hideTitle = guard && (apps.covers(pkg)
                || (pkg == null && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION
                        && (pkgs.wasSlowNull(w) || !apps.added().isEmpty())));
        if (!title.isEmpty() && !hideTitle) {
            o.put("title", clip(title, 60));
        }
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        o.put("bounds", boundsJson(b));
        if (w.isActive()) o.put("active", true);
        return o;
    }

    private JSONArray windowsJson(List<AccessibilityWindowInfo> ws, int max) {
        return windowsJson(ws, max, new WindowPackages());
    }

    private JSONArray windowsJson(List<AccessibilityWindowInfo> ws, int max, WindowPackages pkgs) {
        boolean guard = Prefs.sensitiveGuardEnabled(this);
        JSONArray arr = new JSONArray();
        for (AccessibilityWindowInfo w : ws) {
            if (arr.length() >= max) break;
            try {
                arr.put(windowJson(w, guard, pkgs));
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private static Rect imeBounds(List<AccessibilityWindowInfo> ws) {
        for (AccessibilityWindowInfo w : ws) {
            if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                Rect b = new Rect();
                w.getBoundsInScreen(b);
                if (!b.isEmpty()) return b;
            }
        }
        return null;
    }

    private static boolean windowContains(AccessibilityWindowInfo w, int x, int y) {
        if (Build.VERSION.SDK_INT >= 33) {
            Region region = new Region();
            w.getRegionInScreen(region);
            return region.contains(x, y);
        }
        Rect b = new Rect();
        w.getBoundsInScreen(b);
        return b.contains(x, y);
    }

    /**
     * Refuses a gesture whose point is covered by a window the caller did not
     * mean to touch: a heads-up notification, an overlay, the status or
     * navigation bar, and (unless the caller gave explicit coordinates) the
     * keyboard or another app window.
     *
     * @param nodeWindowId window the target node lives in, or -1 for raw coordinates
     * @param allowIme whether touching the keyboard is acceptable
     */
    private void rejectIfCovered(int x, int y, int nodeWindowId, boolean allowIme) throws BridgeException {
        AccessibilityWindowInfo top = null;
        for (AccessibilityWindowInfo w : windowsSafe()) { // topmost first
            if (windowContains(w, x, y)) {
                top = w;
                break;
            }
        }
        if (top == null || top.isActive()) return;
        int type = top.getType();
        if (nodeWindowId >= 0) {
            if (top.getId() == nodeWindowId) return;
        } else {
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION) return;
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && allowIme) return;
        }
        BridgeException e = BridgeException.notSent("obscured",
                "Point (" + x + "," + y + ") is covered by a " + windowTypeName(type) + " window.");
        try {
            e.put("covered_by", windowJson(top, Prefs.sensitiveGuardEnabled(this), new WindowPackages()));
        } catch (Exception ignored) {
        }
        throw e.withScreen();
    }

    // ---------------------------------------------------------------- protected screens

    /** Worker only. A preview needs a positive result for every application window.
     * Keep this pass independent of the node guard state used by concurrent phone RPCs. */
    boolean safeForBrowserPip(long deadline) {
        SensitiveApps apps = Prefs.sensitiveApps(this);
        boolean foundApp = false;
        for (AccessibilityWindowInfo window : windowsSafe(deadline)) {
            if (now() >= deadline) return false;
            String pkg = windowPackage(window);
            if (apps.covers(pkg)) return false;
            if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                if (pkg == null || pkg.trim().isEmpty()) return false;
                foundApp = true;
            }
        }
        return foundApp && now() < deadline;
    }

    /**
     * The app covered by Sensitive App Guard that is on screen, or null. A
     * protected app in any window counts, not only the foreground one: a
     * screenshot or a coordinate tap reaches split-screen and floating
     * windows just the same. Always null while the guard is switched off.
     */
    public String sensitiveOnScreen() {
        return sensitiveOnScreen(windowsSafe());
    }

    private String sensitiveOnScreen(List<AccessibilityWindowInfo> ws) {
        return sensitiveOnScreen(ws, new WindowPackages());
    }

    private String sensitiveOnScreen(List<AccessibilityWindowInfo> ws, WindowPackages pkgs) {
        boolean on = Prefs.sensitiveGuardEnabled(this);
        // Every path that reads the screen comes through here first, so this
        // is where the per-node checks below learn the current setting.
        SensitiveApps apps = Prefs.sensitiveApps(this);
        guardOn = on;
        guardedApps = apps;
        hiddenTexts = on ? NotificationBridgeService.protectedTexts() : Collections.<String>emptySet();
        if (!on) return null;
        String fg = foregroundPackage(ws, pkgs);
        if (apps.covers(fg)) {
            clearScreenshots();
            return fg;
        }
        for (AccessibilityWindowInfo w : ws) {
            String pkg = pkgs.of(w);
            if (apps.covers(pkg)) {
                clearScreenshots();
                return pkg;
            }
        }
        return null;
    }

    /**
     * Refuses to read or touch the screen while a protected app is on it.
     *
     * @param alsoOwnUi also refuse while DroidPod's own screen is showing. That
     *     screen holds the pairing code and the switches for these very
     *     protections, so a client may read its (redacted) tree but never
     *     capture its pixels or operate it.
     */
    public void guardScreen(boolean alsoOwnUi) throws BridgeException {
        guardScreen(alsoOwnUi, Long.MAX_VALUE);
    }

    public void guardScreen(boolean alsoOwnUi, long deadline) throws BridgeException {
        // The legacy consent dialog is DroidPod's own permission flow: no
        // remote read or input may reach it, whatever started earlier.
        if (LegacyScreenCapture.consentPending()) {
            throw BridgeException.guarded("protected_ui",
                    "DroidPod is asking for screenshot permission on the phone.");
        }
        if (now() >= deadline) {
            throw alsoOwnUi
                    ? BridgeException.notSent("deadline_exceeded",
                            "The request ran out of time before checking the screen.")
                    : BridgeException.failed("deadline_exceeded",
                            "The request ran out of time before checking the screen.");
        }
        List<AccessibilityWindowInfo> ws = windowsSafe(deadline);
        WindowPackages pkgs = new WindowPackages(deadline);
        String blocked = sensitiveOnScreen(ws, pkgs);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!alsoOwnUi && !guardOn) return;
        boolean anyAppNull = false;
        for (AccessibilityWindowInfo w : ws) {
            String pkg = pkgs.of(w);
            if (alsoOwnUi && BridgeService.PACKAGE.equals(pkg)) {
                throw BridgeException.guarded("protected_ui",
                        "DroidPod's own screen cannot be operated or captured remotely.");
            }
            if (guardOn && guardedApps.covers(pkg)) {
                clearScreenshots();
                throw BridgeException.blockedApp(pkg);
            }
            if (pkg == null && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                anyAppNull = true;
                if (alsoOwnUi && pkgs.wasSlowNull(w)) {
                    throw BridgeException.notSent("no_active_window",
                            "An application window did not respond in time to verify whether it is protected.");
                }
            }
        }
        if (pkgs.hasUncheckedWindow() && (alsoOwnUi || (guardOn && !guardedApps.added().isEmpty()))) {
            throw alsoOwnUi
                    ? BridgeException.notSent("deadline_exceeded",
                            "The request ran out of time before checking the screen.")
                    : BridgeException.failed("deadline_exceeded",
                            "The request ran out of time before checking the screen.");
        }
        if (anyAppNull) {
            if (now() >= deadline) {
                if (alsoOwnUi || (guardOn && !guardedApps.added().isEmpty())) {
                    throw alsoOwnUi
                            ? BridgeException.notSent("deadline_exceeded",
                                    "The request ran out of time before checking the screen.")
                            : BridgeException.failed("deadline_exceeded",
                                    "The request ran out of time before checking the screen.");
                }
                return;
            }
            AccessibilityNodeInfo active = getRootInActiveWindow();
            String activePkg = active != null ? str(active.getPackageName()) : "";
            if (!activePkg.isEmpty()) {
                if (guardOn && guardedApps.covers(activePkg)) {
                    clearScreenshots();
                    throw BridgeException.blockedApp(activePkg);
                }
                if (alsoOwnUi && BridgeService.PACKAGE.equals(activePkg)) {
                    throw BridgeException.guarded("protected_ui",
                            "DroidPod's own screen cannot be operated or captured remotely.");
                }
            }
        }
    }

    /** Text read from DroidPod's own windows, with the pairing code and the webhook settings blanked out. */
    static String ownSafe(AccessibilityNodeInfo n, String s) {
        if (s.isEmpty()) return s;
        CharSequence pkg = n.getPackageName();
        if (pkg == null || !BridgeService.PACKAGE.contentEquals(pkg)) return s;
        return Prefs.redactOwnSecrets(s);
    }

    // A protected app's content also turns up outside its own windows, where
    // the window check above cannot see it: the system UI draws its
    // notifications (shade, lock screen, heads-up banner), a window of another
    // app can embed one of its views, and the recents screen shows a picture
    // of it. The three checks below cover those.

    static final String SYSTEM_UI = "com.android.systemui";

    /** Sensitive App Guard as of the last {@link #sensitiveOnScreen}. */
    private static volatile boolean guardOn;
    /** The protected apps as of the last {@link #sensitiveOnScreen}. */
    private static volatile SensitiveApps guardedApps = SensitiveApps.of("");
    /** What protected apps' notifications say, as of the last {@link #sensitiveOnScreen}; empty while the guard is off. */
    private static volatile Set<String> hiddenTexts = Collections.emptySet();

    private static final String BROWSER_PRIVATE_ID = BridgeService.PACKAGE + ":id/browser_private";
    private static final String ACTIVITY_LOG_ID = BridgeService.PACKAGE + ":id/activity_log";

    private static final String DIAGNOSTICS_ID = BridgeService.PACKAGE + ":id/connection_diagnostics";

    /** Owner-only activity log and connection report, independent of the app guard. */
    static boolean isOwnerOnlyNode(AccessibilityNodeInfo n) {
        CharSequence pkg = n.getPackageName();
        return pkg != null && BridgeService.PACKAGE.contentEquals(pkg)
                && (BROWSER_PRIVATE_ID.equals(n.getViewIdResourceName())
                        || ACTIVITY_LOG_ID.equals(n.getViewIdResourceName())
                        || DIAGNOSTICS_ID.equals(n.getViewIdResourceName()));
    }

    /**
     * A node that is left out of every tree and search with everything in it:
     * one a protected app put into somebody else's window, or the activity log.
     */
    static boolean isProtectedNode(AccessibilityNodeInfo n) {
        if (isOwnerOnlyNode(n)) return true;
        if (!guardOn) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && guardedApps.covers(pkg.toString());
    }

    /** Whether s, shown by the system UI, is text of a protected app's notification. */
    static boolean isProtectedText(AccessibilityNodeInfo n, String s) {
        Set<String> hidden = hiddenTexts;
        if (hidden.isEmpty() || s.isEmpty()) return false;
        CharSequence pkg = n.getPackageName();
        return pkg != null && SYSTEM_UI.contentEquals(pkg) && GuardText.matches(s, hidden);
    }

    /**
     * Whether n is a small picture, such as a notification's icon in the status
     * bar. Android describes that icon with the app's name, and older versions
     * also with what the notification says, but none of it is in the picture.
     */
    private boolean isIcon(AccessibilityNodeInfo n) {
        CharSequence cls = n.getClassName();
        if (cls == null || !"android.widget.ImageView".contentEquals(cls)) return false;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        return GuardText.isIconSized(r.width(), r.height(), getResources().getDisplayMetrics().density);
    }

    private static final long APP_NAMES_TTL_MS = 60_000;

    /** The names of the installed apps that one list covers, and when they were read. */
    private static final class AppNames {
        final SensitiveApps apps;
        final Map<String, String> names;
        final long at;

        AppNames(SensitiveApps apps, Map<String, String> names, long at) {
            this.apps = apps;
            this.names = names;
            this.at = at;
        }
    }

    private volatile AppNames protectedAppNames;

    /** Normalized display name -> package, for the installed apps the guard covers. */
    private Map<String, String> protectedAppNames() {
        long t = now();
        SensitiveApps apps = guardedApps;
        AppNames known = protectedAppNames;
        // Names read for another list say nothing about an app added since.
        if (known != null && known.apps == apps && t - known.at < APP_NAMES_TTL_MS) return known.names;
        Map<String, String> names = new HashMap<>();
        try {
            PackageManager pm = getPackageManager();
            for (ApplicationInfo app : pm.getInstalledApplications(0)) {
                if (!apps.covers(app.packageName)) continue;
                putName(names, app.loadLabel(pm), app.packageName);
                // A task is named after its activity, which may carry a label of its own.
                Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                        .setPackage(app.packageName);
                for (ResolveInfo ri : pm.queryIntentActivities(launch, 0)) {
                    putName(names, ri.loadLabel(pm), app.packageName);
                }
            }
        } catch (Exception ignored) {
            // Without the list of apps there are no names to look for.
        }
        protectedAppNames = new AppNames(apps, names, t);
        return names;
    }

    private static void putName(Map<String, String> names, CharSequence label, String pkg) {
        String name = GuardText.normalize(label);
        if (name.length() >= 2) names.put(name, pkg);
    }

    /**
     * Refuses a screenshot that would show a protected app from outside its
     * own windows. The tree leaves such content out node by node; pixels
     * cannot be cut out of a picture as reliably, so the picture is not taken.
     * A notification counts while its text can be seen, not for its icon alone.
     */
    public void guardPixels() throws BridgeException {
        if (LegacyScreenCapture.consentPending()) {
            throw BridgeException.guarded("protected_ui",
                    "DroidPod is asking for screenshot permission on the phone.");
        }
        List<AccessibilityWindowInfo> ws = windowsSafe();
        WindowPackages pkgs = new WindowPackages();
        String blocked = sensitiveOnScreen(ws, pkgs);
        if (blocked != null) throw BridgeException.blockedApp(blocked);
        if (!guardOn) return;
        final long screenArea = (long) screenSize()[0] * screenSize()[1];
        final Map<String, String> names = protectedAppNames();
        final Rect r = new Rect();
        for (AccessibilityWindowInfo w : ws) {
            final boolean app = w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION;
            if (app && pkgs.wasSlowNull(w)) {
                throw BridgeException.failed("screenshot_failed",
                        "A window did not respond in time to check it for protected apps, so the screen is not"
                                + " captured. phone.read() still reads it.");
            }
            final String cachedPkg = pkgs.of(w);
            AccessibilityNodeInfo root = fetchWindowRoot(w);
            if (root == null) {
                if (app) {
                    throw BridgeException.failed("screenshot_failed",
                            "An application window could not be inspected for protected apps, so the screen is not"
                                    + " captured. phone.read() still reads it.");
                }
                continue;
            }
            String rootPkg = str(root.getPackageName());
            if (guardedApps.covers(rootPkg)) {
                clearScreenshots();
                throw BridgeException.blockedApp(rootPkg);
            }
            if (BridgeService.PACKAGE.equals(rootPkg)) {
                throw BridgeException.guarded("protected_ui",
                        "DroidPod's own screen cannot be operated or captured remotely.");
            }
            if (isProtectedNode(root)) {
                clearScreenshots();
                throw BridgeException.blockedApp(rootPkg);
            }
            final boolean systemUi = SYSTEM_UI.equals(rootPkg) || SYSTEM_UI.equals(cachedPkg);
            final String[] found = new String[2];
            walk(root, n -> {
                String text = isPasswordNode(n) ? "" : str(n.getText());
                String desc = str(n.getContentDescription());
                if (systemUi && (isProtectedText(n, text) || isProtectedText(n, desc) && !isIcon(n))) {
                    found[0] = "blocked_notification";
                    return false;
                }
                if (app) {
                    // A big element named after a protected app is a picture of
                    // it: its card on the recents screen, or one of its widgets.
                    String pkg = names.get(GuardText.normalize(desc));
                    if (pkg == null) pkg = names.get(GuardText.normalize(text));
                    if (pkg != null) {
                        n.getBoundsInScreen(r);
                        if (GuardText.isPreviewSized((long) r.width() * r.height(), screenArea)) {
                            found[0] = "blocked_app";
                            found[1] = pkg;
                            return false;
                        }
                    }
                }
                return true;
            }, Long.MAX_VALUE, n -> {
                if (n == null) {
                    found[0] = "unchecked";
                    return false;
                }
                // A view the protected app itself put there, whatever it is
                // called and however small: a widget, an autofill suggestion.
                if (isOwnerOnlyNode(n)) return true;
                found[0] = "blocked_app";
                found[1] = str(n.getPackageName());
                return false;
            });
            if ("blocked_notification".equals(found[0])) {
                throw BridgeException.guarded("blocked_notification",
                        "A notification from an app protected by Sensitive App Guard is on screen,"
                                + " so the screen is not captured.");
            }
            if ("unchecked".equals(found[0])) {
                throw BridgeException.failed("screenshot_failed",
                        "This screen holds too much to check all of it for protected apps, so it is not"
                                + " captured. phone.read() still reads it.");
            }
            if (found[0] != null) throw BridgeException.blockedApp(found[1]);
        }
    }

    /**
     * Legacy (Android 10 and older) screenshot: no accessibility
     * takeScreenshot before API 30, so the frame comes from the
     * MediaProjection facade. Consent comes only from MainActivity;
     * guards run before and after the frame, the overlay is suppressed
     * only around the capture itself, and encoding happens after it
     * returns. The frame goes through the same {@link Screenshot} as
     * the modern path, so grid/zoom/crop and screenshot_id coordinates
     * work the same on legacy devices.
     */
    public JSONObject takeLegacyScreenshotBase64(JSONObject p) throws Exception {
        Screenshot shot = Screenshot.create(screenContext(), p, lastScreenshotFor(p));
        JSONObject out = deliver(shot, captureLegacy(shot, p.optInt("quality", 75), false));
        recordScreenshot(p, shot);
        return out;
    }

    private void checkCapture(boolean owner) throws BridgeException {
        if (owner) {
            TakeControl.requireViewer(this);
        } else {
            recheckScreen();
            guardPixels();
        }
    }

    private Screenshot.Encoded captureLegacy(Screenshot shot, int quality, boolean owner) throws Exception {
        AgentOverlay ov = overlay;
        Bitmap soft;
        try {
            if (!BrowserDisplay.phoneStarted()) throw BridgeException.notSent("busy", "The browser preview is still closing.");
            if (ov != null) ov.suppressForScreenshot(true);
            soft = LegacyScreenCapture.capture(this, () -> checkCapture(owner));
        } finally {
            if (ov != null) ov.suppressForScreenshot(false);
            BrowserDisplay.phoneFinished();
        }
        Screenshot.Encoded encoded;
        try {
            shot.checkSize(soft.getWidth(), soft.getHeight());
            // A grid drawn on the source needs a mutable bitmap; a
            // cropped legacy frame can be an immutable subset.
            Bitmap enc = soft;
            if (shot.drawOnSource() && !soft.isMutable()) {
                enc = soft.copy(Bitmap.Config.ARGB_8888, true);
                if (enc == null) throw new IllegalStateException("Cannot copy screenshot");
            }
            try {
                encoded = shot.encode(enc, quality);
            } finally {
                if (enc != soft) enc.recycle();
            }
        } finally {
            soft.recycle();
        }
        checkCapture(owner);
        shot.checkContext(screenContext());
        return encoded;
    }

    /**
     * The response for a frame that passed every check, with a short-lived
     * {@code file_id} for the exact JPEG bytes it delivers. Issuing is best
     * effort: when the handle cannot be kept the screenshot still arrives,
     * without {@code file_id}. The handle is bound to the caller and the bytes
     * are kept in memory only ({@link ImageStore}).
     */
    private JSONObject deliver(Screenshot shot, Screenshot.Encoded encoded) throws Exception {
        JSONObject out = encoded.result;
        String fileId = null;
        try {
            fileId = images.put(shot.caller, encoded.jpeg, System.currentTimeMillis());
        } catch (RuntimeException e) {
            Log.w(TAG, "file_id not issued: " + e.getClass().getSimpleName());
        }
        if (fileId != null) {
            out.put("file_id", fileId);
            out.put("file_id_ttl_seconds", ImageStore.TTL_MS / 1000L);
        }
        return out;
    }

    /**
     * {@code phone_files}: delegates to {@link PhoneFiles}.
     */
    public JSONObject files(JSONObject p) throws Exception {
        return PhoneFiles.dispatch(this, this, p);
    }

    /** What the user is looking at, reduced to what tells two screens apart. */
    public static final class Snapshot {
        String fgPkg;
        int windowId = -1;
        String title = "";
        String rootPkg = "";

        boolean sameWindow(Snapshot o) {
            return windowId == o.windowId && eq(title, o.title) && eq(rootPkg, o.rootPkg);
        }
    }

    public Snapshot snapshot() {
        return snapshot(windowsSafe(), getActiveRoot());
    }

    private Snapshot snapshot(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root) {
        return snapshot(ws, root, new WindowPackages());
    }

    private Snapshot snapshot(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root, WindowPackages pkgs) {
        Snapshot s = new Snapshot();
        s.fgPkg = foregroundPackage(ws, pkgs);
        if (root != null) {
            s.windowId = root.getWindowId();
            s.rootPkg = str(root.getPackageName());
        }
        for (AccessibilityWindowInfo w : ws) {
            if (w.getId() == s.windowId) {
                s.title = str(w.getTitle());
                break;
            }
        }
        return s;
    }

    /**
     * Fills the accessibility portion of phone_status in a single window pass,
     * returning whether Sensitive App Guard currently sees a protected app.
     */
    public boolean fillStatus(JSONObject out) throws Exception {
        long start = now();
        try {
            List<AccessibilityWindowInfo> ws = windowsSafe();
            WindowPackages pkgs = new WindowPackages();
            // Run the guard pass before serializing windows so any protected package
            // resolved after a transient null is cached and its window title is omitted.
            String blocked = sensitiveOnScreen(ws, pkgs);
            out.put("foreground_package", foregroundPackage(ws, pkgs));
            out.put("ime_visible", imeBounds(ws) != null);
            int[] size = screenSize();
            out.put("screen_size", new JSONArray().put(size[0]).put(size[1]));
            out.put("windows", windowsJson(ws, 5, pkgs));
            if (blocked == null && guardOn) {
                for (AccessibilityWindowInfo w : ws) {
                    String resolved = pkgs.peek(w);
                    if (guardedApps.covers(resolved)) {
                        clearScreenshots();
                        blocked = resolved;
                        break;
                    }
                }
            }
            // What the system actually granted this service, as opposed to what the XML asks for.
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                if (Build.VERSION.SDK_INT >= 31) out.put("accessibility_tool", info.isAccessibilityTool());
                if (Build.VERSION.SDK_INT >= 33) {
                    out.put("ime_editor", (info.flags & AccessibilityServiceInfo.FLAG_INPUT_METHOD_EDITOR) != 0
                            && getInputMethod() != null);
                }
            }
            return blocked != null;
        } finally {
            Diagnostics.RpcTrace trace = Diagnostics.currentRpc();
            if (trace != null) trace.statusMs += Math.max(0L, now() - start);
        }
    }

    /** Polls until pkg is the foreground app. */
    public boolean waitForForeground(String pkg, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            if (pkg.equals(foregroundPackage())) return true;
            if (now() >= end) return false;
            sleep(Math.min(60, Math.max(1, end - now())));
        }
    }

    /** Polls until the active window or foreground app differs from before. */
    public boolean waitForChange(Snapshot before, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            Snapshot s = snapshot();
            if (!s.sameWindow(before) || !eq(s.fgPkg, before.fgPkg)) return true;
            if (now() >= end) return false;
            sleep(Math.min(60, Math.max(1, end - now())));
        }
    }

    /**
     * Finishes a link that should end in pkg: waits until pkg is in front and
     * still there once the screen has settled, then reports launched and the
     * screen. Only a window that is listed right now counts: while apps change
     * places there is none, and {@link #foregroundPackage} names the old app.
     *
     * @param direct Android gives the link to pkg itself; otherwise another app, such as a browser, comes first
     */
    void finishLink(JSONObject out, Snapshot before, JSONObject p, String pkg, boolean direct, long end)
            throws Exception {
        finishLink(out, before, p, pkg, direct, end, Long.MAX_VALUE);
    }

    void finishLink(JSONObject out, Snapshot before, JSONObject p, String pkg, boolean direct, long end,
            long deadline) throws Exception {
        SettleMode mode = parseSettle(p, true);
        boolean settle = wantsSettle(p, mode);
        boolean settled = false;
        boolean launched = false;
        boolean moved = true;
        if (pkg.equals(before.fgPkg)) {
            // In front already, which says nothing yet about the link.
            if (direct) waitForChange(before, Math.min(changeWaitMs(mode), end - now()));
            else moved = waitToGiveWay(pkg, before, end);
        }
        while (moved && !launched) {
            settled = false;
            if (!waitForWindow(pkg, end)) break;
            if (settle) {
                long settleDeadline = deadline == Long.MAX_VALUE ? Long.MAX_VALUE
                        : Math.max(now(), deadline - (p.optBoolean("return_tree", true) ? TREE_RESERVE_MS : 100));
                settleForAction(now(), mode, true, settleDeadline);
                settled = true;
            }
            launched = pkg.equals(listedApp(windowsSafe()));
            if (now() >= end) break;
        }
        out.put("launched", launched);
        finishAction(out, before, now(), p, settled, deadline);
    }

    /** Polls until a window of pkg is the app window in front. */
    private boolean waitForWindow(String pkg, long end) {
        while (true) {
            if (pkg.equals(listedApp(windowsSafe()))) return true;
            if (now() >= end) return false;
            sleep(Math.min(60, Math.max(1, end - now())));
        }
    }

    /**
     * For a link that another app opens while pkg is in front: polls until pkg
     * has made way, so that it being in front afterwards means it came back.
     * That other app can be gone again between two polls; pkg then counts as
     * back once it has stayed for a moment after it was gone, or in another
     * window. False when pkg never moved.
     */
    private boolean waitToGiveWay(String pkg, Snapshot before, long end) {
        boolean gone = false;
        long backAt = 0;
        while (true) {
            List<AccessibilityWindowInfo> ws = windowsSafe();
            Snapshot s = snapshot(ws, getActiveRoot());
            String app = listedApp(ws);
            if (app == null) {
                gone = true;
                backAt = 0;
            } else if (!pkg.equals(app)) {
                return true;
            } else if (gone || (pkg.equals(s.rootPkg) && s.windowId != before.windowId)) {
                if (backAt == 0) backAt = now();
                if (now() - backAt >= GIVE_WAY_MS) return true;
            }
            if (now() >= end) return false;
            sleep(Math.min(60, Math.max(1, end - now())));
        }
    }

    /** How long a link may take to change the screen. */
    static long changeWaitMs(SettleMode mode) {
        return mode == SettleMode.FAST ? 1200 : 2500;
    }

    private static boolean wantsSettle(JSONObject p, SettleMode mode) {
        return (p.optBoolean("return_tree", true) || Boolean.TRUE.equals(p.opt("return_screenshot"))
                || hasExplicitSettle(p)) && mode != SettleMode.NONE;
    }

    /** The longest that settling and reading the screen normally take in {@link #finishAction}. */
    static long finishReserveMs(JSONObject p) throws BridgeException {
        SettleMode mode = parseSettle(p, true);
        long settle = !wantsSettle(p, mode) ? 0 : mode == SettleMode.FAST ? FAST_SETTLE_MAX_MS : SETTLE_MAX_MS;
        return settle + (p.optBoolean("return_tree", true) ? TREE_RESERVE_MS : 100);
    }

    // ---------------------------------------------------------------- generations

    private static final class Entry {
        AccessibilityNodeInfo node;
        String cls;
        String resId;
        String text;
        String desc;
        List<String> merged;
        boolean volatileText;

        /** Whether d still shows what this entry recorded (the check resolveNode makes). */
        boolean shows(ScreenTree.N d) {
            return d.cls.equals(cls) && d.resId.equals(resId) && d.desc.equals(desc)
                    && (volatileText || d.text.equals(text));
        }
    }

    /**
     * One captured tree. node_id = gen * 1000 + index, so an id from an older
     * tree can never resolve against a newer one.
     */
    private static final class Generation {
        final int gen;
        final int windowId;
        /** {@link #inputSeq} when the tree was taken: an input since then means a fresh tree. */
        final long inputMark;
        /** The window the tree was taken of; null for a tree with no nodes. */
        final Snapshot snap;
        final List<Entry> entries = new ArrayList<>();
        final Map<AccessibilityNodeInfo, Integer> index = new HashMap<>();

        Generation(int gen, int windowId) {
            this(gen, windowId, -1, null);
        }

        Generation(int gen, int windowId, long inputMark, Snapshot snap) {
            this.gen = gen;
            this.windowId = windowId;
            this.inputMark = inputMark;
            this.snap = snap;
        }

        /**
         * The id of n in this tree. A node recorded earlier keeps its id
         * while it shows the same content; a view that changed in place
         * (async update, a recycled row) gets a new id, and the old one is
         * retired so it fails as stale_node. -1 when the tree is full.
         */
        synchronized int idFor(ScreenTree.N n) {
            Integer known = index.get(n.node);
            if (known != null) {
                Entry old = get(known);
                if (old != null && old.shows(n)) return known;
                entries.set(known % IDS_PER_GEN - 1, null);
                index.remove(n.node);
            }
            if (entries.size() >= IDS_PER_GEN - 1) return -1;
            Entry e = new Entry();
            e.node = n.node;
            e.cls = n.cls;
            e.resId = n.resId;
            e.text = n.text;
            e.desc = n.desc;
            e.merged = n.merged;
            // Field contents change as the agent types; that is not a recycled view.
            e.volatileText = n.editable || n.password;
            entries.add(e);
            int id = gen * IDS_PER_GEN + entries.size();
            index.put(n.node, id);
            return id;
        }

        synchronized Entry get(int id) {
            if (id / IDS_PER_GEN != gen) return null;
            int idx = id % IDS_PER_GEN;
            return idx >= 1 && idx <= entries.size() ? entries.get(idx - 1) : null;
        }

        /** How many more ids this tree can give. */
        synchronized int free() {
            return IDS_PER_GEN - 1 - entries.size();
        }
    }

    private volatile Generation current;
    private final Object genLock = new Object();
    private int genNext = -1;
    private int genLimit = -1;
    /** Counts inputs sent (RpcDispatcher calls {@link #noteInput} before each). */
    private final java.util.concurrent.atomic.AtomicLong inputSeq = new java.util.concurrent.atomic.AtomicLong();

    /** An input is about to run: the next read-only find takes a fresh tree. */
    public void noteInput() {
        inputSeq.incrementAndGet();
    }

    /**
     * The latest tree when a read-only lookup (find) may add to it instead of
     * starting a new one, so the node_ids an earlier find or read returned
     * stay valid: the same active window and foreground app, no input since
     * it was taken, and no protected app on screen. Otherwise null. Ids keep
     * their own check (resolveNode), so a node that changed is still stale.
     */
    private Generation reusableGeneration(List<AccessibilityWindowInfo> ws, AccessibilityNodeInfo root, long deadline) {
        Generation g = current;
        if (g == null || g.snap == null || root == null || g.windowId != root.getWindowId()) return null;
        if (g.inputMark != inputSeq.get()) return null;
        WindowPackages pkgs = new WindowPackages(deadline);
        pkgs.seed(ws, root);
        Snapshot now = snapshot(ws, root, pkgs);
        if (!g.snap.sameWindow(now) || !eq(g.snap.fgPkg, now.fgPkg)) return null;
        if (sensitiveOnScreen(ws, pkgs) != null) return null;
        if (guardOn && !guardedApps.added().isEmpty() && pkgs.hasUncheckedWindow()) return null;
        return g;
    }

    /** Generation numbers are reserved in persisted blocks so ids stay unique across restarts. */
    private int nextGen() {
        synchronized (genLock) {
            if (genNext < 0 || genNext >= genLimit) {
                SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
                int base = sp.getInt(KEY_GEN_BASE, 1);
                if (base < 1 || base >= GEN_MOD) base = 1;
                genNext = base;
                genLimit = base + GEN_BLOCK;
                sp.edit().putInt(KEY_GEN_BASE, genLimit >= GEN_MOD ? 1 : genLimit).apply();
            }
            return genNext++;
        }
    }

    private static BridgeException stale(int nodeId, String why) {
        return BridgeException.notSent("stale_node", "node_id " + nodeId + " is stale: " + why).withScreen();
    }

    /**
     * Turns a node_id back into a live node, or fails with stale_node when the
     * id is from an older tree, the node left the active window, or the view
     * was recycled for other content (RecyclerView / LazyColumn).
     */
    private AccessibilityNodeInfo resolveNode(int nodeId) throws BridgeException {
        Generation g = current;
        Entry e = g == null ? null : g.get(nodeId);
        if (e == null) throw stale(nodeId, "it does not belong to the latest tree");
        AccessibilityNodeInfo n = e.node;
        if (!n.refresh()) throw stale(nodeId, "the node is gone");
        if (!n.isVisibleToUser()) throw stale(nodeId, "the node is no longer visible");
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null || root.getWindowId() != n.getWindowId()) {
            throw stale(nodeId, "its window is no longer the active window");
        }
        if (!e.shows(ScreenTree.describe(n))) {
            throw stale(nodeId, "the view now shows different content");
        }
        return n;
    }

    // ---------------------------------------------------------------- tree capture

    private static final class Capture {
        JSONObject screen;
        Snapshot snap;
        ScreenTree.N row;
    }

    public JSONObject captureScreen(JSONObject p) throws Exception {
        return capture(p, Long.MAX_VALUE).screen;
    }

    private Capture capture(JSONObject p) throws Exception {
        return capture(p, Long.MAX_VALUE);
    }

    private Capture capture(JSONObject p, long deadline) throws Exception {
        return capture(p, deadline, null);
    }

    private Capture capture(JSONObject p, long deadline, Entry row) throws Exception {
        long start = now();
        try {
            if (LegacyScreenCapture.consentPending()) {
                throw BridgeException.guarded("protected_ui",
                        "DroidPod is asking for screenshot permission on the phone.");
            }
            boolean compact = !"json".equals(p.optString("format", "compact"));
            boolean onlyInteractive = p.optBoolean("only_interactive", true);
            int limit = Math.max(10, Math.min(p.optInt("max_nodes", 120), 300));

            List<AccessibilityWindowInfo> ws = windowsSafe(deadline);
            WindowPackages pkgs = new WindowPackages(deadline);
            AccessibilityNodeInfo root = getActiveRoot(deadline);
            pkgs.seed(ws, root);
            // Every tree a client ever receives is built here, so run the guard check
            // before serializing windows: any protected package resolved after a
            // transient null is cached so windowsJson() omits its title too.
            String blocked = sensitiveOnScreen(ws, pkgs);
            Capture cap = new Capture();
            cap.snap = snapshot(ws, root, pkgs);

            JSONObject screen = new JSONObject();
            cap.screen = screen;
            screen.put("format", compact ? "compact" : "json");
            screen.put("package", cap.snap.fgPkg);
            if (root != null && !cap.snap.rootPkg.isEmpty() && !cap.snap.rootPkg.equals(cap.snap.fgPkg)) {
                screen.put("tree_package", cap.snap.rootPkg);
            }
            screen.put("screen_on", isScreenOn());
            screen.put("is_locked", isLocked());
            screen.put("ime_visible", imeBounds(ws) != null);
            screen.put("windows", windowsJson(ws, 5, pkgs));

            if (blocked == null && guardOn) {
                if (!cap.snap.rootPkg.isEmpty() && guardedApps.covers(cap.snap.rootPkg)) {
                    clearScreenshots();
                    blocked = cap.snap.rootPkg;
                } else {
                    for (AccessibilityWindowInfo w : ws) {
                        String resolved = pkgs.peek(w);
                        if (guardedApps.covers(resolved)) {
                            clearScreenshots();
                            blocked = resolved;
                            break;
                        }
                    }
                }
            }
            // A long read of a folded label needs the same window checks as the original
            // capture. Only revisit that row, without publishing a new generation.
            if (row != null) {
                if (blocked != null) throw BridgeException.blockedApp(blocked);
                if (now() >= deadline || (guardOn && !guardedApps.added().isEmpty() && pkgs.hasUncheckedWindow())) {
                    throw BridgeException.failed("deadline_exceeded", "Could not verify the active window.");
                }
                if (root == null || root.getWindowId() != row.node.getWindowId()) return cap;
                boolean[] incomplete = {false};
                ScreenTree.N live = ScreenTree.buildTree(row.node, incomplete, new int[1], deadline);
                if (!incomplete[0] && !live.hidden && !live.password && row.shows(live)) {
                    ScreenTree.mergeLabels(live);
                    if (row.merged.equals(live.merged)) cap.row = live;
                }
                return cap;
            }
            if (blocked != null) {
                current = new Generation(nextGen(), -1);
                screen.put("truncated", false);
                screen.put("node_count", 0);
                screen.put("error", "blocked_app");
                screen.put("blocked_package", blocked);
                if (compact) screen.put("tree", "");
                else screen.put("nodes", new JSONArray());
                return cap;
            }
            if ((root == null && now() >= deadline)
                    || (guardOn && !guardedApps.added().isEmpty() && pkgs.hasUncheckedWindow())) {
                current = new Generation(nextGen(), -1);
                screen.put("truncated", false);
                screen.put("node_count", 0);
                screen.put("error", "deadline_exceeded");
                if (compact) screen.put("tree", "");
                else screen.put("nodes", new JSONArray());
                return cap;
            }

            if (root == null) {
                current = new Generation(nextGen(), -1);
                screen.put("truncated", false);
                screen.put("node_count", 0);
                screen.put("error", "no_active_window");
                if (compact) screen.put("tree", "");
                else screen.put("nodes", new JSONArray());
                return cap;
            }

            boolean[] truncated = {false};
            int[] hidden = {0};
            List<ScreenTree.N> kept = ScreenTree.lines(root, onlyInteractive, truncated, hidden, deadline);

            int omitted = 0;
            if (kept.size() > limit) {
                omitted = kept.size() - limit;
                kept = ScreenTree.trim(kept, limit, screenSize()[1]);
                truncated[0] = true;
            }

            Generation g = new Generation(nextGen(), root.getWindowId(), inputSeq.get(), cap.snap);
            StringBuilder lines = new StringBuilder();
            JSONArray nodes = new JSONArray();
            int count = 0;
            for (ScreenTree.N n : kept) {
                int id = g.idFor(n);
                if (id < 0) {
                    truncated[0] = true;
                    break;
                }
                count++;
                if (compact) {
                    if (lines.length() > 0) lines.append('\n');
                    ScreenTree.appendLine(lines, id, n);
                } else {
                    nodes.put(ScreenTree.nodeJson(id, n));
                }
            }
            current = g;

            screen.put("truncated", truncated[0]);
            screen.put("node_count", count);
            if (omitted > 0) screen.put("omitted", omitted);
            // Says only that something was left out, never what.
            if (hidden[0] > 0) screen.put("hidden_protected", hidden[0]);
            if (compact) screen.put("tree", lines.toString());
            else screen.put("nodes", nodes);
            return cap;
        } finally {
            Diagnostics.RpcTrace trace = Diagnostics.currentRpc();
            if (trace != null) trace.captureMs += Math.max(0L, now() - start);
        }
    }

    /** A selectable target, addressed by an id from the generation attached to the same result. */
    private JSONObject candidateJson(AccessibilityNodeInfo node, String matched) throws Exception {
        ScreenTree.N n = ScreenTree.describe(node);
        JSONObject o = new JSONObject();
        Generation g = current;
        int id = g == null ? -1 : g.idFor(n);
        if (id > 0) o.put("node_id", id);
        o.put("class", n.cls);
        String text = !n.text.isEmpty() ? n.text : (matched != null ? matched : "");
        if (!text.isEmpty()) o.put("text", clip(text, 120));
        if (!n.desc.isEmpty()) o.put("desc", clip(n.desc, 120));
        if (!n.hint.isEmpty()) o.put("hint", clip(n.hint, 80));
        if (!n.resId.isEmpty()) o.put("res_id", n.resId);
        if (n.password) o.put("password", true);
        o.put("bounds", boundsJson(n.b));
        return o;
    }

    /** A text match, reported as the row it belongs to so its id is one the tree shows. */
    private JSONObject matchJson(AccessibilityNodeInfo match, String matched) throws Exception {
        AccessibilityNodeInfo row = actionableAncestor(match, false);
        return candidateJson(row != null ? row : match, matched);
    }

    /**
     * For reads that no input preceded: if the screen is in the middle of a
     * transition, let it finish, since a tree taken halfway mixes two screens
     * and reports bounds that are still moving.
     */
    private void steadyScreen(SettleMode mode) {
        steadyScreen(mode, Long.MAX_VALUE);
    }

    private void steadyScreen(SettleMode mode, long deadline) {
        if (mode == SettleMode.NONE) return;
        long t = now();
        long settleDeadline = deadline == Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(t, deadline - TREE_RESERVE_MS);
        if (t >= settleDeadline) return;
        int windowMs = mode == SettleMode.FAST ? 80 : 150;
        boolean structuralBusy = lastStructuralEventAt > 0 && t - lastStructuralEventAt < windowMs;
        boolean contentBusy = mode == SettleMode.NORMAL && lastUiEventAt > 0 && t - lastUiEventAt < 150;
        String winSig = windowsSignature(settleDeadline);
        if (!structuralBusy && !contentBusy && winSig != null) return;
        if (mode == SettleMode.FAST) {
            int quiet = structuralBusy ? 80 : 0;
            int churn = structuralBusy ? 150 : 0;
            settleLayout(t, quiet, churn, 350, true, settleDeadline);
        } else if (structuralBusy || winSig == null) {
            int quiet = structuralBusy ? 150 : 0;
            int churn = structuralBusy ? 350 : 0;
            settleLayout(t, quiet, churn, 900, true, settleDeadline);
        } else {
            // Content-only events without a structural change: confirm two spaced
            // layout samples agree rather than stalling for a timer or spinner.
            settleLayout(t, 120, 120, 450, true, settleDeadline);
        }
    }

    public JSONObject getTree(JSONObject p) throws Exception {
        return getTree(p, Long.MAX_VALUE);
    }

    public JSONObject getTree(JSONObject p, long deadline) throws Exception {
        validateOptions(p, GET_TREE_KEYS, false, "phone.read", null);
        boundedInt(p, "max_nodes", 120, 10, 300, false);
        if (hasValue(p, "format")) {
            Object fmt = p.opt("format");
            if (!(fmt instanceof String) || (!"compact".equals(fmt) && !"json".equals(fmt))) {
                throw BridgeException.failed("invalid_args", "format must be compact or json.");
            }
        }
        SettleMode mode = parseSettle(p, false);
        steadyScreen(mode, deadline);
        return new JSONObject().put("screen", capture(p, deadline).screen);
    }

    /**
     * Settles after an input and attaches the resulting screen. window_changed
     * and app_changed are observations of what the input led to, not errors.
     */
    public void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p) throws Exception {
        finishAction(out, before, actionAt, p, false, Long.MAX_VALUE);
    }

    public void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p, long deadline)
            throws Exception {
        finishAction(out, before, actionAt, p, false, deadline);
    }

    private void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p, boolean alreadySettled)
            throws Exception {
        finishAction(out, before, actionAt, p, alreadySettled, Long.MAX_VALUE);
    }

    private void finishAction(JSONObject out, Snapshot before, long actionAt, JSONObject p, boolean alreadySettled,
            long deadline) throws Exception {
        boolean tree = p.optBoolean("return_tree", true);
        SettleMode mode = parseSettle(p, true);
        boolean wantSettle = wantsSettle(p, mode);
        if (!tree && !wantSettle) return;
        if (wantSettle && !alreadySettled) {
            long settleDeadline = deadline == Long.MAX_VALUE ? Long.MAX_VALUE
                    : Math.max(now(), deadline - (tree ? TREE_RESERVE_MS : 100));
            settleForAction(actionAt, mode, true, settleDeadline);
        } else if (tree && !alreadySettled) {
            refreshCache();
        }
        if (!tree) return;
        Capture cap = capture(p, deadline);
        if (before != null) {
            out.put("window_changed", !before.sameWindow(cap.snap));
            out.put("app_changed", !eq(before.fgPkg, cap.snap.fgPkg));
        }
        out.put("screen", cap.screen);
    }

    /** The screen attached to a failed input, after whatever it set off has settled. */
    public JSONObject captureAfterFailure(JSONObject p) throws Exception {
        return captureAfterFailure(p, Long.MAX_VALUE);
    }

    public JSONObject captureAfterFailure(JSONObject p, long deadline) throws Exception {
        SettleMode mode = SettleMode.NORMAL;
        try {
            mode = parseSettle(p, false);
        } catch (BridgeException ignored) {
        }
        long settleDeadline = deadline == Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(now(), deadline - TREE_RESERVE_MS);
        if (mode == SettleMode.NONE) {
            refreshCache();
        } else if (mode == SettleMode.FAST) {
            settleLayout(now(), 80, 150, 350, true, settleDeadline);
        } else {
            settleLayout(now(), 120, 250, 700, true, settleDeadline);
        }
        return capture(p, deadline).screen;
    }

    // ---------------------------------------------------------------- traversal & selectors

    private interface Visitor {
        /** @return false to stop the walk */
        boolean visit(AccessibilityNodeInfo n);
    }

    /** Document-order walk over root and the visible nodes under it ({@link Visibility}). */
    private static void walk(AccessibilityNodeInfo root, Visitor v) {
        walk(root, v, Long.MAX_VALUE);
    }

    /**
     * The same walk, ending by limit (an uptime) when that comes before its
     * own {@link #CAPTURE_BUDGET_MS}: a loop of reads (read_list) passes its
     * RPC deadline, so no read starts a fresh budget past it. The return value
     * distinguishes a complete search from a stopped or partially hidden one.
     */
    private static boolean walk(AccessibilityNodeInfo root, Visitor v, long limit) {
        return walk(root, v, limit, null);
    }

    /**
     * @param leftOut is shown each visible node the walk leaves out (see {@link #isProtectedNode}), and
     *     null when the walk reaches a limit before it has seen everything; or null
     */
    private static boolean walk(AccessibilityNodeInfo root, Visitor v, long limit, Visitor leftOut) {
        return walk(root, v, limit, leftOut, false);
    }

    // Only a focused-field lookup inside the exclusive viewer operation may
    // traverse an agent-protected window. No text or tree leaves this lookup.
    private static boolean walk(AccessibilityNodeInfo root, Visitor v, long limit, Visitor leftOut,
            boolean ownerFocus) {
        if (root == null || (!ownerFocus && isProtectedNode(root))) return false;
        boolean complete = true;
        boolean timedOut = false;
        ArrayDeque<AccessibilityNodeInfo> stack = new ArrayDeque<>();
        stack.push(root);
        int visited = 0;
        // Nodes that are not visible themselves, counted apart so that they never take the place of visible ones.
        int opened = 0;
        long deadline = Math.min(now() + CAPTURE_BUDGET_MS, limit);
        while (!stack.isEmpty() && visited < MAX_VISIT) {
            if (now() >= deadline) {
                timedOut = true;
                break;
            }
            AccessibilityNodeInfo n = stack.pop();
            if (n == root || n.isVisibleToUser()) {
                visited++;
                if (!v.visit(n)) return false;
            }
            for (int i = n.getChildCount() - 1; i >= 0; i--) {
                if (now() >= deadline) {
                    timedOut = true;
                    break;
                }
                AccessibilityNodeInfo c = n.getChild(i);
                if (c == null) {
                    complete = false;
                } else if (!ownerFocus && isProtectedNode(c)) {
                    complete = false;
                    if (leftOut != null && c.isVisibleToUser() && !leftOut.visit(c)) return false;
                } else if (c.isVisibleToUser()) {
                    stack.push(c);
                } else if (Visibility.opens(n, c) && ++opened <= MAX_VISIT) {
                    stack.push(c);
                }
            }
            if (timedOut) break;
        }
        boolean cut = timedOut || !stack.isEmpty() || opened > MAX_VISIT;
        if (cut && leftOut != null) leftOut.visit(null);
        return complete && !cut;
    }

    /** Text and description a node shows, minus placeholders and passwords. */
    private static String[] shownText(AccessibilityNodeInfo n) {
        String t = isPasswordNode(n) ? "" : realText(n).trim();
        String d = str(n.getContentDescription());
        if (isProtectedText(n, t) || isProtectedText(n, d)) return new String[] {"", ""};
        return new String[] {ownSafe(n, t), ownSafe(n, d)};
    }

    private long halfScreenArea() {
        int[] size = screenSize();
        return (long) size[0] * size[1] / 2;
    }

    /**
     * The node itself when it is clickable, else the nearest clickable ancestor
     * that is still "the same control": the climb stops at a scrolling container
     * or anything covering most of the screen (a clickable WebView or root), which
     * would turn a click on a label into a click on the page.
     */
    private AccessibilityNodeInfo actionableAncestor(AccessibilityNodeInfo n, boolean longClick) {
        return actionableAncestor(n, longClick, halfScreenArea());
    }

    private static AccessibilityNodeInfo actionableAncestor(AccessibilityNodeInfo n, boolean longClick, long half) {
        Rect b = new Rect();
        AccessibilityNodeInfo cur = n;
        for (int up = 0; up < 7 && cur != null; up++) {
            if (up > 0) {
                if (cur.isScrollable()) return null;
                cur.getBoundsInScreen(b);
                if ((long) b.width() * b.height() > half) return null;
            }
            // Not a holder that is passed through on the way to visible nodes: it is never a target itself.
            if (cur.isVisibleToUser() && (longClick ? cur.isLongClickable() : cur.isClickable())) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    /** Shared effective-clickable definition used by find() output and selector clickable filtering. */
    private static boolean isEffectivelyClickable(AccessibilityNodeInfo n, long half) {
        return n.isClickable() || actionableAncestor(n, false, half) != null;
    }

    /**
     * The selector in an action's parameters (text, desc, hint, text_regex,
     * res_id, class, editable, clickable, within, index), or null when none of
     * its matching keys is set. A bad text_regex is invalid_regex; nothing is sent.
     */
    static Selector selectorFrom(JSONObject p) throws BridgeException {
        return selectorFrom(p, true);
    }

    static Selector selectorFrom(JSONObject p, boolean input) throws BridgeException {
        if (p == null) return null;
        try {
            Selector within = null;
            if (p.has("within") && p.isNull("within")) {
                String msg = "within must be a string or an object.";
                throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
            }
            Object w = p.opt("within");
            // A within that names nothing (blank string or empty/blank object) is
            // refused, not dropped: dropping it would widen the match to the whole screen.
            if (w != null && !JSONObject.NULL.equals(w)) {
                if (w instanceof String) {
                    if (Selector.blank((String) w)) {
                        String msg = "within is blank: give a text, #res_id or an object.";
                        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
                    }
                    within = Selector.ofString((String) w);
                    if (within == null || within.isEmpty()) {
                        String msg = "within needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable.";
                        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
                    }
                } else if (w instanceof JSONObject) {
                    JSONObject o = (JSONObject) w;
                    validateOptions(o, SELECTOR_BASE_KEYS, input, "within", null);
                    within = new Selector(optStr(o, "text"), optStr(o, "desc"), optStr(o, "hint"),
                            optStr(o, "text_regex"), optStr(o, "res_id"), optStr(o, "class"),
                            strictBool(o, "editable", input), strictBool(o, "clickable", input), null, null);
                    if (within.isEmpty()) {
                        String msg = "within needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable.";
                        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
                    }
                } else {
                    String msg = "within must be a string or an object.";
                    throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
                }
            }
            Integer index = strictInt(p, "index", input);
            if (index != null && index < 0) {
                String msg = "index must be 0 or more.";
                throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
            }
            Boolean editable = strictBool(p, "editable", input);
            Boolean clickable = strictBool(p, "clickable", input);
            Selector sel = new Selector(optStr(p, "text"), optStr(p, "desc"), optStr(p, "hint"),
                    optStr(p, "text_regex"), optStr(p, "res_id"), optStr(p, "class"),
                    editable, clickable, within, index);
            return sel.isEmpty() ? null : sel;
        } catch (Selector.InvalidRegex e) {
            throw input ? BridgeException.notSent("invalid_regex", e.getMessage())
                    : BridgeException.failed("invalid_regex", e.getMessage());
        }
    }

    /** Parses a target selector (object or non-blank text shorthand), shared by phone_type and phone_click. */
    private static Selector parseTargetSelector(JSONObject p, String context) throws BridgeException {
        if (p == null || !p.has("target")) return null;
        if (p.isNull("target")) {
            throw BridgeException.notSent("invalid_args", "target must be a selector object or non-blank text.");
        }
        Object t = p.opt("target");
        Selector sel;
        if (t instanceof JSONObject) {
            JSONObject to = (JSONObject) t;
            validateOptions(to, SELECTOR_KEYS, true, context, null);
            sel = selectorFrom(to, true);
        } else if (t instanceof String) {
            if (Selector.blank((String) t)) {
                throw BridgeException.notSent("invalid_args", "target is blank.");
            }
            try {
                sel = selectorFrom(new JSONObject().put("text", t), true);
            } catch (BridgeException e) {
                throw e;
            } catch (Exception e) {
                throw BridgeException.notSent("invalid_args", "target is invalid.");
            }
        } else {
            throw BridgeException.notSent("invalid_args", "target must be a selector object or non-blank text.");
        }
        if (sel == null) {
            throw BridgeException.notSent("invalid_args",
                    "target needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable.");
        }
        return sel;
    }

    /** A node the selector matched, with how well. */
    private static final class Hit {
        final AccessibilityNodeInfo node;
        final int quality;

        Hit(AccessibilityNodeInfo node, int quality) {
            this.node = node;
            this.quality = quality;
        }
    }

    /**
     * Every visible node under root the selector matches, in document order,
     * limited to the inside of the within containers when there are any.
     * Protected nodes are skipped by the walk and protected text never
     * matches (shownText). Returns null when within matches no container.
     */
    private List<Hit> collectMatches(AccessibilityNodeInfo root, Selector sel) throws BridgeException {
        return collectMatches(root, sel, now() + CAPTURE_BUDGET_MS);
    }

    private List<Hit> collectMatches(AccessibilityNodeInfo root, Selector sel, final long limit) throws BridgeException {
        List<AccessibilityNodeInfo> scopes = new ArrayList<>();
        List<Hit> containers = null;
        if (sel.within != null) {
            containers = collectMatches(root, sel.within, limit);
            List<Hit> best = bestQuality(containers);
            if (best.isEmpty()) return null;
            for (Hit h : best) scopes.add(h.node);
        } else {
            scopes.add(root);
        }
        List<Hit> hits = matchInside(scopes, sel, sel.within != null, limit);
        if (!hits.isEmpty() || sel.within == null) return hits;
        // A list row rarely labels itself: the label is a sibling of the
        // button inside a plain row container. When nothing matched inside
        // the nodes within named, look inside the rows that hold them.
        List<AccessibilityNodeInfo> rows = new ArrayList<>();
        for (Hit h : bestQuality(containers)) {
            if (now() >= limit) break;
            AccessibilityNodeInfo row = rowContainer(h.node);
            if (row != null && !rows.contains(row)) rows.add(row);
        }
        return rows.isEmpty() ? hits : matchInside(rows, sel, true, limit);
    }

    /**
     * Drops scopes that sit inside another scope in the same list, so a broad
     * within (such as {editable: false}) never re-walks the same subtree for
     * every descendant container.
     */
    private static List<AccessibilityNodeInfo> pruneNestedScopes(List<AccessibilityNodeInfo> scopes) {
        if (scopes.size() <= 1) return scopes;
        Set<AccessibilityNodeInfo> set = new HashSet<>(scopes);
        List<AccessibilityNodeInfo> out = new ArrayList<>(scopes.size());
        for (AccessibilityNodeInfo s : scopes) {
            boolean nested = false;
            AccessibilityNodeInfo cur = s.getParent();
            for (int up = 0; up < 64 && cur != null; up++) {
                if (set.contains(cur)) {
                    nested = true;
                    break;
                }
                cur = cur.getParent();
            }
            if (!nested) out.add(s);
        }
        return out;
    }

    /** Every node under the scopes the selector matches, in document order; skipScope leaves the scopes out. */
    private List<Hit> matchInside(List<AccessibilityNodeInfo> scopes, Selector sel, final boolean skipScope,
            final long limit) throws BridgeException {
        List<AccessibilityNodeInfo> pruned = pruneNestedScopes(scopes);
        final boolean wantHint = sel.hint != null;
        final long half = sel.clickable != null ? halfScreenArea() : 0L;
        final Map<AccessibilityNodeInfo, Hit> out = new LinkedHashMap<>();
        try {
            for (final AccessibilityNodeInfo scope : pruned) {
                if (now() >= limit) break;
                walk(scope, n -> {
                    if (skipScope && n.equals(scope)) return true;
                    String[] td = shownText(n);
                    String hint = "";
                    if (wantHint) {
                        hint = str(n.getHintText());
                        if (isProtectedText(n, hint)) hint = "";
                        hint = ownSafe(n, hint);
                    }
                    int q = sel.match(td[0], td[1], hint, str(n.getViewIdResourceName()), str(n.getClassName()),
                            n.isEditable(), () -> isEffectivelyClickable(n, half));
                    if (q != Selector.NONE && !out.containsKey(n)) out.put(n, new Hit(n, q));
                    return true;
                }, limit);
            }
        } catch (Selector.RegexTimeout e) {
            throw BridgeException.notSent("invalid_regex", e.getMessage() + "; simplify the pattern.");
        }
        return new ArrayList<>(out.values());
    }

    /** A list or scrolling container, by what it does or what it is. */
    private static boolean isListLike(AccessibilityNodeInfo n) {
        if (n.isScrollable() || n.getCollectionInfo() != null) return true;
        String cls = str(n.getClassName());
        return cls.endsWith("RecyclerView") || cls.endsWith("ListView") || cls.endsWith("GridView")
                || cls.endsWith("ScrollView");
    }

    /**
     * The row or card a label sits in, for within: climbing from the label
     * to the nearest list (through wrappers of any size), the child of the
     * list on the way, narrowed down past wrappers as tall as the list and
     * past sections that hold other rows with labels of their own. Without
     * a list, the nearest clickable ancestor that is not most of the screen.
     * Never the list, the root or a container covering most of the screen;
     * null when there is no such row or the label is the row itself, so a
     * button in a neighbouring row is never taken for the label's.
     */
    private AccessibilityNodeInfo rowContainer(AccessibilityNodeInfo label) {
        int[] size = screenSize();
        long big = (long) size[0] * size[1] * 3 / 4;
        List<AccessibilityNodeInfo> path = new ArrayList<>();
        path.add(label);
        Rect b = new Rect();
        AccessibilityNodeInfo cur = label.getParent();
        for (int up = 0; up < 16 && cur != null; up++) {
            if (isListLike(cur)) return rowIn(cur, path);
            if (cur.getParent() == null) break;
            // The same nodes visibleChildren lists: holders it passes through are no rows.
            if (cur.isVisibleToUser()) path.add(cur);
            cur = cur.getParent();
        }
        for (int i = 1; i < path.size(); i++) {
            path.get(i).getBoundsInScreen(b);
            if ((long) b.width() * b.height() > big) break;
            if (path.get(i).isClickable()) return path.get(i);
        }
        return null;
    }

    /** rowContainer once it found the list: path runs from the label up to the list's child. */
    private static AccessibilityNodeInfo rowIn(AccessibilityNodeInfo listNode, List<AccessibilityNodeInfo> path) {
        Rect list = new Rect();
        listNode.getBoundsInScreen(list);
        Rect b = new Rect();
        int cand = path.size() - 1;
        while (cand >= 1) {
            AccessibilityNodeInfo c = path.get(cand);
            c.getBoundsInScreen(b);
            // ScrollView > LinearLayout > rows: the wrapper is not a row.
            boolean wrapper = visibleChildren(c).size() >= 2
                    && b.height() * 10L >= list.height() * 9L && b.width() * 10L >= list.width() * 9L;
            if (!wrapper && !holdsOtherRows(c, path.get(cand - 1))) break;
            cand--;
        }
        return cand >= 1 ? path.get(cand) : null;
    }

    /**
     * Whether c is a section rather than one row: own is itself a container,
     * and beside own c holds a full-width container stacked above or below it
     * that looks like a sibling row (its own label, a clickable row, or a
     * same-class row container holding controls). When own is a leaf label, c
     * is the tightest container around it.
     */
    private static boolean holdsOtherRows(AccessibilityNodeInfo c, AccessibilityNodeInfo own) {
        if (own.getChildCount() == 0) return false;
        List<AccessibilityNodeInfo> kids = visibleChildren(c);
        if (kids.size() < 2) return false;
        Rect cb = new Rect();
        c.getBoundsInScreen(cb);
        Rect ob = new Rect();
        own.getBoundsInScreen(ob);
        Rect kb = new Rect();
        for (AccessibilityNodeInfo k : kids) {
            if (k.equals(own) || k.getChildCount() == 0) continue;
            k.getBoundsInScreen(kb);
            boolean stacked = kb.top >= ob.bottom || kb.bottom <= ob.top;
            if (!stacked || kb.width() * 10L < cb.width() * 6L) continue;
            if (hasOwnLabel(k, 0) || k.isClickable() || hasInteractive(k, 0)) return true;
        }
        return false;
    }

    /** Whether n holds any interactive control below it (a button-only sibling row). */
    private static boolean hasInteractive(AccessibilityNodeInfo n, int depth) {
        for (AccessibilityNodeInfo k : visibleChildren(n)) {
            if (k.isClickable() || k.isLongClickable() || k.isCheckable() || k.isEditable()) return true;
            if (depth < 4 && hasInteractive(k, depth + 1)) return true;
        }
        return false;
    }

    /** Whether n holds visible text outside any control below it: a row label rather than a button caption. */
    private static boolean hasOwnLabel(AccessibilityNodeInfo n, int depth) {
        for (AccessibilityNodeInfo k : visibleChildren(n)) {
            if (k.isClickable() || k.isLongClickable() || k.isCheckable() || k.isEditable()) continue;
            if (!Selector.norm(shownText(k)[0]).isEmpty()) return true;
            if (depth < 4 && hasOwnLabel(k, depth + 1)) return true;
        }
        return false;
    }

    /** The exact matches when there are any, else the partial ones. */
    private static List<Hit> bestQuality(List<Hit> hits) {
        List<Hit> exact = new ArrayList<>();
        if (hits == null) return exact;
        for (Hit h : hits) if (h.quality == Selector.EXACT) exact.add(h);
        return exact.isEmpty() ? hits : exact;
    }

    private static List<AccessibilityNodeInfo> orderedMatches(List<Hit> hits) {
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        for (Hit h : bestQuality(hits)) nodes.add(h.node);
        sortReading(nodes);
        return nodes;
    }

    /** Sorts nodes into reading order: top to bottom, then a row left to right (Selector.readingOrder). */
    private static void sortReading(List<AccessibilityNodeInfo> nodes) {
        int n = nodes.size();
        int[] left = new int[n];
        int[] top = new int[n];
        Rect r = new Rect();
        for (int k = 0; k < n; k++) {
            nodes.get(k).getBoundsInScreen(r);
            left[k] = r.left;
            top[k] = r.top;
        }
        int[] order = Selector.readingOrder(left, top);
        List<AccessibilityNodeInfo> sorted = new ArrayList<>(n);
        for (int idx : order) sorted.add(nodes.get(idx));
        nodes.clear();
        nodes.addAll(sorted);
    }

    private static BridgeException noMatch(Selector sel, String why) {
        return BridgeException.notSent("no_match", "No visible node matches " + sel.describe()
                + (why == null ? "." : ": " + why + ".")).withScreen();
    }

    /**
     * Resolves a selector to the single target it names. An exact match wins
     * when it is unique; several distinct targets are never guessed between
     * and come back as ambiguous_selector with candidates, unless index picks
     * one of them in reading order. For a click the target is the clickable
     * control a matched label belongs to; for typing (editable) only input
     * fields count.
     */
    private AccessibilityNodeInfo resolveSelector(Selector sel, boolean longClick, boolean editable, JSONObject p)
            throws Exception {
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null) {
            throw BridgeException.notSent("no_active_window", "No active window to search.").withScreen();
        }
        List<Hit> hits = collectMatches(root, sel);
        if (hits == null) throw noMatch(sel, "no container matches within");
        if (editable) {
            List<Hit> fields = new ArrayList<>();
            for (Hit h : hits) if (h.node.isEditable()) fields.add(h);
            hits = fields;
        }
        List<Hit> pool = bestQuality(hits);
        if (pool.isEmpty()) throw noMatch(sel, editable ? "no input field" : null);

        // target -> matched node, in document order
        Map<AccessibilityNodeInfo, AccessibilityNodeInfo> targetsOf = new LinkedHashMap<>();
        Set<AccessibilityNodeInfo> clickableTargets = new HashSet<>();
        for (Hit h : pool) {
            AccessibilityNodeInfo target = h.node;
            if (!editable) {
                AccessibilityNodeInfo actionable = actionableAncestor(h.node, longClick);
                if (actionable != null) {
                    target = actionable;
                    clickableTargets.add(target);
                }
            }
            if (!targetsOf.containsKey(target)) targetsOf.put(target, h.node);
        }
        // A plain label that merely repeats the text is not a rival to a clickable target.
        List<AccessibilityNodeInfo> targets = new ArrayList<>();
        for (AccessibilityNodeInfo t : targetsOf.keySet()) if (clickableTargets.contains(t)) targets.add(t);
        if (targets.isEmpty()) targets.addAll(targetsOf.keySet());

        if (sel.index != null) {
            sortReading(targets);
            if (sel.index >= targets.size()) {
                throw noMatch(sel, "index " + sel.index + " is out of range, " + targets.size()
                        + (targets.size() == 1 ? " target matches" : " targets match"));
            }
            return targets.get(sel.index);
        }
        if (targets.size() == 1) return targets.get(0);

        sortReading(targets);
        JSONObject screen = captureScreen(p);
        JSONArray candidates = new JSONArray();
        for (AccessibilityNodeInfo t : targets) {
            if (candidates.length() >= 8) break;
            String[] td = shownText(targetsOf.get(t));
            candidates.put(candidateJson(t, !td[0].isEmpty() ? td[0] : td[1]));
        }
        throw BridgeException.notSent("ambiguous_selector",
                        targets.size() + " targets match; refusing to guess. Add index or a narrower key.")
                .put("candidates", candidates)
                .put("screen", screen);
    }

    /** Reads just one field, without replacing the generation or using clipped find results. */
    JSONObject readText(JSONObject p, long deadline) throws Exception {
        validateOptions(p, READ_TEXT_KEYS, false, "phone.readText", null);
        int max = boundedInt(p, "max_text_len", 4000, 1, 8192, false);
        String take = p.optString("take", "text");
        if (!"text".equals(take) && !"desc".equals(take) && !"hint".equals(take)) {
            throw BridgeException.failed("invalid_args", "take must be text, desc or hint.");
        }
        Integer id = strictInt(p, "node_id", false);
        Selector sel = selectorFrom(p, false);
        if ((id == null) == (sel == null) || (id != null && (p.has("within") || p.has("index")))) {
            throw BridgeException.failed("invalid_args", "Give either node_id or a selector.");
        }

        ScreenTree.N n = null;
        Entry entry = null;
        if (id != null) {
            AccessibilityNodeInfo node;
            Generation g = current;
            try {
                node = resolveNode(id);
            } catch (BridgeException e) {
                // Input failures attach a replacement screen. A field read should stay small.
                throw BridgeException.failed(e.code, e.getMessage());
            }
            entry = g == null ? null : g.get(id);
            if (entry == null || current != g) throw BridgeException.failed("stale_node", "The tree changed.");
            if (!isProtectedNode(node)) n = ScreenTree.describe(node);
        } else {
            AccessibilityNodeInfo root = getActiveRoot(deadline);
            if (root != null) {
                List<Hit> hits = collectMatches(root, sel, Math.min(deadline, now() + CAPTURE_BUDGET_MS));
                int index = sel.index == null ? 0 : sel.index;
                for (AccessibilityNodeInfo node : orderedMatches(hits)) {
                    if (now() >= deadline) break;
                    if (isProtectedNode(node)) continue;
                    // A hidden notification can still match by class or resource ID.
                    // Only readable rows count toward the requested position.
                    ScreenTree.N candidate = ScreenTree.describe(node);
                    if (candidate.hidden) continue;
                    if (index-- == 0) {
                        n = candidate;
                        break;
                    }
                }
            }
        }
        if (now() >= deadline) throw BridgeException.failed("deadline_exceeded", "Text lookup timed out.");
        if (n == null || n.hidden) throw BridgeException.failed("no_match", "No visible node matches the selector.");
        if (n.password) throw BridgeException.guarded("sensitive_field", "Cannot read a password field.");

        // A tree row can include several child labels. Recheck them on the live row:
        // resolveNode checks the parent's own fields, which may be empty on recycled rows.
        if (entry != null && entry.merged != null) {
            n = capture(p, deadline, entry).row;
            if (n == null) throw BridgeException.failed("stale_node", "The row labels could not be verified.");
        }
        String value = "desc".equals(take) ? n.desc : "hint".equals(take) ? n.hint : ScreenTree.label(n);
        int end = 0;
        for (int i = 0; i < max && end < value.length(); i++) {
            end += Character.charCount(value.codePointAt(end));
        }
        return new JSONObject().put("text", value.substring(0, end)).put("truncated", end < value.length());
    }

    /**
     * Read-only: every visible node a selector matches, with node_ids from a
     * fresh tree (so a later click can use them). The tree goes through
     * capture, so a protected app answers blocked_app and protected text never
     * matches.
     */
    public JSONObject find(JSONObject p) throws Exception {
        return find(p, Long.MAX_VALUE);
    }

    public JSONObject find(JSONObject p, long deadline) throws Exception {
        validateOptions(p, FIND_KEYS, false, "find", null);
        SettleMode settleMode = parseSettle(p, false);
        Selector sel = selectorFrom(p, false);
        if (sel == null) {
            throw BridgeException.failed("invalid_args",
                    "Give a selector: text, desc, hint, text_regex, res_id, class, editable or clickable.");
        }
        int max = boundedInt(p, "max", 50, 1, 200, false);
        steadyScreen(settleMode, deadline);
        if (now() >= deadline) {
            throw BridgeException.failed("deadline_exceeded",
                    "The request ran out of time before searching the screen.");
        }
        JSONObject out = new JSONObject();
        AccessibilityNodeInfo root = getActiveRoot(deadline);
        List<AccessibilityWindowInfo> ws = windowsSafe(deadline);
        Generation g = reusableGeneration(ws, root, deadline);
        // A tree with too few ids left for this answer is not added to: the
        // matches start a fresh one instead of coming back without ids.
        if (g != null && g.free() < max) g = null;
        if (g != null) {
            // The screen is the one the latest tree showed: the matches join
            // that tree, and the ids it (or an earlier find) gave stay valid.
            out.put("package", g.snap.fgPkg);
        } else {
            JSONObject treeParams = new JSONObject().put("format", "json").put("max_nodes", 300);
            Capture cap = capture(treeParams, deadline);
            String err = cap.screen.optString("error", "");
            if ("blocked_app".equals(err)) {
                throw BridgeException.blockedApp(cap.screen.optString("blocked_package", ""));
            }
            if ("deadline_exceeded".equals(err)) {
                throw BridgeException.failed("deadline_exceeded",
                        "The request ran out of time before searching the screen.");
            }
            out.put("package", cap.snap.fgPkg);
            root = getActiveRoot(deadline);
            if (root == null) {
                if (now() >= deadline) {
                    throw BridgeException.failed("deadline_exceeded",
                            "The request ran out of time before searching the screen.");
                }
                out.put("count", 0);
                out.put("matches", new JSONArray());
                return out;
            }
            if (!err.isEmpty()) {
                out.put("count", 0);
                out.put("matches", new JSONArray());
                return out;
            }
            g = current;
        }
        if (now() >= deadline) {
            throw BridgeException.failed("deadline_exceeded",
                    "The request ran out of time before searching the screen.");
        }
        List<Hit> hits = collectMatches(root, sel, Math.min(now() + CAPTURE_BUDGET_MS, deadline));
        if (now() >= deadline) {
            throw BridgeException.failed("deadline_exceeded",
                    "The request ran out of time while searching the screen.");
        }
        List<AccessibilityNodeInfo> nodes = orderedMatches(hits);
        if (sel.index != null) {
            nodes = sel.index < nodes.size()
                    ? new ArrayList<>(Collections.singletonList(nodes.get(sel.index)))
                    : new ArrayList<>();
        }
        long half = halfScreenArea();
        JSONArray matches = new JSONArray();
        for (AccessibilityNodeInfo node : nodes) {
            if (matches.length() >= max) break;
            ScreenTree.N n = ScreenTree.describe(node);
            if (n.hidden) continue;
            JSONObject o = new JSONObject();
            int id = g == null ? -1 : g.idFor(n);
            if (id > 0) o.put("node_id", id);
            o.put("text", clip(n.text, 500));
            o.put("desc", clip(n.desc, 300));
            o.put("hint", clip(n.hint, 120));
            o.put("res_id", n.resId);
            o.put("class", n.cls);
            o.put("bounds", boundsJson(n.b));
            o.put("clickable", isEffectivelyClickable(node, half));
            o.put("editable", n.editable);
            o.put("enabled", n.enabled);
            if (n.checkable) o.put("checked", n.checked);
            if (n.password) o.put("password", true);
            matches.put(o);
        }
        out.put("count", nodes.size());
        if (nodes.size() > matches.length()) out.put("truncated", true);
        out.put("matches", matches);
        return out;
    }

    // ---------------------------------------------------------------- gestures

    private enum Gesture { COMPLETED, CANCELLED, REJECTED, TIMEOUT }

    private Gesture runGesture(Path path, long durationMs, int x, int y) throws BridgeException {
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, durationMs))
                .build();
        return runGesture(gd, durationMs, x, y);
    }

    // Waiting for Android to publish the curtain's touch region takes one or more
    // frames. Pin the underlying windows, including dialogs and non-rectangular
    // occluders, so a point checked before the wait cannot land in a different window.
    final class GestureTarget {
        private final int rotation = displayRotation();
        private final int[] size = screenSize();
        private final List<AccessibilityWindowInfo> windows = windowsSafe();
        private final Snapshot active = snapshot(windows, getActiveRoot());

        boolean unchanged() {
            List<AccessibilityWindowInfo> current = windowsSafe();
            if (windows.isEmpty() || current.size() != windows.size()
                    || rotation != displayRotation() || !Arrays.equals(size, screenSize())) return false;
            Snapshot now = snapshot(current, getActiveRoot());
            if (!active.sameWindow(now) || !eq(active.fgPkg, now.fgPkg)) return false;
            Region before = new Region(), after = new Region();
            for (int i = 0; i < windows.size(); i++) {
                AccessibilityWindowInfo a = windows.get(i), b = current.get(i);
                if (a.getId() != b.getId() || a.getType() != b.getType()
                        || a.isActive() != b.isActive() || a.isFocused() != b.isFocused()) return false;
                a.getRegionInScreen(before);
                b.getRegionInScreen(after);
                if (!before.equals(after)) return false;
            }
            return true;
        }
    }

    private void checkGestureTarget(BlackScreen.Pass pass) throws BridgeException {
        if (pass == null) return;
        refreshCache();
        recheckScreen();
        guardInput(false);
        if (!pass.canDispatch()) {
            throw BridgeException.notSent("gesture_rejected", "Screen changed before the gesture was sent.");
        }
    }

    private Gesture runGesture(GestureDescription gd, long totalDurationMs, int... starts) throws BridgeException {
        BlackScreen screen = blackScreen;
        try (BlackScreen.Pass pass = screen == null ? null : screen.allow(starts)) {
            checkGestureTarget(pass);
            Gesture result = dispatchAndWait(gd, totalDurationMs);
            return pass != null && pass.intercepted ? Gesture.CANCELLED : result;
        }
    }

    private Gesture dispatchAndWait(GestureDescription gd, long totalDurationMs) throws BridgeException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Gesture> result = new AtomicReference<>(Gesture.TIMEOUT);
        InputPauseGuard.beforeInput(this);
        boolean dispatched = dispatchGesture(gd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                result.set(Gesture.COMPLETED);
                latch.countDown();
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                result.set(Gesture.CANCELLED);
                latch.countDown();
            }
        }, null);
        if (!dispatched) return Gesture.REJECTED;
        try {
            latch.await(totalDurationMs + 2000, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        return result.get();
    }

    /** A cancelled or unconfirmed gesture may have touched the screen partway. */
    private static void requireCompleted(Gesture g) throws BridgeException {
        switch (g) {
            case COMPLETED:
                return;
            case REJECTED:
                throw BridgeException.notSent("gesture_rejected", "The system refused to dispatch the gesture.");
            case CANCELLED:
                throw BridgeException.unknown("gesture_cancelled",
                        "The gesture was cancelled partway and may have partly landed.").withScreen();
            default:
                throw BridgeException.unknown("gesture_timeout",
                        "The gesture was dispatched but never confirmed.").withScreen();
        }
    }

    /** How long a dispatched tap, double tap, and long press keep the finger down. */
    private static final long TAP_MS = 80;
    private static final long OWNER_TAP_MS = 32;
    private static final long LONG_PRESS_MS = 700;
    private static final long DOUBLE_TAP_STROKE_MS = 60;
    // Android ViewConfiguration.DOUBLE_TAP_MIN_TIME is 40ms and DOUBLE_TAP_TIMEOUT is 300ms.
    private static final long DOUBLE_TAP_GAP_MS = 80;
    private static final long DOUBLE_TAP_TOTAL_MS = DOUBLE_TAP_STROKE_MS * 2 + DOUBLE_TAP_GAP_MS;

    private Gesture tap(int x, int y, boolean longPress) throws BridgeException {
        Path p = new Path();
        p.moveTo(x, y);
        return runGesture(p, longPress ? LONG_PRESS_MS : TAP_MS, x, y);
    }

    // The owner touches the rendered display, including the keyboard,
    // notifications and system bars. Never consult the agent's tree or cursor.
    private void checkOwnerLayout(long layout) throws BridgeException {
        TakeControl.requireViewer(this);
        if (layout != ownerLayout) {
            throw BridgeException.notSent("stale_screenshot", "The screen changed before input.");
        }
    }

    void ownerPress(int x, int y, long layout, boolean longPress) throws BridgeException {
        Path path = new Path();
        path.moveTo(x, y);
        checkOwnerLayout(layout);
        requireCompleted(runGesture(path, longPress ? LONG_PRESS_MS : OWNER_TAP_MS, x, y));
    }

    void ownerSwipe(int x1, int y1, int x2, int y2, long layout, int durationMs) throws BridgeException {
        checkOwnerLayout(layout);
        requireCompleted(swipe(x1, y1, x2, y2, Math.max(50, Math.min(durationMs, 3000))));
    }

    private Gesture doubleTap(int x, int y) throws BridgeException {
        Path p1 = new Path();
        p1.moveTo(x, y);
        Path p2 = new Path();
        p2.moveTo(x, y);
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p1, 0, DOUBLE_TAP_STROKE_MS))
                .addStroke(new GestureDescription.StrokeDescription(
                        p2, DOUBLE_TAP_STROKE_MS + DOUBLE_TAP_GAP_MS, DOUBLE_TAP_STROKE_MS))
                .build();
        return runGesture(gd, DOUBLE_TAP_TOTAL_MS, x, y);
    }

    private Gesture swipe(int x1, int y1, int x2, int y2, long durationMs) throws BridgeException {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        return runGesture(p, durationMs, x1, y1);
    }

    /**
     * Press-hold-drag: when holdMs > 0, uses StrokeDescription(willContinue=true)
     * followed by continueStroke() after the hold so the finger stays
     * down continuously from the long-press into the move. If the second stroke is
     * refused after the hold already landed, reports CANCELLED (outcome=unknown),
     * never REJECTED (outcome=not_sent).
     */
    private void dragGesture(int x1, int y1, int x2, int y2, int toWinId, long holdMs, long durationMs)
            throws BridgeException {
        Path movePath = new Path();
        movePath.moveTo(x1, y1);
        movePath.lineTo(x2, y2);
        if (holdMs <= 0) {
            cursorDrag(x1, y1, x2, y2, durationMs);
            requireCompleted(runGesture(movePath, durationMs, x1, y1));
            return;
        }
        BlackScreen screen = blackScreen;
        try (BlackScreen.Pass pass = screen == null ? null : screen.allow(x1, y1)) {
            holdAndDrag(x1, y1, x2, y2, toWinId, holdMs, durationMs, movePath, pass);
            if (pass != null && pass.intercepted) requireCompleted(Gesture.CANCELLED);
        }
    }

    private void holdAndDrag(int x1, int y1, int x2, int y2, int toWinId, long holdMs,
            long durationMs, Path movePath, BlackScreen.Pass pass) throws BridgeException {
        Path holdPath = new Path();
        holdPath.moveTo(x1, y1);
        GestureDescription.StrokeDescription holdStroke =
                new GestureDescription.StrokeDescription(holdPath, 0, holdMs, true);
        GestureDescription holdGd = new GestureDescription.Builder()
                .addStroke(holdStroke)
                .build();

        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean expired = new AtomicBoolean(false);
        AtomicReference<Gesture> result = new AtomicReference<>(Gesture.TIMEOUT);
        AtomicReference<BridgeException> abortError = new AtomicReference<>();
        cursorPress(x1, y1, holdMs);
        InputPauseGuard request = InputPauseGuard.request(this);
        checkGestureTarget(pass);
        InputPauseGuard.beforeInput(this);
        long moveAt = now() + holdMs;
        boolean dispatched = dispatchGesture(holdGd, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription gestureDescription) {
                // A stationary, continuing stroke can complete on DOWN alone. Keep the
                // pointer down until the deadline, then recheck the screen and pause state.
                if (now() < moveAt) {
                    new Handler(getMainLooper()).postAtTime(this::move, moveAt);
                } else {
                    move();
                }
            }

            private void move() {
                if (expired.get()) return;
                String stop = stepStop();
                if (stop != null) {
                    BridgeException ex = BridgeException.unknown(stop,
                            "The drag stopped before moving because the phone state changed (" + stop
                                    + "); the initial press already landed.");
                    if (!GUARD_STOPS.contains(stop)) ex.withScreen();
                    if ("device_locked".equals(stop)) {
                        ex.put("credential_required", LockScreen.needsCredential(PhoneAccessibilityService.this));
                    }
                    abortError.set(ex);
                    result.set(Gesture.CANCELLED);
                    latch.countDown();
                    return;
                }
                try {
                    rejectIfCovered(x2, y2, toWinId, false);
                } catch (BridgeException covered) {
                    abortError.set(BridgeException.unknown(covered.code,
                            "The drag stopped before moving because the destination became covered; "
                                    + "the initial press already landed.").withScreen());
                    result.set(Gesture.CANCELLED);
                    latch.countDown();
                    return;
                }
                GestureDescription.StrokeDescription moveStroke =
                        holdStroke.continueStroke(movePath, 0, durationMs, false);
                GestureDescription moveGd = new GestureDescription.Builder()
                        .addStroke(moveStroke)
                        .build();
                cursorDrag(x1, y1, x2, y2, durationMs);
                if (pass != null && !pass.canDispatch()) {
                    // Only the hold landed. Rotation can revoke the pass during it.
                    result.set(Gesture.CANCELLED);
                    latch.countDown();
                    return;
                }
                // The callback runs off the RPC thread, without its ThreadLocal.
                if (request.stale(PhoneAccessibilityService.this)) {
                    abortError.set(BridgeException.unknown("paused",
                            "Paused before moving. The initial press already landed."));
                    result.set(Gesture.CANCELLED);
                    latch.countDown();
                    return;
                }
                if (expired.get()) return;
                boolean moved = dispatchGesture(moveGd, new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gd2) {
                        result.set(Gesture.COMPLETED);
                        latch.countDown();
                    }

                    @Override
                    public void onCancelled(GestureDescription gd2) {
                        result.set(Gesture.CANCELLED);
                        latch.countDown();
                    }
                }, null);
                if (!moved) {
                    // The hold already touched the screen; never report not_sent.
                    result.set(Gesture.CANCELLED);
                    latch.countDown();
                }
            }

            @Override
            public void onCancelled(GestureDescription gestureDescription) {
                result.set(Gesture.CANCELLED);
                latch.countDown();
            }
        }, null);
        if (!dispatched) {
            requireCompleted(Gesture.REJECTED);
            return;
        }
        try {
            if (!latch.await(holdMs + durationMs + 3000, TimeUnit.MILLISECONDS)) {
                expired.set(true);
            }
        } catch (InterruptedException ignored) {
            expired.set(true);
            Thread.currentThread().interrupt();
        }
        if (abortError.get() != null) throw abortError.get();
        requireCompleted(result.get());
    }

    private Gesture pinchGesture(int f1x1, int f1y1, int f1x2, int f1y2,
            int f2x1, int f2y1, int f2x2, int f2y2, long durationMs) throws BridgeException {
        Path p1 = new Path();
        p1.moveTo(f1x1, f1y1);
        p1.lineTo(f1x2, f1y2);
        Path p2 = new Path();
        p2.moveTo(f2x1, f2y1);
        p2.lineTo(f2x2, f2y2);
        GestureDescription gd = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p1, 0, durationMs))
                .addStroke(new GestureDescription.StrokeDescription(p2, 0, durationMs))
                .build();
        return runGesture(gd, durationMs, f1x1, f1y1, f2x1, f2y1);
    }

    // ---------------------------------------------------------------- screenshot

    private static final int MAX_SCREENSHOT_CALLERS = 16;
    /** file_id -> delivered JPEG bytes; cleared with the cached screenshot geometry. */
    ImageStore images = new ImageStore();
    private final Map<String, Screenshot> lastScreenshots =
            new LinkedHashMap<String, Screenshot>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Screenshot> eldest) {
                    return size() > MAX_SCREENSHOT_CALLERS;
                }
            };

    private Screenshot lastScreenshotFor(JSONObject p) {
        String caller = p.optString(RpcDispatcher.PARAM_CALLER_ID, "");
        synchronized (lastScreenshots) {
            return lastScreenshots.get(caller);
        }
    }

    private void recordScreenshot(JSONObject p, Screenshot shot) {
        String caller = p.optString(RpcDispatcher.PARAM_CALLER_ID, "");
        synchronized (lastScreenshots) {
            lastScreenshots.put(caller, shot);
        }
    }

    private void clearScreenshots() {
        synchronized (lastScreenshots) {
            lastScreenshots.clear();
        }
        images.clear();
    }

    /** One screenshot is encoded at a time, off the main thread. */
    private static final Executor SHOT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-screenshot");
        t.setDaemon(true);
        return t;
    });

    /** Package-private so Robolectric tests can supply a software bitmap when HardwareBuffer is absent. */
    Bitmap screenshotBitmap(ScreenshotResult screenshot, Screenshot shot) throws BridgeException {
        return readScreenshot(screenshot, shot, false);
    }

    Bitmap readScreenshot(ScreenshotResult screenshot, Screenshot shot, boolean scale) throws BridgeException {
        HardwareBuffer hb = screenshot.getHardwareBuffer();
        Bitmap hw = null;
        try {
            hw = Bitmap.wrapHardwareBuffer(hb, screenshot.getColorSpace());
            if (hw == null) throw new IllegalStateException("Cannot wrap screenshot");
            shot.checkSize(hw.getWidth(), hw.getHeight());
            if (scale && shot.width < shot.screenWidth) {
                try {
                    Bitmap small = OwnerFrameEncoder.downsample(hw, shot);
                    if (small != null) return small;
                } catch (RuntimeException | LinkageError ignored) {
                    // Some devices cannot rasterize hardware images offscreen.
                }
            }
            Bitmap soft = hw.copy(Bitmap.Config.ARGB_8888, shot.drawOnSource());
            if (soft == null) throw new IllegalStateException("Cannot copy screenshot");
            return soft;
        } finally {
            if (hw != null) hw.recycle();
            if (hb != null) hb.close();
        }
    }

    // A display capture would show the curtain. Never lift it for the camera or
    // capture behind a dialog, keyboard or another app. Require screen coordinates.
    private void checkCurtainWindow(Screenshot.ScreenContext ctx) throws BridgeException {
        if (Build.VERSION.SDK_INT < 34) {
            throw BridgeException.failed("unsupported", "Screenshots with black screen require Android 14 or later.");
        }
        guardInput(false);
        boolean found = false;
        Rect bounds = new Rect();
        for (AccessibilityWindowInfo w : windowsSafe()) {
            w.getBoundsInScreen(bounds);
            if (w.getType() == AccessibilityWindowInfo.TYPE_SYSTEM && !w.isFocused() && !w.isActive()
                    && SYSTEM_UI.equals(windowPackage(w))
                    && (bounds.height() <= ctx.height / 10 || bounds.width() <= ctx.width / 10)) continue;
            if (found || w.getId() != ctx.windowId || !w.isFocused()
                    || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                    || ctx.fgPkg == null || !ctx.fgPkg.equals(windowPackage(w))
                    || !bounds.equals(new Rect(0, 0, ctx.width, ctx.height))) {
                throw BridgeException.failed("screenshot_failed", "Black screen needs one full-screen app to capture.");
            }
            found = true;
        }
        if (!found) throw BridgeException.failed("screenshot_failed", "No full-screen app to capture.");
    }

    public JSONObject takeScreenshotBase64(JSONObject p) throws Exception {
        Screenshot shot = Screenshot.create(screenContext(), p, lastScreenshotFor(p));
        JSONObject out = deliver(shot, captureModern(shot, p.optInt("quality", 75), false, null));
        recordScreenshot(p, shot);
        return out;
    }

    // Android rejects takeScreenshot requests <= 333 ms apart, including
    // one just before handoff. Only the viewer uses this scheduling hint.
    private volatile long nextScreenshotAt;

    long ownerCaptureDelay() {
        return Math.max(0, nextScreenshotAt - SystemClock.uptimeMillis());
    }

    private Screenshot.Encoded captureModern(Screenshot shot, int quality, boolean owner,
            OwnerFrameEncoder stream) throws Exception {
        if (Build.VERSION.SDK_INT < 30) {
            throw BridgeException.failed("unsupported", "takeScreenshot requires Android 11+ (API 30)");
        }
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Screenshot.Encoded> outRef = new AtomicReference<>();
        AtomicReference<BridgeException> errRef = new AtomicReference<>();

        BlackScreen curtain = blackScreen;
        Screenshot.ScreenContext ctx = null;
        if (curtain != null) {
            // Keep the viewer connected until the owner lifts the curtain locally.
            // Android 13 cannot capture an individual window behind it.
            if (owner && Build.VERSION.SDK_INT < 34) {
                throw BridgeException.failed("screenshot_failed", "Black screen is active.");
            }
            ctx = screenContext();
            shot.checkContext(ctx);
            checkCurtainWindow(ctx);
        }
        AgentOverlay ov = curtain == null ? overlay : null;
        try {
            if (!BrowserDisplay.phoneStarted()) throw BridgeException.notSent("busy", "The browser preview is still closing.");
            if (ov != null) ov.suppressForScreenshot(true);
            // Copying, scaling and compressing a full-screen bitmap takes long
            // enough to stall the main thread, which also delivers this
            // service's accessibility events; the callback runs elsewhere.
            TakeScreenshotCallback callback = new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult screenshot) {
                    Bitmap soft = null;
                    try {
                        soft = stream == null
                                ? screenshotBitmap(screenshot, shot) : readScreenshot(screenshot, shot, true);
                        outRef.set(stream == null ? shot.encode(soft, quality) : stream.encode(soft, shot, quality));
                    } catch (BridgeException e) {
                        errRef.set(e);
                    } catch (Exception e) {
                        errRef.set(BridgeException.failed("screenshot_failed", "Could not encode the screenshot."));
                    } finally {
                        if (soft != null) soft.recycle();
                        latch.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    BridgeException failure = BridgeException.failed("screenshot_failed",
                            "takeScreenshot failed with errorCode=" + errorCode);
                    if (owner && errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        failure.put("interval_short", true);
                    }
                    errRef.set(failure);
                    latch.countDown();
                }
            };
            nextScreenshotAt = SystemClock.uptimeMillis() + 335;
            if (curtain != null) takeScreenshotOfWindow(ctx.windowId, SHOT_EXECUTOR, callback);
            else takeScreenshot(Display.DEFAULT_DISPLAY, SHOT_EXECUTOR, callback);

            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw BridgeException.failed("screenshot_timeout", "takeScreenshot timed out");
            }
        } finally {
            if (ov != null) ov.suppressForScreenshot(false);
            BrowserDisplay.phoneFinished();
        }
        if (errRef.get() != null) {
            throw errRef.get();
        }
        if (blackScreen != curtain) {
            throw BridgeException.failed("stale_screenshot", "Black screen changed during capture.");
        }
        // A callback that arrives after the timeout must not replace the last delivered geometry.
        checkCapture(owner);
        if (curtain != null) checkCurtainWindow(ctx);
        shot.checkContext(screenContext());
        return outRef.get();
    }

    /** Owner JPEGs never enter the agent image store or its coordinate cache. */
    JSONObject captureOwnerFrame(Screenshot shot, OwnerFrameEncoder stream) throws Exception {
        TakeControl.requireViewer(this);
        Screenshot.Encoded encoded;
        try {
            encoded = LegacyScreenCapture.isLegacy() ? captureLegacy(shot, 60, true) : captureModern(shot, 60, true, stream);
        } catch (BridgeException e) {
            if (!e.extra.optBoolean("interval_short")) throw e;
            // Binder scheduling jitter can put the request just inside
            // the limit. A rejected capture doesn't restart Android's timer.
            nextScreenshotAt = SystemClock.uptimeMillis() + 33;
            return new JSONObject().put("ok", true).put("retry_ms", 33);
        }
        guardInput(false);
        if (stream != null && stream.hashes != null) return encoded.result;
        return new JSONObject().put("base64", encoded.result.getString("base64"))
                .put("image_width", shot.width).put("image_height", shot.height)
                .put("screenshot_id", shot.id);
    }

    void invalidateScreenReferences() {
        clearOwnerUpdate();
        current = null;
        noteInput();
        clearScreenshots();
        refreshCache();
    }

    // ---------------------------------------------------------------- click

    public JSONObject click(JSONObject p) throws Exception {
        validateOptions(p, CLICK_KEYS, true, "phone.click", null);
        SettleMode settleMode = parseSettle(p, true);
        boolean longClick = p.optBoolean("long_click", false);
        boolean doubleClick = p.optBoolean("double_click", false);
        if (longClick && doubleClick) {
            throw BridgeException.notSent("invalid_args", "Cannot combine long_click and double_click.");
        }
        Integer nodeId = strictInt(p, "node_id", true);
        Selector targetSel = parseTargetSelector(p, "phone.click.target");
        boolean hasTopSelAny = false;
        for (String k : SELECTOR_KEYS) {
            if (p.has(k)) {
                hasTopSelAny = true;
                break;
            }
        }
        if (targetSel != null && hasTopSelAny) {
            throw BridgeException.notSent("invalid_args",
                    "Do not mix target with top-level selector keys.");
        }
        Selector topSel = targetSel != null ? null : selectorFrom(p, true);
        Selector sel = targetSel != null ? targetSel : topSel;
        Integer x = strictInt(p, "x", true);
        Integer y = strictInt(p, "y", true);
        boolean hasSelectorMod = targetSel == null && (hasValue(p, "within") || hasValue(p, "index"));
        boolean hasCoords = x != null || y != null;
        boolean hasCoordMod = hasValue(p, "coord_space") || hasValue(p, "screenshot_id");
        if (hasSelectorMod && topSel == null) {
            throw BridgeException.notSent("invalid_args",
                    "within and index require a selector key: text, desc, hint, text_regex, res_id, class, editable or clickable.");
        }
        int modes = (nodeId != null ? 1 : 0) + (sel != null ? 1 : 0) + (hasCoords ? 1 : 0);
        if (modes > 1) {
            throw BridgeException.notSent("invalid_args",
                    "Provide only one target: node_id, a selector (top-level or target), or x and y.");
        }
        if (hasCoords && (x == null || y == null)) {
            throw BridgeException.notSent("invalid_args", "Coordinate clicks need both x and y.");
        }
        boolean byNode = nodeId != null || sel != null;
        boolean raw = p.optBoolean("raw", false);
        if (raw && (!hasCoords || longClick || doubleClick)) {
            throw BridgeException.notSent("invalid_args", "Use raw:true only for a single tap with x and y.");
        }
        if (hasCoordMod && !hasCoords) {
            throw BridgeException.notSent("invalid_args", "Use coord_space and screenshot_id with x and y only.");
        }
        if (!byNode && !hasCoords) {
            throw BridgeException.notSent("invalid_args",
                    "Provide node_id, a selector (top-level or target), or x and y.");
        }
        guardInput(false);

        Snapshot before = snapshot();
        JSONObject out = new JSONObject();

        if (!byNode) {
            int tx = x;
            int ty = y;
            Screenshot.ScreenContext ctx = screenContext();
            Screenshot shot = Screenshot.forCoordinates(lastScreenshotFor(p), p, p, ctx);
            if (shot != null) {
                int[] mapped = shot.map(x, y);
                tx = mapped[0];
                ty = mapped[1];
            }
            if (tx < 0 || ty < 0 || tx >= ctx.width || ty >= ctx.height) {
                throw BridgeException.notSent("out_of_bounds",
                        "(" + tx + "," + ty + ") is outside the " + ctx.width + "x" + ctx.height + " screen.");
            }
            aimCursor(tx, ty, waitCursor(settleMode));
            if (raw) {
                // aimCursor rechecks Pause and protected windows. Recheck the lock after the glide too.
                guardInput(false);
            } else {
                rejectIfCovered(tx, ty, -1, true);
            }
            if (doubleClick) {
                cursorPress(tx, ty, DOUBLE_TAP_TOTAL_MS);
                requireCompleted(doubleTap(tx, ty));
                out.put("method", "gesture_double_tap_xy");
            } else {
                cursorPress(tx, ty, longClick ? LONG_PRESS_MS : TAP_MS);
                requireCompleted(tap(tx, ty, longClick));
                out.put("method", "gesture_xy");
            }
            out.put("outcome", BridgeException.SENT);
            out.put("x", tx);
            out.put("y", ty);
            finishAction(out, before, now(), p);
            return out;
        }

        AccessibilityNodeInfo target = nodeId != null
                ? resolveNode(nodeId)
                : resolveSelector(sel, longClick, false, p);
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The target is disabled.").withScreen();
        }

        if (doubleClick) {
            Rect r = new Rect();
            target.getBoundsInScreen(r);
            int[] size = screenSize();
            if (!r.intersect(0, 0, size[0], size[1]) || r.width() < 4 || r.height() < 4) {
                throw BridgeException.notSent("not_visible", "The target is off screen.").withScreen();
            }
            int cx = r.centerX();
            int cy = r.centerY();
            aimCursor(cx, cy, waitCursor(settleMode));
            rejectIfCovered(cx, cy, target.getWindowId(), false);
            cursorPress(cx, cy, DOUBLE_TAP_TOTAL_MS);
            requireCompleted(doubleTap(cx, cy));
            out.put("outcome", BridgeException.SENT);
            out.put("method", "gesture_double_tap");
            out.put("x", cx);
            out.put("y", cy);
            finishAction(out, before, now(), p);
            return out;
        }

        // Promote to a clickable ancestor only when the target itself is not
        // clickable, and deliver exactly one action.
        // Web DOM nodes (Chrome Custom Tabs, Android WebView, GeckoView) often
        // report ACTION_CLICK=true while only moving focus instead of firing
        // touch/pointer handlers on SPA tabs and custom controls. Deliver a
        // single real touch gesture up front so the click is never sent twice.
        boolean preferGesture = isWebContentNode(target);
        AccessibilityNodeInfo actionable = actionableAncestor(target, longClick);
        // Either way the input lands on the target's centre; bring the cursor there first.
        aimCursorAt(target, false, waitCursor(settleMode));
        long at = now();
        if (!preferGesture && actionable != null) {
            cursorPressNode(target, longClick);
            InputPauseGuard.beforeInput(this);
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                // A slow refusal is not proof that nothing happened; tapping as
                // well could click twice.
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }

        Rect r = new Rect();
        target.getBoundsInScreen(r);
        int[] size = screenSize();
        boolean onScreen = r.intersect(0, 0, size[0], size[1]) && r.width() >= 4 && r.height() >= 4;
        if (onScreen) {
            int cx = r.centerX();
            int cy = r.centerY();
            rejectIfCovered(cx, cy, target.getWindowId(), false);
            cursorPress(cx, cy, longClick ? LONG_PRESS_MS : TAP_MS);
            requireCompleted(tap(cx, cy, longClick));
            out.put("outcome", BridgeException.SENT);
            out.put("method", preferGesture ? "gesture_web" : "gesture_bounds_fallback");
            out.put("x", cx);
            out.put("y", cy);
            finishAction(out, before, now(), p);
            return out;
        }
        if (preferGesture && actionable != null) {
            cursorPressNode(target, longClick);
            at = now();
            InputPauseGuard.beforeInput(this);
            boolean ok = actionable.performAction(longClick
                    ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                    : AccessibilityNodeInfo.ACTION_CLICK);
            long took = now() - at;
            if (ok) {
                out.put("outcome", BridgeException.SENT);
                out.put("method", "accessibility_action");
                if (!actionable.equals(target)) out.put("promoted_to_parent", true);
                finishAction(out, before, at, p);
                return out;
            }
            if (took > SLOW_ACTION_MS) {
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the click; it may still have registered.")
                        .withScreen();
            }
        }
        throw BridgeException.notSent("not_visible", "The target is off screen.").withScreen();
    }

    /**
     * Whether node is a DOM node inside a WebView / Chrome Custom Tab / browser
     * engine (as opposed to the browser's own native toolbar or an Android view).
     */
    private static boolean isWebContentNode(AccessibilityNodeInfo node) {
        if (node == null) return false;
        try {
            Bundle extras = node.getExtras();
            if (extras != null && extras.containsKey("AccessibilityNodeInfo.chromeRole")) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        AccessibilityNodeInfo cur = node;
        for (int up = 0; up < 48 && cur != null; up++) {
            CharSequence cls = cur.getClassName();
            if (cls != null) {
                String c = cls.toString();
                if ("android.webkit.WebView".equals(c) || c.endsWith(".WebView") || c.endsWith(".GeckoView")) {
                    return up > 0;
                }
            }
            cur = cur.getParent();
        }
        return false;
    }

    // ---------------------------------------------------------------- type

    private static String normalize(String s) {
        if (s == null) return "";
        String n = Normalizer.normalize(s, Normalizer.Form.NFC);
        return n.replace("\r\n", "\n").replace('\u00a0', ' ').trim();
    }

    // A new identity for every start/restart. Android can return a new wrapper on
    // each getCurrentInputConnection(), even within the same session.
    private volatile ImeEditor currentEditor;

    @Override
    public InputMethod onCreateInputMethod() {
        return new InputMethod(this) {
            @Override public void onStartInput(EditorInfo info, boolean restarting) {
                currentEditor = getCurrentInputStarted() ? ImeEditor.start(info, getCurrentInputConnection(),
                        () -> InputPauseGuard.beforeInput(PhoneAccessibilityService.this)) : null;
            }

            @Override public void onFinishInput() {
                currentEditor = null;
            }
        };
    }

    private ImeEditor editorFor(AccessibilityNodeInfo target, ImeEditor previous, long waitMs) {
        if (Build.VERSION.SDK_INT < 33 || target.getPackageName() == null) return null;
        long end = now() + waitMs;
        while (true) {
            ImeEditor e = currentEditor;
            if (e != null && e != previous && e.pkg != null && !e.pkg.isEmpty()
                    && e.pkg.contentEquals(target.getPackageName())) return e;
            if (now() >= end) return null;
            sleep(50);
        }
    }

    private void guardEditor(ImeEditor e) throws BridgeException {
        if (BridgeService.PACKAGE.equals(e.pkg)) {
            throw BridgeException.guarded("protected_ui", "DroidPod cannot be operated remotely.");
        }
        if (Prefs.sensitiveGuardEnabled(this) && Prefs.sensitiveApps(this).covers(e.pkg)) {
            throw BridgeException.blockedApp(e.pkg);
        }
    }

    /**
     * Never use the remembered foreground package as evidence of an input target.
     *
     * <p>The editor names its package, not its window. For direct input another app window,
     * such as the other half of a split screen, is allowed only when it is neither active
     * nor focused and shows a different package: a second window of the same app, or one
     * whose package cannot be read, could hold the editor.
     */
    private boolean editorWindow(ImeEditor e, int windowId, boolean direct) throws BridgeException {
        guardEditor(e);
        return matchesEditorWindow(e, windowId, direct);
    }

    private boolean matchesEditorWindow(ImeEditor e, int windowId, boolean direct) throws BridgeException {
        if (e.pkg == null || e.pkg.isEmpty() || windowId < 0 || currentEditor != e) return false;
        if (direct && SYSTEM_UI.equals(e.pkg)) return false;
        List<AccessibilityWindowInfo> windows = windowsSafe();
        if (direct && imeBounds(windows) == null) return false;
        boolean found = false;
        for (AccessibilityWindowInfo w : windows) {
            if (w.getId() == windowId) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !w.isFocused()
                        || !e.pkg.equals(windowPackage(w)) || (direct && !w.isActive())) return false;
                found = true;
            } else if (w.isFocused() || (direct && (w.isActive()
                    || (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION
                    && !otherApp(w, e.pkg))))) {
                return false;
            }
        }
        return found;
    }

    /**
     * True for a window of an app other than {@code pkg}. The screen guard read the windows
     * a moment earlier, so a protected app or DroidPod itself showing up since is refused
     * here, with the package this check is about to trust.
     */
    private boolean otherApp(AccessibilityWindowInfo w, String pkg) throws BridgeException {
        String own = windowPackage(w);
        if (own == null || own.isEmpty() || own.equals(pkg)) return false;
        if (BridgeService.PACKAGE.equals(own)) {
            throw BridgeException.guarded("protected_ui",
                    "DroidPod's own screen cannot be operated or captured remotely.");
        }
        if (Prefs.sensitiveGuardEnabled(this) && Prefs.sensitiveApps(this).covers(own)) {
            throw BridgeException.blockedApp(own);
        }
        return true;
    }

    private void checkEditor(ImeEditor e, int windowId, AccessibilityNodeInfo target, long deadline, boolean submitting)
            throws BridgeException {
        guardInput(false);
        recheckScreen();
        if (!editorWindow(e, windowId, target == null) || (target != null
                && (!target.refresh() || !target.isFocused() || !target.isEnabled() || !target.isVisibleToUser()
                || isProtectedNode(target) || (!submitting && isPasswordNode(target))
                || !e.pkg.equals(str(target.getPackageName()))))
                || currentEditor != e || now() >= deadline) {
            throw BridgeException.notSent("ime_changed", "The editor is no longer available.");
        }
    }

    private JSONObject typeDirect(JSONObject p, ImeEditor e, int windowId, String text, boolean append,
            boolean submit, long deadline, SettleMode settleMode) throws Exception {
        if (e.password || !e.textEditor) {
            throw BridgeException.notSent(e.password ? "ime_password" : "ime_unsupported",
                    e.password ? "Direct input cannot edit passwords." : "Direct input requires a text editor.");
        }
        Snapshot before = snapshot();
        long at = now();
        ImeEditor.Check check = () -> checkEditor(e, windowId, null, deadline, false);
        boolean matches;
        try {
            matches = e.write(text, append, null, check);
        } catch (BridgeException ex) {
            if (BridgeException.UNKNOWN.equals(ex.outcome)) {
                ex.put("method", "ime_direct").put("value_matches", JSONObject.NULL);
                if (submit) ex.put("submit_sent", false);
            }
            throw ex;
        }
        if (!matches) {
            BridgeException ex = BridgeException.unknown("ime_unverified", "The editor did not show the requested text.")
                    .put("method", "ime_direct").put("value_matches", false);
            if (submit) ex.put("submit_sent", false).put("submit_reason", "value_mismatch");
            throw ex;
        }
        JSONObject out = new JSONObject().put("outcome", BridgeException.SENT)
                .put("method", "ime_direct").put("value_matches", true);
        boolean settled = false;
        if (submit) {
            out.put("ime_action", imeActionName(e.action));
            if (e.noEnter) out.put("ime_no_enter_action", true);
            if (!e.canSubmitDirect()) {
                out.put("submit_sent", false).put("submit_reason", "no_ime_action");
            } else {
                try {
                    check.check();
                } catch (BridgeException ex) {
                    // The text was already delivered. Never invite a retry of the whole input.
                    return out.put("error_code", ex.code).put("error", ex.getMessage())
                            .put("submit_sent", false).put("submit_reason", ex.code);
                }
                at = now();
                try {
                    e.submit();
                } catch (BridgeException ex) {
                    throw ex.put("method", "ime_direct").put("value_matches", true)
                            .put("submit_sent", JSONObject.NULL);
                }
                out.put("submit_sent", true).put("submit_method", "editor_action");
                boolean wantLayout = p.optBoolean("return_tree", true) || hasExplicitSettle(p);
                long settleDeadline = deadline == Long.MAX_VALUE ? Long.MAX_VALUE
                        : Math.max(now(), deadline - (p.optBoolean("return_tree", true) ? TREE_RESERVE_MS : 100));
                settleForAction(at, settleMode, wantLayout, settleDeadline);
                if (!wantLayout) refreshCache();
                settled = true;
                Snapshot after = snapshot();
                out.put("submit_effect", !eq(before.fgPkg, after.fgPkg) ? "app_changed"
                        : !before.sameWindow(after) ? "window_changed"
                        : imeBounds(windowsSafe()) == null ? "ime_hidden" : "none_observed");
            }
        }
        finishAction(out, before, at, p, settled, deadline);
        return out;
    }

    private static String imeActionName(int action) {
        switch (action) {
            case EditorInfo.IME_ACTION_GO:
                return "go";
            case EditorInfo.IME_ACTION_SEARCH:
                return "search";
            case EditorInfo.IME_ACTION_SEND:
                return "send";
            case EditorInfo.IME_ACTION_NEXT:
                return "next";
            case EditorInfo.IME_ACTION_DONE:
                return "done";
            case EditorInfo.IME_ACTION_PREVIOUS:
                return "previous";
            case EditorInfo.IME_ACTION_NONE:
                return "none";
            default:
                return "unspecified";
        }
    }

    private static boolean isRealImeAction(int action) {
        return action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_SEARCH
                || action == EditorInfo.IME_ACTION_SEND || action == EditorInfo.IME_ACTION_NEXT
                || action == EditorInfo.IME_ACTION_DONE || action == EditorInfo.IME_ACTION_PREVIOUS;
    }

    private static boolean hasAction(AccessibilityNodeInfo n, int actionId) {
        for (AccessibilityAction a : n.getActionList()) {
            if (a.getId() == actionId) return true;
        }
        return false;
    }

    private AccessibilityNodeInfo focusedInput() {
        return focusedInput(false);
    }

    private AccessibilityNodeInfo focusedInput(boolean ownerFocus) {
        AccessibilityNodeInfo f = null;
        try {
            f = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        } catch (Exception ignored) {
        }
        if (f == null) {
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) f = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        }
        if (f != null && f.isEditable() && f.isVisibleToUser()) return f;
        return singleFocusedField(ownerFocus);
    }

    /**
     * Android 9–12 do not always report FOCUS_INPUT for a field that is plainly focused on
     * screen. The field on screen is then the answer, but only while there is exactly one such
     * field: two of them leave it unknown which one a keystroke would reach, and putting text
     * in the wrong field goes unnoticed.
     */
    private AccessibilityNodeInfo singleFocusedField(boolean ownerFocus) {
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null) return null;
        final AccessibilityNodeInfo[] found = {null};
        final int[] count = {0};
        boolean complete = walk(root, n -> {
            if (n.isEditable() && n.isFocused() && n.isVisibleToUser()) {
                count[0]++;
                found[0] = n;
            }
            return count[0] < 2;
        }, Long.MAX_VALUE, null, ownerFocus);
        return complete && count[0] == 1 ? found[0] : null;
    }

    private static boolean waitFocused(AccessibilityNodeInfo n, long maxMs) {
        long end = now() + maxMs;
        while (true) {
            if (n.refresh() && n.isFocused()) return true;
            if (now() >= end) return false;
            sleep(40);
        }
    }

    // Replace only the field the owner already focused. Do not run the
    // agent selector, collect candidates, or attach any text to the result.
    void ownerText(String text, long layout, long deadline) throws BridgeException {
        checkOwnerLayout(layout);
        AccessibilityNodeInfo field = focusedInput(true);
        if (field == null || !field.isFocused() || !field.isEnabled() || now() >= deadline) {
            throw BridgeException.notSent("no_focused_field", "Focus a field first.");
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        checkOwnerLayout(layout);
        long at = now();
        InputPauseGuard.beforeInput(this);
        if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return;
        if (now() - at > SLOW_ACTION_MS) {
            throw BridgeException.unknown("action_timeout", "The edit may have been applied.");
        }
        ImeEditor editor = isPasswordNode(field) ? null : editorFor(field, null, 400);
        if (editor == null || editor.password) {
            throw BridgeException.notSent("set_text_failed", "The field declined the edit.");
        }
        int window = field.getWindowId();
        editor.write(text, false, realText(field), () -> {
            checkOwnerLayout(layout);
            if (!matchesEditorWindow(editor, window, false) || !field.refresh() || !field.isFocused()
                    || !field.isVisibleToUser() || !field.isEnabled() || isPasswordNode(field)
                    || !editor.pkg.equals(str(field.getPackageName())) || currentEditor != editor || now() >= deadline) {
                throw BridgeException.notSent("set_text_failed", "The focused field changed.");
            }
        });
    }

    public JSONObject typeText(JSONObject p, long deadline) throws Exception {
        validateOptions(p, TYPE_KEYS, true, "phone.type", TYPE_SELECTOR_HINT_KEYS);
        SettleMode settleMode = parseSettle(p, true);
        String text = null;
        if (hasValue(p, "text")) {
            Object rawText = p.opt("text");
            if (!(rawText instanceof String)) {
                throw BridgeException.notSent("invalid_args", "text must be a string.");
            }
            text = (String) rawText;
        }
        boolean submit = p.optBoolean("submit", false);
        boolean append = p.optBoolean("append", false);
        Integer nodeId = strictInt(p, "node_id", true);
        Selector targetSel = parseTargetSelector(p, "phone.type.target");
        if (nodeId != null && targetSel != null) {
            throw BridgeException.notSent("invalid_args", "Provide either node_id or target, not both.");
        }
        if (targetSel != null && Boolean.FALSE.equals(targetSel.editable)) {
            throw BridgeException.notSent("invalid_args", "phone.type target cannot use editable:false.");
        }
        if (append && text == null) {
            throw BridgeException.notSent("invalid_args", "append requires text.");
        }
        if (text == null && !submit) {
            throw BridgeException.notSent("invalid_args", "text is required unless submit is true.");
        }
        guardInput(false);

        AccessibilityNodeInfo target;
        if (targetSel != null) {
            target = resolveSelector(targetSel, false, true, p);
        } else if (nodeId != null) {
            target = resolveNode(nodeId);
            if (!target.isEditable()) {
                throw BridgeException.notSent("not_editable", "node_id " + nodeId + " is not an input field.")
                        .withScreen();
            }
        } else {
            // Typing into whichever field happens to come first would put text
            // in the wrong place without anyone noticing.
            target = focusedInput();
            if (target == null) {
                JSONArray candidates = new JSONArray();
                List<AccessibilityNodeInfo> editables = new ArrayList<>();
                AccessibilityNodeInfo root = getActiveRoot(deadline);
                ImeEditor editor = currentEditor;
                boolean[] passwordVisible = {false};
                boolean complete = walk(root, n -> {
                    if (isPasswordNode(n)) passwordVisible[0] = true;
                    if (n.isEditable()) editables.add(n);
                    return editables.size() < 8;
                }, deadline);
                if (Build.VERSION.SDK_INT >= 33 && Boolean.TRUE.equals(p.opt("ime_fallback"))
                        && !p.has("node_id") && !p.has("target") && text != null && complete && editables.isEmpty()
                        && !passwordVisible[0] && editor != null && editorWindow(editor, root.getWindowId(), true)
                        && editor.pkg.equals(str(root.getPackageName()))) {
                    return typeDirect(p, editor, root.getWindowId(), text, append, submit, deadline, settleMode);
                }
                JSONObject screen = capture(p, deadline).screen;
                for (AccessibilityNodeInfo e : editables) candidates.put(candidateJson(e, null));
                String hint = "Tap the intended field and check the keyboard and app before typing.";
                if (!editables.isEmpty()) {
                    hint = "Use a candidate's node_id only if it is the intended field. Otherwise tap the intended field.";
                } else if (Build.VERSION.SDK_INT >= 33 && complete && !passwordVisible[0]
                        && screen.optBoolean("ime_visible")) {
                    if (text == null) {
                        hint = "Direct input requires text. To submit an existing draft, check it and tap the app's action button.";
                    } else if (!Boolean.TRUE.equals(p.opt("ime_fallback"))) {
                        hint = "Confirm the intended non-password field and keyboard are active, then try ime_fallback:true with text and no node_id or target.";
                    } else {
                        hint = "No unambiguous editor session. Check the app, dismiss overlapping windows and tap the intended field.";
                    }
                }
                throw BridgeException.notSent("no_focused_field", "No input field is focused.")
                        .put("hint", hint).put("candidates", candidates)
                        .put("screen", screen);
            }
        }
        if (!target.isEnabled()) {
            throw BridgeException.notSent("node_disabled", "The field is disabled.").withScreen();
        }

        // Typing has no touch point; the cursor only goes to the field it is about to fill.
        aimCursorAt(target, true, waitCursor(settleMode));

        Snapshot before = snapshot();
        boolean imeBefore = imeBounds(windowsSafe()) != null;
        if (isProtectedNode(target)) throw BridgeException.blockedApp(str(target.getPackageName()));
        if (BridgeService.PACKAGE.equals(str(target.getPackageName()))) {
            throw BridgeException.guarded("protected_ui", "DroidPod cannot be operated remotely.");
        }
        JSONObject out = new JSONObject();
        long at = now();

        // A focus action can finish before onStartInput arrives for the new field.
        // Never use the previous field's session, even within the same package.
        ImeEditor previous = target.isFocused() ? null : currentEditor;
        if (!target.isFocused()) {
            InputPauseGuard.beforeInput(this);
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            if (!waitFocused(target, 300)) {
                InputPauseGuard.beforeInput(this);
                target.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                waitFocused(target, 400);
            }
        }

        ImeEditor fieldEditor = target.isFocused() ? editorFor(target, previous, previous == null ? 0 : 200) : null;
        recheckScreen();
        boolean password = isPasswordNode(target) || (fieldEditor != null && fieldEditor.password);
        String valueBefore = password ? "" : realText(target);
        boolean matches = true;
        if (text != null) {
            if (append && password) {
                throw BridgeException.notSent("append_unsupported",
                        "append is not available on password fields, whose content cannot be read.");
            }
            String finalText = append ? valueBefore + text : text;
            Bundle args = new Bundle();
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText);
            at = now();
            InputPauseGuard.beforeInput(this);
            boolean ok = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
            long took = now() - at;
            String method = "set_text";
            if (!ok) {
                if (took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the text; it may still have been set.")
                            .withScreen();
                }
                at = now();
                ImeEditor editor = password ? null : editorFor(target, previous, 400);
                if (editor != null && !editor.password && target.isFocused()) {
                    int windowId = target.getWindowId();
                    editor.write(text, append, valueBefore,
                            () -> checkEditor(editor, windowId, target, deadline, false));
                    ok = true;
                    method = "ime_commit";
                }
            }
            if (!ok) {
                throw BridgeException.notSent("set_text_failed",
                        "The field accepted neither ACTION_SET_TEXT nor an input-connection commit.")
                        .withScreen();
            }
            out.put("method", method);

            // The field updates asynchronously; give it a moment before judging.
            String expected = normalize(finalText);
            String value = null;
            boolean gone = false;
            long end = now() + 500;
            while (true) {
                if (!target.refresh()) {
                    gone = true;
                    break;
                }
                ImeEditor active = editorFor(target, previous, 0);
                if (password || isPasswordNode(target) || (active != null && active.password)) {
                    password = true;
                    // Preserve the node contract: compare only displayed length. Never
                    // copy, return or query surrounding text for a password.
                    CharSequence shown = target.getText();
                    int displayedLength = shown == null || target.isShowingHintText() ? 0
                            : Character.codePointCount(shown, 0, shown.length());
                    matches = displayedLength == finalText.codePointCount(0, finalText.length());
                } else {
                    value = realText(target);
                    matches = normalize(value).equals(expected);
                }
                if (matches || now() >= end) break;
                sleep(50);
            }
            if (gone) {
                matches = false;
                out.put("value_matches", JSONObject.NULL);
                out.put("field_gone", true);
            } else {
                if (password) out.put("value_masked", true).put("value_matches", matches);
                else out.put("value", clip(value, 500)).put("value_matches", matches);
            }
            if (!password && !valueBefore.trim().isEmpty()) {
                out.put("value_before", clip(valueBefore, 2000));
            }
            out.put("outcome", BridgeException.SENT);
        }

        boolean settled = false;
        if (submit) {
            String reason = null;
            String method = null;
            ImeEditor ime = null;
            if (text != null && !matches) {
                reason = password ? "value_unverified" : "value_mismatch";
            } else {
                target.refresh();
                ime = editorFor(target, previous, 500);
                boolean imeEnter = Build.VERSION.SDK_INT >= 30
                        && hasAction(target, AccessibilityAction.ACTION_IME_ENTER.getId());
                // A multiline field (a chat box) turns "enter" into a newline;
                // only a real editor action counts as submit.
                boolean real = ime != null
                        ? isRealImeAction(ime.action) && !ime.noEnter
                        : imeEnter && !target.isMultiLine();
                if (!real) reason = "no_ime_action";
                else if (imeEnter) method = "ime_enter";
                else if (ime != null) method = "editor_action";
                else reason = "no_ime_action";
            }
            if (ime != null) {
                out.put("ime_action", imeActionName(ime.action));
                if (ime.noEnter) out.put("ime_no_enter_action", true);
            }

            if (method == null) {
                out.put("submit_sent", false);
                out.put("submit_reason", reason);
                if (text == null) {
                    throw BridgeException.notSent("no_ime_action",
                            "This field has no IME submit action.").withScreen();
                }
            } else {
                String valueAtSubmit = password || isPasswordNode(target) || (ime != null && ime.password)
                        ? "" : realText(target);
                at = now();
                boolean ok;
                if ("ime_enter".equals(method)) {
                    InputPauseGuard.beforeInput(this);
                    ok = target.performAction(AccessibilityAction.ACTION_IME_ENTER.getId());
                } else {
                    try {
                        checkEditor(ime, target.getWindowId(), target, deadline, true);
                    } catch (BridgeException ex) {
                        if (text == null) throw ex;
                        return out.put("error_code", ex.code).put("error", ex.getMessage())
                                .put("submit_sent", false).put("submit_reason", ex.code);
                    }
                    ime.submit();
                    ok = true;
                }
                long took = now() - at;
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the submit; it may still have run.")
                            .withScreen();
                }
                out.put("submit_sent", ok);
                if (!ok) {
                    out.put("submit_reason", "ime_action_failed");
                    if (text == null) {
                        throw BridgeException.notSent("ime_action_failed",
                                "The field refused its IME action.").withScreen();
                    }
                } else {
                    out.put("submit_method", method);
                    out.put("outcome", BridgeException.SENT);
                    boolean wantLayout = p.optBoolean("return_tree", true) || hasExplicitSettle(p);
                    long settleDeadline = deadline == Long.MAX_VALUE ? Long.MAX_VALUE
                            : Math.max(now(), deadline - (p.optBoolean("return_tree", true) ? TREE_RESERVE_MS : 100));
                    settleForAction(at, settleMode, wantLayout, settleDeadline);
                    if (!wantLayout) refreshCache();
                    settled = true;
                    Snapshot after = snapshot();
                    String effect;
                    if (!eq(before.fgPkg, after.fgPkg)) effect = "app_changed";
                    else if (!before.sameWindow(after)) effect = "window_changed";
                    else if (!target.refresh() || !target.isVisibleToUser()) effect = "field_gone";
                    else if (!password && !isPasswordNode(target) && !valueAtSubmit.trim().isEmpty()
                            && realText(target).trim().isEmpty()) {
                        effect = "field_cleared";
                    } else if (!target.isFocused()) effect = "focus_moved";
                    else if (imeBefore && imeBounds(windowsSafe()) == null) effect = "ime_hidden";
                    else effect = "none_observed";
                    out.put("submit_effect", effect);
                }
            }
        }

        finishAction(out, before, at, p, settled, deadline);
        return out;
    }

    // ---------------------------------------------------------------- scroll

    private static int specificScrollAction(String dir) {
        switch (dir) {
            case "up":
                return android.R.id.accessibilityActionScrollUp;
            case "left":
                return android.R.id.accessibilityActionScrollLeft;
            case "right":
                return android.R.id.accessibilityActionScrollRight;
            default:
                return android.R.id.accessibilityActionScrollDown;
        }
    }

    private static int genericScrollAction(String dir) {
        return ("up".equals(dir) || "left".equals(dir))
                ? AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                : AccessibilityNodeInfo.ACTION_SCROLL_FORWARD;
    }

    private static boolean hasAnyScrollAction(AccessibilityNodeInfo n) {
        for (AccessibilityAction a : n.getActionList()) {
            int id = a.getId();
            if (id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                    || id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                    || id == android.R.id.accessibilityActionScrollUp
                    || id == android.R.id.accessibilityActionScrollDown
                    || id == android.R.id.accessibilityActionScrollLeft
                    || id == android.R.id.accessibilityActionScrollRight) {
                return true;
            }
        }
        return false;
    }

    /** TRUE vertical, FALSE horizontal, null when it scrolls both ways. */
    private static Boolean scrollsVertically(AccessibilityNodeInfo n) {
        boolean v = hasAction(n, android.R.id.accessibilityActionScrollDown)
                || hasAction(n, android.R.id.accessibilityActionScrollUp);
        boolean h = hasAction(n, android.R.id.accessibilityActionScrollLeft)
                || hasAction(n, android.R.id.accessibilityActionScrollRight);
        if (v && h) return null;
        if (v) return Boolean.TRUE;
        if (h) return Boolean.FALSE;
        // Lists only offer forward/backward, which a horizontal pager would
        // happily take for "down".
        AccessibilityNodeInfo.CollectionInfo ci = n.getCollectionInfo();
        if (ci != null && ci.getRowCount() <= 1 && ci.getColumnCount() > 1) return Boolean.FALSE;
        String cls = n.getClassName() == null ? "" : n.getClassName().toString();
        if (cls.contains("ViewPager") || cls.contains("HorizontalScrollView")) return Boolean.FALSE;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        if (b.width() > b.height() * 2) return Boolean.FALSE;
        return Boolean.TRUE;
    }

    private static int scrollActionFor(AccessibilityNodeInfo n, String dir) {
        if (hasAction(n, specificScrollAction(dir))) return specificScrollAction(dir);
        if (hasAction(n, genericScrollAction(dir))) return genericScrollAction(dir);
        return 0;
    }

    /**
     * Picks what to scroll when the caller named no node: the largest container
     * that can still move in this direction. Nested scrolling is common (a
     * collapsing header around a list), and the outer container runs out long
     * before the list inside it does.
     */
    private static AccessibilityNodeInfo pickScrollable(AccessibilityNodeInfo root, final String dir) {
        final boolean vertical = dir.equals("down") || dir.equals("up");
        // [0] can scroll this way, [1] offers no scroll actions at all (gesture only), [2] exhausted
        final AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[3];
        final long[] bestArea = new long[3];
        final Rect b = new Rect();
        walk(root, n -> {
            if (!n.isScrollable() || !n.isEnabled()) return true;
            Boolean v = scrollsVertically(n);
            if (v != null && v != vertical) return true;
            int slot = scrollActionFor(n, dir) != 0 ? 0 : hasAnyScrollAction(n) ? 2 : 1;
            n.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            // On a tie the inner container wins: it is the one holding the content.
            if (area >= bestArea[slot]) {
                bestArea[slot] = area;
                best[slot] = n;
            }
            return true;
        });
        return best[0] != null ? best[0] : best[1] != null ? best[1] : best[2];
    }

    private static final class Scan {
        AccessibilityNodeInfo match;
        String matched;
        int fingerprint = 17;
    }

    /**
     * One pass that both looks for text and fingerprints what is visible.
     * Editable nodes never match: a search box holding the query is not a result.
     * When exact is false, an exact match still wins over an earlier substring match.
     */
    private static Scan scan(AccessibilityNodeInfo root, String needle, boolean exact) {
        final Scan s = new Scan();
        final String q = needle == null ? null : Selector.norm(needle.trim());
        final Rect r = new Rect();
        final boolean[] exactHit = {false};
        walk(root, n -> {
            CharSequence t = n.getText();
            CharSequence d = n.getContentDescription();
            n.getBoundsInScreen(r);
            int h = s.fingerprint;
            h = 31 * h + (t == null ? 0 : t.toString().hashCode());
            h = 31 * h + (d == null ? 0 : d.toString().hashCode());
            h = 31 * h + r.left;
            h = 31 * h + r.top;
            h = 31 * h + r.right;
            h = 31 * h + r.bottom;
            s.fingerprint = h;
            if (q != null && !exactHit[0] && !n.isEditable()) {
                String[] td = shownText(n);
                String tl = Selector.norm(td[0]);
                String dl = Selector.norm(td[1]);
                if (tl.equals(q)) {
                    s.match = n;
                    s.matched = td[0];
                    exactHit[0] = true;
                } else if (dl.equals(q)) {
                    s.match = n;
                    s.matched = td[1];
                    exactHit[0] = true;
                } else if (!exact && s.match == null) {
                    if (tl.contains(q)) {
                        s.match = n;
                        s.matched = td[0];
                    } else if (dl.contains(q)) {
                        s.match = n;
                        s.matched = td[1];
                    }
                }
            }
            return true;
        });
        return s;
    }

    private static final class Step {
        /** False when the list had already run out in this direction and nothing was sent. */
        boolean delivered;
        /** Whether content moved; null when only a tree comparison can tell. */
        Boolean moved;
        String method;
    }

    private Step scrollStep(AccessibilityNodeInfo node, String dir, boolean waitForCursor) throws BridgeException {
        Step step = new Step();
        if (node != null) {
            int action = scrollActionFor(node, dir);
            if (action != 0) {
                aimCursorAt(node, false, waitForCursor);
                long at = now();
                InputPauseGuard.beforeInput(this);
                boolean ok = node.performAction(action);
                long took = now() - at;
                if (ok) cursorNudgeNode(node, dir);
                if (!ok && took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the scroll; it may still have moved.")
                            .withScreen();
                }
                step.delivered = true;
                step.moved = ok;
                step.method = "accessibility_scroll";
                return step;
            }
            if (hasAnyScrollAction(node)) {
                // The view drops the action for a direction it cannot scroll any further.
                step.delivered = false;
                step.moved = false;
                step.method = "accessibility_scroll";
                return step;
            }
        }

        // Gesture fallback, kept inside the scrolling area and off the keyboard:
        // a swipe across Gboard would glide-type.
        List<AccessibilityWindowInfo> ws = windowsSafe();
        int[] size = screenSize();
        Rect area = new Rect();
        int windowId = -1;
        if (node != null) {
            node.getBoundsInScreen(area);
            windowId = node.getWindowId();
        } else {
            AccessibilityNodeInfo root = getActiveRoot();
            if (root != null) {
                root.getBoundsInScreen(area);
                windowId = root.getWindowId();
            } else {
                area.set(0, 0, size[0], size[1]);
            }
        }
        if (!area.intersect(0, 0, size[0], size[1])) area.setEmpty();
        Rect ime = imeBounds(ws);
        if (ime != null && Rect.intersects(area, ime)) {
            if (ime.top > area.top) area.bottom = Math.min(area.bottom, ime.top);
            else area.setEmpty();
        }
        if (area.width() < 200 || area.height() < 240) {
            throw BridgeException.notSent("no_scroll_area",
                    "There is no room to swipe outside the keyboard.").withScreen();
        }
        int x1 = area.centerX(), x2 = area.centerX(), y1 = area.centerY(), y2 = area.centerY();
        int near = 28, far = 72;
        switch (dir) {
            case "up":
                y1 = area.top + area.height() * near / 100;
                y2 = area.top + area.height() * far / 100;
                break;
            case "left":
                x1 = area.left + area.width() * 20 / 100;
                x2 = area.left + area.width() * 80 / 100;
                break;
            case "right":
                x1 = area.left + area.width() * 80 / 100;
                x2 = area.left + area.width() * 20 / 100;
                break;
            default:
                y1 = area.top + area.height() * far / 100;
                y2 = area.top + area.height() * near / 100;
        }
        aimCursor(x1, y1, waitForCursor);
        rejectIfCovered(x1, y1, windowId, false);
        rejectIfCovered(x2, y2, windowId, false);
        cursorDrag(x1, y1, x2, y2, 350);
        requireCompleted(swipe(x1, y1, x2, y2, 350));
        step.delivered = true;
        step.moved = null;
        step.method = "gesture_swipe";
        return step;
    }

    public JSONObject scroll(JSONObject p, long deadline) throws Exception {
        validateOptions(p, SCROLL_KEYS, true, "phone.scroll", null);
        boolean hasSwipe = hasValue(p, "x1") || hasValue(p, "y1") || hasValue(p, "x2") || hasValue(p, "y2");
        if (hasSwipe) {
            if (hasValue(p, "direction") || hasValue(p, "node_id") || hasValue(p, "until_text")
                    || hasValue(p, "exact") || hasValue(p, "max_scrolls")) {
                throw BridgeException.notSent("invalid_args",
                        "Do not combine coordinate swipe (x1, y1, x2, y2) with direction, node_id, until_text, exact or max_scrolls.");
            }
            return coordinateSwipe(p, deadline);
        }
        SettleMode settleMode = parseSettle(p, true);
        if (hasValue(p, "coord_space") || hasValue(p, "screenshot_id") || hasValue(p, "duration_ms")) {
            throw BridgeException.notSent("invalid_args", "Coordinate swipes need x1, y1, x2 and y2.");
        }

        String dir = p.optString("direction", "down");
        if (!dir.equals("down") && !dir.equals("up") && !dir.equals("left") && !dir.equals("right")) {
            throw BridgeException.notSent("invalid_args", "direction must be down, up, left or right.");
        }
        String untilText = optQuery(p, "until_text", true);
        boolean exact = p.optBoolean("exact", false);
        int maxScrolls = boundedInt(p, "max_scrolls", 8, 1, 25, true);
        if (untilText == null && (p.has("max_scrolls") || p.has("exact"))) {
            throw BridgeException.notSent("invalid_args", "max_scrolls and exact require until_text.");
        }
        Integer nodeId = strictInt(p, "node_id", true);
        guardInput(false);

        AccessibilityNodeInfo root = getActiveRoot();
        AccessibilityNodeInfo node;
        if (nodeId != null) {
            node = resolveNode(nodeId);
            if (!node.isScrollable()) {
                throw BridgeException.notSent("not_scrollable", "node_id " + nodeId + " is not scrollable.")
                        .withScreen();
            }
        } else {
            node = pickScrollable(root, dir);
        }

        Snapshot before = snapshot();
        JSONObject out = new JSONObject();
        long loopEnd = Math.min(now() + SCROLL_LOOP_BUDGET_MS, deadline - TREE_RESERVE_MS);
        long at = now();
        int scrolls = 0;
        boolean reachedEnd = false;
        boolean budgetExhausted = false;
        String method = null;
        String stoppedBy = null;
        String stoppedMsg = null;

        Scan seen = scan(root, untilText, exact);
        boolean found = untilText != null && seen.match != null;
        int rounds = untilText != null ? maxScrolls : 1;
        boolean settledAfterScroll = false;

        while (!found && scrolls < rounds) {
            // One more round costs a glide, the swipe and the settle after it.
            if (scrolls > 0 && now() + 1500 > loopEnd) {
                budgetExhausted = true;
                break;
            }
            if (scrolls > 0) {
                // The screen may have changed under the earlier swipes.
                String stop = stepStop();
                if (stop != null) {
                    stoppedBy = stop;
                    break;
                }
                if (nodeId == null) {
                    node = pickScrollable(root, dir);
                } else if (node == null || !node.refresh() || !node.isVisibleToUser()
                        || root == null || root.getWindowId() != node.getWindowId()) {
                    stoppedBy = "stale_node";
                    break;
                } else if (!node.isScrollable() && !hasAnyScrollAction(node)) {
                    stoppedBy = "not_scrollable";
                    break;
                }
            }
            Step step;
            try {
                step = scrollStep(node, dir, scrolls == 0 && waitCursor(settleMode));
            } catch (BridgeException e) {
                // A step whose delivery is unknown makes the whole call unknown,
                // however many scrolls went out before it.
                if (failsWholeLoop(scrolls, e)) throw e.put("scrolls", scrolls);
                // Earlier scrolls already moved the screen; report where it stopped.
                stoppedBy = e.code;
                stoppedMsg = e.getMessage();
                break;
            }
            method = step.method;
            if (!step.delivered) {
                reachedEnd = true;
                break;
            }
            scrolls++;
            at = now();
            settledAfterScroll = false;
            boolean last = untilText == null;
            long stepSettleLimit = deadline == Long.MAX_VALUE ? Long.MAX_VALUE
                    : Math.max(now(), deadline - (p.optBoolean("return_tree", true) ? TREE_RESERVE_MS : 100));
            if (last && !p.optBoolean("return_tree", true)) {
                if (Boolean.FALSE.equals(step.moved)) reachedEnd = true;
                if (hasExplicitSettle(p) && settleMode != SettleMode.NONE) {
                    settleScrollStep(at, settleMode, false, stepSettleLimit);
                    settledAfterScroll = true;
                }
                break;
            }
            settleScrollStep(at, settleMode, untilText != null, stepSettleLimit);
            settledAfterScroll = true;
            root = getActiveRoot(deadline);
            Scan after = scan(root, untilText, exact);
            if (untilText != null && after.match != null) {
                seen = after;
                found = true;
                break;
            }
            if (Boolean.FALSE.equals(step.moved)) {
                reachedEnd = true;
                break;
            }
            if (after.fingerprint == seen.fingerprint) {
                if (settleMode == SettleMode.NONE) {
                    if (untilText == null) break;
                    // A 60ms loop step may precede the next frame's scroll update; confirm once before declaring reached_end.
                    settleLayout(at, SCROLL_SETTLE_QUIET_MS, SCROLL_SETTLE_CHURN_MS, SCROLL_SETTLE_MAX_MS,
                            true, stepSettleLimit);
                    root = getActiveRoot(deadline);
                    after = scan(root, untilText, exact);
                    if (after.match != null) {
                        seen = after;
                        found = true;
                        break;
                    }
                    if (after.fingerprint == seen.fingerprint) {
                        reachedEnd = true;
                        break;
                    }
                } else {
                    reachedEnd = true;
                    break;
                }
            }
            seen = after;
        }

        if (scrolls == 0 && !found) {
            // Already at the end: no input went out, and saying "sent" would be a lie.
            throw BridgeException.notSent("reached_end",
                            "Nothing scrolled: the content is already at its " + dir + " end.")
                    .put("reached_end", true)
                    .put("scrolls", 0)
                    .withScreen();
        }
        out.put("outcome", BridgeException.SENT);
        out.put("scrolls", scrolls);
        if (method != null) out.put("method", method);
        if (reachedEnd) out.put("reached_end", true);
        if (budgetExhausted) out.put("budget_exhausted", true);
        if (stoppedBy != null) putStop(out, stoppedBy, stoppedMsg);
        if (untilText != null) {
            out.put("found", found);
            if (!found && !reachedEnd && !budgetExhausted && stoppedBy == null) {
                out.put("max_scrolls_reached", true);
            }
        }

        AccessibilityNodeInfo match = found ? seen.match : null;
        String matched = found ? seen.matched : null;
        if (p.optBoolean("return_tree", true)) {
            finishAction(out, before, at, p, scrolls == 0 || settledAfterScroll, deadline);
        } else if (match != null) {
            // The match needs an id from a live generation to be clickable.
            capture(p, deadline);
        }
        if (match != null && match.refresh()) out.put("match", matchJson(match, matched));
        return out;
    }

    /**
     * Refusals by a protection that a loop of inputs (scroll, read_list) can
     * run into after its first input. Besides stopped_by they are reported as
     * the call's error_code, the way a refusal before any input is, so no
     * client takes the partial result for a clean one.
     */
    static final Set<String> GUARD_STOPS = new HashSet<>(Arrays.asList(
            "blocked_app", "protected_ui", "paused", "server_paused", "device_locked"));

    /**
     * Whether a step that failed after done earlier ones fails the whole
     * call: when nothing went out yet (it is the call's own refusal), and when
     * the step's own delivery is unknown (the call can then only be unknown).
     * Otherwise the loop stops there and reports it.
     */
    static boolean failsWholeLoop(int done, BridgeException e) {
        return done == 0 || BridgeException.UNKNOWN.equals(e.outcome);
    }

    /** Records why a loop stopped; a guard refusal also becomes the call's error_code. */
    static void putStop(JSONObject out, String stoppedBy, String message) throws Exception {
        out.put("stopped_by", stoppedBy);
        if (GUARD_STOPS.contains(stoppedBy)) {
            out.put("error_code", stoppedBy);
            out.put("error", message != null ? message : "Stopped by a protection on the phone: " + stoppedBy + ".");
        }
        if ("device_locked".equals(stoppedBy) && instance != null) {
            out.put("credential_required", LockScreen.needsCredential(instance));
        }
    }

    // ---------------------------------------------------------------- read_list

    private static final int READ_LIST_MAX_SCROLLS = 30;
    private static final int READ_LIST_MAX_ITEMS = 500;
    /** One more round costs the scroll, its settle and a read. */
    private static final long READ_LIST_ROUND_MS = 1800;
    /** How long read_list waits for a list that showed nothing new to load more. */
    private static final long READ_LIST_RECHECK_MS = 600;

    /** One row of a list as read_list reports it. */
    private static final class Row {
        String text;
        String desc;
        String resId;
        String cls;
        final Rect b = new Rect();
        boolean header;
        String key;
    }

    /** within / group_selector given as a string ("#id" or a text) or an object. */
    private static Selector selectorValue(Object v, String key) throws Exception {
        if (v == null || v == JSONObject.NULL) return null;
        Selector sel;
        if (v instanceof String) {
            if (Selector.blank((String) v)) {
                throw BridgeException.notSent("invalid_args", key + " is blank.");
            }
            try {
                sel = Selector.ofString((String) v);
            } catch (Selector.InvalidRegex e) {
                throw BridgeException.notSent("invalid_regex", e.getMessage());
            }
        } else if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            validateOptions(o, SELECTOR_BASE_KEYS, true, key, null);
            sel = selectorFrom(o);
        } else {
            throw BridgeException.notSent("invalid_args", key + " must be a string or an object.");
        }
        if (sel == null || sel.isEmpty()) {
            throw BridgeException.notSent("invalid_args",
                    key + " needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable.");
        }
        return sel;
    }

    /**
     * The rows of a list: item_res_id nodes when given, else the list's
     * children. With item_res_id and group_selector both given, the group
     * headers are collected too, in document order between the items, so
     * every item still gets its group; a header inside an item is that
     * item's own text and is not collected again.
     */
    private List<Row> readRows(AccessibilityNodeInfo scope, AccessibilityNodeInfo body, final Selector item,
            final Selector group, final long limit) {
        final List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        final long half = group != null && group.clickable != null ? halfScreenArea() : 0L;
        if (item != null) {
            final boolean[] first = {true};
            final Rect lastItem = new Rect();
            final Rect b = new Rect();
            walk(scope, n -> {
                if (first[0]) {
                    first[0] = false;
                    if (n.equals(scope)) return true;
                }
                n.getBoundsInScreen(b);
                if (item.resIdMatches(str(n.getViewIdResourceName()))) {
                    nodes.add(n);
                    lastItem.set(b);
                } else if (group != null && !(lastItem.contains(b) && !lastItem.isEmpty())) {
                    String[] td = shownText(n);
                    if (group.match(td[0], td[1], "", str(n.getViewIdResourceName()), str(n.getClassName()),
                            n.isEditable(), () -> isEffectivelyClickable(n, half))
                            != Selector.NONE) {
                        nodes.add(n);
                    }
                }
                return nodes.size() < 300;
            }, limit);
        } else {
            nodes.addAll(listRows(body, limit));
        }
        List<Row> rows = new ArrayList<>();
        for (AccessibilityNodeInfo node : nodes) {
            if (now() >= limit) break;
            Row r = rowOf(node, group, half, limit);
            if (r != null) rows.add(r);
        }
        return rows;
    }

    /**
     * The visible children of n, in order. One that is not visible but holds
     * visible nodes ({@link Visibility#opens}) is replaced by those.
     */
    private static List<AccessibilityNodeInfo> visibleChildren(AccessibilityNodeInfo n) {
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        addVisibleChildren(n, out, 0);
        return out;
    }

    private static void addVisibleChildren(AccessibilityNodeInfo n, List<AccessibilityNodeInfo> out, int depth) {
        for (int i = 0; i < n.getChildCount(); i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null || isProtectedNode(c)) continue;
            if (c.isVisibleToUser()) {
                out.add(c);
            } else if (depth < LIST_WRAPPER_DEPTH && Visibility.opens(n, c)) {
                addVisibleChildren(c, out, depth + 1);
            }
        }
    }

    /** How many wrapper levels read_list opens on its way from the list to its rows. */
    private static final int LIST_WRAPPER_DEPTH = 5;
    private static final int LIST_MAX_ROWS = 300;

    /**
     * The rows of a list when no item_res_id names them. They come from the
     * list itself: a vertical scrolling list inside the container when there
     * is one (Settings: app_bar + content_frame > RecyclerView), not the
     * container's own children. list is that list (listBody), the same node
     * read_list scrolls. On the way down, wrappers are opened: an only child
     * holding the rest (a WebView's document, the LinearLayout of a
     * ScrollView), and a child much taller than the visible list or nearly as
     * tall holding several rows, which is structure rather than a row.
     */
    private List<AccessibilityNodeInfo> listRows(AccessibilityNodeInfo list, long limit) {
        Rect view = new Rect();
        list.getBoundsInScreen(view);
        List<AccessibilityNodeInfo> out = new ArrayList<>();
        expandRows(list, Math.max(1, view.height()), 0, out, limit);
        return out;
    }

    private void expandRows(AccessibilityNodeInfo parent, int viewport, int depth,
            List<AccessibilityNodeInfo> out, long limit) {
        List<AccessibilityNodeInfo> kids = visibleChildren(parent);
        for (AccessibilityNodeInfo kid : kids) {
            if (out.size() >= LIST_MAX_ROWS || now() >= limit) return;
            if (depth < LIST_WRAPPER_DEPTH && isListWrapper(kid, kids.size() == 1, viewport)) {
                expandRows(kid, viewport, depth + 1, out, limit);
            } else {
                out.add(kid);
            }
        }
    }

    private static boolean isListWrapper(AccessibilityNodeInfo n, boolean onlyChild, int viewport) {
        List<AccessibilityNodeInfo> kids = visibleChildren(n);
        if (kids.isEmpty()) return false;
        Rect b = new Rect();
        n.getBoundsInScreen(b);
        int h = b.height();
        if (h * 2L > viewport * 3L) return true; // taller than 1.5 screens of the list
        boolean nearlyFull = h * 4L >= viewport * 3L;
        // Children that are rows themselves (most of the width, and they
        // hold views or do something), as opposed to the labels and icons
        // of one row, or an avatar beside a message.
        int rowLike = 0;
        Rect kb = new Rect();
        for (AccessibilityNodeInfo k : kids) {
            k.getBoundsInScreen(kb);
            if (kb.width() * 10L < b.width() * 6L) continue;
            if (k.getChildCount() > 0 || k.isClickable() || k.isCheckable()) rowLike++;
        }
        if (onlyChild) {
            // A single short row that does something is a row, not a wrapper.
            if (n.isClickable() && !nearlyFull) return false;
            // Something that only passes one view through.
            if (kids.size() == 1) return kids.get(0).getChildCount() > 0;
            // Only open when its children look like rows themselves: plain
            // labels (sender, long body, timestamp) belong to one card.
            return rowLike >= 2;
        }
        return nearlyFull && rowLike >= 2 && !n.isClickable();
    }

    /**
     * The list read_list reads rows from: the container, or the vertical
     * scrolling list inside it that covers most of it (down to the innermost
     * such list, a few levels deep).
     */
    private static AccessibilityNodeInfo listBody(AccessibilityNodeInfo container, long limit) {
        AccessibilityNodeInfo cur = container;
        for (int depth = 0; depth < 4; depth++) {
            AccessibilityNodeInfo inner = innerList(cur, limit);
            if (inner == null) break;
            cur = inner;
        }
        return cur;
    }

    private static AccessibilityNodeInfo innerList(final AccessibilityNodeInfo outer, long limit) {
        Rect ob = new Rect();
        outer.getBoundsInScreen(ob);
        final long outerArea = (long) ob.width() * ob.height();
        final AccessibilityNodeInfo[] best = new AccessibilityNodeInfo[1];
        final long[] bestArea = {0};
        final Rect b = new Rect();
        walk(outer, n -> {
            if (n.equals(outer) || !n.isScrollable() || !n.isEnabled()) return true;
            if (Boolean.FALSE.equals(scrollsVertically(n))) return true;
            n.getBoundsInScreen(b);
            long area = (long) b.width() * b.height();
            // At least 40% of the container: a small inner scroller is part of a row.
            if (area * 10 < outerArea * 4) return true;
            if (area > bestArea[0]) {
                bestArea[0] = area;
                best[0] = n;
            }
            return true;
        }, limit);
        return best[0];
    }

    /** A row's labels, joined in reading order; null for a row that shows nothing. */
    private Row rowOf(AccessibilityNodeInfo node, final Selector group, final long half, long limit) {
        final List<String> texts = new ArrayList<>();
        final List<String> descs = new ArrayList<>();
        final boolean[] header = {false};
        walk(node, n -> {
            String[] td = shownText(n);
            if (!td[0].isEmpty() && !texts.contains(td[0])) texts.add(td[0]);
            if (!td[1].isEmpty() && !descs.contains(td[1]) && !texts.contains(td[1])) descs.add(td[1]);
            if (group != null && !header[0] && group.match(td[0], td[1], "",
                    str(n.getViewIdResourceName()), str(n.getClassName()),
                    n.isEditable(), () -> isEffectivelyClickable(n, half)) != Selector.NONE) {
                header[0] = true;
            }
            return texts.size() < 40;
        }, limit);
        if (texts.isEmpty() && descs.isEmpty()) return null;
        Row r = new Row();
        r.text = clip(String.join(" | ", texts), 1000);
        r.desc = clip(String.join(" | ", descs), 500);
        r.resId = shortResId(node.getViewIdResourceName());
        r.cls = ScreenTree.shortClass(node.getClassName());
        node.getBoundsInScreen(r.b);
        r.header = header[0];
        r.key = ListMerge.key(r.text, r.desc, r.resId, r.cls);
        return r;
    }

    private static boolean stopMatches(Row r, String stopText, boolean exact, java.util.regex.Pattern stopRe) {
        if (stopText != null) {
            String q = Selector.norm(stopText.trim());
            String t = Selector.norm(r.text);
            String d = Selector.norm(r.desc);
            if (exact) {
                if (t.equals(q) || d.equals(q)) return true;
                for (String part : t.split(" \\| ")) if (part.equals(q)) return true;
                for (String part : d.split(" \\| ")) if (part.equals(q)) return true;
            } else if (t.contains(q) || d.contains(q)) {
                return true;
            }
        }
        return stopRe != null && (Selector.find(stopRe, r.text) || Selector.find(stopRe, r.desc));
    }

    /** Whether node is ancestor itself or sits below it in the view tree. */
    private static boolean isInside(AccessibilityNodeInfo node, AccessibilityNodeInfo ancestor) {
        AccessibilityNodeInfo cur = node;
        for (int up = 0; up < 32 && cur != null; up++) {
            if (cur.equals(ancestor)) return true;
            cur = cur.getParent();
        }
        return false;
    }

    /** The node read_list scrolls: the container itself, a list inside it, or one around it. */
    private static AccessibilityNodeInfo scrollTarget(AccessibilityNodeInfo container, String dir) {
        if (container == null) return null;
        if (container.isScrollable()) return container;
        AccessibilityNodeInfo inner = pickScrollable(container, dir);
        if (inner != null) return inner;
        AccessibilityNodeInfo cur = container.getParent();
        for (int up = 0; up < 8 && cur != null; up++) {
            if (cur.isScrollable()) return cur;
            cur = cur.getParent();
        }
        return null;
    }

    /**
     * Collects the rows of a scrolling list: reads the visible rows, scrolls,
     * and merges each new screen with the last one (ListMerge) until the
     * list ends, a limit or stop condition is reached, or the foreground app
     * changes. It never scrolls or reads another app: the package is checked
     * after every scroll, before anything is read. Pause and the deadline are
     * checked every round.
     */
    public JSONObject readList(JSONObject p, long deadline) throws Exception {
        validateOptions(p, READ_LIST_KEYS, true, "phone.readList", null);
        SettleMode settleMode = parseSettle(p, true);
        String dir = p.optString("direction", "down");
        if (!dir.equals("down") && !dir.equals("up")) {
            throw BridgeException.notSent("invalid_args", "direction must be down or up.");
        }
        int maxScrolls = boundedInt(p, "max_scrolls", 10, 0, READ_LIST_MAX_SCROLLS, true);
        int maxItems = boundedInt(p, "max_items", 100, 1, READ_LIST_MAX_ITEMS, true);
        if (p.has("exact") && !p.has("stop_on_text")) {
            throw BridgeException.notSent("invalid_args", "exact requires stop_on_text.");
        }
        String stopText = optQuery(p, "stop_on_text", true);
        boolean exact = p.optBoolean("exact", false);
        java.util.regex.Pattern stopRe;
        try {
            stopRe = Selector.compile(optStr(p, "stop_regex"));
        } catch (Selector.InvalidRegex e) {
            throw BridgeException.notSent("invalid_regex", e.getMessage().replace("text_regex", "stop_regex"));
        }
        Selector within = selectorValue(p.opt("within"), "within");
        Selector group = selectorValue(p.opt("group_selector"), "group_selector");
        Selector item = null;
        if (p.has("item_res_id") && !p.isNull("item_res_id")) {
            Object rawItem = p.opt("item_res_id");
            if (!(rawItem instanceof String) || Selector.blank((String) rawItem)) {
                throw BridgeException.notSent("invalid_args", "item_res_id is blank.");
            }
            item = new Selector(null, null, null, null, (String) rawItem, null, null, null);
            if (item.isEmpty()) {
                throw BridgeException.notSent("invalid_args", "item_res_id is blank.");
            }
        }
        guardInput(false);

        steadyScreen(settleMode, deadline);
        Snapshot before = snapshot();
        String startPkg = before.fgPkg;
        long loopEnd = deadline - TREE_RESERVE_MS;

        List<Row> all = new ArrayList<>();
        List<String> prevKeys = null;
        // 0: the last scroll brought new rows; 1: it did not, and the list
        // was read again after a pause; 2: one more scroll went out since.
        int stall = 0;
        int items = 0;
        int scrolls = 0;
        boolean reachedEnd = false;
        boolean truncated = false;
        boolean settledAfterScroll = true;
        String stoppedBy = null;
        String method = null;
        long at = now();

        String stoppedMsg = null;
        try {
            while (true) {
                if (Prefs.isPaused(this)) {
                    stoppedBy = "paused";
                    break;
                }
                if (scrolls > 0 && now() >= loopEnd) {
                    stoppedBy = "budget";
                    break;
                }
                // Another app came up (the list's row opened something, a call
                // came in): stop before reading or scrolling it.
                String pkg = foregroundPackage();
                if (scrolls > 0 && !eq(pkg, startPkg)) {
                    stoppedBy = "app_changed";
                    break;
                }
                String blocked = sensitiveOnScreen();
                if (blocked != null) {
                    if (scrolls == 0) throw BridgeException.blockedApp(blocked);
                    stoppedBy = "blocked_app";
                    break;
                }

                AccessibilityNodeInfo root = getActiveRoot();
                if (root == null) {
                    if (scrolls == 0) {
                        throw BridgeException.notSent("no_active_window", "No active window to read.").withScreen();
                    }
                    stoppedBy = "no_active_window";
                    break;
                }
                AccessibilityNodeInfo container;
                if (within != null) {
                    List<Hit> c = bestQuality(collectMatches(root, within, loopEnd));
                    container = c.isEmpty() ? null : c.get(0).node;
                    if (container == null) {
                        if (scrolls == 0) throw noMatch(within, "no container matches within");
                        stoppedBy = "list_gone";
                        break;
                    }
                } else {
                    container = pickScrollable(root, dir);
                    if (container == null && item != null) container = root;
                    if (container == null) {
                        if (scrolls == 0) {
                            throw BridgeException.notSent("no_list",
                                    "No scrolling list on screen; give within or item_res_id.").withScreen();
                        }
                        stoppedBy = "list_gone";
                        break;
                    }
                }

                // One list per round, both read and scrolled: pick the inner
                // list first, then the scroller; when the scroller sits inside
                // container (e.g. a small inner list), read from that same
                // list so reading and scrolling never disagree.
                AccessibilityNodeInfo body = listBody(container, loopEnd);
                AccessibilityNodeInfo scroller = scrollTarget(body, dir);
                AccessibilityNodeInfo readScope = container;
                AccessibilityNodeInfo readBody = body;
                if (scroller != null && isInside(scroller, container)) {
                    readBody = scroller;
                    readScope = scroller;
                }
                List<Row> rows = readRows(readScope, readBody, item, group, loopEnd);
                // Merged in scroll order: for "up" the rows nearest the start come last on screen.
                if (dir.equals("up")) Collections.reverse(rows);
                List<String> keys = new ArrayList<>(rows.size());
                for (Row r : rows) keys.add(r.key);
                int from = prevKeys == null ? 0 : ListMerge.merge(prevKeys, keys).fresh;

                boolean stopHit = false;
                for (int i = from; i < rows.size(); i++) {
                    Row r = rows.get(i);
                    if (!r.header) {
                        if (items >= maxItems) {
                            truncated = true;
                            break;
                        }
                        items++;
                        if (stopMatches(r, stopText, exact, stopRe)) stopHit = true;
                    }
                    all.add(r);
                }
                if (truncated) {
                    stoppedBy = "max_items";
                    break;
                }
                if (stopHit) {
                    stoppedBy = stopText != null ? "stop_on_text" : "stop_regex";
                    break;
                }
                boolean retryScroll = false;
                if (prevKeys != null && from >= rows.size()) {
                    // The scroll showed nothing new: the end of the list, a
                    // list still loading (older messages), or a read cut
                    // short. Only a list seen unchanged after a second look
                    // (and one more scroll when there is room) is its end.
                    if (now() >= loopEnd) {
                        stoppedBy = "budget";
                        break;
                    }
                    if (stall == 0) {
                        if (now() + READ_LIST_RECHECK_MS + 100 >= loopEnd) {
                            stoppedBy = "budget";
                            break;
                        }
                        String stop = listStop(startPkg);
                        if (stop != null) {
                            stoppedBy = stop;
                            break;
                        }
                        stall = 1;
                        long until = now() + READ_LIST_RECHECK_MS;
                        while (now() < until) sleep(Math.min(50, until - now()));
                        refreshCache();
                        continue;
                    }
                    if (stall == 1 && scrolls < maxScrolls && now() + READ_LIST_ROUND_MS > loopEnd) {
                        // No time for the one more scroll that would tell.
                        stoppedBy = "budget";
                        break;
                    }
                    if (stall == 1 && scrolls < maxScrolls) {
                        stall = 2;
                        retryScroll = true;
                    } else {
                        if (rows.isEmpty()) {
                            // Nothing readable: no proof the list ended.
                            stoppedBy = "no_progress";
                        } else {
                            reachedEnd = true;
                            stoppedBy = "end";
                        }
                        break;
                    }
                } else {
                    stall = 0;
                    prevKeys = keys;
                }
                if (!retryScroll && scrolls >= maxScrolls) {
                    // The list may well go on: the rows are a part of it.
                    stoppedBy = "max_scrolls";
                    truncated = true;
                    break;
                }
                if (now() + READ_LIST_ROUND_MS > loopEnd) {
                    stoppedBy = "budget";
                    break;
                }
                // Checked again right before the gesture: the read above took
                // time, and the swipe must not land on another app, a
                // protected one, or a phone paused meanwhile.
                String stop = listStop(startPkg);
                if (stop != null) {
                    stoppedBy = stop;
                    break;
                }

                Step step;
                try {
                    step = scrollStep(scroller, dir, scrolls == 0 && waitCursor(settleMode));
                } catch (BridgeException e) {
                    if (failsWholeLoop(scrolls, e)) throw e.put("scrolls", scrolls);
                    stoppedBy = e.code;
                    stoppedMsg = e.getMessage();
                    break;
                }
                method = step.method;
                if (!step.delivered) {
                    reachedEnd = true;
                    stoppedBy = "end";
                    break;
                }
                scrolls++;
                at = now();
                settledAfterScroll = false;
                if (Boolean.FALSE.equals(step.moved)) {
                    reachedEnd = true;
                    stoppedBy = "end";
                    break;
                }
                settleScrollStep(at, settleMode, true, Math.max(now(), loopEnd));
                settledAfterScroll = true;
            }
        } catch (Selector.RegexTimeout e) {
            if (scrolls == 0) throw BridgeException.notSent("invalid_regex", e.getMessage() + "; simplify the pattern.");
            stoppedBy = "invalid_regex";
        }

        // Checked once more before anything read leaves the phone.
        if (Prefs.isPaused(this)) stoppedBy = "paused";
        // The rows were read from the list's own app before any change; what
        // came up after them is never captured (see return_tree below).
        String endStop = "paused".equals(stoppedBy) ? null : listStop(startPkg);
        if (endStop != null && GUARD_STOPS.contains(endStop) && !GUARD_STOPS.contains(stoppedBy)) {
            stoppedBy = endStop;
        }
        JSONObject out = new JSONObject();
        out.put("outcome", scrolls > 0 ? BridgeException.SENT : BridgeException.NOT_SENT);
        out.put("scrolls", scrolls);
        if (method != null) out.put("method", method);
        if ("paused".equals(stoppedBy)) {
            // Nothing read leaves the phone once it is paused.
            out.put("error_code", "paused");
            out.put("error", "DroidPod was paused on the phone while the list was being read.");
            out.put("items", new JSONArray());
            out.put("count", 0);
            return out;
        }
        if (dir.equals("up")) Collections.reverse(all);
        JSONArray arr = new JSONArray();
        String currentGroup = null;
        for (Row r : all) {
            if (r.header) {
                currentGroup = r.text.isEmpty() ? r.desc : r.text;
                continue;
            }
            JSONObject o = new JSONObject();
            o.put("text", r.text);
            if (!r.desc.isEmpty()) o.put("desc", r.desc);
            if (!r.resId.isEmpty()) o.put("res_id", r.resId);
            o.put("class", r.cls);
            o.put("bounds", boundsJson(r.b));
            if (currentGroup != null) o.put("group", currentGroup);
            arr.put(o);
        }
        out.put("items", arr);
        out.put("count", arr.length());
        out.put("reached_end", reachedEnd);
        putStop(out, stoppedBy, stoppedMsg);
        out.put("truncated", truncated);
        out.put("package", startPkg);
        if (p.optBoolean("return_tree", false)) {
            if (endStop != null || "app_changed".equals(stoppedBy) || GUARD_STOPS.contains(stoppedBy)) {
                // Never capture what came up instead of the list: another
                // app, a protected one, or DroidPod's own screen.
                out.put("screen_skipped", endStop != null ? endStop : stoppedBy);
            } else {
                JSONObject tp = new JSONObject(p.toString());
                tp.put("return_tree", true);
                finishAction(out, before, at, tp, settledAfterScroll, deadline);
            }
        }
        return out;
    }

    /**
     * Why read_list must not touch or capture the screen now, or null: the
     * phone was paused, another app came up, a protected app or DroidPod's
     * own screen is showing.
     */
    private String listStop(String startPkg) {
        if (Prefs.isPaused(this)) return "paused";
        if (!eq(foregroundPackage(), startPkg)) return "app_changed";
        return stepStop();
    }

    /** Why the next input of a loop must not go out (paused, locked, a protected screen), or null. */
    private String stepStop() {
        if (Prefs.isPaused(this)) return "paused";
        try {
            guardInput(false);
            guardScreen(true);
        } catch (BridgeException e) {
            return e.code;
        }
        return null;
    }

    private JSONObject coordinateSwipe(JSONObject p, long deadline) throws Exception {
        SettleMode settleMode = parseSettle(p, true);
        Integer x1 = strictInt(p, "x1", true), y1 = strictInt(p, "y1", true),
                x2 = strictInt(p, "x2", true), y2 = strictInt(p, "y2", true);
        if (x1 == null || y1 == null || x2 == null || y2 == null) {
            throw BridgeException.notSent("invalid_args", "A coordinate swipe needs x1, y1, x2 and y2.");
        }
        int duration = boundedInt(p, "duration_ms", 300, 50, 3000, true);
        guardInput(true);
        Screenshot.ScreenContext ctx = screenContext();
        Screenshot shot = Screenshot.forCoordinates(lastScreenshotFor(p), p, p, ctx);
        if (shot != null) {
            int[] start = shot.map(x1, y1);
            int[] end = shot.map(x2, y2);
            x1 = start[0];
            y1 = start[1];
            x2 = end[0];
            y2 = end[1];
        }
        for (int[] pt : new int[][] {{x1, y1}, {x2, y2}}) {
            if (pt[0] < 0 || pt[1] < 0 || pt[0] >= ctx.width || pt[1] >= ctx.height) {
                throw BridgeException.notSent("out_of_bounds", "(" + pt[0] + "," + pt[1]
                        + ") is outside the " + ctx.width + "x" + ctx.height + " screen.");
            }
        }
        aimCursor(x1, y1, waitCursor(settleMode));
        rejectIfCovered(x1, y1, -1, false);
        Snapshot before = snapshot();
        cursorDrag(x1, y1, x2, y2, duration);
        long at = now();
        requireCompleted(swipe(x1, y1, x2, y2, duration));
        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("method", "gesture_swipe_xy");
        out.put("duration_ms", duration);
        finishAction(out, before, now(), p, deadline);
        return out;
    }

    // ---------------------------------------------------------------- drag & pinch

    static int boundedInt(JSONObject p, String key, int def, int min, int max, boolean input)
            throws BridgeException {
        Integer n = strictInt(p, key, input);
        if (n == null) return def;
        if (n >= min && n <= max) return n;
        String msg = key + " must be an integer from " + min + " to " + max + ".";
        throw input ? BridgeException.notSent("invalid_args", msg) : BridgeException.failed("invalid_args", msg);
    }

    private Selector dragSelector(JSONObject p, String key) throws BridgeException {
        if (!p.has(key)) return null;
        if (p.isNull(key)) {
            throw BridgeException.notSent("invalid_args",
                    key + " must be a selector object or non-blank text.");
        }
        Object v = p.opt(key);
        if (v instanceof JSONObject) {
            JSONObject vo = (JSONObject) v;
            validateOptions(vo, SELECTOR_KEYS, true, "phone.drag." + key, null);
            Selector s = selectorFrom(vo, true);
            if (s == null) {
                throw BridgeException.notSent("invalid_args",
                        key + " needs a key: text, desc, hint, text_regex, res_id, class, editable or clickable.");
            }
            return s;
        }
        if (v instanceof String && !Selector.blank((String) v)) {
            try {
                return selectorFrom(new JSONObject().put("text", v));
            } catch (BridgeException e) {
                throw e;
            } catch (Exception e) {
                throw BridgeException.notSent("invalid_args", key + " is invalid.");
            }
        }
        throw BridgeException.notSent("invalid_args",
                key + " must be a selector object or non-blank text.");
    }

    public JSONObject drag(JSONObject p) throws Exception {
        validateOptions(p, DRAG_KEYS, true, "phone.drag", null);
        SettleMode settleMode = parseSettle(p, true);
        Integer fromNodeId = strictInt(p, "from_node_id", true);
        Selector fromSel = dragSelector(p, "from");
        Integer x1 = strictInt(p, "x1", true), y1 = strictInt(p, "y1", true);
        boolean fromByNode = fromNodeId != null || fromSel != null;
        if ((fromNodeId != null && fromSel != null) || (fromByNode && (x1 != null || y1 != null))) {
            throw BridgeException.notSent("invalid_args",
                    "Specify drag start using one of from_node_id, from, or x1/y1.");
        }
        if (!fromByNode && (x1 == null || y1 == null)) {
            throw BridgeException.notSent("invalid_args",
                    "Provide a drag start: from_node_id, from selector, or x1 and y1.");
        }

        Integer toNodeId = strictInt(p, "to_node_id", true);
        Selector toSel = dragSelector(p, "to");
        Integer x2 = strictInt(p, "x2", true), y2 = strictInt(p, "y2", true);
        boolean toByNode = toNodeId != null || toSel != null;
        if ((toNodeId != null && toSel != null) || (toByNode && (x2 != null || y2 != null))) {
            throw BridgeException.notSent("invalid_args",
                    "Specify drag end using one of to_node_id, to, or x2/y2.");
        }
        if (!toByNode && (x2 == null || y2 == null)) {
            throw BridgeException.notSent("invalid_args",
                    "Provide a drag end: to_node_id, to selector, or x2 and y2.");
        }

        boolean usesCoords = !fromByNode || !toByNode;
        if (!usesCoords && (!p.isNull("coord_space") || !p.isNull("screenshot_id"))) {
            throw BridgeException.notSent("invalid_args",
                    "Use coord_space and screenshot_id only with x1/y1 or x2/y2.");
        }
        int holdMs = boundedInt(p, "hold_ms", 500, 0, 3000, true);
        int durationMs = boundedInt(p, "duration_ms", 500, 50, 5000, true);
        guardInput(false);

        Screenshot.ScreenContext ctx = screenContext();
        Screenshot shot = usesCoords ? Screenshot.forCoordinates(lastScreenshotFor(p), p, p, ctx) : null;

        int sx, sy, fromWinId = -1;
        if (fromByNode) {
            AccessibilityNodeInfo fromNode = fromNodeId != null
                    ? resolveNode(fromNodeId)
                    : resolveSelector(fromSel, false, false, p);
            if (!fromNode.isEnabled()) {
                throw BridgeException.notSent("node_disabled", "The drag start target is disabled.").withScreen();
            }
            Rect r = visibleBounds(fromNode);
            if (r == null) {
                throw BridgeException.notSent("not_visible", "The drag start target is off screen.").withScreen();
            }
            sx = r.centerX();
            sy = r.centerY();
            fromWinId = fromNode.getWindowId();
        } else {
            if (shot != null) {
                int[] mapped = shot.map(x1, y1);
                sx = mapped[0];
                sy = mapped[1];
            } else {
                sx = x1;
                sy = y1;
            }
            if (sx < 0 || sy < 0 || sx >= ctx.width || sy >= ctx.height) {
                throw BridgeException.notSent("out_of_bounds",
                        "(" + sx + "," + sy + ") is outside the " + ctx.width + "x" + ctx.height + " screen.");
            }
        }

        int ex, ey, toWinId = -1;
        if (toByNode) {
            AccessibilityNodeInfo toNode = toNodeId != null
                    ? resolveNode(toNodeId)
                    : resolveSelector(toSel, false, false, p);
            Rect r = visibleBounds(toNode);
            if (r == null) {
                throw BridgeException.notSent("not_visible", "The drag end target is off screen.").withScreen();
            }
            ex = r.centerX();
            ey = r.centerY();
            toWinId = toNode.getWindowId();
        } else {
            if (shot != null) {
                int[] mapped = shot.map(x2, y2);
                ex = mapped[0];
                ey = mapped[1];
            } else {
                ex = x2;
                ey = y2;
            }
            if (ex < 0 || ey < 0 || ex >= ctx.width || ey >= ctx.height) {
                throw BridgeException.notSent("out_of_bounds",
                        "(" + ex + "," + ey + ") is outside the " + ctx.width + "x" + ctx.height + " screen.");
            }
        }

        if (sx == ex && sy == ey) {
            throw BridgeException.notSent("invalid_args",
                    "Start and end points must differ; use phone.click with long_click:true to press in place.");
        }

        aimCursor(sx, sy, waitCursor(settleMode));
        rejectIfCovered(sx, sy, fromWinId, false);
        rejectIfCovered(ex, ey, toWinId, false);
        Snapshot before = snapshot();
        dragGesture(sx, sy, ex, ey, toWinId, holdMs, durationMs);

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("method", holdMs > 0 ? "gesture_long_drag" : "gesture_drag");
        out.put("x1", sx);
        out.put("y1", sy);
        out.put("x2", ex);
        out.put("y2", ey);
        out.put("hold_ms", holdMs);
        out.put("duration_ms", durationMs);
        finishAction(out, before, now(), p);
        return out;
    }

    public JSONObject pinch(JSONObject p) throws Exception {
        validateOptions(p, PINCH_KEYS, true, "phone.pinch", null);
        SettleMode settleMode = parseSettle(p, true);
        Object scaleObj = p.opt("scale");
        double scale = scaleObj instanceof Number ? ((Number) scaleObj).doubleValue() : Double.NaN;
        if (Double.isNaN(scale) || Double.isInfinite(scale) || scale < 0.1 || scale > 10.0
                || scale == 1.0) {
            throw BridgeException.notSent("invalid_args",
                    "scale must be a number from 0.1 to 10.0 and not equal to 1.0 (>1 zooms in, <1 zooms out).");
        }
        int durationMs = boundedInt(p, "duration_ms", 400, 100, 2000, true);
        Integer nodeId = strictInt(p, "node_id", true);
        Integer centerX = strictInt(p, "center_x", true);
        Integer centerY = strictInt(p, "center_y", true);
        boolean hasCenter = centerX != null || centerY != null;
        if (nodeId != null && hasCenter) {
            throw BridgeException.notSent("invalid_args", "Use either node_id or center_x/center_y, not both.");
        }
        if (hasCenter && (centerX == null || centerY == null)) {
            throw BridgeException.notSent("invalid_args", "Provide both center_x and center_y.");
        }
        if (!hasCenter && (!p.isNull("coord_space") || !p.isNull("screenshot_id"))) {
            throw BridgeException.notSent("invalid_args",
                    "Use coord_space and screenshot_id only with center_x and center_y.");
        }
        guardInput(false);

        Screenshot.ScreenContext ctx = screenContext();
        Rect usable = new Rect(0, 0, ctx.width, ctx.height);
        Rect ime = imeBounds(windowsSafe());
        if (ime != null && Rect.intersects(usable, ime)) {
            if (ime.top > usable.top) usable.bottom = Math.min(usable.bottom, ime.top);
            else usable.setEmpty();
        }

        int cx, cy, winId = -1;
        if (nodeId != null) {
            AccessibilityNodeInfo node = resolveNode(nodeId);
            Rect r = visibleBounds(node);
            if (r == null || !r.intersect(usable) || r.width() < 40 || r.height() < 40) {
                throw BridgeException.notSent("no_pinch_area",
                        "Not enough visible space inside node_id " + nodeId + " to pinch.").withScreen();
            }
            usable.set(r);
            cx = usable.centerX();
            cy = usable.centerY();
            winId = node.getWindowId();
        } else if (hasCenter) {
            Screenshot shot = Screenshot.forCoordinates(lastScreenshotFor(p), p, p, ctx);
            if (shot != null) {
                int[] mapped = shot.map(centerX, centerY);
                cx = mapped[0];
                cy = mapped[1];
            } else {
                cx = centerX;
                cy = centerY;
            }
            if (cx < 0 || cy < 0 || cx >= ctx.width || cy >= ctx.height) {
                throw BridgeException.notSent("out_of_bounds",
                        "(" + cx + "," + cy + ") is outside the " + ctx.width + "x" + ctx.height + " screen.");
            }
        } else {
            if (usable.width() < 80 || usable.height() < 80) {
                throw BridgeException.notSent("no_pinch_area",
                        "There is no room to pinch outside the keyboard.").withScreen();
            }
            cx = usable.centerX();
            cy = usable.centerY();
        }

        int minDim = Math.min(usable.width(), usable.height());
        int margin = Math.min(24, minDim / 10);
        int maxHalfX = Math.min(cx - (usable.left + margin), (usable.right - margin) - cx);
        int maxHalfY = Math.min(cy - (usable.top + margin), (usable.bottom - margin) - cy);
        int maxAxis = Math.min(Math.min(maxHalfX, maxHalfY), minDim * 42 / 100);
        int minAxis = Math.max(16, minDim * 5 / 100);
        if (maxAxis < minAxis + 12) {
            throw BridgeException.notSent("no_pinch_area",
                    "Not enough unobstructed space around (" + cx + "," + cy + ") to pinch.").withScreen();
        }

        int anchor = Math.min(maxAxis, Math.max(minAxis, minDim * 14 / 100));
        int startAxis, endAxis;
        if (scale > 1.0) {
            startAxis = Math.max(minAxis, Math.min(anchor, (int) Math.round(maxAxis / scale)));
            endAxis = Math.min(maxAxis, Math.max(startAxis + 12, (int) Math.round(startAxis * scale)));
        } else {
            double inv = 1.0 / scale;
            endAxis = Math.max(minAxis, Math.min(anchor, (int) Math.round(maxAxis / inv)));
            startAxis = Math.min(maxAxis, Math.max(endAxis + 12, (int) Math.round(endAxis * inv)));
        }

        int f1x1 = cx - startAxis, f1y1 = cy - startAxis;
        int f1x2 = cx - endAxis, f1y2 = cy - endAxis;
        int f2x1 = cx + startAxis, f2y1 = cy + startAxis;
        int f2x2 = cx + endAxis, f2y2 = cy + endAxis;

        aimCursor(cx, cy, waitCursor(settleMode));
        for (int[] pt : new int[][] {{f1x1, f1y1}, {f1x2, f1y2}, {f2x1, f2y1}, {f2x2, f2y2}}) {
            rejectIfCovered(pt[0], pt[1], winId, false);
        }
        Snapshot before = snapshot();
        cursorPress(cx, cy, durationMs);
        requireCompleted(pinchGesture(f1x1, f1y1, f1x2, f1y2, f2x1, f2y1, f2x2, f2y2, durationMs));

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("method", "gesture_pinch");
        out.put("direction", scale > 1.0 ? "zoom_in" : "zoom_out");
        out.put("scale", scale);
        out.put("center_x", cx);
        out.put("center_y", cy);
        out.put("duration_ms", durationMs);
        finishAction(out, before, now(), p);
        return out;
    }

    // ---------------------------------------------------------------- special keys

    private static int editorKeyCode(String key) {
        switch (key) {
            case "enter": return KeyEvent.KEYCODE_ENTER;
            case "backspace": return KeyEvent.KEYCODE_DEL;
            case "delete": return KeyEvent.KEYCODE_FORWARD_DEL;
            case "tab": return KeyEvent.KEYCODE_TAB;
            case "escape": return KeyEvent.KEYCODE_ESCAPE;
            case "move_home": return KeyEvent.KEYCODE_MOVE_HOME;
            case "move_end": return KeyEvent.KEYCODE_MOVE_END;
            case "page_up": return KeyEvent.KEYCODE_PAGE_UP;
            case "page_down": return KeyEvent.KEYCODE_PAGE_DOWN;
            case "dpad_up": return KeyEvent.KEYCODE_DPAD_UP;
            case "dpad_down": return KeyEvent.KEYCODE_DPAD_DOWN;
            case "dpad_left": return KeyEvent.KEYCODE_DPAD_LEFT;
            case "dpad_right": return KeyEvent.KEYCODE_DPAD_RIGHT;
            default: return 0;
        }
    }

    private static int globalDpadAction(String key) {
        if (Build.VERSION.SDK_INT < 33) return 0;
        switch (key) {
            case "dpad_up": return GLOBAL_ACTION_DPAD_UP;
            case "dpad_down": return GLOBAL_ACTION_DPAD_DOWN;
            case "dpad_left": return GLOBAL_ACTION_DPAD_LEFT;
            case "dpad_right": return GLOBAL_ACTION_DPAD_RIGHT;
            case "dpad_center": return GLOBAL_ACTION_DPAD_CENTER;
            default: return 0;
        }
    }

    public JSONObject pressKey(JSONObject p, long deadline) throws Exception {
        validateOptions(p, KEY_KEYS, true, "phone.key", null);
        parseSettle(p, true);
        String key = p.optString("key", "");
        boolean paste = "paste".equals(key);
        boolean selectAll = "select_all".equals(key);
        int keyCode = editorKeyCode(key);
        int dpadAction = globalDpadAction(key);
        boolean isDpad = "dpad_up".equals(key) || "dpad_down".equals(key)
                || "dpad_left".equals(key) || "dpad_right".equals(key) || "dpad_center".equals(key);
        if (!paste && !selectAll && keyCode == 0 && !isDpad) {
            throw BridgeException.notSent("invalid_args", "Unsupported key: " + key);
        }
        int repeat = boundedInt(p, "repeat", 1, 1, 20, true);
        if ((paste || selectAll) && repeat != 1) {
            throw BridgeException.notSent("invalid_args", key + " cannot be repeated.");
        }
        guardInput(false);
        if (paste) return pressKeyInField(p, key, repeat, deadline);
        if (Build.VERSION.SDK_INT < 33) {
            // Android 13 is the first version with an IME connection to send keys through.
            // Below it, the field and the keyboard carry what they can: enter through the
            // field's own IME action, backspace by rewriting the field's text.
            return pressKeyInField(p, key, repeat, deadline);
        }

        // Check whether a verified, non-password text editor is active.
        AccessibilityNodeInfo focused = focusedInput();
        ImeEditor editor = currentEditor;
        int editorWindowId = -1;
        boolean verifiedEditor = false;
        if (focused != null) {
            if (isPasswordNode(focused)) {
                throw BridgeException.notSent("ime_password", "Cannot send keys to a password field.");
            }
            if (isProtectedNode(focused)) throw BridgeException.blockedApp(str(focused.getPackageName()));
            if (BridgeService.PACKAGE.equals(str(focused.getPackageName()))) {
                throw BridgeException.guarded("protected_ui", "DroidPod cannot be operated remotely.");
            }
            if (editor != null) {
                if (editor.password) {
                    throw BridgeException.notSent("ime_password", "Cannot send keys to a password field.");
                }
                if (editor.pkg != null && editor.pkg.equals(str(focused.getPackageName()))
                        && editorWindow(editor, focused.getWindowId(), false)) {
                    verifiedEditor = true;
                    editorWindowId = focused.getWindowId();
                }
            }
        } else {
            AccessibilityNodeInfo root = getActiveRoot();
            boolean[] passwordVisible = {false};
            boolean complete = walk(root, n -> {
                if (isPasswordNode(n)) passwordVisible[0] = true;
                return true;
            }, deadline);
            if (editor != null && editor.password) {
                throw BridgeException.notSent("ime_password", "Cannot send keys to a password field.");
            } else if (complete && !passwordVisible[0] && editor != null && root != null
                    && editorWindow(editor, root.getWindowId(), true)
                    && editor.pkg.equals(str(root.getPackageName()))) {
                verifiedEditor = true;
                editorWindowId = root.getWindowId();
            }
        }

        Snapshot before = snapshot();
        long at = now();
        int sent = 0;
        String stoppedBy = null;
        String stoppedMsg = null;
        String method;

        if ("dpad_center".equals(key) || (isDpad && !verifiedEditor)) {
            method = "global_dpad";
            for (int i = 0; i < repeat; i++) {
                if (i > 0) {
                    String stop = stepStop();
                    if (stop != null) {
                        stoppedBy = stop;
                        break;
                    }
                    if (now() >= deadline) {
                        stoppedBy = "budget";
                        break;
                    }
                }
                at = now();
                InputPauseGuard.beforeInput(this);
                if (!performGlobalAction(dpadAction)) {
                    if (sent == 0) {
                        throw BridgeException.notSent("global_action_failed",
                                "The system refused the " + key + " action.");
                    }
                    stoppedBy = "global_action_failed";
                    stoppedMsg = "The system refused the " + key + " action.";
                    break;
                }
                sent++;
                if (i + 1 < repeat) sleep(30);
            }
        } else {
            if (!verifiedEditor) {
                throw BridgeException.notSent("no_focused_field",
                                "No active text editor is ready for key input.")
                        .put("hint", "Focus a non-password text field and wait for the keyboard before sending editor keys.")
                        .withScreen();
            }
            method = selectAll ? "ime_context_action" : "ime_key";
            for (int i = 0; i < repeat; i++) {
                try {
                    checkEditor(editor, editorWindowId, focused, deadline, false);
                } catch (BridgeException ex) {
                    if (sent == 0) throw ex;
                    stoppedBy = ex.code;
                    stoppedMsg = ex.getMessage();
                    break;
                }
                at = now();
                try {
                    if (selectAll) editor.selectAllOnly();
                    else editor.sendKey(keyCode);
                } catch (BridgeException ex) {
                    if (sent > 0) ex.put("sent_count", sent);
                    throw ex;
                }
                sent++;
                if (i + 1 < repeat) sleep(30);
            }
        }

        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("key", key);
        out.put("method", method);
        out.put("sent_count", sent);
        if (stoppedBy != null) putStop(out, stoppedBy, stoppedMsg);
        finishAction(out, before, at, p, deadline);
        return out;
    }

    /**
     * phone_key on Android 9–12, where there is no IME connection to send keys through.
     *
     * Only the two keys the field itself can carry are offered: `enter`, through the field's
     * own ACTION_IME_ENTER (API 30+), and `backspace`, by writing the shortened text back. A
     * backspace removes what a keyboard would: the selection when there is one, and otherwise
     * the code points before the cursor. Every other key fails with the version that has it.
     */
    private JSONObject pressKeyInField(JSONObject p, String key, int repeat, long deadline)
            throws Exception {
        boolean enter = "enter".equals(key);
        boolean backspace = "backspace".equals(key);
        boolean paste = "paste".equals(key);
        if (!enter && !backspace && !paste) {
            throw BridgeException.notSent("unsupported",
                    "phone.key " + key + " requires Android 13+ (API 33).")
                    .put("hint", "Android 9–10 supports backspace and paste. Android 11–12 also supports one enter if the field offers an IME action.");
        }
        AccessibilityNodeInfo field = focusedInput();
        if (field == null) {
            throw BridgeException.notSent("no_focused_field", "No input field is focused.")
                    .put("hint", "Tap the intended text field and wait for the keyboard before sending keys.")
                    .withScreen();
        }
        checkKeyFieldPolicy(field, paste);
        if (enter) {
            // A second submit would send what the first one already sent: one press, one submit.
            if (Build.VERSION.SDK_INT < 30) {
                throw BridgeException.notSent("unsupported",
                        "phone.key enter requires Android 11+ (API 30).")
                        .put("hint", "Tap the app's own send, search or done button on this Android version.")
                        .withScreen();
            }
            if (repeat != 1) {
                throw BridgeException.notSent("invalid_args",
                        "Android 11–12 allows one enter per call. Repeating enter requires Android 13+ (API 33).");
            }
            if (!hasAction(field, AccessibilityAction.ACTION_IME_ENTER.getId())) {
                throw BridgeException.notSent("no_ime_action", "This field has no IME submit action.")
                        .put("hint", "Tap the app's own send, search or done button instead.")
                        .withScreen();
            }
        }

        // Read the backspace target before taking the snapshot: if it changes by the time
        // the snapshot is done, the newer edit wins and nothing is written.
        String textBefore = null;
        int selectionStartBefore = -1;
        int selectionEndBefore = -1;
        if (backspace) {
            if (!field.refresh()) throw fieldChanged("the field is gone");
            textBefore = realText(field);
            selectionStartBefore = field.getTextSelectionStart();
            selectionEndBefore = field.getTextSelectionEnd();
        }

        Snapshot before = paste ? null : snapshot();
        JSONObject out = new JSONObject();
        long at = now();
        String method;
        if (paste) ClipboardActivity.checkPaste(this, deadline);
        revalidateKeyField(field, deadline, paste);
        if (paste) {
            InputPauseGuard.beforeInput(this);
            at = now();
            if (!field.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                if (now() - at > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout", "Paste may have run. Check the field before retrying.");
                }
                throw BridgeException.notSent("ime_action_failed", "The field refused paste.").withScreen();
            }
            method = "paste";
            out.put("sent_count", 1);
        } else if (backspace) {
            if (!textBefore.equals(realText(field))
                    || selectionStartBefore != field.getTextSelectionStart()
                    || selectionEndBefore != field.getTextSelectionEnd()) {
                throw fieldChanged("its text or selection changed");
            }
            method = "set_text";
            out.put("sent_count", deleteAtCursor(field, repeat, out));
        } else {
            if (!hasAction(field, AccessibilityAction.ACTION_IME_ENTER.getId())) {
                throw BridgeException.notSent("no_ime_action", "This field has no IME submit action.")
                        .put("hint", "Tap the app's own send, search or done button instead.")
                        .withScreen();
            }
            method = "ime_enter";
            at = now();
            InputPauseGuard.beforeInput(this);
            boolean ok = field.performAction(AccessibilityAction.ACTION_IME_ENTER.getId());
            if (!ok) {
                long took = now() - at;
                if (took > SLOW_ACTION_MS) {
                    throw BridgeException.unknown("action_timeout",
                            "The app took " + took + "ms to refuse the submit; it may still have run.")
                            .withScreen();
                }
                throw BridgeException.notSent("ime_action_failed",
                        "The field refused its IME action.").withScreen();
            }
            out.put("sent_count", 1);
        }

        out.put("outcome", BridgeException.SENT);
        out.put("key", key);
        out.put("method", method);
        // An ordinary field can echo the whole clip into a post-action tree.
        if (paste) {
            SettleMode mode = parseSettle(p, true);
            if (wantsSettle(p, mode)) settleForAction(at, mode, true, deadline);
        } else {
            finishAction(out, before, at, p, deadline);
        }
        return out;
    }

    private void checkKeyFieldPolicy(AccessibilityNodeInfo field, boolean paste) throws BridgeException {
        if (isPasswordNode(field) && (!paste || Prefs.sensitiveGuardEnabled(this))) {
            throw BridgeException.notSent("ime_password", "Cannot send keys to a password field.");
        }
        if (isProtectedNode(field)) throw BridgeException.blockedApp(str(field.getPackageName()));
        if (BridgeService.PACKAGE.equals(str(field.getPackageName()))) {
            throw BridgeException.guarded("protected_ui", "DroidPod cannot be operated remotely.");
        }
    }

    private static BridgeException fieldChanged(String why) {
        return BridgeException.notSent("field_changed",
                "The focused field changed before the key was sent: " + why + ".")
                .put("hint", "Nothing was sent. Read the screen again and tap the intended field before retrying.")
                .withScreen();
    }

    /**
     * Refreshes the target right before a key is sent, after the snapshot: it must still be the
     * focused, editable, visible field in the active window, allowed for this key,
     * and the request must still have time left. Anything else is refused before touching it.
     */
    private void revalidateKeyField(AccessibilityNodeInfo field, long deadline, boolean paste) throws BridgeException {
        recheckScreen();
        guardInput(false);
        if (!field.refresh()) throw fieldChanged("the field is gone");
        AccessibilityNodeInfo root = getActiveRoot();
        if (root == null || root.getWindowId() != field.getWindowId()
                || !field.isFocused() || !field.isEditable() || !field.isEnabled()
                || !field.isVisibleToUser()) {
            throw fieldChanged("it is no longer the focused field in the active window");
        }
        checkKeyFieldPolicy(field, paste);
        if (now() >= deadline) {
            throw BridgeException.notSent("deadline_exceeded",
                    "The request ran out of time before the key was sent.")
                    .put("hint", "Nothing was sent. Retry the call.").withScreen();
        }
    }

    /**
     * Types backspace into a field by writing its text back without what the key would remove:
     * the selection, else `repeat` code points before the cursor. Returns how many code points
     * went (0 when there is nothing before the cursor; nothing is written back then). The cursor
     * is put where the deletion ended: some fields (a standard EditText) ignore the selection in
     * the set-text bundle and move it to the end, so it is checked and, when needed, set with
     * ACTION_SET_SELECTION. `caret_restored` in out says whether it was verified there; when the
     * text changed but the cursor could not be restored, that is reported instead of failing the
     * call as unsent, so the caller does not delete again.
     */
    private int deleteAtCursor(AccessibilityNodeInfo field, int repeat, JSONObject out) throws Exception {
        String text = realText(field);
        int length = text.length();
        int selectionStart = field.getTextSelectionStart();
        int selectionEnd = field.getTextSelectionEnd();
        boolean known = selectionStart >= 0 && selectionEnd >= 0
                && selectionStart <= length && selectionEnd <= length;
        if (!known) {
            if (length > 0) {
                throw BridgeException.notSent("unknown_selection",
                        "The field did not report a usable cursor or selection (got "
                                + selectionStart + ", " + selectionEnd + " for " + length + " characters).")
                        .put("hint", "Tap inside the text to place the cursor, then try again.")
                        .withScreen();
            }
            // An empty field has nothing to delete, whichever way a missing cursor is read.
            out.put("caret_restored", true);
            return 0;
        }
        int from = Math.min(selectionStart, selectionEnd);
        int to = Math.max(selectionStart, selectionEnd);
        int presses = repeat;
        if (from != to) presses--;  // the first press takes the selection itself
        while (presses > 0 && from > 0) {
            from -= Character.charCount(text.codePointBefore(from));
            presses--;
        }
        int deleted = text.codePointCount(from, to);
        if (deleted == 0) {
            out.put("caret_restored", true);
            return 0;
        }
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text.substring(0, from) + text.substring(to));
        // Without this, the cursor would land at the end of the text instead of where it was.
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from);
        args.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, from);
        long at = now();
        InputPauseGuard.beforeInput(this);
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            long took = now() - at;
            if (took > SLOW_ACTION_MS) {
                throw BridgeException.unknown("action_timeout",
                        "The app took " + took + "ms to refuse the text change; it may still have been set.")
                        .withScreen();
            }
            throw BridgeException.notSent("set_text_failed",
                    "The field refused the text change.").withScreen();
        }
        // The text is changed from here on. The cursor may not be where the bundle asked:
        // check it, and move it with ACTION_SET_SELECTION if the field put it elsewhere.
        boolean caretRestored = caretAt(field, from);
        if (!caretRestored) {
            Bundle selection = new Bundle();
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from);
            selection.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, from);
            InputPauseGuard.beforeInput(this);
            field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection);
            caretRestored = caretAt(field, from);
        }
        out.put("caret_restored", caretRestored);
        if (!caretRestored) {
            out.put("hint", "The text changed, but the cursor could not be moved back to the deletion point. "
                    + "Inspect the field before sending another key.");
        }
        return deleted;
    }

    /** Refreshes the field and reports whether its cursor is at index, collapsed. */
    private static boolean caretAt(AccessibilityNodeInfo field, int index) {
        if (!field.refresh()) return false;
        return field.getTextSelectionStart() == index && field.getTextSelectionEnd() == index;
    }

    // ---------------------------------------------------------------- wait

    /**
     * The first visible node (reading order) a wait selector matches, as a
     * Scan; with exact, only exact matches count. Input fields count only
     * when fieldsCount.
     */
    private Scan selectorScan(AccessibilityNodeInfo root, Selector sel, boolean exact, boolean fieldsCount, long limit)
            throws BridgeException {
        Scan s = new Scan();
        if (root == null) return s;
        List<Hit> hits = collectMatches(root, sel, limit);
        if (hits == null) return s;
        List<Hit> pool = new ArrayList<>();
        for (Hit h : hits) {
            if (!fieldsCount && h.node.isEditable()) continue;
            if (exact && h.quality != Selector.EXACT) continue;
            pool.add(h);
        }
        List<AccessibilityNodeInfo> nodes = new ArrayList<>();
        for (Hit h : bestQuality(pool)) nodes.add(h.node);
        if (nodes.isEmpty()) return s;
        sortReading(nodes);
        int i = sel.index == null ? 0 : sel.index;
        if (i >= nodes.size()) return s;
        s.match = nodes.get(i);
        String[] td = shownText(s.match);
        s.matched = !td[0].isEmpty() ? td[0] : td[1];
        return s;
    }

    /** Keys that turn phone_wait's text into a selector condition (see {@link #waitFor}). */
    private static final String[] WAIT_SELECTOR_KEYS = {
            "desc", "hint", "text_regex", "res_id", "class", "editable", "clickable", "within"};

    public JSONObject waitFor(JSONObject p, long deadline) throws Exception {
        validateOptions(p, WAIT_KEYS, false, "phone.wait", null);
        SettleMode settleMode = parseSettle(p, false);
        String text = optQuery(p, "text", false);
        String textGone = optQuery(p, "text_gone", false);
        String pkg = optStr(p, "package");
        boolean exact = p.optBoolean("exact", false);
        // With a selector key, text joins the selector (it matches the way
        // phone_click's does); without one, text keeps its plain meaning.
        boolean selectorMode = false;
        for (String k : WAIT_SELECTOR_KEYS) {
            if (p.has(k) && (!p.isNull(k) || "editable".equals(k) || "clickable".equals(k) || "within".equals(k))) {
                selectorMode = true;
            }
        }
        Selector sel = selectorMode ? selectorFrom(p, false) : null;
        if (selectorMode && sel == null) {
            throw BridgeException.failed("invalid_args",
                    "within needs another key: text, desc, hint, text_regex, res_id, class, editable or clickable.");
        }
        if (text == null && textGone == null && pkg == null && sel == null) {
            throw BridgeException.failed("invalid_args",
                    "Provide text, text_gone, package or a selector (desc, hint, text_regex, res_id, class, editable, clickable, within).");
        }
        // Input fields count when editable:true is given, or when editable is
        // omitted and a key can name a field (hint/res_id/class). Explicit
        // editable:false always excludes input fields (also enforced by sel.match).
        boolean fieldsCount = sel != null && (Boolean.TRUE.equals(sel.editable)
                || (sel.editable == null && (sel.hint != null || sel.resId != null || sel.cls != null)));
        long timeout = boundedInt(p, "timeout_ms", 5000, 0, WAIT_MAX_MS, false);
        long start = now();
        long end = Math.min(start + timeout, deadline - TREE_RESERVE_MS);

        boolean matched = false;
        Scan hit = null;
        long nextPoll = start;
        while (true) {
            long revision = uiRevision;
            refreshCache();
            // A wait can outlast the app it started in; matching text inside a
            // protected app would leak its screen one guess at a time.
            guardScreen(false);
            AccessibilityNodeInfo root = getActiveRoot(Long.MAX_VALUE, textGone == null);
            boolean ok = true;
            Scan s = null;
            if (pkg != null && !pkg.equals(foregroundPackage())) ok = false;
            if (ok && sel != null) {
                long scanLimit = timeout == 0
                        ? now() + CAPTURE_BUDGET_MS
                        : Math.min(now() + CAPTURE_BUDGET_MS, Math.max(now() + 1, end));
                s = selectorScan(root, sel, exact, fieldsCount, scanLimit);
                if (s.match == null) ok = false;
            } else if (ok && text != null) {
                s = scan(root, text, exact);
                if (s.match == null) ok = false;
            }
            // An event can arrive between windows. A missing tree cannot confirm disappearance.
            if (ok && textGone != null && (root == null || scan(root, textGone, exact).match != null)) ok = false;
            if (ok) {
                matched = true;
                hit = s;
                break;
            }
            long checked = now();
            if (checked >= end) break;
            // An unrelated event must not postpone the next silent poll.
            if (checked >= nextPoll) {
                long pollMs = (checked - start) < 800 ? 80 : 150;
                nextPoll = Math.min(end, checked + pollMs);
            }
            awaitRescan(revision, checked + WAIT_EVENT_GAP_MS, nextPoll);
        }

        JSONObject out = new JSONObject();
        out.put("matched", matched);
        if (!matched) out.put("budget_exhausted", true);
        out.put("waited_ms", now() - start);
        boolean returnTree = p.optBoolean("return_tree", true);
        boolean wantSettle = (returnTree || hasExplicitSettle(p)) && settleMode != SettleMode.NONE;
        if (wantSettle) {
            steadyScreen(settleMode, deadline);
        }
        if (returnTree) {
            out.put("screen", capture(p, deadline).screen);
        } else if (hit != null) {
            capture(p, deadline);
        }
        if (hit != null && hit.match != null && hit.match.refresh()) {
            out.put("match", matchJson(hit.match, hit.matched));
        }
        return out;
    }

    // ---------------------------------------------------------------- global actions

    public JSONObject performGlobal(JSONObject p) throws Exception {
        validateOptions(p, GLOBAL_ACTION_KEYS, true, "phone.globalAction", null);
        SettleMode settleMode = parseSettle(p, true);
        String a = p.optString("action", "");
        JSONObject out = new JSONObject();
        if ("wake".equals(a)) {
            boolean wasOn = isScreenOn();
            boolean on = wasOn || wakeScreen(this);
            if (!on) {
                throw BridgeException.notSent("wake_failed",
                        "The screen stayed off: this device does not let a background service wake it.")
                        .put("screen_on", false);
            }
            out.put("outcome", BridgeException.SENT);
            out.put("screen_on", true);
            if (wasOn) out.put("already_on", true);
            openLockScreen();
            LockScreen.describe(this, out);
            return out;
        }
        if ("lock".equals(a)) return lockPhone();
        int code;
        if ("back".equals(a)) code = GLOBAL_ACTION_BACK;
        else if ("home".equals(a)) code = GLOBAL_ACTION_HOME;
        else if ("recents".equals(a)) code = GLOBAL_ACTION_RECENTS;
        else if ("notifications".equals(a)) code = GLOBAL_ACTION_NOTIFICATIONS;
        else if ("quick_settings".equals(a)) code = GLOBAL_ACTION_QUICK_SETTINGS;
        else if ("dismiss_notifications".equals(a)) {
            if (Build.VERSION.SDK_INT < 31) {
                throw BridgeException.notSent("unsupported",
                        "dismiss_notifications requires Android 12+ (API 31).");
            }
            code = GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE;
        }
        else throw BridgeException.notSent("invalid_args", "Unsupported global action: " + a);

        if (!isScreenOn()) throw BridgeException.notSent("screen_off", "The screen is off.");
        Snapshot before = snapshot();
        long at = now();
        InputPauseGuard.beforeInput(this);
        if (!performGlobalAction(code)) {
            throw BridgeException.notSent("global_action_failed", "The system refused the " + a + " action.");
        }
        out.put("outcome", BridgeException.SENT);
        out.put("action", a);
        finishAction(out, before, at, p);
        return out;
    }

    /**
     * Turns the screen off and locks, as the power button does. The system says
     * yes whatever comes of it, so the answer is the state afterwards: a phone
     * whose screen lock is None only goes dark.
     */
    private JSONObject lockPhone() throws Exception {
        // Nothing that keeps or marks the screen for an agent belongs on a locked phone.
        screenHold.cancel();
        InputPauseGuard.beforeInput(this);
        if (!performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)) {
            throw BridgeException.notSent("global_action_failed", "The system refused the lock action.");
        }
        hideOverlay();
        long end = now() + 2000;
        while (isScreenOn() && now() < end) sleep(50);
        LockScreen.waitLocked(this, 800);
        JSONObject out = new JSONObject();
        out.put("outcome", BridgeException.SENT);
        out.put("action", "lock");
        out.put("screen_on", isScreenOn());
        LockScreen.describe(this, out);
        return out;
    }

    /**
     * Tries to turn the screen on and reports whether it actually came on.
     * ACQUIRE_CAUSES_WAKEUP is gated by the TURN_SCREEN_ON app-op since Android 13.
     */
    @SuppressWarnings("deprecation")
    public static boolean wakeScreen(Context ctx) throws BridgeException {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        if (pm == null) return false;
        if (pm.isInteractive()) return true;
        try {
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.FULL_WAKE_LOCK
                            | PowerManager.ACQUIRE_CAUSES_WAKEUP
                            | PowerManager.ON_AFTER_RELEASE,
                    "DroidPod:WakeLock");
            InputPauseGuard.beforeInput(ctx);
            wl.acquire(3000);
            long end = now() + 1500;
            while (!pm.isInteractive() && now() < end) sleep(50);
            try {
                wl.release();
            } catch (RuntimeException ignored) {
            }
        } catch (BridgeException e) {
            throw e;
        } catch (Exception ignored) {
        }
        return pm.isInteractive();
    }
}
