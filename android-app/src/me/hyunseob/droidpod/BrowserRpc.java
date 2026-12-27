package me.hyunseob.droidpod;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Call;
import me.hyunseob.droidpod.browser.BrowserSessionManager.LocalView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerFrame;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerStatus;
import me.hyunseob.droidpod.browser.BrowserSessionManager.PageView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Prepared;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Receipt;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Saved;
import me.hyunseob.droidpod.browser.BrowserSessionManager.SeenNode;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Status;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Summary;
import me.hyunseob.droidpod.browser.BrowserSessionManager.TabInfo;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Target;
import me.hyunseob.droidpod.browser.CefriumBrowserEngine;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;
import me.hyunseob.droidpod.browser.UnavailableBrowserEngine;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The {@code browser_*} actions of the sealed local link: arguments and answers
 * around {@link BrowserSessionManager}. android-app/BROWSER_RPC.md lists them.
 *
 * <p>tsfunnel names the client of every call an agent makes. An action of the
 * owner's comes without one, and is refused with one. The browser takes no part
 * in the screen lease. A separate, optional viewer never wakes or unlocks the phone.
 *
 * <p>Only an action's name and an exception's class are ever logged.
 */
final class BrowserRpc {
    private static final String LOCAL = BrowserSessionManager.LOCAL;
    private static final String TAG = "DroidPod";
    private static final int MAX_VALUE = 20_000;
    private static final int WAIT_MS = 10_000;
    private static final int WAIT_MAX_MS = 30_000;
    private static final int FRAME_WAIT_MS = 10_000;
    private static final int UNDO_MS = 1_000;
    /** The engine lives as long as the process, and what it has open with it. */
    private static BrowserRpc shared;
    /**
     * Held while the browser changes hands. Who has it is known in two places,
     * the manager and the phone's block, and only one change at a time may touch
     * them. Taken before {@link TakeControl}'s gate, never the other way round,
     * and never by what must not wait: a pause and a revocation.
     */
    private static final ReentrantLock transitions = new ReentrantLock(true);

    private final Context ctx;
    private final BrowserSessionManager manager;
    final OsrInputQueue inputs = new OsrInputQueue(this);

    BrowserRpc(Context ctx, ManagedBrowserEngine engine) {
        Context app = ctx.getApplicationContext();
        this.ctx = app;
        manager = new BrowserSessionManager(engine, new BrowserSessionManager.Host() {
            @Override
            public long now() {
                return SystemClock.uptimeMillis();
            }

            @Override
            public void schedule(Runnable work, long delayMs) {
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(work, delayMs);
            }

            @Override public void taskChanged(String id) {
                BrowserDisplay.taskChanged(id);
            }

            @Override public void watchChanged() {
                BrowserDisplay.changed();
            }

            @Override
            public void pointer(String page, long document, int x, int y, int scroll) {
                BrowserDisplay.pointer(page, document, x, y, scroll);
            }

            @Override
            public boolean paused() {
                return Prefs.isPaused(app);
            }

            @Override
            public boolean disabled() {
                return !Prefs.browserEnabled(app);
            }

            @Override
            public boolean isOwnHost(String url) {
                return SafeUrls.isOwnHost(url, BridgeState.get().mcpUrl);
            }

            @Override
            public boolean sensitiveGuardEnabled() {
                return Prefs.sensitiveGuardEnabled(app);
            }

            @Override
            public String pasteText(long deadline) throws BrowserException {
                try {
                    return RpcDispatcher.pagePasteText(app, deadline);
                } catch (BridgeException e) {
                    throw BrowserException.notSent(e.code, e.getMessage());
                } catch (Exception e) {
                    throw BrowserException.notSent("clipboard_unavailable", "Could not read the clipboard.");
                }
            }

            @Override
            public Saved load() {
                return Prefs.browser(app);
            }

            @Override
            public boolean save(Saved saved) {
                return Prefs.saveBrowser(app, saved);
            }
        });
    }

    static synchronized BrowserRpc get(Context ctx) {
        if (shared == null) {
            // The engine's classes are not even loaded where they cannot run.
            shared = new BrowserRpc(ctx, Build.VERSION.SDK_INT < ManagedBrowserEngine.MIN_ANDROID_API
                    ? new UnavailableBrowserEngine("android_version") : new CefriumBrowserEngine(ctx));
        }
        return shared;
    }

    /** For tests; null forgets everything but what is saved, as a new process does. */
    static synchronized void replace(BrowserRpc next) {
        shared = next;
    }

    static void trimMemory() {
        BrowserRpc rpc = existing();
        if (rpc != null) new Thread(rpc.manager::trimMemory, "DroidPod-browser-trim").start();
    }

    static void resumeTrim() {
        BrowserRpc rpc = existing();
        if (rpc != null) {
            rpc.manager.resumeTrim();
            BrowserDisplay.taskChanged(rpc.manager.ownerStatus().task());
        }
    }

    private static synchronized BrowserRpc existing() {
        return shared;
    }

    /** Whether an action may take longer than the others: pages load as slowly as they like. */
    static boolean mayTakeLong(String action) {
        switch (action) {
            case "browser_open":
            case "browser_goto":
            case "browser_back":
            case "browser_reload":
            case "browser_wait":
                return true;
            default:
                return false;
        }
    }

    // ---- What ends a turn ----------------------------------------------------------------------

    /** Pause, revocation and the end of the service. Does not block; {@link TakeControl#freeze} calls it. */
    static void freeze() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.manager.freeze();
        BrowserDisplay.close();
    }

    static void interruptAgent() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.manager.interruptAgent();
    }

    static void phoneControlEnded() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.manager.syncPreviewTask();
    }

    static void serviceStopped() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.manager.stopped();
    }

    static long nextGeneration(Context ctx) {
        BrowserRpc rpc = get(ctx);
        LocalView view = rpc.localView();
        if (view.localOwner() && view.status().locked()) {
            OwnerStatus s = view.status();
            rpc.pending.compareAndSet(null, new LocalChange("claim", s.task(), s.prepare(), ""));
        }
        return rpc.manager.nextGeneration();
    }

    static String taskId(Context ctx) {
        return get(ctx).manager.ownerStatus().task();
    }

    static void revokedAll(Context ctx, long generation) {
        get(ctx).manager.revoked(null, generation);
        BrowserDisplay.close();
    }

    static void revoked(Context ctx, String client) {
        get(ctx).manager.revoked(client);
    }

    // ---- On the phone itself ---------------------------------------------------------------------
    // The owner's switch and buttons, called by the app's own screens and never
    // over the local link. All but glance() block, off the main thread.

    /**
     * What the phone's own screen shows of the browser: never an address, a page
     * or a client. {@code reason} is empty where the browser can be used.
     */
    record Glance(String reason, State state, boolean locked, boolean used) {
    }

    static Glance glance(Context ctx) {
        OwnerStatus now = get(ctx).manager.ownerStatus();
        return new Glance(now.reason(), get(ctx).shown(now.state()), now.locked(), now.used());
    }

    /**
     * The owner's way out on the phone itself, with no viewer left to do it:
     * closes all tabs and ends the current browser task.
     */
    static void endHold(Context ctx, long deadline) throws BridgeException {
        if (TakeControl.browserHeld(ctx)) endAll(ctx, deadline);
    }

    /** Ends whatever the browser is doing, for an agent or the owner. */
    static void endAll(Context ctx, long deadline) throws BridgeException {
        BrowserRpc rpc = get(ctx);
        rpc.manager.interruptAgent();
        try {
            transition(deadline, () -> rpc.endHere(deadline));
        } catch (BrowserException e) {
            throw failed(e);
        }
    }

    /** Ends what the browser is doing, then deletes its cookies and site data. */
    static void clearProfile(Context ctx, long deadline) throws BridgeException {
        BrowserRpc rpc = get(ctx);
        rpc.manager.interruptAgent();
        try {
            transition(deadline, () -> {
                rpc.endHere(deadline);
                OwnerStatus cleared = rpc.manager.clearProfile();
                Log.i(TAG, "The managed browser's data was cleared on the phone.");
                return cleared;
            });
        } catch (BrowserException e) {
            throw failed(e);
        }
    }

    /** The owner's switch. Off means at once: what is open is closed. */
    static void setEnabled(Context ctx, boolean on, long deadline) throws BridgeException {
        boolean written = Prefs.setBrowserEnabled(ctx, on);
        if (!on) BrowserDisplay.close();
        // It counts from here on, written or not.
        try {
            if (!on && (get(ctx).manager.ownerStatus().state() != State.IDLE || TakeControl.browserHeld(ctx))) {
                endAll(ctx, deadline);
            }
        } finally {
            BridgeService.refreshOngoingNotification();
        }
        if (!written) throw BridgeException.failed("storage_error", "The setting could not be saved.");
    }

    /** Local owner recovery, during a transition. */
    private OwnerStatus endHere(long deadline) throws BridgeException, BrowserException {
        Log.i(TAG, "The managed browser is ended without a viewer (" + manager.ownerStatus().tabs().size() + " tabs).");
        if (!TakeControl.browserHeld(ctx)) return manager.ownerEnd("", 0);
        return TakeControl.endBrowserTurn(ctx, TakeControl.browserTurn(), deadline, () -> manager.ownerEnd("", 0));
    }

    LocalView localView() {
        return manager.localView();
    }

    boolean localOwner() {
        return manager.localOwner();
    }

    LocalView attach(ManagedBrowserEngine.LocalFrameListener listener) {
        return manager.watch(listener);
    }

    BrowserSessionManager.Preview preview(String task, ManagedBrowserEngine.LocalFrameListener listener) {
        return manager.preview(task, listener);
    }

    void detach(ManagedBrowserEngine.LocalFrameListener listener) {
        manager.detach(listener);
    }

    private final AtomicReference<LocalChange> pending = new AtomicReference<>();

    // No page data or credentials travel with a change. Go verifies it with a fresh sealed status read.
    private record LocalChange(String op, String task, String token, String page) { }

    static void retryLocalChange() {
        BrowserRpc rpc = existing();
        if (rpc != null) rpc.syncChange();
    }

    private LocalChange retryQueued;

    private void syncChange() {
        syncChange(pending.get(), 1000);
    }

    private synchronized void syncChange(LocalChange change, int delayMs) {
        if (change == null || pending.get() != change) return;
        OwnerStatus state = manager.ownerStatus();
        boolean claim = change.op.equals("claim");
        // A returned task can expire before Go acknowledges it. Only an unlocked, idle browser
        // can confirm the old task ended. Go checks the task ID and live state again.
        boolean ended = !claim && state.state() == State.IDLE && !state.locked();
        if (!ended && (!state.prepare().equals(change.token) || claim && !manager.localOwner())) {
            pending.compareAndSet(change, null);
            return;
        }
        try {
            String path = ended ? "/control/browser-ended" : "/control/browser-local";
            JSONObject body = new JSONObject().put("task_id", change.task);
            if (!ended) {
                body.put("op", change.op).put("prepare_token", change.token).put("page", change.page);
            }
            JSONObject result = ControlClient.controlCall("POST", path, body, 5000);
            if (result.optInt("http_status") == 200 && result.optBoolean("ok")) {
                if (pending.compareAndSet(change, null)) BridgeState.update(bs -> bs.takeBlocked = claim);
                return;
            }
        } catch (Exception ignored) {
            // Offline use is allowed. The Android hold survives and control polls retry claims.
        }
        if (claim || pending.get() != change || retryQueued == change) return;
        retryQueued = change;
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() ->
                ControlClient.controlPool.execute(() -> retry(change, Math.min(30_000, delayMs * 2))), delayMs);
    }

    private synchronized void retry(LocalChange change, int delayMs) {
        if (retryQueued != change) return;
        retryQueued = null;
        syncChange(change, delayMs);
    }

    /** Only the phone UI calls these methods. Never accept a local identity over RPC. */
    void localTake(LocalView seen, long deadline) throws BridgeException, BrowserException {
        transition(deadline, () -> {
            if (TakeControl.blocked(ctx) && !TakeControl.browserHeld(ctx)) throw denied();
            OwnerStatus s = seen.status();
            OwnerStatus now = manager.ownerStatus();
            if (now.state() != s.state() || !now.prepare().equals(s.prepare()) || s.state() == State.OWNER
                    || (s.state() == State.IDLE && s.locked())) throw denied();
            OwnerStatus result;
            try {
                result = begin(LOCAL, seen.page(), s.task(), s.prepare(), deadline);
            } catch (BridgeException | BrowserException | RuntimeException e) {
                manager.cancelLocalPrepare(s);
                throw e;
            }
            if (result.locked()) pending.set(new LocalChange("claim", result.task(), result.prepare(), ""));
            return result;
        });
        syncChange();
    }

    void localFinish(LocalView seen, boolean giveBack, long deadline) throws BridgeException, BrowserException {
        if (giveBack && pending.get() != null) syncChange();
        transition(deadline, () -> {
            long turn = localTurn(seen);
            String session = BrowserSessionManager.localSession(turn);
            if (!seen.status().locked()) {
                if (giveBack) throw BrowserException.notSent("no_agent", "There is no agent to return to.");
                return manager.ownerEnd(session, turn);
            }
            if (giveBack) manager.prepareReturn(turn, seen.page(), deadline);
            OwnerStatus result;
            try {
                result = TakeControl.endBrowserTurn(ctx, turn, deadline, () -> giveBack
                        ? manager.ownerReturn(session, seen.page(), turn, deadline) : manager.ownerEnd(session, turn));
            } finally {
                // The phone gate can fail before ownerReturn even runs.
                if (giveBack) manager.cancelReturn(turn);
            }
            pending.set(new LocalChange(giveBack ? "return" : "end", seen.status().task(), result.prepare(), seen.page()));
            return result;
        });
        syncChange();
    }

    private long localTurn(LocalView seen) throws BridgeException, BrowserException {
        if (!seen.controlling() || seen.status().takeover() == 0 || Updater.installing()) throw denied();
        return turn(BrowserSessionManager.localSession(seen.status().takeover()), seen.status().takeover());
    }

    void mount(LocalView seen, ManagedBrowserEngine.SurfaceHost host, long deadline)
            throws BrowserException, BridgeException {
        manager.mount(localTurn(seen), seen.page(), host, deadline);
    }

    void ensureLocal(LocalView seen, ManagedBrowserEngine.SurfaceHost host, long deadline)
            throws BrowserException, BridgeException {
        manager.ensureLocal(localTurn(seen), seen.page(), host, deadline);
    }

    void localInput(LocalView seen, long seq, OwnerInput input, java.util.function.BooleanSupplier active)
            throws BrowserException, BridgeException {
        long turn = localTurn(seen);
        manager.ownerInput(BrowserSessionManager.localSession(turn), seen.page(), seen.document(), seq,
                input, SystemClock.uptimeMillis() + 5000, active);
    }

    void newTab(LocalView seen, ManagedBrowserEngine.SurfaceHost host, long deadline)
            throws BrowserException, BridgeException {
        manager.localBlank(localTurn(seen), host, deadline);
    }

    android.view.View surface(ManagedBrowserEngine.SurfaceHost host, LocalView seen) {
        return (android.view.View) manager.present(host, seen);
    }

    ManagedBrowserEngine.Presentation presentation(ManagedBrowserEngine.SurfaceHost host, LocalView seen) {
        return manager.presentation(host, seen);
    }

    boolean accepts(ManagedBrowserEngine.Presentation token, boolean file) {
        return manager.accepts(token, file);
    }

    void resetInput(ManagedBrowserEngine.Presentation token) {
        manager.resetInput(token);
    }

    void pauseSurface(ManagedBrowserEngine.SurfaceHost host, ManagedBrowserEngine.Presentation picker) {
        manager.hide(host, false, picker);
    }

    void hideSurface(ManagedBrowserEngine.SurfaceHost host, boolean destroy) {
        manager.hide(host, destroy);
    }

    void recover(LocalView seen, long deadline) throws BridgeException, BrowserException {
        transition(deadline, () -> {
            OwnerStatus now = manager.ownerStatus();
            if (!now.equals(seen.status()) || now.state() != State.IDLE || !now.tabs().isEmpty()
                    || !now.locked() && !TakeControl.browserHeld(ctx)) throw denied();
            OwnerStatus result = endHere(deadline);
            pending.set(new LocalChange("end", "", result.prepare(), ""));
            return result;
        });
        syncChange();
    }

    void checkAddress(String url) throws BrowserException { manager.checkAddress(url); }
    void configureSurfaces() { manager.configureSurfaces(); }
    void stop(LocalView seen) { manager.surfaceAction(seen, false); }
    void exitFullscreen(LocalView seen) { manager.surfaceAction(seen, true); }

    String tabOrigin(String page) { return manager.tabOrigin(page); }

    void endWatching(LocalView seen, long deadline) throws BridgeException, BrowserException {
        transition(deadline, () -> {
            OwnerStatus ended = manager.endWatching(seen.status());
            pending.set(new LocalChange("end", seen.status().task(), ended.prepare(), ""));
            return ended;
        });
        syncChange();
    }

    enum Navigation { SELECT, CLOSE, BACK, FORWARD, RELOAD, GO, MODE }

    void localNavigate(LocalView seen, Navigation action, String value, long deadline)
            throws BrowserException, BridgeException {
        long number = localTurn(seen);
        String session = BrowserSessionManager.localSession(number);
        String page = seen.page();
        switch (action) {
            case SELECT -> manager.ownerSelect(session, value, deadline);
            case CLOSE -> manager.ownerClose(session, value, deadline);
            case BACK -> manager.ownerBack(session, page, deadline);
            case FORWARD -> manager.localForward(number, page, deadline);
            case RELOAD -> manager.ownerReload(session, page, deadline);
            case GO -> manager.ownerGoTo(session, page, value, deadline);
            case MODE -> manager.ownerResize(session, page,
                    seen.mode() == Mode.MOBILE ? Mode.DESKTOP : Mode.MOBILE, deadline);
        }
    }

    private static BridgeException failed(BrowserException e) {
        return BridgeException.failed(e.code, e.getMessage());
    }

    private interface Transition<T> {
        T run() throws BridgeException, BrowserException;
    }

    private static <T> T transition(long deadline, Transition<T> change) throws BridgeException, BrowserException {
        try {
            long wait = Math.max(0, deadline - SystemClock.uptimeMillis() - 100);
            if (!transitions.tryLock(wait, TimeUnit.MILLISECONDS)) throw changing();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw changing();
        }
        try {
            return change.run();
        } finally {
            transitions.unlock();
            BrowserDisplay.changed();
        }
    }

    private static BridgeException changing() {
        return BridgeException.notSent("busy", "The browser is just changing hands.");
    }

    /** The actions that tell whether an input was delivered. */
    private static boolean isInput(String action) {
        switch (action) {
            case "browser_click":
            case "browser_type":
            case "browser_paste":
            case "browser_press":
            case "browser_scroll":
            case "browser_evaluate":
            case "browser_cdp":
            case "browser_owner_input":
                return true;
            default:
                return false;
        }
    }

    // ---- Dispatch ----------------------------------------------------------------------------------

    JSONObject dispatch(String action, JSONObject p, long deadline) {
        boolean input = isInput(action);
        PowerManager.WakeLock awake = null;
        try {
            // The processor only: pages load and draw with the display off.
            PowerManager power = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (power != null) {
                awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidPod:Browser");
                awake.acquire(Math.max(1, deadline - SystemClock.uptimeMillis()) + 5_000);
            }
            String client = p.optString(RpcDispatcher.PARAM_CALLER_ID, "");
            JSONObject answer = client.isEmpty() ? owner(action, new Args(p), deadline)
                    : agent(action, new Args(p), client, deadline);
            if (input) answer.put("outcome", BridgeException.SENT);
            return answer;
        } catch (BrowserException e) {
            switch (e.outcome) {
                case NOT_SENT:
                    return BridgeException.guarded(e.code, e.getMessage()).toJson(true);
                case UNKNOWN:
                    return BridgeException.unknown(e.code, e.getMessage()).toJson(true);
                default:
                    // An input that failed for another reason was never delivered.
                    return BridgeException.failed(e.code, e.getMessage()).toJson(input);
            }
        } catch (BridgeException e) {
            return e.toJson(input);
        } catch (Exception e) {
            Log.e(TAG, "RPC " + Diagnostics.safeAction(action) + " failed: " + e.getClass().getSimpleName());
            return (input ? BridgeException.unknown("internal_error", "The browser call failed.")
                    : BridgeException.failed("internal_error", "The browser call failed.")).toJson(input);
        } finally {
            if (awake != null && awake.isHeld()) awake.release();
        }
    }

    // ---- Agents ---------------------------------------------------------------------------------------

    private JSONObject agent(String action, Args a, String client, long deadline) throws Exception {
        InputPauseGuard request = InputPauseGuard.request(ctx);
        if (request.stale(ctx)) throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
        if (action.equals("browser_status")) {
            a.only();
            return status(manager.status(client));
        }
        // No browser call may straddle a change of owner, of the phone or of the browser.
        if (!TakeControl.enterAgent(ctx)) {
            throw BridgeException.guarded("owner_control", "The owner has control.");
        }
        try {
            if (Updater.installing()) {
                throw BridgeException.notSent(UpdateRules.RUNNING,
                        "DroidPod is installing an update and is about to restart.");
            }
            Call call = new Call(client, a.string("task_id", ""), deadline, () -> request.stale(ctx), a.number("_auth_gen", 1));
            if (action.equals("browser_touch")) {
                a.only("task_id");
                manager.touch(call);
                return ok();
            }
            JSONObject answer;
            BrowserActivity watching = BrowserDisplay.actionStarted(client, call.task());
            try {
                answer = act(action, a, call);
            } finally {
                BrowserDisplay.actionEnded(watching);
            }
            // After a script that failed, the next answer tells of the task.
            if (answer.has("task") || answer.has("error_code")) return answer;
            if (action.equals("browser_release") || action.equals("browser_invite")) return answer;
            try {
                return answer.put("task", summary(manager.summary(call)));
            } catch (BrowserException e) {
                // Interrupted right after an input went out: it was still sent.
                if (isInput(action)) return answer;
                throw e;
            }
        } finally {
            TakeControl.exitAgent();
        }
    }

    private JSONObject act(String action, Args a, Call call) throws Exception {
        switch (action) {
            case "browser_open": {
                a.only("task_id", "url", "mode");
                BrowserSessionManager.Opened opened = manager.open(call, a.string("url"), a.mode(Mode.MOBILE));
                Call next = new Call(call.client(), opened.task(), call.deadline(), call.stopped());
                return ok().put("page", opened.page()).put("task", summary(manager.summary(next)));
            }
            case "browser_tabs":
                a.only("task_id");
                return ok().put("tabs", tabs(manager.tabs(call)));
            case "browser_goto":
                a.only("task_id", "page", "url");
                BrowserSessionManager.Location location = manager.goTo(call, a.page(), a.string("url"));
                return ok().put("url", location.url()).put("title", location.title());
            case "browser_back":
                a.only("task_id", "page");
                manager.back(call, a.page());
                return ok();
            case "browser_reload":
                a.only("task_id", "page");
                manager.reload(call, a.page());
                return ok();
            case "browser_resize":
                a.only("task_id", "page", "mode");
                manager.resize(call, a.page(), a.mode(null));
                return ok();
            case "browser_close":
                a.only("task_id", "page");
                manager.close(call, a.page());
                return ok();
            case "browser_snapshot":
                a.only("task_id", "page");
                return nodes(manager.snapshot(call, a.page()));
            case "browser_find":
                a.only("task_id", "page", "target");
                return nodes(manager.find(call, a.page(), a.target(true)));
            case "browser_read_field": {
                a.only("task_id", "page", "target");
                String value = manager.readField(call, a.page(), a.target(true));
                boolean cut = value.length() > MAX_VALUE;
                return ok().put("value", cut ? value.substring(0, MAX_VALUE) : value).put("truncated", cut);
            }
            case "browser_click":
                a.only("task_id", "page", "target");
                return receipt(manager.click(call, a.page(), a.target(true)));
            case "browser_type":
                a.only("task_id", "page", "target", "text", "submit");
                return receipt(manager.type(call, a.page(), a.target(true), a.text(), a.flag("submit")));
            case "browser_paste":
                a.only("task_id", "page", "target");
                return receipt(manager.paste(call, a.page(), a.target(false)));
            case "browser_press":
                a.only("task_id", "page", "key");
                return receipt(manager.press(call, a.page(), a.webKey()));
            case "browser_scroll": {
                a.only("task_id", "page", "target", "direction");
                String direction = a.string("direction");
                if (!direction.equals("up") && !direction.equals("down")) throw invalid("direction is up or down.");
                Receipt moved = manager.scroll(call, a.page(), direction.equals("down"), a.target(false));
                return receipt(moved).put("moved", moved.moved());
            }
            case "browser_wait": {
                a.only("task_id", "page", "target", "state", "timeout_ms");
                String state = a.string("state", "visible");
                if (!state.equals("visible") && !state.equals("hidden")) throw invalid("state is visible or hidden.");
                int timeout = a.integer("timeout_ms", WAIT_MS);
                if (timeout < 0 || timeout > WAIT_MAX_MS) throw invalid("timeout_ms is 0 to " + WAIT_MAX_MS + ".");
                manager.waitFor(call, a.page(), a.target(true), state.equals("visible"), timeout);
                return ok();
            }
            case "browser_screenshot": {
                a.only("task_id", "page", "format");
                String format = a.string("format", "jpeg");
                if (!format.equals("jpeg") && !format.equals("png")) throw invalid("format is jpeg or png.");
                return image(ok(), manager.screenshot(call, a.page(), format.equals("png")));
            }
            case "browser_evaluate":
                a.only("task_id", "page", "script", "arg");
                return reply(manager.evaluate(call, a.page(), a.string("script"), a.json("arg")));
            case "browser_cdp": {
                a.only("task_id", "page", "method", "params");
                JSONObject params = a.object("params");
                String url = params.opt("url") instanceof String text ? text : null;
                return reply(manager.cdp(call, a.page(), a.string("method"), url, params.toString()));
            }
            case "browser_release":
                a.only("task_id");
                return ok().put("owner_tabs", manager.release(call));
            case "browser_invite":
                a.only("task_id", "page");
                manager.invite(call, a.page());
                return ok().put("state", State.WAITING.id);
            default:
                throw denied();
        }
    }

    // ---- The owner -----------------------------------------------------------------------------------------

    private JSONObject owner(String action, Args a, long deadline) throws Exception {
        String session = a.string("session", "");
        if (LOCAL.equals(session) || session.startsWith(LOCAL + ":")) throw denied();
        switch (action) {
            case "browser_owner_status":
                a.only();
                LocalView view = manager.localView();
                JSONObject status = owner(view.status());
                if (view.localOwner()) status.put("local", true);
                return status;
            case "browser_owner_invite": {
                a.only("page");
                String page = a.string("page", "");
                return owner(transition(deadline, () -> {
                    manager.ownerInvite(page);
                    return manager.ownerStatus();
                }));
            }
            case "browser_invite_end":
                a.only();
                return owner(transition(deadline, () -> {
                    manager.inviteEnded();
                    return manager.ownerStatus();
                }));
            case "browser_owner_begin": {
                a.only("session", "page", "task_id", "prepare_token");
                if (session.isEmpty()) throw denied();
                String page = a.string("page", "");
                String task = a.string("task_id", "");
                String token = a.string("prepare_token", "");
                return owner(transition(deadline, () -> begin(session, page, task, token, deadline)), false);
            }
            case "browser_owner_frame": {
                a.only("session", "after", "wait_ms");
                int wait = Math.max(0, Math.min(a.integer("wait_ms", FRAME_WAIT_MS), FRAME_WAIT_MS));
                long until = Math.min(deadline - 500, SystemClock.uptimeMillis() + wait);
                var current = manager.viewerUpdate(session, a.number("after", 0), until);
                OwnerFrame frame = current.frame();
                JSONObject answer = viewerMeta(current.tabsVersion(), current.tabCount(), current.wakeFailed());
                if (frame == null) return answer.put("unchanged", true)
                        .put("page", current.page()).put("origin", current.origin());
                return image(answer.put("id", frame.id()).put("page", frame.page()).put("document", frame.document())
                        .put("origin", frame.origin()), frame.image());
            }
            case "browser_owner_tabs": {
                a.only("session", "offset");
                OwnerStatus current = manager.viewerStatus(session);
                int offset = a.integer("offset", -1);
                if (offset < -1 || offset >= BrowserSessionManager.MAX_TABS) throw invalid("Invalid offset.");
                int size = current.tabs().size();
                // A negative or now stale offset follows the current selection.
                if (offset < 0 || offset >= size) offset = current.selectedIndex() / 200 * 200;
                return viewerMeta(current).put("offset", offset)
                        .put("tabs", tabs(current.tabs().subList(offset, Math.min(size, offset + 200))));
            }
            case "browser_owner_input":
                if (Updater.installing()) {
                    throw BridgeException.notSent(UpdateRules.RUNNING,
                            "DroidPod is installing an update and is about to restart.");
                }
                manager.ownerInput(session, a.page(), a.number("document", -1), a.number("seq", -1), a.input(), deadline);
                return ok();
            case "browser_owner_tab":
                return owner(tab(session, a, deadline), false);
            case "browser_owner_disconnect": {
                a.only("session", "takeover");
                long claimed = a.number("takeover", 0);
                return owner(transition(deadline, () -> {
                    turn(session, claimed);
                    manager.ownerDisconnect(session);
                    return manager.ownerStatus();
                }));
            }
            case "browser_owner_return": {
                a.only("session", "page", "takeover");
                String page = a.page();
                long claimed = a.number("takeover", 0);
                return owner(transition(deadline, () -> {
                    long turn = turn(session, claimed);
                    return TakeControl.endBrowserTurn(ctx, turn, deadline,
                            () -> manager.ownerReturn(session, page, turn, deadline));
                }));
            }
            case "browser_owner_end": {
                a.only("session", "takeover");
                long claimed = a.number("takeover", 0);
                return owner(transition(deadline, () -> {
                    if (session.isEmpty()) {
                        if (manager.localOwner()) throw denied();
                        return endHere(deadline);
                    }
                    long turn = turn(session, claimed);
                    return TakeControl.endBrowserTurn(ctx, turn, deadline,
                            () -> manager.ownerEnd(session, turn));
                }));
            }
            case "browser_revoke": {
                a.only("client_id");
                String client = a.string("client_id", "");
                manager.revoked(client.isEmpty() ? null : client, a.number("_auth_gen", 0));
                return owner(manager.ownerStatus());
            }
            default:
                throw denied();
        }
    }

    /** Whatever an agent is doing ends first, then nothing new starts, then the owner looks. */
    private OwnerStatus begin(String session, String page, String task, String token, long deadline)
            throws BridgeException, BrowserException {
        if (LOCAL.equals(session) && token.isEmpty() && task.isEmpty()) {
            if (TakeControl.browserHeld(ctx)) throw denied();
            return manager.startLocal(TakeControl.nextBrowserTurn(), deadline);
        }
        Prepared ready = manager.ownerPrepare(session, page, task, token, deadline);
        if (LOCAL.equals(session) && task.isEmpty() && !manager.ownerStatus().locked() && !TakeControl.browserHeld(ctx)) {
            return manager.ownerBegin(session, page, ready, TakeControl.nextBrowserTurn(), deadline);
        }
        TakeControl.BrowserHold hold = TakeControl.holdForBrowser(ctx, deadline, LOCAL.equals(session));
        try {
            return manager.ownerBegin(session, page, ready, hold.turn(), deadline);
        } catch (BrowserException | RuntimeException e) {
            try {
                TakeControl.undoBrowserHold(ctx, hold, SystemClock.uptimeMillis() + UNDO_MS);
            } catch (BridgeException kept) {
                // Agents stay out, and the owner can still end it all.
                e.addSuppressed(kept);
            }
            throw e;
        }
    }

    /** The turn that a connection has, which has to be the one it names when it names one. */
    private long turn(String session, long claimed) throws BridgeException, BrowserException {
        long turn = manager.takeover(session);
        if (claimed != 0 && claimed != turn) throw denied();
        return turn;
    }

    private OwnerStatus tab(String session, Args a, long deadline) throws Exception {
        String op = a.string("op");
        switch (op) {
            case "select":
                a.only("session", "op", "page");
                return manager.ownerSelect(session, a.page(), deadline);
            case "open":
                a.only("session", "op", "url", "mode");
                return manager.ownerOpen(session, a.string("url"), a.mode(Mode.MOBILE), deadline);
            case "goto":
                a.only("session", "op", "page", "url");
                return manager.ownerGoTo(session, a.page(), a.string("url"), deadline);
            case "back":
                a.only("session", "op", "page");
                return manager.ownerBack(session, a.page(), deadline);
            case "reload":
                a.only("session", "op", "page");
                return manager.ownerReload(session, a.page(), deadline);
            case "resize":
                a.only("session", "op", "page", "mode");
                return manager.ownerResize(session, a.page(), a.mode(null), deadline);
            case "close":
                a.only("session", "op", "page");
                return manager.ownerClose(session, a.page(), deadline);
            default:
                throw invalid("Unknown op.");
        }
    }

    private static BridgeException denied() {
        return BridgeException.guarded("owner_control", "This caller may not do that.");
    }

    private static BridgeException invalid(String message) {
        return BridgeException.guarded("invalid_args", message);
    }

    // ---- Answers ------------------------------------------------------------------------------------------------

    private static JSONObject ok() throws JSONException {
        return new JSONObject().put("ok", true);
    }

    private JSONObject status(Status s) throws JSONException {
        JSONObject o = ok().put("available", s.available()).put("busy", s.busy());
        if (!s.available()) o.put("reason", s.reason());
        o.put("state", shown(s.state()).id);
        if (TakeControl.blocked(ctx)) return o.put("take_blocked", true);
        if (s.task() != null) o.put("task", summary(s.task()));
        return o;
    }

    /** After a restart the tabs are gone, and the owner still has the phone until ending it. */
    private State shown(State state) {
        return state == State.IDLE && TakeControl.browserHeld(ctx) ? State.DISCONNECTED : state;
    }

    private static JSONObject summary(Summary s) throws JSONException {
        JSONObject o = new JSONObject().put("task_id", s.task()).put("state", s.state().id).put("tabs", tabs(s.tabs()));
        if (s.tabCount() > s.tabs().size()) o.put("tab_count", s.tabCount());
        if (!s.newPages().isEmpty()) o.put("newPages", new JSONArray(s.newPages()));
        if (s.blockedPopups() > 0) o.put("blockedPopups", s.blockedPopups());
        if (s.returnedPage() != null) o.put("returnedPage", s.returnedPage());
        return o;
    }

    private static JSONArray tabs(List<TabInfo> tabs) throws JSONException {
        JSONArray out = new JSONArray();
        for (TabInfo tab : tabs) {
            JSONObject o = new JSONObject().put("label", tab.label()).put("openedBy", tab.openedBy().id);
            if (!tab.title().isEmpty()) o.put("title", tab.title());
            if (tab.opener() != null) o.put("opener", tab.opener());
            out.put(o);
        }
        return out;
    }

    private static JSONObject nodes(PageView view) throws JSONException {
        JSONArray nodes = new JSONArray();
        for (SeenNode node : view.nodes()) {
            JSONObject o = new JSONObject().put("role", node.role()).put("name", node.name());
            if (node.ref() != null) o.put("ref", node.ref());
            o.put("checked", node.checked()).put("disabled", node.disabled())
                    .put("href", node.href()).put("value", node.value());
            nodes.put(o);
        }
        JSONObject answer = ok().put("page", view.page()).put("nodes", nodes).put("truncated", view.truncated());
        if (view.location() != null) answer.put("url", view.location().url()).put("title", view.location().title());
        return answer;
    }

    private static JSONObject receipt(Receipt r) throws JSONException {
        JSONObject o = ok().put("popups", tabs(r.popups()));
        if (r.blockedPopups() > 0) o.put("blockedPopups", r.blockedPopups());
        return o;
    }

    /**
     * What a script or a DevTools method came to. A failure of its own is an
     * answer to an input that was delivered, and its text is for the agent alone.
     */
    private static JSONObject reply(Reply r) throws JSONException {
        if (!r.error().isEmpty()) return new JSONObject().put("error_code", r.error()).put("error", r.message());
        JSONObject o = ok();
        if (r.json() != null) o.put("json", r.json());
        return o;
    }

    private static JSONObject image(JSONObject o, ManagedBrowserEngine.Frame image) throws JSONException {
        return o.put("mime_type", image.mimeType()).put("base64", Base64.encodeToString(image.bytes(), Base64.NO_WRAP))
                .put("image_width", image.width()).put("image_height", image.height());
    }

    private static JSONObject viewerMeta(OwnerStatus s) throws JSONException {
        return viewerMeta(s.tabsVersion(), s.tabs().size(), s.wakeFailed());
    }

    private static JSONObject viewerMeta(long version, int count, boolean failed) throws JSONException {
        JSONObject o = ok().put("tabs_version", version).put("tab_count", count);
        if (failed) o.put("wake_failed", true);
        return o;
    }

    private static JSONObject owner(OwnerStatus s) throws JSONException {
        return owner(s, true);
    }

    private static JSONObject owner(OwnerStatus s, boolean inventory) throws JSONException {
        JSONObject o = inventory ? ok().put("tabs", tabs(s.tabs())) : viewerMeta(s);
        o.put("available", s.available()).put("state", s.state().id).put("client_id", s.client())
                .put("locked", s.locked()).put("used", s.used());
        if (!s.available()) o.put("reason", s.reason());
        if (!s.task().isEmpty()) o.put("task_id", s.task());
        if (!s.page().isEmpty()) o.put("page", s.page()).put("origin", s.origin());
        if (!s.prepare().isEmpty()) o.put("prepare_token", s.prepare());
        if (s.takeover() != 0) o.put("takeover", s.takeover());
        return o;
    }

    // ---- Arguments -------------------------------------------------------------------------------------------------

    /** Reads arguments strictly: a wrong type or an unknown name is an error, not a default. */
    private static final class Args {
        private final JSONObject p;

        Args(JSONObject p) {
            this.p = p;
        }

        void only(String... names) throws BridgeException {
            List<String> known = List.of(names);
            for (Iterator<String> it = p.keys(); it.hasNext(); ) {
                String key = it.next();
                // Never the name itself, which the caller chose.
                if (!known.contains(key) && !key.equals(RpcDispatcher.PARAM_CALLER_ID) && !key.equals("_auth_gen")) throw invalid("Unknown argument.");
            }
        }

        String string(String key, String none) throws BridgeException {
            if (!p.has(key)) return none;
            if (!(p.opt(key) instanceof String value)) throw invalid(key + " must be a string.");
            return value;
        }

        String string(String key) throws BridgeException {
            String value = string(key, "");
            if (value.isEmpty()) throw invalid(key + " is required.");
            return value;
        }

        String text() throws BridgeException {
            if (!p.has("text")) throw invalid("text is required.");
            return string("text", "");
        }

        OwnerInput.Key webKey() throws BridgeException {
            return switch (string("key")) {
                case "Enter" -> OwnerInput.Key.ENTER;
                case "Tab" -> OwnerInput.Key.TAB;
                case "Escape" -> OwnerInput.Key.ESCAPE;
                case "Backspace" -> OwnerInput.Key.BACKSPACE;
                case "Delete" -> OwnerInput.Key.DELETE;
                case "ArrowUp" -> OwnerInput.Key.UP;
                case "ArrowDown" -> OwnerInput.Key.DOWN;
                case "ArrowLeft" -> OwnerInput.Key.LEFT;
                case "ArrowRight" -> OwnerInput.Key.RIGHT;
                case "Home" -> OwnerInput.Key.HOME;
                case "End" -> OwnerInput.Key.END;
                case "PageUp" -> OwnerInput.Key.PAGE_UP;
                case "PageDown" -> OwnerInput.Key.PAGE_DOWN;
                case "Space" -> OwnerInput.Key.SPACE;
                default -> throw invalid("Unknown WebKey.");
            };
        }

        String page() throws BridgeException {
            return string("page");
        }

        /** Any value as JSON, or null when there is none. */
        String json(String key) {
            if (!p.has(key)) return null;
            String list = new JSONArray().put(p.opt(key)).toString();
            return list.substring(1, list.length() - 1);
        }

        JSONObject object(String key) throws BridgeException {
            if (!p.has(key)) return new JSONObject();
            if (!(p.opt(key) instanceof JSONObject value)) throw invalid(key + " must be an object.");
            return value;
        }

        boolean flag(String key) throws BridgeException {
            if (!p.has(key)) return false;
            if (!(p.opt(key) instanceof Boolean value)) throw invalid(key + " must be true or false.");
            return value;
        }

        long number(String key, long none) throws BridgeException {
            if (!p.has(key)) return none;
            if (!(p.opt(key) instanceof Number value) || value.doubleValue() != value.longValue()) {
                throw invalid(key + " must be a whole number.");
            }
            return value.longValue();
        }

        int integer(String key, int none) throws BridgeException {
            long value = number(key, none);
            if (value != (int) value) throw invalid(key + " is out of range.");
            return (int) value;
        }

        float real(String key) throws BridgeException {
            if (!(p.opt(key) instanceof Number value) || !Float.isFinite(value.floatValue())) {
                throw invalid(key + " must be a number.");
            }
            return value.floatValue();
        }

        Mode mode(Mode none) throws BridgeException {
            if (!p.has("mode") && none != null) return none;
            Mode mode = Mode.of(string("mode"));
            if (mode == null) throw invalid("mode is desktop or mobile.");
            return mode;
        }

        /** {@code "@5"}, {@code {ref}}, {@code {role, name}} or {@code {css}}. */
        Target target(boolean required) throws BridgeException {
            Object value = p.opt("target");
            if (value == null && !required) return null;
            if (value instanceof String ref) return Target.ref(ref);
            if (value instanceof JSONObject o) {
                // The RPC envelope's metadata exceptions in only() never apply to a target.
                if (o.has(RpcDispatcher.PARAM_CALLER_ID) || o.has("_auth_gen")) throw invalid("Unknown target key.");
                Args t = new Args(o);
                if (o.has("ref")) {
                    t.only("ref");
                    return Target.ref(t.string("ref"));
                }
                if (o.has("css")) {
                    t.only("css");
                    return Target.css(t.string("css"));
                }
                t.only("role", "name");
                return Target.named(t.string("role"), t.string("name"));
            }
            throw invalid("Use one target: \"@5\", {ref:\"@5\"}, {role, name} or {css}.");
        }

        OwnerInput input() throws BridgeException {
            String kind = string("kind");
            switch (kind) {
                case "touch":
                    only("session", "page", "document", "seq", "kind", "phase", "x", "y", "pointer");
                    int pointer = integer("pointer", 0);
                    if (pointer < 0 || pointer > 9) throw invalid("pointer is out of range.");
                    return OwnerInput.touch(phase(), real("x"), real("y"), pointer);
                case "mouse":
                    only("session", "page", "document", "seq", "kind", "phase", "x", "y");
                    return OwnerInput.mouse(phase(), real("x"), real("y"));
                case "wheel":
                    only("session", "page", "document", "seq", "kind", "x", "y", "dx", "dy");
                    return OwnerInput.wheel(real("x"), real("y"), real("dx"), real("dy"));
                case "key":
                    only("session", "page", "document", "seq", "kind", "key");
                    try {
                        return OwnerInput.key(OwnerInput.Key.valueOf(string("key").toUpperCase(java.util.Locale.ROOT)));
                    } catch (IllegalArgumentException e) {
                        throw invalid("Unknown key.");
                    }
                case "compose":
                    only("session", "page", "document", "seq", "kind", "text");
                    return OwnerInput.compose(text());
                case "commit":
                    only("session", "page", "document", "seq", "kind", "text");
                    return OwnerInput.commit(text());
                case "finish_composing":
                case "cancel_composing":
                    only("session", "page", "document", "seq", "kind");
                    return OwnerInput.endComposing(kind.equals("finish_composing"));
                default:
                    throw invalid("Unknown kind of input.");
            }
        }

        private OwnerInput.Phase phase() throws BridgeException {
            switch (string("phase")) {
                case "down":
                    return OwnerInput.Phase.DOWN;
                case "move":
                    return OwnerInput.Phase.MOVE;
                case "up":
                    return OwnerInput.Phase.UP;
                case "cancel":
                    return OwnerInput.Phase.CANCEL;
                default:
                    throw invalid("phase is down, move, up or cancel.");
            }
        }
    }
}
