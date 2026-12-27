package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import me.hyunseob.droidpod.browser.BrowserException;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Phone side of the owner handoff, reachable only through the sealed local link.
 * The block survives a restart. The permission to view or drive the screen never does.
 */
final class TakeControl {
    private static final String BLOCKED = "take_blocked";
    // The same block while the owner has the managed browser. The two end separately.
    private static final String BROWSER = "take_browser_blocked";
    private static final String PRIVATE_SINCE = "take_private_since";
    private static final String PRIVATE_INTERVALS = "take_private_intervals";
    private static final int INTERVAL_LIMIT = 32;
    private static final ReentrantReadWriteLock gate = new ReentrantReadWriteLock(true);
    private static final AtomicLong interruption = new AtomicLong();
    // Only the writer touches the viewer and its geometry. Never store pixels.
    private static String viewer = "";
    private static long generation;
    private static long lastSequence;
    // A status request started before a handoff cannot close its private interval.
    private static volatile Object handoff = new Object();
    private static final int TAP_FRAME_MS = 1200;
    private static final ArrayDeque<Frame> frames = new ArrayDeque<>();
    // Changed by the writer only. Numbers are never used twice while the app
    // runs; after a restart nobody has the browser, and its block is number 0's.
    private static final java.util.concurrent.atomic.AtomicLong lastBrowserTurn = new java.util.concurrent.atomic.AtomicLong();

    static long nextBrowserTurn() { return lastBrowserTurn.incrementAndGet(); }
    private static volatile long browserTurn;

    /**
     * The phone, kept for one of the owner's turns with the managed browser.
     * {@code before} is the turn that had it, and {@code fresh} is true when
     * nobody did.
     */
    record BrowserHold(long turn, long before, boolean fresh) {
    }

    interface BrowserStep<T> {
        T run() throws BrowserException;
    }

    private static final class Frame {
        final WeakReference<PhoneAccessibilityService> service;
        final Screenshot shot;
        final long layout;
        final long at = SystemClock.elapsedRealtime();
        boolean tapOnly;
        byte[][] hashes;

        boolean canPatch(Frame previous, String base) {
            if (previous == null || previous.service.get() != service.get()) return false;
            Screenshot old = previous.shot;
            return old.id.equals(base) && shot.windowId >= 0 && old.windowId == shot.windowId
                    && shot.fgPkg != null && shot.fgPkg.equals(old.fgPkg)
                    && shot.screenWidth == old.screenWidth && shot.screenHeight == old.screenHeight
                    && shot.rotation == old.rotation && shot.width == old.width && shot.height == old.height;
        }

        Frame(PhoneAccessibilityService service, Screenshot shot) {
            this.service = new WeakReference<>(service);
            this.shot = shot;
            layout = service.ownerLayout();
        }
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
    }

    static boolean blocked(Context ctx) {
        return blocked(prefs(ctx));
    }

    private static boolean blocked(SharedPreferences sp) {
        return sp.getBoolean(BLOCKED, false) || sp.getBoolean(BROWSER, false);
    }

    static boolean browserHeld(Context ctx) {
        return prefs(ctx).getBoolean(BROWSER, false);
    }

    /** The turn that the browser's block belongs to now. Stable only for {@link BrowserRpc}'s transitions. */
    static long browserTurn() {
        return browserTurn;
    }

    /**
     * Keeps every agent out while the owner has the managed browser. Unlike a
     * handoff of the phone it leaves the display alone, asleep or locked.
     *
     * <p>Every call is a turn of its own, also when the phone was kept already.
     * From here on, only this turn can let agents back in.
     */
    static BrowserHold holdForBrowser(Context ctx, long deadline) throws BridgeException {
        return holdForBrowser(ctx, deadline, false);
    }

    static BrowserHold holdForBrowser(Context ctx, long deadline, boolean local) throws BridgeException {
        long start = interruption.get();
        lock(deadline);
        try {
            check(ctx, start);
            SharedPreferences sp = prefs(ctx);
            if (local && sp.getBoolean(BLOCKED, false)) throw denied();
            // Do not let an intervening browser turn close a private phone interval
            // before the sealed status check confirms the idle return.
            if (!blocked(sp) && sp.contains(PRIVATE_SINCE)) throw busy();
            boolean fresh = !sp.getBoolean(BROWSER, false);
            if (fresh) {
                clearAgentView();
                SharedPreferences.Editor edit = sp.edit().putBoolean(BROWSER, true);
                if (!sp.contains(PRIVATE_SINCE)) edit.putLong(PRIVATE_SINCE, System.currentTimeMillis());
                handoff = new Object();
                if (!edit.commit()) {
                    // It holds in memory all the same, for a turn that nobody has.
                    sp.edit().putBoolean(BROWSER, false).apply();
                    throw notSaved();
                }
            }
            long before = browserTurn;
            browserTurn = nextBrowserTurn();
            return new BrowserHold(browserTurn, before, fresh);
        } finally {
            gate.writeLock().unlock();
        }
    }

    /**
     * Takes back a hold whose turn never began: agents return, or the turn that
     * it interrupted has the phone again. Does nothing once a newer turn has it.
     */
    static void undoBrowserHold(Context ctx, BrowserHold hold, long deadline) throws BridgeException {
        lock(deadline);
        try {
            if (hold.turn() != browserTurn) return;
            if (hold.fresh()) liftBrowserBlock(ctx);
            else browserTurn = hold.before();
        } finally {
            gate.writeLock().unlock();
        }
    }

    /**
     * Ends a turn: the browser's own step first, then the phone's block, with no
     * agent and no other turn in between. A turn that is no longer the current
     * one fails with {@code owner_control} before either.
     */
    static <T> T endBrowserTurn(Context ctx, long turn, long deadline, BrowserStep<T> step)
            throws BridgeException, BrowserException {
        lock(deadline);
        try {
            if (turn != browserTurn) throw denied();
            T done = step.run();
            liftBrowserBlock(ctx);
            return done;
        } finally {
            gate.writeLock().unlock();
        }
    }

    private static void liftBrowserBlock(Context ctx) throws BridgeException {
        SharedPreferences sp = prefs(ctx);
        if (!sp.getBoolean(BROWSER, false)) return;
        SharedPreferences.Editor edit = sp.edit().putBoolean(BROWSER, false);
        try {
            if (!sp.getBoolean(BLOCKED, false)) recordInterval(sp, edit);
        } catch (JSONException e) {
            throw notSaved();
        }
        if (!edit.commit()) throw notSaved();
    }

    private static BridgeException notSaved() {
        return BridgeException.failed("storage_error", "Could not save handoff.");
    }

    private static void lock(long deadline) throws BridgeException {
        try {
            long wait = Math.max(0, deadline - SystemClock.uptimeMillis() - 100);
            if (!gate.writeLock().tryLock(wait, TimeUnit.MILLISECONDS)) throw busy();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw busy();
        }
    }

    /** Nothing an agent saw or started before may be used once the owner has control. */
    private static void clearAgentView() {
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax != null) {
            // A handoff ends the agent indicator, never the owner's black screen.
            ax.hideIndicator();
            ax.screenHold.cancel();
            ax.invalidateScreenReferences();
        }
        FileTransferStore.shared().clear();
    }

    static Object pendingNotificationReturn(Context ctx) {
        Object ticket = handoff;
        return !blocked(ctx) && prefs(ctx).contains(PRIVATE_SINCE) ? ticket : null;
    }

    // The sealed control status must confirm Go committed the return. A lost
    // event or a process restart is recovered by the next successful sync.
    static void confirmNotificationReturn(Context ctx, Object ticket) {
        if (ticket == null) return;
        gate.writeLock().lock();
        try {
            if (ticket != pendingNotificationReturn(ctx)) return;
            SharedPreferences sp = prefs(ctx);
            SharedPreferences.Editor edit = sp.edit();
            recordInterval(sp, edit);
            if (!edit.commit()) return;
        } catch (JSONException ignored) {
            // Keep withholding notifications if the private intervals are unreadable.
            return;
        } finally {
            gate.writeLock().unlock();
        }
        // Restore the floating preview only after Go also committed the idle return.
        BrowserRpc.phoneControlEnded();
    }

    // A listener can reconnect after the handoff and replay active notifications.
    // Remember bounded time ranges, never their senders, keys or contents. Existing
    // conversations posted outside a handoff stay readable and replyable.
    static boolean hideNotification(Context ctx, long postedAt) {
        SharedPreferences sp = prefs(ctx);
        if (blocked(sp) || sp.contains(PRIVATE_SINCE)) return true;
        String saved = sp.getString(PRIVATE_INTERVALS, "");
        if (saved.isEmpty()) return false;
        try {
            JSONArray times = new JSONArray(saved);
            for (int i = 0; i < times.length(); i += 2) {
                if (postedAt >= times.getLong(i) && postedAt <= times.getLong(i + 1)) return true;
            }
            return false;
        } catch (JSONException e) {
            return true;
        }
    }

    private static void recordInterval(SharedPreferences sp, SharedPreferences.Editor edit) throws JSONException {
        JSONArray times = new JSONArray(sp.getString(PRIVATE_INTERVALS, "[]"));
        // Merge the two oldest ranges when full, so old private messages stay private.
        if (times.length() >= 2 * INTERVAL_LIMIT) {
            times.remove(1);
            times.remove(1);
        }
        long start = sp.getLong(PRIVATE_SINCE, 0);
        long end = System.currentTimeMillis();
        times.put(Math.min(start, end)).put(Math.max(start, end));
        edit.remove(PRIVATE_SINCE).putString(PRIVATE_INTERVALS, times.toString());
    }

    // Only the thread holding the authenticated viewer's exclusive operation
    // may use owner capture/input. Neither a request flag nor BLOCKED alone
    // grants this permission. Recheck after waits and before publishing pixels.
    static void requireViewer(PhoneAccessibilityService ax) throws BridgeException {
        if (!gate.isWriteLockedByCurrentThread() || viewer.isEmpty() || !blocked(ax)
                || ax != PhoneAccessibilityService.instance) throw denied();
        check(ax, generation);
        ax.guardInput(false);
        if (LegacyScreenCapture.consentPending()) {
            throw BridgeException.guarded("protected_ui", "Screen capture consent is pending.");
        }
    }

    static void freeze() {
        interruption.incrementAndGet();
        BrowserRpc.freeze();
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax != null && blocked(ax)) {
            ax.clearOwnerUpdate();
            ax.screenHold.cancel();
        }
    }

    static boolean enterAgent(Context ctx) {
        try {
            if (!gate.readLock().tryLock(0, TimeUnit.MILLISECONDS)) return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        if (!blocked(ctx)) return true;
        exitAgent();
        return false;
    }

    static void exitAgent() {
        gate.readLock().unlock();
    }

    private static BridgeException denied() {
        return BridgeException.guarded("owner_control", "This viewer has no control.");
    }

    private static BridgeException busy() {
        return BridgeException.notSent("busy", "Another operation is running on the phone.");
    }

    private static void check(Context ctx, long start) throws BridgeException {
        if (Prefs.isPaused(ctx)) throw BridgeException.guarded("paused", "DroidPod is paused.");
        if (start != interruption.get()) throw denied();
    }

    // No journal, activity log, overlay, attached error tree or exception message
    // from a private input may make its way into later agent calls or logs.
    static JSONObject dispatch(Context ctx, String action, JSONObject p, long deadline, Lock inputLock) {
        boolean input = "take_input".equals(action);
        boolean begin = "take_begin".equals(action);
        boolean idleEnd = "take_idle_end".equals(action);
        boolean end = "take_end".equals(action);
        long start = interruption.get();
        try {
            if (!p.optString(RpcDispatcher.PARAM_CALLER_ID, "").isEmpty()) throw denied();
            String session = p.optString("session", "");
            if (!end && session.isEmpty()) throw denied();
            // No viewer is named only when the owner ends it all on the phone. The
            // browser's turn ends first, and takes the gate itself.
            if (end && session.isEmpty()) BrowserRpc.endHold(ctx, deadline);
            // A page that is still loading would hold up the owner for as long as it likes.
            if (begin) BrowserRpc.interruptAgent();
            // Only transitions wait for outstanding calls. Never queue an input.
            long wait = begin || end || idleEnd ? Math.max(0, deadline - SystemClock.uptimeMillis() - 100) : 0;
            if (!gate.writeLock().tryLock(wait, TimeUnit.MILLISECONDS)) throw busy();
            try {
                if (end) {
                    boolean held = prefs(ctx).getBoolean(BLOCKED, false);
                    if (!session.isEmpty() && held && !session.equals(viewer)) throw denied();
                    return transition(ctx, "", start, false);
                }
                check(ctx, start);
                if (SystemClock.uptimeMillis() >= deadline) throw busy();
                if (begin && browserHeld(ctx)) throw denied();
                if (begin) return transition(ctx, session, start, false);
                if (!blocked(ctx) || !viewer.equals(session) || generation != start) throw denied();
                PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
                if (ax == null) {
                    throw BridgeException.guarded("accessibility_disabled", "Accessibility is disabled.");
                }
                if (idleEnd) {
                    if (browserHeld(ctx)) throw denied();
                    if (!inputLock.tryLock()) throw busy();
                    try {
                        if (Updater.installing()) throw busy();
                        return returnFromHome(ax, start, deadline, p.optLong("valid_until_ms", 0));
                    } finally {
                        inputLock.unlock();
                    }
                }
                long seq = input ? p.optLong("seq", 0) : 0;
                if (input && p.has("seq")) {
                    if (seq <= lastSequence) throw BridgeException.notSent("stale_input", "Already consumed.");
                    lastSequence = seq;
                }
                if (input) ax.clearOwnerUpdate();
                if ("take_frame".equals(action) && p.has("base_id") && ax.ownerCaptureDelay() == 0) {
                    ax.awaitOwnerUpdate(deadline);
                    // Recheck all permissions and the display after any wait.
                    check(ctx, start);
                    if (ax != PhoneAccessibilityService.instance) throw denied();
                    if (SystemClock.uptimeMillis() >= deadline) throw busy();
                }
                requireViewer(ax);
                if ("take_frame".equals(action)) {
                    long delay = ax.ownerCaptureDelay();
                    if (delay > 0) {
                        // Leave the phone free to accept input while Go waits.
                        return new JSONObject().put("ok", true).put("retry_ms", delay);
                    }
                    Screenshot.ScreenContext screen = ax.screenContext();
                    int width = screen.width > screen.height ? 864 : 540;
                    Screenshot shot = Screenshot.create(screen, new JSONObject().put("max_width", width), null);
                    Frame frame = new Frame(ax, shot);
                    Frame previous = frames.peekLast();
                    OwnerFrameEncoder stream = null;
                    if (p.has("base_id") && !LegacyScreenCapture.isLegacy()) {
                        stream = new OwnerFrameEncoder(frame.canPatch(previous, p.optString("base_id"))
                                ? previous.hashes : null, Boolean.TRUE.equals(p.opt("crop")));
                    }
                    JSONObject out = ax.captureOwnerFrame(shot, stream);
                    check(ctx, start);
                    if (ax != PhoneAccessibilityService.instance) throw denied();
                    if (out.has("retry_ms")) return out;
                    if (previous != null) previous.hashes = null;
                    if (stream != null) frame.hashes = stream.hashes;
                    if (frames.size() >= 12) frames.removeFirst();
                    frames.addLast(frame);
                    return out;
                }
                if (!input) throw denied();
                if (!inputLock.tryLock()) throw busy();
                try {
                    if (Updater.installing()) throw busy();
                    Frame selected = null;
                    for (Frame f : frames) {
                        if (f.shot.id.equals(p.optString("screenshot_id", ""))) selected = f;
                    }
                    // Only a new, sequenced short tap may use a pre-tap frame.
                    // Scrolling, navigation, typing and uncertain results all
                    // require a new observation. Never roll geometry backwards.
                    boolean tap = seq > 0 && "tap".equals(p.optString("action"));
                    if (selected == null || selected.service.get() != ax
                            || (selected.tapOnly && !tap)
                            || SystemClock.elapsedRealtime() - selected.at > (selected.tapOnly ? TAP_FRAME_MS : 5000)) {
                        throw BridgeException.notSent("stale_screenshot", "A fresh frame is required.");
                    }
                    Screenshot.ScreenContext current = ax.screenContext();
                    selected.shot.checkContext(current);
                    if (selected.tapOnly && (current.windowId < 0 || current.windowId != selected.shot.windowId
                            || current.fgPkg == null || !current.fgPkg.equals(selected.shot.fgPkg))) {
                        throw BridgeException.notSent("stale_screenshot", "The window cannot be verified.");
                    }
                    if (tap) {
                        while (frames.getFirst() != selected) frames.removeFirst();
                        for (Frame frame : frames) frame.tapOnly = true;
                    } else {
                        frames.clear();
                    }
                    long ticket = ax.screenHold.generation();
                    check(ctx, start);
                    PhoneAccessibilityService.OwnerUpdate update = tap && !LegacyScreenCapture.isLegacy()
                            ? ax.watchOwnerTap(selected.shot.windowId) : null;
                    send(ax, selected, p, deadline);
                    if (update != null) update.until = SystemClock.uptimeMillis() + 40;
                    // A frame never keeps the device awake. An input may
                    // itself have paused or revoked access, or locked the phone.
                    try {
                        ax.screenHold.ownerSent(ticket, 15_000);
                    } catch (BridgeException | RuntimeException ignored) {
                        // The input was sent even if the next screen is unavailable.
                        ax.clearOwnerUpdate();
                        frames.clear();
                        ax.screenHold.cancel();
                    }
                    return new JSONObject().put("outcome", BridgeException.SENT);
                } finally {
                    inputLock.unlock();
                }
            } catch (Exception e) {
                // A transient lock screen or an uncertain input must
                // invalidate even geometry that would otherwise match again.
                PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
                if (ax != null) ax.clearOwnerUpdate();
                frames.clear();
                throw e;
            } finally {
                gate.writeLock().unlock();
            }
        } catch (BridgeException e) {
            return (BridgeException.UNKNOWN.equals(e.outcome)
                    ? BridgeException.unknown(e.code, "Check the latest frame before continuing.")
                    : BridgeException.guarded(e.code, "The phone refused the request.")).toJson(input);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return (input ? BridgeException.unknown("internal_error", "Input outcome unknown.")
                    : BridgeException.failed("internal_error", "Owner request failed.")).toJson(input);
        }
    }

    // The timer may outlive the browser. Never unlock the device or grant
    // access on the strength of a successful Home key dispatch alone.
    private static JSONObject returnFromHome(PhoneAccessibilityService ax, long start, long deadline, long validUntil)
            throws Exception {
        String home = GuardAppList.homePackage(ax);
        if (home == null || "android".equals(home)) throw denied();
        // A suspended phone may deliver the timer late. Never wake it for an old request.
        if (System.currentTimeMillis() >= validUntil || SystemClock.uptimeMillis() >= deadline) throw denied();
        if (!ax.isScreenOn()) {
            if (ax.isLocked() || LockScreen.needsCredential(ax)) throw LockScreen.refusal(ax);
            if (ax != PhoneAccessibilityService.instance || LegacyScreenCapture.consentPending()) throw denied();
            check(ax, start);
            PhoneAccessibilityService.wakeScreen(ax);
        }
        InputPauseGuard.beforeInput(ax);
        checkIdleViewer(ax, deadline, validUntil);
        if (!ax.sendIdleHome()) throw denied();

        // Send Home once. Let the previous window or a transient banner disappear.
        long end = Math.min(deadline, SystemClock.uptimeMillis() + 10_000);
        long remaining;
        while ((remaining = end - SystemClock.uptimeMillis()) > 0) {
            SystemClock.sleep(Math.min(250, remaining));
            checkIdleViewer(ax, end, validUntil);
            if (!ax.onlyHomeVisible(home, end)) continue;
            ax.guardScreen(true, end);
            ax.guardPixels();
            if (!ax.onlyHomeVisible(home, end)) continue;
            checkIdleViewer(ax, end, validUntil);
            return transition(ax, "", start, true);
        }
        throw denied();
    }

    private static void checkIdleViewer(PhoneAccessibilityService ax, long deadline, long validUntil)
            throws BridgeException {
        requireViewer(ax);
        if (LockScreen.needsCredential(ax)) throw LockScreen.refusal(ax);
        if (SystemClock.uptimeMillis() >= deadline || System.currentTimeMillis() >= validUntil) throw denied();
    }

    private static JSONObject transition(Context ctx, String session, long start, boolean idle) throws Exception {
        boolean active = !session.isEmpty();
        viewer = "";
        lastSequence = 0;
        frames.clear();
        clearAgentView();
        SharedPreferences sp = prefs(ctx);
        SharedPreferences.Editor edit = sp.edit().putBoolean(BLOCKED, active);
        if (active && !sp.contains(PRIVATE_SINCE)) edit.putLong(PRIVATE_SINCE, System.currentTimeMillis());
        if (!active && !idle && !sp.getBoolean(BROWSER, false) && sp.contains(PRIVATE_SINCE)) {
            recordInterval(sp, edit);
        }
        boolean saved = edit.commit();
        handoff = new Object();
        if (!saved) throw notSaved();
        if (active) {
            check(ctx, start);
            generation = start;
            viewer = session;
            // Never dismiss the lock screen here. Only wake an unlocked, eligible display.
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax != null && !ax.isScreenOn() && !ax.isLocked() && !LockScreen.needsCredential(ctx)) {
                try {
                    if (LegacyScreenCapture.consentPending()) throw denied();
                    check(ctx, start);
                    PhoneAccessibilityService.wakeScreen(ctx);
                } catch (BridgeException ignored) {
                    // The first frame reports the blocking condition. Return remains possible.
                }
            }
        }
        return new JSONObject().put("ok", true);
    }

    private static int coordinate(JSONObject p, String key) throws BridgeException {
        Integer n = PhoneAccessibilityService.strictInt(p, key, true);
        if (n == null) throw BridgeException.notSent("invalid_args", "Missing coordinate.");
        return n;
    }

    private static void send(PhoneAccessibilityService ax, Frame frame, JSONObject p, long deadline)
            throws Exception {
        Screenshot shot = frame.shot;
        String action = p.optString("action", "");
        switch (action) {
            case "tap":
            case "long_press": {
                int[] pt = shot.map(coordinate(p, "x"), coordinate(p, "y"));
                ax.ownerPress(pt[0], pt[1], frame.layout, "long_press".equals(action));
                return;
            }
            case "swipe": {
                int[] from = shot.map(coordinate(p, "x"), coordinate(p, "y"));
                int[] to = shot.map(coordinate(p, "x2"), coordinate(p, "y2"));
                ax.ownerSwipe(from[0], from[1], to[0], to[1], frame.layout, p.optInt("duration_ms", 300));
                return;
            }
            case "text":
                if (!(p.opt("text") instanceof String) || p.getString("text").length() > 4096) break;
                ax.ownerText(p.getString("text"), frame.layout, deadline);
                return;
            case "home":
            case "back":
            case "recents":
                requireViewer(ax);
                ax.performGlobal(new JSONObject().put("return_tree", false).put("settle", "none")
                        .put("action", action));
                return;
        }
        throw BridgeException.notSent("invalid_args", "Unsupported input.");
    }

    private TakeControl() { }
}
