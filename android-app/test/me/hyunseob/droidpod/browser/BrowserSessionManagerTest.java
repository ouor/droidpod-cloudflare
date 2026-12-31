package me.hyunseob.droidpod.browser;

import static me.hyunseob.droidpod.Check.eq;
import static me.hyunseob.droidpod.Check.that;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Call;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OpenedBy;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerFrame;
import me.hyunseob.droidpod.browser.BrowserSessionManager.PageView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Receipt;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Saved;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Summary;
import me.hyunseob.droidpod.browser.BrowserSessionManager.TabInfo;
import me.hyunseob.droidpod.browser.BrowserSessionManager.Target;
import me.hyunseob.droidpod.browser.FakeBrowserEngine.FakeTab;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Availability;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Key;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.OwnerInput.Phase;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;

/** The browser task and its tabs, with an engine that has no browser. */
public final class BrowserSessionManagerTest {
    private static final String URL = "https://shop.example/orders";
    private static final Target BUY = Target.named("button", "Buy");

    /** What outlives a restart, and the switches a test turns. */
    private static final class World implements BrowserSessionManager.Host {
        Saved saved = Saved.NEW;
        long offset;
        volatile boolean paused;
        volatile boolean disabled;
        boolean full;
        final java.util.ArrayDeque<Runnable> jobs = new java.util.ArrayDeque<>();

        @Override public void background(Runnable work) { jobs.add(work); }
        void drain() { while (!jobs.isEmpty()) jobs.remove().run(); }
        boolean guarded = true;
        int reads;
        Runnable duringRead = () -> {};

        @Override public boolean sensitiveGuardEnabled() { return guarded; }

        @Override public String pasteText(long deadline) {
            reads++;
            duringRead.run();
            return "test";
        }

        @Override public long now() {
            return offset + System.nanoTime() / 1_000_000;
        }

        @Override public boolean paused() {
            return paused;
        }

        @Override public boolean disabled() {
            return disabled;
        }

        @Override public boolean isOwnHost(String url) {
            return url.contains("//phone.tail1.ts.net");
        }

        @Override public Saved load() {
            return saved;
        }

        @Override public boolean save(Saved next) {
            if (full) return false;
            saved = next;
            return true;
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private final World world = new World();
    private FakeBrowserEngine engine;
    private BrowserSessionManager m;
    private String task = "";
    private long turns = 40;

    private BrowserSessionManagerTest() {
        restart();
    }

    /** A new process: only what was saved is left. */
    private void restart() {
        engine = new FakeBrowserEngine();
        m = new BrowserSessionManager(engine, world);
    }

    private long soon() {
        return world.now() + 5_000;
    }

    private Call call(String client, String task) {
        return new Call(client, task, soon(), () -> false);
    }

    private Call call() {
        return call("agent", task);
    }

    private FakeTab open() throws Exception {
        task = m.open(call(), URL, Mode.DESKTOP).task();
        return engine.last();
    }

    /** As the app does it: the agent is stopped first, then the owner gets control. */
    private BrowserSessionManager.OwnerStatus begin(String session, String label, long deadline) throws BrowserException {
        return m.ownerBegin(session, label, m.ownerPrepare(session, label, "", "", deadline), ++turns, deadline);
    }

    private BrowserSessionManager.OwnerStatus begin(String session, String label) throws BrowserException {
        return begin(session, label, soon());
    }

    private static BrowserException failure(Step step) {
        try {
            step.run();
            return null;
        } catch (BrowserException e) {
            return e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static void refused(String code, Step step, String what) {
        BrowserException e = failure(step);
        eq(code, e == null ? "no failure" : e.code, what);
    }

    private static String ref(PageView view, String name) {
        for (BrowserSessionManager.SeenNode node : view.nodes()) {
            if (node.name().equals(name)) return node.ref();
        }
        throw new AssertionError(name);
    }

    private static List<String> labels(List<TabInfo> tabs) {
        return tabs.stream().map(TabInfo::label).toList();
    }

    private State state() {
        return m.ownerStatus().state();
    }

    public static void run() throws Exception {
        new BrowserSessionManagerTest().localSurfaces();
        new BrowserSessionManagerTest().liveLocal();
        new BrowserSessionManagerTest().hybridPool();
        new BrowserSessionManagerTest().wakeLocal();
        new BrowserSessionManagerTest().localRevoke();
        new BrowserSessionManagerTest().surfaceInterruption();
        new BrowserSessionManagerTest().interruptedBootstrap();
        new BrowserSessionManagerTest().pendingUntilCommit();
        new BrowserSessionManagerTest().backgroundLoadFailure();
        new BrowserSessionManagerTest().longRedirect();
        new BrowserSessionManagerTest().ownerLifecycle();
        new BrowserSessionManagerTest().lifecycle();
        new BrowserSessionManagerTest().otherClients();
        new BrowserSessionManagerTest().sleepingTabs();
        new BrowserSessionManagerTest().tabCeiling();
        new BrowserSessionManagerTest().historyBudget();
        new BrowserSessionManagerTest().sleepingOwners();
        new BrowserSessionManagerTest().sleepingClaims();
        new BrowserSessionManagerTest().sleepingDestinations();
        new BrowserSessionManagerTest().popupLimits();
        new BrowserSessionManagerTest().popupProtection();
        for (int depth : List.of(4, 5)) {
            for (String action : List.of("open", "wake", "mount", "return", "popup", "phone", "remote", "display")) {
                new BrowserSessionManagerTest().fullOpenerChain(depth, action);
            }
        }
        new BrowserSessionManagerTest().uncommittedPopup();
        new BrowserSessionManagerTest().returnedSleepers();
        new BrowserSessionManagerTest().trimDuringOperation();
        new BrowserSessionManagerTest().closedWhileSleeping();
        new BrowserSessionManagerTest().popupBurst();
        new BrowserSessionManagerTest().sleepingPopup();
        new BrowserSessionManagerTest().wakeInterrupted();
        new BrowserSessionManagerTest().popups();
        new BrowserSessionManagerTest().remotePopups();
        new BrowserSessionManagerTest().labels();
        new BrowserSessionManagerTest().references();
        new BrowserSessionManagerTest().targets();
        new BrowserSessionManagerTest().paste();
        new BrowserSessionManagerTest().ownerTabs();
        new BrowserSessionManagerTest().agentUseFollowsTabs();
        new BrowserSessionManagerTest().retainedTabsStayPrivate();
        new BrowserSessionManagerTest().lateOpen();
        new BrowserSessionManagerTest().expiry();
        new BrowserSessionManagerTest().takeover();
        new BrowserSessionManagerTest().takeoverDuringAnInput();
        new BrowserSessionManagerTest().takeoverDuringEvaluation();
        new BrowserSessionManagerTest().invitation();
        new BrowserSessionManagerTest().ownerInput();
        new BrowserSessionManagerTest().ownerPages();
        new BrowserSessionManagerTest().disconnect();
        new BrowserSessionManagerTest().endAllowsAnotherClient();
        new BrowserSessionManagerTest().crashDuringOwnerControl();
        new BrowserSessionManagerTest().clearing();
        new BrowserSessionManagerTest().unavailable();
        new BrowserSessionManagerTest().addresses();
        new BrowserSessionManagerTest().pause();
        new BrowserSessionManagerTest().failedLoads();
        new BrowserSessionManagerTest().revocation();
        new BrowserSessionManagerTest().fullStorage();
        new BrowserSessionManagerTest().crashedPage();
        new BrowserSessionManagerTest().oneAtATime();
        new BrowserSessionManagerTest().waiting();
        new BrowserSessionManagerTest().stopping();
        new BrowserSessionManagerTest().staleViewerNeverUnlocks();
        new BrowserSessionManagerTest().claimIsForOneTask();
        new BrowserSessionManagerTest().activeViewerIsNotReplaced();
        new BrowserSessionManagerTest().nothingBetweenPrepareAndBegin();
        new BrowserSessionManagerTest().stalePictures();
        new BrowserSessionManagerTest().ownerInputRaces();
        new BrowserSessionManagerTest().referenceRaces();
        new BrowserSessionManagerTest().stopsThePages();
        new BrowserSessionManagerTest().revocationWithFullStorage();
        new BrowserSessionManagerTest().tabsNeverExceedTheLimit();
        new BrowserSessionManagerTest().sensitiveScreenshot();
        new BrowserSessionManagerTest().switchedOff();
        pageExpressions();
        new BrowserSessionManagerTest().scripts();
        new BrowserSessionManagerTest().scriptsAndTheOwner();
        new BrowserSessionManagerTest().devTools();
        urls();
    }

    private void liveLocal() throws Exception {
        FakeTab first = open();
        ManagedBrowserEngine.SurfaceHost host = () -> true;
        begin(BrowserSessionManager.LOCAL, "p1");
        String session = BrowserSessionManager.localSession(turns);
        m.ensureLocal(turns, "p1", host, soon());
        that(m.localView().live() && !m.localView().surface(), "existing page stays off screen");
        m.present(host, m.localView());
        m.hide(host, true);
        that(!first.closed && !first.visible, "destroying the viewer only detaches");
        m.present(host, m.localView());
        FakeTab child = first.popup(URL, true, true);
        eq("p2", m.localView().page(), "a local off-screen popup is selected");
        that(m.localView().agentUsed() && !first.visible, "inherits the warning and hides its opener");
        m.ownerSelect(session, "p1", soon());
        m.present(host, m.localView());
        first.whileFlushing = () -> first.url = "https://phone.tail1.ts.net/take";
        refused("protected_ui", () -> m.prepareReturn(turns, "p1", soon()), "validate after flushing");
        that(world.saved.locked() && !first.visible, "failed return retains the hold and unbinds the host");
        first.whileFlushing = null;
        first.url = URL;
        child.url = "https://127.0.0.1/";
        m.prepareReturn(turns, "p1", soon());
        that(child.closed && engine.last().url.isEmpty(), "refused background page is blank");
        first.url = "https://127.0.0.1/";
        refused("blocked_address", () -> m.ownerReturn(session, "p1", turns, soon()), "a late redirect cannot escape");
        first.url = URL;
        m.prepareReturn(turns, "p1", soon());
        m.ownerReturn(session, "p1", turns, soon());
        that(!first.closed && first.flushes >= 2 && !world.saved.locked(), "same live tab after return");
        eq(List.of("load"), first.done, "neither handoff navigates");
        refused("snapshot_required", () -> m.click(call(), "p1", BUY), "document still needs an observation");
        m.snapshot(call(), "p1");
        m.click(call(), "p1", BUY);
    }

    private void hybridPool() throws Exception {
        var originals = List.of(open(), open(), open());
        begin(BrowserSessionManager.LOCAL, "p3");
        ManagedBrowserEngine.SurfaceHost host = () -> true;
        m.localBlank(turns, host, soon());
        FakeTab nativeTab = engine.last();
        String session = BrowserSessionManager.localSession(turns);
        m.ownerGoTo(session, "p4", URL, soon());
        for (String page : List.of("p3", "p4", "p3")) {
            m.ownerSelect(session, page, soon());
            m.ensureLocal(turns, page, host, soon());
            eq(4, engine.tabs.size(), "switching preserves both renderers");
        }
        m.ownerSelect(session, "p4", soon());
        engine.failLoad = BrowserException.failed("navigation_failed", "offline");
        refused("navigation_failed", () -> m.prepareReturn(turns, "p4", soon()), "failed conversion in a full pool");
        that(nativeTab.parked() && m.localView().controlling(), "a failed return restores control");
        m.ensureLocal(turns, "p4", host, soon());
        that(engine.last().surface() && m.localView().live(), "remount in the parked slot");
        for (FakeTab original : originals) that(!original.closed, "remount must preserve every off-screen tab");
        m.ownerSelect(session, "p3", soon());
        m.prepareReturn(turns, "p3", soon());
        m.ownerReturn(session, "p3", turns, soon());
        for (FakeTab original : originals) {
            that(!original.closed && original.flushes > 0, "no off-screen eviction for a temporary slot");
            eq(List.of("load"), original.done, "no reload");
        }
        that(nativeTab.closed && nativeTab.flushes > 0 && !engine.last().surface(), "only the surface converted");
        eq(4, engine.peakLive, "conversion did not exceed the pool");
        eq(URL, engine.last().url, "native final URL restored");
    }

    private void wakeLocal() throws Exception {
        FakeTab first = open();
        for (int i = 0; i < 4; i++) open();
        that(first.closed, "first tab sleeps");
        begin(BrowserSessionManager.LOCAL, "p1");
        that(!m.localView().live(), "viewer can distinguish a sleeper");
        m.ensureLocal(turns, "p1", () -> true, soon());
        FakeTab restored = engine.last();
        that(!restored.surface() && restored.restored == 1, "agent tab wakes off screen");
        m.prepareReturn(turns, "p1", soon());
        m.ownerReturn(BrowserSessionManager.localSession(turns), "p1", turns, soon());
        that(!restored.closed && restored.done.isEmpty(), "wake is the only restore");
    }

    private void localRevoke() throws Exception {
        FakeTab first = open();
        begin(BrowserSessionManager.LOCAL, "p1");
        m.present(() -> true, m.localView());
        m.revoked("other");
        that(first.visible, "an unrelated revoke leaves the viewer alone");
        m.revoked("agent");
        that(!first.visible && !first.closed && world.saved.locked(), "revocation detaches without resuming");
        eq(State.DISCONNECTED, state(), "explicit local recovery required");
    }

    private void localSurfaces() throws Exception {
        FakeTab original = open();
        ManagedBrowserEngine.SurfaceHost host = () -> true;
        begin(BrowserSessionManager.LOCAL, "p1");
        String session = BrowserSessionManager.localSession(turns);
        m.mount(turns, "p1", host, soon());
        FakeTab nativePage = engine.last();
        that(original.closed && original.flushes == 1 && nativePage.surface(), "replace OSR after flushing");
        eq(URL, nativePage.url, "same URL");
        eq(Mode.DESKTOP, nativePage.mode, "preserve explicit desktop");
        eq(engine.profiles.get(0), engine.profiles.get(1), "same profile");
        that(m.ownerStatus().tabs().get(0).agentUsed(), "agent history survives");
        refused("owner_control", () -> m.snapshot(call(), "p1"), "local hold");
        refused("owner_control", () -> begin("other", "p1"), "remote cannot claim");
        nativePage.url = "https://shop.example/signed-in";
        FakeTab popup = nativePage.popup(URL);
        eq("p2", m.localView().page(), "agent-used popup becomes active");
        that(m.ownerStatus().tabs().get(1).agentUsed(), "popup inherits warning");
        m.localBlank(turns, host, soon());
        FakeTab owned = engine.last();
        eq(Mode.MOBILE, owned.mode, "owner opens mobile");
        that(!m.ownerStatus().tabs().get(2).agentUsed(), "new tab has no inherited warning");
        m.localBlank(turns, host, soon());
        m.ownerClose(session, "p4", soon());
        m.ownerClose(session, "p2", soon());
        that(popup.closed, "native popup closed");
        m.ownerGoTo(session, "p3", "https://shop.example/profile", soon());
        m.ownerSelect(session, "p1", soon());
        m.prepareReturn(turns, "p1", soon());
        that(owned.closed && nativePage.closed && nativePage.flushes == 1, "surface browsers flushed and closed");
        m.ownerReturn(session, "p1", turns, soon());
        eq(List.of("p1", "p3"), labels(m.ownerStatus().tabs()), "stable labels after return");
        eq("https://shop.example/signed-in", m.localView().url(), "final URL restored");
        eq("https://shop.example/profile", engine.last().url, "other owner tab restored");
        that(!engine.last().surface() && !m.localView().surface(), "OSR for the agent");
        refused("snapshot_required", () -> m.click(call(), "p1", BUY), "fresh observation required");
    }

    private void ownerLifecycle() throws Exception {
        open();
        var stale = m.ownerStatus();
        begin(BrowserSessionManager.LOCAL, "p1");
        refused("owner_control", () -> m.endWatching(stale), "a watch menu cannot stop a later owner");
        ManagedBrowserEngine.SurfaceHost host = () -> true;
        m.mount(turns, "p1", host, soon());
        var surface = engine.last();
        m.hide(host, true);
        that(surface.closed && m.localOwner() && world.saved.locked(), "destroy closes renderer only");
        m.mount(turns, "p1", () -> true, soon());
        eq(URL, engine.last().url, "resume native tab from parked URL");
        m.revoked(null);
        that(engine.last().closed && world.saved.locked(), "revoke all parks the surface");
        eq(State.DISCONNECTED, state(), "the disconnected hold survives revoke");
        m.ownerEnd("", 0);
        task = "";
        m.open(call("next", ""), URL, Mode.MOBILE);
        refused("owner_control", () -> m.endWatching(stale), "an old sheet cannot end a new task");
        m.endWatching(m.ownerStatus());
        eq(State.IDLE, state(), "the current watch menu ends its task");
    }

    private void surfaceInterruption() throws Exception {
        open();
        begin(BrowserSessionManager.LOCAL, "p1");
        ManagedBrowserEngine.SurfaceHost host = () -> true;
        m.mount(turns, "p1", host, soon());
        FakeTab nativePage = engine.last();
        nativePage.url = "https://phone.tail1.ts.net/take";
        refused("protected_ui", () -> m.prepareReturn(turns, "p1", soon()), "validate final URL again");
        that(world.saved.locked() && m.localOwner(), "failed handoff keeps hold");
        nativePage.url = URL;
        engine.duringLoad = m::freeze;
        that(failure(() -> m.prepareReturn(turns, "p1", soon())) != null, "pause interrupts conversion");
        that(nativePage.closed && engine.last().closed && world.saved.locked(), "close both sides without unlocking");
        eq(State.DISCONNECTED, state(), "pause keeps owner hold");
        begin("remote", "p1");
        world.drain();
        that(!engine.last().surface() && engine.last().frames != null, "remote resume uses OSR");
        eq(URL, engine.last().url, "restore parked URL");
    }

    private void interruptedBootstrap() throws Exception {
        open();
        begin(BrowserSessionManager.LOCAL, "p1");
        ManagedBrowserEngine.SurfaceHost host = () -> true;
        engine.duringLoad = () -> {
            FakeTab tab = engine.last();
            tab.url = "about:blank";
            tab.listener.onDocument(tab, true);
            eq("", m.localView().url(), "bootstrap document has no address");
            m.hide(host, true);
        };
        engine.failLoad = BrowserException.notSent("page_closed", "closed");
        refused("page_closed", () -> m.mount(turns, "p1", host, soon()), "Back while mounting");
        that(engine.last().parked() && world.saved.locked(), "the interrupted surface stays parked");
        m.prepareReturn(turns, "p1", soon());
        m.ownerReturn(BrowserSessionManager.localSession(turns), "p1", turns, soon());
        eq(URL, engine.last().url, "return restores the requested address");

        begin(BrowserSessionManager.LOCAL, "p1");
        engine.duringLoad = m::freeze;
        that(failure(() -> m.mount(turns, "p1", host, soon())) != null, "pause during bootstrap");
        eq("", m.localView().url(), "no address before commit on pause");
        begin("remote", "p1");
        world.drain();
        eq(URL, engine.last().url, "remote resumption restores the parked target");
        m.ownerDisconnect("remote");
        begin(BrowserSessionManager.LOCAL, "p1");
        engine.duringLoad = () -> m.revoked(null);
        refused("owner_control", () -> m.mount(turns, "p1", host, soon()), "revoke interrupts bootstrap");
        that(world.saved.locked() && engine.last().parked(), "revoke retains the owner hold");
        begin(BrowserSessionManager.LOCAL, "p1");
        m.mount(turns, "p1", host, soon());
        eq(URL, engine.last().url, "owner can resume the checked URL after revoke");
        refused("no_agent", () -> m.prepareReturn(turns, "p1", soon()), "never return to the revoked client");
    }

    private void pendingUntilCommit() throws Exception {
        open();
        begin(BrowserSessionManager.LOCAL, "p1");
        engine.duringLoad = () -> {
            FakeTab tab = engine.last();
            tab.url = "about:blank#start";
            tab.listener.onDocument(tab, false);
            eq("", m.localView().url(), "bootstrap fragment has no address");
            tab.url = "https://shop.example/redirect";
            tab.listener.onDocument(tab, false);
            eq(tab.url, m.localView().url(), "the committed redirect wins");
            tab.url = "about:blank";
            tab.listener.onDocument(tab, true);
            eq("", m.localView().url(), "an intentional blank never resurrects the old target");
        };
        m.mount(turns, "p1", () -> true, soon());
    }

    private void backgroundLoadFailure() throws Exception {
        open();
        begin(BrowserSessionManager.LOCAL, "p1");
        String session = BrowserSessionManager.localSession(turns);
        m.mount(turns, "p1", () -> true, soon());
        FakeTab first = engine.last();
        m.localBlank(turns, () -> true, soon());
        FakeTab selected = engine.last();
        m.ownerGoTo(session, "p2", "https://shop.example/active", soon());
        m.localBlank(turns, () -> true, soon());
        FakeTab blocked = engine.last();
        blocked.url = "https://phone.tail1.ts.net/take";
        m.ownerSelect(session, "p2", soon());
        engine.failLoad = BrowserException.failed("navigation_failed", "offline");
        refused("navigation_failed", () -> m.prepareReturn(turns, "p2", soon()), "active load is mandatory");
        that(!selected.closed && !first.closed && world.saved.locked(), "keep the hold on active failure");
        engine.duringLoad = () -> engine.duringLoad = () ->
                engine.failLoad = BrowserException.failed("navigation_failed", "offline");
        m.prepareReturn(turns, "p2", soon());
        m.ownerReturn(session, "p2", turns, soon());
        eq("https://shop.example/active", m.localView().url(), "background error does not block return");
        that(selected.closed && first.closed && !world.saved.locked(), "both native tabs closed before release");
        eq(List.of("p1", "p2", "p3"), labels(m.ownerStatus().tabs()), "keep failed tab identity");
        that(blocked.closed && engine.last().done.isEmpty() && m.tabOrigin("p3").isEmpty(),
                "never reload or remember a blocked secondary URL");
        begin(BrowserSessionManager.LOCAL, "p1");
        m.mount(turns, "p1", () -> true, soon());
        eq(URL, engine.last().url, "failed background tab can retry its target");
        m.ownerSelect(BrowserSessionManager.localSession(turns), "p2", soon());
        engine.duringLoad = m::freeze;
        refused("owner_control", () -> m.prepareReturn(turns, "p2", soon()), "pause interrupts background restore");
        that(world.saved.locked() && engine.last().closed, "pause closes the replacement and retains the hold");
    }

    private void longRedirect() throws Exception {
        FakeTab original = open();
        String target = URL + "?state=" + "x".repeat(BrowserUrls.MAX_LENGTH);
        refused("invalid_url", () -> m.checkAddress(target), "typed URL length still checked");
        original.url = target;
        begin(BrowserSessionManager.LOCAL, "p1");
        m.mount(turns, "p1", () -> true, soon());
        eq(target, engine.last().url, "mount long committed URL");
        engine.last().url = "https://127.0.0.1/" + "x".repeat(BrowserUrls.MAX_LENGTH);
        refused("blocked_address", () -> m.prepareReturn(turns, "p1", soon()), "long URL still passes policy");
        engine.last().url = target;
        m.prepareReturn(turns, "p1", soon());
        eq(target, engine.last().url, "return long committed URL");
    }

    private void lifecycle() throws Exception {
        that(m.status("agent").available(), "the engine is there");
        that(!m.status("other").busy(), "any paired caller can start");
        eq(0, engine.starts, "status starts no engine");

        BrowserSessionManager.Opened opened = m.open(call(), URL, Mode.MOBILE);
        task = opened.task();
        eq("p1", opened.page(), "first label");
        that(task.length() >= 10 && !task.equals("t1"), "the task id cannot be guessed");
        eq(Mode.MOBILE, engine.last().mode, "mode");
        eq("managed-1", engine.profiles.get(0), "profile");
        eq(new Summary(task, State.READY, List.of(new TabInfo("p1", OpenedBy.AGENT, null, "", true, false)), List.of(), 0, null, 1),
                m.summary(call()), "summary");
        refused("busy", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "one task at a time");
        eq(task, m.status("agent").task().task(), "a client that lost its task id can ask for it");

        PageView seen = m.snapshot(call(), "p1");
        eq(3, seen.nodes().size(), "nodes");
        eq(null, ref(seen, "Title"), "what cannot be used has no reference");
        that(ref(seen, "Buy").matches("@\\d+"), "a short reference");
        that(m.click(call(), "p1", Target.ref(ref(seen, "Buy"))).popups().isEmpty(), "no popup");
        m.type(call(), "p1", Target.named("textbox", "Search"), "한글");
        eq("한글", m.readField(call(), "p1", Target.named("textbox", "Search")), "read back");
        that(m.scroll(call(), "p1", true, null).moved(), "scrolled");
        that(!m.scroll(call(), "p1", false, null).moved(), "at the end");
        eq("image/png", m.screenshot(call(), "p1", true).mimeType(), "screenshot");
        eq(List.of("load", "click Buy", "type Search", "down", "up"), engine.last().done, "each input once");

        eq(0, m.release(call()), "nothing of the owner's is left");
        that(engine.last().closed, "release closes the tab");
        eq(State.IDLE, state(), "idle");
        String old = task;
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "a released task is gone");
        task = "";
        open();
        that(!task.equals(old), "a new task has a new id");
        refused("task_not_found", () -> m.tabs(call("agent", old)), "and the old id leads nowhere");
        that(!world.saved.locked(), "an ordinary release locks nothing");
    }

    private void otherClients() throws Exception {
        FakeTab tab = open();
        for (Step step : List.<Step>of(() -> m.tabs(call("other", task)), () -> m.snapshot(call("other", task), "p1"),
                () -> m.click(call("other", task), "p1", BUY), () -> m.release(call("other", task)),
                () -> m.tabs(call("", task)), () -> m.tabs(call("agent", "")), () -> m.tabs(call("agent", "t")))) {
            refused("task_not_found", step, "a task id alone gives nothing");
        }
        refused("task_not_found", () -> m.open(call("other", task), URL, Mode.DESKTOP), "nor another tab");
        eq(List.of("load"), tab.done, "nothing reached the page");
        that(m.status("other").busy(), "other clients see a busy browser");
        refused("busy", () -> m.open(call("other", ""), URL, Mode.DESKTOP), "cannot start a second task");
        eq(null, m.status("other").task(), "and the status tells nothing");
    }

    private void sleepingTabs() throws Exception {
        FakeTab first = open();
        m.goTo(call(), "p1", URL + "/detail");
        first.title = "Orders";
        FakeTab second = open();
        open();
        open();
        PageView seen = m.snapshot(call(), "p1");
        open();
        that(second.closed && !first.closed, "the least recently used inactive renderer sleeps");
        for (int i = 5; i < 62; i++) open();
        eq(4, engine.peakLive, "never a fifth renderer");
        eq(62, m.tabs(call()).size(), "all labels survive");
        that(first.closed && first.serialized == 1 && first.flushes == 1, "flush and save before close");
        eq("Orders", m.ownerStatus().tabs().get(0).title(), "owner still sees title");
        FakeTab active = engine.last();
        m.trimMemory();
        that(!active.closed && engine.liveCount() == 1, "pressure spares the active tab");
        eq(URL + "/detail", m.snapshot(call(), "p1").location().url(), "transparent wake");
        eq(1, engine.last().restored, "restored the blob");
        eq(Mode.DESKTOP, engine.last().mode, "same viewport");
        stale(seen, "discard invalidated the old refs");
        m.back(call(), "p1");
        eq(URL, engine.last().url, "history went back");
        Summary summary = m.summary(call());
        eq(62, summary.tabCount(), "full count");
        eq(50, summary.tabs().size(), "bounded summary");
        eq("p1", summary.tabs().get(0).label(), "active old page included");
        int created = engine.tabs.size();
        m.close(call(), "p2");
        eq(created, engine.tabs.size(), "closing a sleeper does not wake it");
        m.release(call());
        eq(0, engine.liveCount(), "release closes only live tabs");
    }

    private void tabCeiling() throws Exception {
        for (int i = 0; i < 10_000; i++) open();
        eq(10_000, m.summary(call()).tabCount(), "up to ten thousand tabs");
        refused("tab_limit", this::open, "the next open is refused");
        eq(4, engine.peakLive, "renderer pool remains bounded at the ceiling");
        m.close(call(), "p1");
        open();
        eq("p10001", m.localView().page(), "a free slot gets a new label");
        m.release(call());
    }

    private void historyBudget() throws Exception {
        m = new BrowserSessionManager(engine, world, 2, 256);
        for (int i = 0; i < 5; i++) open();
        m.snapshot(call(), "p3");
        eq(1, engine.last().restored, "newer history kept even when waking needs space");
        m.snapshot(call(), "p1");
        eq(0, engine.last().restored, "oldest history dropped");
        eq(URL, engine.last().url, "fallback by URL");
        engine.rejectRestore = true;
        m.snapshot(call(), "p5");
        that(engine.last().restored == 1 && engine.last().done.contains("load"), "rejected blob falls back");
        engine.historySize = BrowserSessionManager.MAX_NAV_STATE + 1;
        m.trimMemory();
        m.snapshot(call(), "p1");
        eq(0, engine.last().restored, "oversized blob discarded");
        engine.last().url = "https://phone.tail1.ts.net/take";
        open();
        open();
        int created = engine.tabs.size();
        refused("protected_ui", () -> m.snapshot(call(), "p1"), "wake checks the saved address");
        eq(created, engine.tabs.size(), "no renderer opened for a forbidden address");
        eq(2, engine.peakLive, "test pool size honored");
        engine.last().url = "file:///blocked";
        open();
        open();
        refused("blocked_scheme", () -> m.snapshot(call(), "p7"), "blocked schemes stay blocked on wake");
    }

    private void sleepingClaims() throws Exception {
        for (String reason : List.of("navigation_failed", "stall", "protected_ui")) {
            restart();
            task = "";
            FakeTab first = open();
            if (reason.equals("protected_ui")) first.url = "https://phone.tail1.ts.net/take";
            for (int i = 1; i < 6; i++) open();
            that(first.closed, "oldest asleep");
            eq("p6", m.ownerStatus().page(), "ready status identifies the active tab");
            eq("p6", begin("viewer", "").page(), "direct claim defaults to active");
            that(world.jobs.isEmpty(), "no load of the oldest tab");
            m.ownerReturn("viewer", "p6", 0, soon());
            m.invite(call(), "p1");
            engine.rejectRestore = true;
            if (reason.equals("stall")) engine.duringLoad = () -> world.offset += BrowserSessionManager.WAKE_MS + 1;
            if (reason.equals("navigation_failed")) engine.failLoad = BrowserException.failed(reason, "failed");
            int created = engine.tabs.size();
            var claimed = begin("viewer", "p1");
            that(claimed.locked() && claimed.page().equals("p1"), "grant control before touching a sleeping tab");
            eq(created, engine.tabs.size(), "claim never waits for a load");
            world.drain();
            if (reason.equals("protected_ui")) eq(created, engine.tabs.size(), "policy refusal creates no renderer");
            that(m.ownerStatus().wakeFailed() && m.ownerStatus().locked(), "failed restore leaves owner in control");
            eq(6, m.ownerStatus().tabs().size(), "all original labels retained");
            m.ownerSelect("viewer", "p6", soon());
            m.trimMemory();
            engine.failLoad = BrowserException.failed("navigation_failed", "failed");
            m.ownerClose("viewer", "p6", soon());
            world.drain();
            var after = m.ownerStatus();
            that(after.locked() && after.wakeFailed() && after.tabs().size() == 5, "close kept failed successor");
            m.ownerReload("viewer", after.page(), soon());
            world.drain();
            if (reason.equals("protected_ui")) {
                that(m.ownerStatus().wakeFailed(), "reload cannot bypass address policy");
            } else {
                that(!m.ownerStatus().wakeFailed() && engine.last().frames != null, "reload without a first frame");
            }
            m.ownerSelect("viewer", "p1", soon());
            m.ownerReturn("viewer", "p1", 0, soon());
            world.drain();
            eq(5, m.tabs(call()).size(), "even a failed tab can be explicitly returned");
        }
    }

    private void sleepingDestinations() throws Exception {
        FakeTab first = open();
        first.url = URL + "x".repeat(8200);
        for (int i = 0; i < 5; i++) open();
        engine.rejectRestore = true;
        m.goTo(call(), "p1", URL + "/new");
        eq(List.of("load"), engine.last().done, "only the destination loaded");
        eq(URL + "/new", engine.last().url, "old overlong redirect does not block goto");
        long now = world.now();
        m.snapshot(new Call("agent", task, now + 15000, () -> false), "p2");
        that(engine.loadDeadline < now + 8000, "a cold snapshot keeps its operation budget");
        m.cdp(call(), "p4", "Page.navigate", URL + "/cdp", "{}");
        eq(0, engine.last().restored, "explicit DevTools navigation skips old address");
        that(!engine.last().done.contains("load"), "DevTools navigation does not precede itself with GET");
        begin("view", "p2");
        m.ownerGoTo("view", "p3", URL + "/owner", soon());
        eq(0, engine.last().restored, "owner goto does not restore the old entry");
        eq(List.of("load"), engine.last().done, "no GET of the old address");
    }

    private void popupLimits() throws Exception {
        FakeTab opener = open();
        for (int i = 0; i < BrowserSessionManager.MAX_AUTO_POPUPS; i++) {
            world.offset += 5001;
            if (i != 0 && i % BrowserSessionManager.MAX_AUTO_PER_OPENER == 0) {
                that(opener.popup(URL) == null, "a slow drip stops for this opener");
                opener = open();
            }
            that(opener.popup(URL) != null, "independent opener allowance");
        }
        opener = open();
        that(opener.popup(URL) == null, "automatic site tab cap");
        that(opener.popup(URL, true, true) != null, "a gesture can still sign in");
        m.close(call(), "p2");
        that(opener.popup(URL) != null, "a closed popup releases capacity");
        FakeTab other = open();
        world.offset += 5001;
        for (int i = 0; i < 3; i++) that(other.popup(URL, true, true) != null, "per-opener burst");
        FakeTab last = open();
        engine.duringOpen = () -> that(last.popup(URL, true, true) != null, "popup alongside a reserved slot");
        open();
        eq(4, engine.liveCount(), "reserved slots respected");
    }

    private void popupProtection() throws Exception {
        FakeTab opener = open();
        FakeTab middle = opener.popup(URL);
        FakeTab login = middle.popup(URL);
        m.snapshot(call(), "p3");
        m.trimMemory();
        that(!opener.closed && !middle.closed && !login.closed, "active opener chain pinned under pressure");
        open();
        m.snapshot(call(), "p3");
        open();
        that(!opener.closed && !middle.closed && !login.closed, "LRU skips all active ancestors");
        FakeTab pending = engine.last().popup(URL + "/pending", false, false);
        m.trimMemory();
        that(pending.closed, "evict before first commit");
        eq(URL + "/pending", m.snapshot(call(), "p6").location().url(), "kept requested popup address");
    }

    private void fullOpenerChain(int depth, String action) throws Exception {
        boolean nativeChain = action.equals("return") || action.equals("phone");
        boolean wake = action.equals("wake");
        if (wake) open(); // A separate tab will be asleep when the chain fills the pool.
        FakeTab tip = open();
        if (nativeChain) {
            begin(BrowserSessionManager.LOCAL, "p1");
            m.mount(turns, "p1", () -> true, soon());
            tip = engine.last();
        }
        String last = "p" + (depth + (wake ? 1 : 0));
        for (int i = 2; i <= depth; i++) {
            tip = tip.popup(URL);
            that(tip != null, "popup " + i + " admitted");
            if (!nativeChain) m.snapshot(call(), "p" + (i + (wake ? 1 : 0)));
        }
        int oldest = depth - 4 + (wake ? 1 : 0);
        if (!nativeChain) {
            // Make the furthest live ancestor more recent than the immediate opener.
            m.snapshot(call(), "p" + (oldest + 1));
            if (action.equals("display")) m.watch((w, h, data) -> {});
            m.snapshot(call(), last);
        }
        m.trimMemory();
        eq(4, engine.liveCount(), "pressure leaves all four members of the active chain live");
        switch (action) {
            case "open", "display" -> open();
            case "wake" -> {
                that(m.tabs(call()).get(0).sleeping(), "independent tab asleep");
                eq(URL, m.snapshot(call(), "p1").location().url(), "wake outside chain");
            }
            case "mount" -> {
                begin(BrowserSessionManager.LOCAL, last);
                m.mount(turns, last, () -> true, soon());
                that(m.localView().surface(), "mounted the selected tab");
            }
            case "return" -> {
                m.prepareReturn(turns, last, soon());
                m.ownerReturn(BrowserSessionManager.localSession(turns), last, turns, soon());
                eq(State.READY, state(), "all surfaces returned");
            }
            case "popup" -> that(tip.popup(URL) != null, "another popup fits");
            case "phone" -> m.localBlank(turns, () -> true, soon());
            case "remote" -> {
                begin("viewer", last);
                m.ownerOpen("viewer", URL, Mode.MOBILE, soon());
            }
            default -> throw new AssertionError(action);
        }
        var tabs = m.ownerStatus().tabs();
        String what = action + " at depth " + depth;
        boolean pinned = action.equals("display");
        eq(!pinned, tabs.get(oldest).sleeping(), "furthest ancestor, unless displayed: " + what);
        eq(pinned, tabs.get(oldest + 1).sleeping(), "next ancestor only if first displayed: " + what);
        that(!tabs.get(oldest + 2).sleeping() && !tabs.get(oldest + 3).sleeping(), "nearest pair live: " + what);
        // Replacement reserves a fourth slot, then closes the old renderer.
        boolean replaced = action.equals("mount") || action.equals("return");
        eq(replaced ? 3 : 4, engine.liveCount(), "pool size: " + what);
        that(engine.peakLive <= 4, "no extra live renderer: " + what);
    }

    private void uncommittedPopup() throws Exception {
        open();
        begin(BrowserSessionManager.LOCAL, "p1");
        m.mount(turns, "p1", () -> true, soon());
        String target = "https://bank.example/login";
        FakeTab popup = engine.last().popup(target, true, false);
        eq("p2", m.localView().page(), "native popup selected");
        eq("", m.localView().url(), "the requested URL cannot identify the initial blank document");
        eq("", m.ownerStatus().origin(), "owner status has no requested origin");
        eq("", m.tabOrigin("p2"), "tab sheet has no requested origin");
        popup.url = "about:blank#fragment";
        popup.listener.onDocument(popup, false);
        eq("", m.localView().url(), "a blank fragment is still blank");
        m.localBlank(turns, () -> true, soon());
        m.trimMemory();
        that(popup.closed, "popup asleep before first commit");
        eq("", m.tabOrigin("p2"), "sleep never promotes a request to a committed address");
        m.ownerSelect(BrowserSessionManager.localSession(turns), "p2", soon());
        eq("", m.localView().url(), "the sleeping popup still has no displayed address");
        m.mount(turns, "p2", () -> true, soon());
        eq(target, engine.last().url, "wake retries the checked target");
        eq(target, m.localView().url(), "now committed");
        eq("https://bank.example", m.tabOrigin("p2"), "now an origin");
        FakeTab child = engine.last().popup(target, true, false);
        child.url = URL;
        child.listener.onDocument(child, true);
        eq(URL, m.localView().url(), "redirect displays its own address");
        child.url = "about:blank";
        child.listener.onDocument(child, true);
        m.localBlank(turns, () -> true, soon());
        m.trimMemory();
        m.ownerSelect(BrowserSessionManager.localSession(turns), "p4", soon());
        m.mount(turns, "p4", () -> true, soon());
        eq("", engine.last().url, "an earlier popup request is gone after commit");
    }

    private void returnedSleepers() throws Exception {
        for (int i = 0; i < 6; i++) open();
        begin("viewer", "p1");
        m.ownerReturn("viewer", "p1", turns, soon());
        world.drain();
        engine.rejectRestore = true;
        for (String label : List.of("p1", "p2")) {
            engine.failLoad = BrowserException.failed("navigation_failed", "failed");
            refused("navigation_failed", () -> m.snapshot(call(), label), "failed wake after return");
            refused("snapshot_required", () -> m.reload(call(), label), "no input to the unseen document");
            refused("snapshot_required", () -> m.cdp(call(), label, "Page.navigate", URL, "{}"), "no DevTools exception");
        }
        int created = engine.tabs.size();
        m.close(call(), "p2");
        eq(created, engine.tabs.size(), "closing a returned sleeper does not wake it");
        refused("snapshot_required", () -> m.close(call(), "p6"), "a live returned tab stays guarded");
        refused("snapshot_required", () -> m.goTo(call(), "p6", URL), "no live navigation before snapshot");
        m.goTo(call(), "p1", URL + "/new");
        eq(List.of("load"), engine.last().done, "only load the replacement");
        refused("snapshot_required", () -> m.reload(call(), "p1"), "observe the new page before further input");
        eq(URL + "/new", m.snapshot(call(), "p1").location().url(), "agent can recover");
    }

    private void trimDuringOperation() throws Exception {
        open();
        FakeTab current = open();
        current.before = m::trimMemory;
        m.snapshot(call(), "p2");
        world.drain();
        eq(1, engine.liveCount(), "deferred trim after operation");
        open();
        world.paused = true;
        m.trimMemory();
        eq(2, engine.liveCount(), "no trim while paused");
        world.paused = false;
        m.resumeTrim();
        world.drain();
        eq(1, engine.liveCount(), "deferred trim on resume");
        FakeTab old = engine.last();
        open();
        CountDownLatch entered = new CountDownLatch(1);
        old.whileFlushing = () -> {
            entered.countDown();
            try { Thread.sleep(100); } catch (InterruptedException e) { throw new AssertionError(e); }
        };
        Thread trim = new Thread(m::trimMemory);
        trim.start();
        that(entered.await(1, java.util.concurrent.TimeUnit.SECONDS), "trim entered engine");
        m.snapshot(call(), "p4");
        trim.join();
        eq(1, engine.liveCount(), "agent waited for trim without a busy error");
    }

    private void closedWhileSleeping() throws Exception {
        FakeTab oldest = open();
        for (int i = 0; i < 3; i++) open();
        oldest.whileFlushing = oldest::close;
        open();
        oldest.listener.onClosed(oldest);
        eq(List.of("p2", "p3", "p4", "p5"), labels(m.tabs(call())), "no zombie from a concurrent close");
        eq(4, engine.liveCount(), "pool is still bounded");
    }

    private void sleepingOwners() throws Exception {
        for (int i = 0; i < 8; i++) open();
        begin("viewer", "p1");
        world.drain();
        eq(1, engine.last().restored, "remote takeover wakes selected tab");
        m.ownerSelect("viewer", "p2", soon());
        world.drain();
        FakeTab active = engine.last();
        eq(1, active.restored, "remote selection restores");
        m.ownerGoTo("viewer", "p3", URL + "/next", soon());
        that(!active.closed, "background navigation protects selected page");
        eq(URL + "/next", engine.last().url, "owner navigation on a sleeper");
        m.ownerDisconnect("viewer");
        begin(BrowserSessionManager.LOCAL, "p4");
        m.mount(turns, "p4", () -> true, soon());
        that(engine.last().surface() && engine.last().restored == 1, "local wake directly on a native surface");
        eq(4, engine.peakLive, "no extra renderer for owner");
        m.prepareReturn(turns, "p4", soon());
        m.ownerReturn(BrowserSessionManager.localSession(turns), "p4", turns, soon());
        refused("snapshot_required", () -> m.reload(call(), "p5"), "sleepers keep the owner handoff guard");
    }

    private void wakeInterrupted() throws Exception {
        FakeTab first = open();
        for (int i = 0; i < 4; i++) open();
        that(first.closed, "sleep before interruption");
        engine.duringOpen = m::interruptAgent;
        that(failure(() -> m.snapshot(call(), "p1")) != null, "interrupted wake is not published");
        that(engine.last().closed, "partially created renderer is closed");
        eq(5, m.tabs(call()).size(), "interruption preserves label");
        m.snapshot(call(), "p1");
        eq(1, engine.last().restored, "retry still has the history");
        engine.last().before = m::trimMemory;
        m.snapshot(call(), "p1");
        that(!engine.last().closed, "memory pressure cannot interrupt the operation");
    }

    private void sleepingPopup() throws Exception {
        FakeTab first = open();
        begin(BrowserSessionManager.LOCAL, "p1");
        m.mount(turns, "p1", () -> true, soon());
        String session = BrowserSessionManager.localSession(turns);
        FakeTab opener = engine.last();
        FakeTab popup = opener.popup(URL);
        opener.popup(URL);
        opener.popup(URL);
        that(opener.popup(URL) == null && opener.tabLimits == 1, "native popup feedback");
        m.localBlank(turns, () -> true, soon());
        m.localBlank(turns, () -> true, soon());
        m.localBlank(turns, () -> true, soon());
        that(first.closed && popup.closed, "surface popup slept after leaving its opener chain");
        m.ownerSelect(session, "p2", soon());
        m.mount(turns, "p2", () -> true, soon());
        TabInfo info = m.ownerStatus().tabs().get(1);
        that(info.agentUsed() && info.openedBy() == OpenedBy.SITE && info.opener().equals("p1"),
                "popup opener and warning survive");
        m.ownerClose(session, "p2", soon());
        m.mount(turns, "p1", () -> true, soon());
        eq("p1", m.localView().page(), "wake the sleeping opener");
        that(engine.last().surface() && engine.last().restored == 1, "restored opener history");
    }

    private void popupBurst() throws Exception {
        FakeTab first = open();
        for (int i = 0; i < 3; i++) open();
        first.after = () -> {
            for (int i = 0; i < 6; i++) {
                that((first.popup("https://pay.example/") != null) == (i < 3), "burst cut off after three");
            }
        };
        Receipt receipt = m.click(call(), "p1", BUY);
        eq(3, receipt.blockedPopups(), "the input counts blocked windows");
        eq(3, receipt.popups().size(), "OAuth windows fit a full pool");
        eq(3, m.summary(call()).blockedPopups(), "so does the task");
        eq(0, m.summary(call()).blockedPopups(), "once");
        that(!first.closed && engine.liveCount() == 4, "do not evict the executing opener");
        open();
        eq(8, m.tabs(call()).size(), "a manual open ignores the burst");
        world.offset += 5001;
        that(engine.last().popup(URL) != null, "window expires");
    }

    private void popups() throws Exception {
        FakeTab first = open();
        first.after = () -> first.popup("https://login.example/");
        Receipt receipt = m.click(call(), "p1", BUY);
        TabInfo popup = new TabInfo("p2", OpenedBy.SITE, "p1", "", true, false);
        eq(List.of(popup), receipt.popups(), "the window an input opened");
        eq(List.of("p2"), m.summary(call()).newPages(), "new");
        eq(List.of(), m.summary(call()).newPages(), "only once");
        eq(List.of(new TabInfo("p1", OpenedBy.AGENT, null, "", true, false), popup), m.tabs(call()), "both");
        m.click(call(), "p1", BUY);
        eq(2L, count(first, "click Buy"), "a window does not take over calls to the page");

        engine.last().popup("https://help.example/");
        eq(new TabInfo("p3", OpenedBy.SITE, "p2", "", true, false), m.tabs(call()).get(2), "a window's window");
        that(m.click(call(), "p1", BUY).popups().isEmpty(), "is not the first page's");
        FakeTab p2 = engine.tabs.get(1);
        p2.listener.onClosed(p2);
        eq(List.of("p1", "p3"), labels(m.tabs(call())), "a window may close itself");
        refused("page_not_found", () -> m.snapshot(call(), "p2"), "and is gone");
        m.release(call());
        that(engine.tabs.get(0).closed && engine.tabs.get(2).closed, "release closes windows too");
        that(first.popup("https://late.example/") == null, "a closed page opens nothing");
    }

    private void remotePopups() throws Exception {
        FakeTab first = open();
        begin("viewer", "p1");
        first.picture("opener");
        OwnerFrame initial = m.ownerFrame("viewer", 0, soon());
        eq("p1", initial.page(), "remote viewer starts on opener");
        long tabsBefore = m.ownerStatus().tabsVersion();

        // An automatic background popup stays in the tab list without hijacking the view.
        FakeTab auto = first.popup("https://ads.example/", false, true);
        that(auto != null, "automatic popup admitted");
        eq("p1", m.ownerStatus().page(), "automatic popup does not hijack remote view");
        that(first.frames != null && auto.frames == null, "frame stream stays on opener");
        that(m.ownerStatus().tabsVersion() > tabsBefore, "tab inventory version bumps");

        // A user-gesture popup (such as Google OAuth) takes the remote view immediately.
        FakeTab oauth = first.popup("https://accounts.example/oauth", true, true);
        that(oauth != null, "gesture popup admitted");
        eq("p3", m.ownerStatus().page(), "gesture popup becomes active remote page");
        eq(null, first.frames, "opener frame listener detached");
        that(oauth.frames != null, "popup frame listener attached");
        oauth.picture("signin");
        OwnerFrame popupFrame = m.ownerFrame("viewer", initial.id(), soon());
        eq("p3", popupFrame.page(), "stream delivers popup frame");
        eq("https://accounts.example", popupFrame.origin(), "stream reports popup origin");
        eq("signin", new String(popupFrame.image().bytes()), "popup pixels arrive");

        // Closing the popup mid-flight before input dispatch also normalizes to stale_input.
        oauth.closed = true;
        refused("stale_input", () -> m.ownerInput("viewer", "p3", popupFrame.document(), 1,
                OwnerInput.touch(Phase.UP, 10, 10, 0), soon()), "mid-flight page_closed is stale_input");
        oauth.closed = false;
        // Closing the popup returns the remote viewer back to its opener.
        oauth.listener.onClosed(oauth);
        eq("p1", m.ownerStatus().page(), "closing popup returns remote view to opener");
        that(first.frames != null, "opener frame listener re-attached");
        // An in-flight input targeting the just-closed popup is stale_input, not a fatal disconnect.
        refused("stale_input", () -> m.ownerInput("viewer", "p3", popupFrame.document(), 2,
                OwnerInput.touch(Phase.UP, 10, 10, 0), soon()), "closed popup input is stale_input");
        first.picture("signed-in");
        OwnerFrame back = m.ownerFrame("viewer", popupFrame.id(), soon());
        eq("p1", back.page(), "stream resumes opener frames");
        eq("signed-in", new String(back.image().bytes()), "opener pixels arrive");

        // Concurrent ownerSelect back to p1 while addPopup is swapping listeners cannot leave p1 detached.
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread switcher = new Thread(() -> {
            started.countDown();
            try {
                m.ownerSelect("viewer", "p1", soon());
            } catch (Throwable t) {
                error.set(t);
            }
        });
        first.onListen = () -> {
            switcher.start();
            try {
                that(started.await(2, TimeUnit.SECONDS), "switcher started");
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        FakeTab raced = first.popup("https://accounts.example/raced", true, true);
        that(raced != null, "second gesture popup admitted");
        switcher.join(2_000);
        eq(null, error.get(), "concurrent ownerSelect succeeded");
        eq("p1", m.ownerStatus().page(), "owner selection won");
        that(first.frames != null && raced.frames == null, "frame listener matches final selection");

        // Concurrent freezeOwner (disconnect) while addPopup is installing a listener cannot leave it attached.
        world.offset += 5001;
        first.onListen = () -> {
            try {
                m.ownerDisconnect("viewer");
            } catch (BrowserException e) {
                throw new AssertionError(e);
            }
        };
        FakeTab frozen = first.popup("https://accounts.example/frozen", true, true);
        that(frozen != null, "popup admitted before disconnect");
        eq(State.DISCONNECTED, state(), "viewer disconnected during popup switch");
        eq(null, first.frames, "opener detached after disconnect");
        eq(null, frozen.frames, "popup listener cleared after concurrent freezeOwner");
    }

    private static long count(FakeTab tab, String what) {
        return tab.done.stream().filter(what::equals).count();
    }

    private void labels() throws Exception {
        open();
        open();
        m.close(call(), "p2");
        that(engine.last().closed, "closed");
        open();
        eq(List.of("p1", "p3"), labels(m.tabs(call())), "a closed label is never used again");
        m.close(call(), "p1");
        m.close(call(), "p3");
        eq(State.READY, state(), "a task without tabs is still a task");
        open();
        eq(List.of("p4"), labels(m.tabs(call())), "not even then");
        for (String label : new String[] {"p1", "p9", "", "P4", "4"}) {
            refused("page_not_found", () -> m.snapshot(call(), label), "no such page: " + label);
        }
    }

    private void references() throws Exception {
        FakeTab tab = open();
        PageView first = m.snapshot(call(), "p1");
        PageView second = m.snapshot(call(), "p1");
        that(!ref(first, "Buy").equals(ref(second, "Buy")), "a reference is never given twice");
        stale(first, "an older snapshot");
        String found = m.find(call(), "p1", BUY).nodes().get(0).ref();
        m.click(call(), "p1", Target.ref(ref(second, "Buy")));
        m.click(call(), "p1", Target.ref(found));
        eq(2L, count(tab, "click Buy"), "finding something keeps the snapshot good");

        PageView seen = m.snapshot(call(), "p1");
        refused("stale_ref", () -> m.click(call(), "p1", Target.ref(found)), "but not the other way round");
        m.goTo(call(), "p1", "https://shop.example/2");
        stale(seen, "after a navigation");
        seen = m.snapshot(call(), "p1");
        m.back(call(), "p1");
        stale(seen, "after going back");
        seen = m.snapshot(call(), "p1");
        m.reload(call(), "p1");
        stale(seen, "after a reload");
        seen = m.snapshot(call(), "p1");
        m.resize(call(), "p1", Mode.MOBILE);
        stale(seen, "after another size");
        seen = m.snapshot(call(), "p1");
        tab.listener.onDocument(tab, true);
        stale(seen, "after the page went elsewhere by itself");
        seen = m.snapshot(call(), "p1");
        tab.listener.onDocument(tab, false);
        stale(seen, "after the page changed its address");

        seen = m.snapshot(call(), "p1");
        tab.nodes.remove(1);
        stale(seen, "after the element is gone");
        open();
        String other = ref(m.snapshot(call(), "p2"), "Buy");
        refused("stale_ref", () -> m.click(call(), "p1", Target.ref(other)), "a reference of another page");
        for (String bad : new String[] {"@", "21", "@x", "@-1", "@0", "@01", "@１", "@99999999999", ""}) {
            refused("invalid_args", () -> m.click(call(), "p1", Target.ref(bad)), "not a reference: " + bad);
        }
        refused("stale_ref", () -> m.click(call(), "p1", Target.ref("@999")), "one that was never given");
        eq(2L, count(tab, "click Buy"), "none of these clicked");

        // The page is replaced while it is being read.
        PageView old = m.snapshot(call(), "p2");
        FakeTab two = engine.last();
        two.before = () -> two.listener.onDocument(two, true);
        PageView fresh = m.snapshot(call(), "p2");
        stale(old, "p2", "read again");
        m.click(call(), "p2", Target.ref(ref(fresh, "Buy")));
    }

    private void stale(PageView seen, String what) {
        stale(seen, "p1", what);
    }

    private void stale(PageView seen, String page, String what) {
        refused("stale_ref", () -> m.click(call(), page, Target.ref(ref(seen, "Buy"))), what);
    }

    private void paste() throws Exception {
        FakeTab tab = open();
        Target target = Target.ref(ref(m.snapshot(call(), "p1"), "Search"));
        tab.sensitive = true;
        refused("sensitive_field", () -> m.paste(call(), "p1", target), "protected target");
        refused("sensitive_field", () -> m.paste(call(), "p1", null), "protected focus");
        refused("stale_ref", () -> m.paste(call(), "p1", Target.ref("@999")), "invalid ref");
        refused("task_not_found", () -> m.paste(call("other", task), "p1", null), "wrong client");
        tab.url = "https://phone.tail1.ts.net/take";
        refused("protected_ui", () -> m.paste(call(), "p1", null), "own site");
        tab.url = URL;
        eq(0, world.reads, "checks happen before accessing the clipboard");
        world.guarded = false;
        m.paste(call(), "p1", target);
        m.paste(call(), "p1", null);
        eq(2, world.reads, "one read per paste");

        world.duringRead = () -> world.guarded = true;
        refused("clipboard_protected", () -> m.paste(call(), "p1", null), "guard enabled during read");
        tab.sensitive = false;
        world.duringRead = () -> world.paused = true;
        refused("paused", () -> m.paste(call(), "p1", null), "paused during read");
        world.paused = false;
        world.duringRead = () -> tab.url = "http://127.0.0.1/";
        refused("blocked_address", () -> m.paste(call(), "p1", target), "address changed during read");
        tab.url = URL;
        world.duringRead = () -> tab.listener.onDocument(tab, true);
        refused("stale_ref", () -> m.paste(call(), "p1", target), "navigation during read");
        world.duringRead = () -> m.revoked("agent");
        refused("request_cancelled", () -> m.paste(call(), "p1", null), "revoked during read");
        eq(List.of("load", "paste Search", "paste focused"), tab.done, "no input after a refusal");
    }

    private void targets() throws Exception {
        FakeTab tab = open();
        refused("no_match", () -> m.click(call(), "p1", Target.named("button", "Sell")), "nothing matches");
        tab.put("button", "Buy", true);
        refused("ambiguous_selector", () -> m.click(call(), "p1", BUY), "two match by name");
        refused("ambiguous_selector", () -> m.type(call(), "p1", Target.css("button"), "x"), "two match by selector");
        refused("ambiguous_selector", () -> m.readField(call(), "p1", BUY), "reading needs one as well");
        eq(List.of("load"), tab.done, "none was guessed");
        PageView both = m.find(call(), "p1", BUY);
        eq(2, both.nodes().size(), "find lists them");
        m.click(call(), "p1", Target.ref(both.nodes().get(1).ref()));
        eq(1L, count(tab, "click Buy"), "and one can be named");
        for (int i = 0; i < 60; i++) tab.put("link", "More", true);
        PageView many = m.find(call(), "p1", Target.named("link", "More"));
        that(many.truncated() && many.nodes().size() == BrowserSessionManager.MAX_MATCHES, "a long list is cut and says so");
        refused("invalid_args", () -> m.type(call(), "p1", BUY, "x".repeat(10_001)), "too much text");
    }

    private void retainedTabsStayPrivate() throws Exception {
        open();
        begin("viewer", "");
        m.ownerOpen("viewer", "https://shop.example/", Mode.MOBILE, soon());
        FakeTab retained = engine.last();
        m.ownerReturn("viewer", "p2", 0, soon());
        m.release(call());
        that(m.status("next").busy(), "only the owner may close a retained page");
        refused("busy", () -> m.open(call("next", ""), URL, Mode.DESKTOP), "new client cannot replace a live page");
        that(!retained.closed, "private tab remains alive");
        m.ownerEnd("", 0);
        m.open(call("next", ""), URL, Mode.DESKTOP);
    }

    private void lateOpen() throws Exception {
        Call old = call("old", "");
        m.revoked(null, 2);
        refused("task_not_found", () -> m.open(old, URL, Mode.DESKTOP), "late initial open");
        m.revoked("old", 2);
        refused("task_not_found", () -> m.open(new Call("old", "", soon(), () -> false, 2), URL, Mode.DESKTOP),
                "single-client revoke");
        m.open(new Call("other", "", soon(), () -> false, 2), URL, Mode.DESKTOP);
        m.revoked(null, 2);
        that(m.status("other").task() != null, "duplicate confirmation cannot revoke a newer pairing");
    }

    private void expiry() throws Exception {
        FakeTab first = open();
        world.offset += 590_000;
        m.expireIdle();
        eq(State.READY, state(), "still held");
        m.touch(call());
        world.offset += 590_000;
        m.expireIdle();
        eq(State.READY, state(), "active mixed run still owns the task after ten minutes");
        refused("task_not_found", () -> m.touch(call("other", task)), "another client cannot extend the task");
        m.invite(call(), "p1");
        world.offset += 700_000;
        m.expireIdle();
        eq(State.WAITING, state(), "invite suspends timeout");
        begin("owner", "p1");
        world.offset += 700_000;
        m.expireIdle();
        eq(State.OWNER, state(), "owner never times out");
        m.ownerReturn("owner", "p1", 0, soon());
        world.offset += 600_001;
        m.expireIdle();
        that(first.closed && state() == State.IDLE, "idle task closed");
        m.open(call("other", ""), URL, Mode.DESKTOP);
    }

    private void agentUseFollowsTabs() throws Exception {
        open();
        begin("viewer", "p1");
        m.ownerOpen("viewer", URL, Mode.MOBILE, soon());
        FakeTab clean = engine.last();
        clean.popup(URL);
        that(!m.ownerStatus().tabs().get(2).agentUsed(), "a clean tab's popup starts clean");
        m.ownerClose("viewer", "p3", soon());
        m.ownerReturn("viewer", "p2", 0, soon());
        that(!m.ownerStatus().tabs().get(1).agentUsed(), "return alone is not agent use");
        m.snapshot(call(), "p2");
        that(m.ownerStatus().tabs().get(1).agentUsed(), "the agent observed the owner's tab");
        m.evaluate(call(), "p2", "1", null);
        clean.popup(URL);
        that(m.ownerStatus().tabs().get(2).agentUsed(), "a popup inherits use of its owner-opened tab");
        m.release(call());
        that(m.ownerStatus().tabs().get(0).agentUsed(), "release preserves use on a retained tab");
    }

    private void ownerTabs() throws Exception {
        FakeTab mine = open();
        begin("viewer", "");
        m.ownerOpen("viewer", "https://bank.example/", Mode.MOBILE, soon());
        eq("p2", m.ownerStatus().page(), "the owner's tab is in view");
        m.ownerReturn("viewer", "p1", 0, soon());
        TabInfo owners = new TabInfo("p2", OpenedBy.OWNER, null, "", false, false);
        eq(owners, m.tabs(call()).get(1), "the agent sees whose it is");
        m.snapshot(call(), "p2");
        refused("owner_tab", () -> m.close(call(), "p2"), "an agent cannot close it");
        that(!engine.last().closed, "still open");

        eq(1, m.release(call()), "release leaves it");
        that(mine.closed && !engine.last().closed, "and closes the rest");
        eq(State.OWNER_TABS, state(), "until the owner decides");
        refused("task_not_found", () -> m.snapshot(call(), "p2"), "the agent's task is over");
        eq("p2", m.ownerStatus().page(), "owner sees the origin of the selected tab before claiming");
        refused("busy", () -> m.clearProfile(), "nor a cleared profile");
        begin("viewer", "");
        refused("no_agent", () -> m.ownerReturn("viewer", "p2", 0, soon()), "there is nobody to return it to");
        m.ownerClose("viewer", "p2", soon());
        eq(State.OWNER, state(), "the owner still has control");
        m.ownerEnd("viewer", 0);
        eq(State.IDLE, state(), "done");
        task = "";
        open();
    }

    private void takeover() throws Exception {
        FakeTab tab = open();
        PageView seen = m.snapshot(call(), "p1");
        tab.picture("before");
        CountDownLatch reading = new CountDownLatch(1);
        AtomicReference<BrowserException> late = new AtomicReference<>();
        tab.before = () -> {
            reading.countDown();
            // Longer than the owner takes to claim control.
            while (state() != State.WAITING) Thread.onSpinWait();
        };
        Thread agent = new Thread(() -> late.set(failure(() -> m.snapshot(call(), "p1"))));
        agent.start();
        that(reading.await(5, TimeUnit.SECONDS), "a call is running");
        eq(State.OWNER, begin("viewer", "").state(), "the owner has control");
        agent.join(5_000);
        eq("waiting_for_owner", late.get() == null ? "a result" : late.get().code, "its result is not handed over");

        that(world.saved.locked(), "from now on the profile is closed to agents");
        for (Step step : List.<Step>of(() -> m.snapshot(call(), "p1"), () -> m.tabs(call()), () -> m.summary(call()),
                () -> m.find(call(), "p1", BUY), () -> m.readField(call(), "p1", BUY), () -> m.click(call(), "p1", BUY),
                () -> m.type(call(), "p1", BUY, "x"), () -> m.scroll(call(), "p1", true, null),
                () -> m.goTo(call(), "p1", URL), () -> m.close(call(), "p1"), () -> m.screenshot(call(), "p1", false),
                () -> m.waitFor(call(), "p1", BUY, true, 100), () -> m.release(call()), () -> m.invite(call(), "p1"))) {
            refused("owner_control", step, "no agent call works");
        }
        refused("owner_control", () -> m.open(call(), URL, Mode.DESKTOP), "nor another tab");
        BrowserSessionManager.Status status = m.status("agent");
        that(status.state() == State.OWNER && status.task() == null, "the status names the state and no more");
        eq(List.of("load"), tab.done, "nothing reached the page");

        tab.picture("one");
        OwnerFrame frame = m.ownerFrame("viewer", 0, soon());
        eq("one", new String(frame.image().bytes()), "the first picture is from now, not from before");
        eq("https://shop.example", frame.origin(), "whose page it is");
        eq(null, m.ownerFrame("viewer", frame.id(), world.now() + 50), "nothing newer");
        refused("owner_control", () -> m.ownerFrame("another", 0, soon()), "one viewer only");
        refused("owner_control", () -> m.ownerReturn("another", "p1", 0, soon()), "nobody else returns it");
        refused("page_not_found", () -> m.ownerReturn("viewer", "p7", 0, soon()), "a page has to be named");

        m.ownerReturn("viewer", "p1", 0, soon());
        that(!world.saved.locked(), "returned");
        eq(null, tab.frames, "no more pictures");
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "the viewer is out");
        eq("p1", m.summary(call()).returnedPage(), "the page the owner handed back");
        refused("snapshot_required", () -> m.click(call(), "p1", BUY), "look first");
        refused("snapshot_required", () -> m.goTo(call(), "p1", URL), "before anything");
        stale(m.snapshot(call(), "p1"), seen);
        m.click(call(), "p1", BUY);
        eq(null, m.summary(call()).returnedPage(), "said until it was looked at");
    }

    private void stale(PageView fresh, PageView old) {
        stale(old, "references from before the owner's turn");
        that(!ref(fresh, "Buy").equals(ref(old, "Buy")), "new ones are new");
    }

    private void takeoverDuringEvaluation() throws Exception {
        FakeTab tab = open();
        CountDownLatch sent = new CountDownLatch(1);
        AtomicReference<BrowserException> interrupted = new AtomicReference<>();
        tab.after = () -> {
            sent.countDown();
            while (state() == State.READY) Thread.onSpinWait();
        };
        Thread agent = new Thread(() -> interrupted.set(failure(() ->
                evaluate("new Promise(resolve => setTimeout(resolve, 2500))"))));
        agent.start();
        that(sent.await(5, TimeUnit.SECONDS), "evaluate has been dispatched");
        BrowserSessionManager.OwnerStatus claimed = begin("viewer", "p1");
        agent.join(5_000);
        eq(BrowserException.Outcome.UNKNOWN, interrupted.get().outcome, "evaluation interrupted after dispatch");
        eq(State.OWNER, claimed.state(), "takeover succeeds");
        eq("p1", claimed.page(), "the original page remains selected");
        that(!tab.closed && tab.frames != null, "the interrupted tab still supplies owner frames");
    }

    private void takeoverDuringAnInput() throws Exception {
        FakeTab tab = open();
        // Claimed right after the click went out: it cannot be called unsent.
        tab.after = () -> {
            try {
                m.ownerInvite("");
            } catch (BrowserException e) {
                throw new AssertionError(e);
            }
        };
        BrowserException e = failure(() -> m.click(call(), "p1", BUY));
        eq(BrowserException.Outcome.UNKNOWN, e.outcome, "the input may have arrived");
        eq("waiting_for_owner", e.code, "and why");
        tab.before = () -> { };
        m.inviteEnded();
        task = "";

        FakeTab next = open();
        next.before = m::freeze;
        e = failure(() -> m.click(call(), "p1", BUY));
        eq(BrowserException.Outcome.NOT_SENT, e.outcome, "stopped before the input went out");
        eq(List.of("load"), next.done, "and nothing did");
    }

    private void invitation() throws Exception {
        open();
        refused("page_not_found", () -> m.invite(call(), "p5"), "a page that is not there");
        m.invite(call(), "p1");
        eq(State.WAITING, state(), "waiting");
        refused("waiting_for_owner", () -> m.snapshot(call(), "p1"), "the agent waits");
        that(!world.saved.locked(), "but nobody has claimed anything");
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "no picture before the owner confirms");
        eq(null, engine.last().frames, "not even drawn");
        m.inviteEnded();
        eq(State.IDLE, state(), "an invitation nobody took ends the task");
        that(engine.last().closed, "with its tabs");
        refused("task_not_found", () -> m.inviteEnded(), "once");
        refused("task_not_found", () -> begin("viewer", ""), "there is nothing left to take over");
        task = "";
        open();
        m.invite(call(), "p1");
        eq("p1", begin("viewer", "").page(), "the page the agent asked about");
    }

    private void ownerInput() throws Exception {
        FakeTab tab = open();
        begin("viewer", "p1");
        tab.picture("a");
        long document = m.ownerFrame("viewer", 0, soon()).document();
        OwnerInput tap = OwnerInput.touch(Phase.DOWN, 10, 20, 0);
        m.ownerInput("viewer", "p1", document, 1, tap, soon());
        m.ownerInput("viewer", "p1", document, 2, OwnerInput.compose("ㅎ"), soon());
        m.ownerInput("viewer", "p1", document, 3, OwnerInput.commit("한"), soon());
        eq(List.of("load", "owner TOUCH", "owner COMPOSE", "owner COMMIT"), tab.done, "delivered in order");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 3, tap, soon()), "never twice");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 2, tap, soon()), "nor late");
        refused("owner_control", () -> m.ownerInput("other", "p1", document, 4, tap, soon()), "nor from another");

        tab.listener.onDocument(tab, false);
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 5, tap, soon()),
                "a tap is for what was seen");
        m.ownerInput("viewer", "p1", document, 6, OwnerInput.commit("글"), soon());
        tab.listener.onDocument(tab, true);
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document, 7, OwnerInput.commit("pw"), soon()),
                "typed text never lands in the next page");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", document + 99, 8, OwnerInput.key(Key.ENTER), soon()),
                "nor in one that never was");
        tab.picture("b");
        long now = m.ownerFrame("viewer", 0, soon()).document();
        that(now != document, "the picture says which page it is of");
        m.ownerInput("viewer", "p1", now, 9, tap, soon());
        eq(6, tab.done.size(), "each once");

        tab.after = m::freeze;
        BrowserException e = failure(() -> m.ownerInput("viewer", "p1", now, 10, tap, soon()));
        eq(BrowserException.Outcome.UNKNOWN, e.outcome, "interrupted after it was sent");
        eq("OwnerInput[COMMIT]", OwnerInput.commit("secret").toString(), "typed text stays out of logs");
    }

    private void ownerPages() throws Exception {
        FakeTab first = open();
        begin("viewer", "");
        FakeTab popup = first.popup("https://login.example/");
        first.picture("opener");
        m.ownerSelect("viewer", "p2", soon());
        eq(null, first.frames, "one page in view");
        first.picture("unseen");
        popup.picture("popup");
        OwnerFrame frame = m.ownerFrame("viewer", 0, soon());
        eq("p2", frame.page(), "the window");
        eq("https://login.example", frame.origin(), "with its own origin");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", 1, 1, OwnerInput.key(Key.TAB), soon()),
                "only the page in view gets input");
        popup.listener.onClosed(popup);
        eq("p1", m.ownerStatus().page(), "a finished sign-in leads back to its opener");
        first.picture("back");
        eq("back", new String(m.ownerFrame("viewer", frame.id(), soon()).image().bytes()), "which is drawn again");
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        m.ownerClose("viewer", "p5", soon());
        refused("protected_ui", () -> m.ownerGoTo("viewer", "p1", "https://phone.tail1.ts.net/manage", soon()),
                "the owner's pages have no place here either");
        m.ownerGoTo("viewer", "p1", "https://shop.example/x", soon());
        m.ownerBack("viewer", "p1", soon());
        m.ownerReload("viewer", "p1", soon());
        eq(Mode.MOBILE, m.ownerResize("viewer", "p1", Mode.MOBILE, soon()) == null ? null : first.mode, "resized");
        m.ownerClose("viewer", "p1", soon());
        that(first.closed, "the owner closes any tab");
        eq(List.of("p3", "p4"), labels(m.ownerStatus().tabs()), "labels go on");
    }

    private void disconnect() throws Exception {
        FakeTab tab = open();
        begin("viewer", "");
        tab.picture("a");
        m.ownerDisconnect("viewer");
        eq(State.DISCONNECTED, state(), "nobody has it");
        eq(null, tab.frames, "nothing is drawn");
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "the connection is over");
        refused("owner_control", () -> m.ownerInput("viewer", "p1", 1, 1, OwnerInput.key(Key.ENTER), soon()), "for input too");
        refused("owner_control", () -> m.ownerReturn("viewer", "p1", 0, soon()), "and cannot return it");
        refused("owner_control", () -> m.snapshot(call(), "p1"), "the agent does not get it by default");
        that(world.saved.locked(), "still locked");
        begin("second", "");
        tab.picture("b");
        eq("b", new String(m.ownerFrame("second", 0, soon()).image().bytes()), "no old picture");
        m.freeze();
        eq(State.DISCONNECTED, state(), "pause and revocation end the connection");
        begin("third", "");
        AtomicReference<BrowserException> waiting = new AtomicReference<>();
        Thread viewer = new Thread(() -> waiting.set(failure(() -> m.ownerFrame("third", 1_000, soon()))));
        viewer.start();
        while (viewer.getState() != Thread.State.TIMED_WAITING) Thread.sleep(5);
        m.freeze();
        viewer.join(5_000);
        eq("owner_control", waiting.get() == null ? "nothing" : waiting.get().code, "a waiting viewer is told at once");
    }

    private void endAllowsAnotherClient() throws Exception {
        FakeTab tab = open();
        begin("viewer", "");
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        refused("owner_control", () -> m.ownerEnd("another", 0), "not by another viewer");
        BrowserSessionManager.OwnerStatus after = m.ownerEnd("viewer", 0);
        that(tab.closed && engine.last().closed, "every tab is closed");
        that(after.state() == State.IDLE && !after.locked(), "the turn is over");
        refused("task_not_found", () -> m.tabs(call()), "old task ended");
        restart();
        String next = m.open(call("other", ""), URL, Mode.DESKTOP).task();
        that(!next.equals(task), "a different client obtains a new task");
        eq("managed-1", engine.profiles.get(0), "site data stays until cleared");
        m.ownerEnd("", 0);
        that(!world.saved.locked(), "local stop allows a new task too");
    }

    private void crashDuringOwnerControl() throws Exception {
        open();
        begin("viewer", "");
        restart();
        eq(State.IDLE, state(), "the tabs are lost");
        refused("owner_control", () -> m.open(call("agent", ""), URL, Mode.DESKTOP), "but control never went back");
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "the task does not come back");
    }

    private void clearing() throws Exception {
        open();
        refused("busy", () -> m.clearProfile(), "not while it is used");
        m.ownerEnd("", 0);
        BrowserSessionManager.OwnerStatus cleared = m.clearProfile();
        eq(List.of("managed-1"), engine.deleted, "the old data go");
        that(!cleared.locked() && !cleared.used() && cleared.client().isEmpty(), "the client may start afresh");
        task = "";
        open();
        eq("managed-2", engine.last() == null ? "" : engine.profiles.get(engine.profiles.size() - 1), "in a new profile");
        m.release(call());
        m.clearProfile();
        m.open(call("other", ""), URL, Mode.DESKTOP);
        eq("managed-3", engine.profiles.get(engine.profiles.size() - 1), "never a name again");
    }

    private void unavailable() throws Exception {
        m = new BrowserSessionManager(new UnavailableBrowserEngine("android_version"), world);
        BrowserSessionManager.Status status = m.status("agent");
        that(!status.available() && status.reason().equals("android_version"), "Android 9 says why");
        BrowserException e = failure(() -> m.open(call(), URL, Mode.DESKTOP));
        eq("browser_unavailable", e.code, "and opens nothing");
        that(e.getMessage().contains("Android 10"), "with the version it takes");
        eq(State.IDLE, state(), "no task is left");
        that(!world.saved.used(), "and nothing counts as used");
        m.clearProfile();
        engine.availability = new Availability(false, "engine_failed");
        m = new BrowserSessionManager(engine, world);
        refused("browser_unavailable", () -> m.open(call(), URL, Mode.DESKTOP), "nor when the engine failed");
    }

    private void addresses() throws Exception {
        String[][] cases = {{"https://phone.tail1.ts.net/manage", "protected_ui"},
                {"http://127.0.0.1:18787/", "blocked_address"}, {"file:///data/", "blocked_scheme"},
                {"javascript:alert(1)", "blocked_scheme"}, {"shop.example", "invalid_url"}};
        for (String[] each : cases) {
            refused(each[1], () -> m.open(call(), each[0], Mode.DESKTOP), each[0]);
        }
        eq(0, engine.starts, "refused before anything starts");
        eq(State.IDLE, state(), "and no task is left");
        FakeTab tab = open();
        for (String[] each : cases) refused(each[1], () -> m.goTo(call(), "p1", each[0]), each[0]);
        eq(List.of("load"), tab.done, "the page stays");
        eq("protected_ui", engine.policy.refusal("https://phone.tail1.ts.net/approve/1", true), "links and redirects");
        eq("protected_ui", engine.policy.refusal("https://phone.tail1.ts.net/x.png", false), "and what pages load");
        eq("blocked_address", engine.policy.refusal("ws://localhost:9222/", false), "sockets as well");
        eq(null, engine.policy.refusal("https://cdn.example/a.js", false), "the rest is allowed");
    }

    private void pause() throws Exception {
        FakeTab tab = open();
        PageView seen = m.snapshot(call(), "p1");
        world.paused = true;
        m.freeze();
        for (Step step : List.<Step>of(() -> m.snapshot(call(), "p1"), () -> m.click(call(), "p1", BUY),
                () -> m.open(call(), URL, Mode.DESKTOP), () -> m.tabs(call()), () -> m.release(call()),
                () -> begin("viewer", ""))) {
            refused("paused", step, "nothing works while paused");
        }
        world.paused = false;
        m.click(call(), "p1", Target.ref(ref(seen, "Buy")));
        eq(1L, count(tab, "click Buy"), "the task goes on after a resume");

        // Paused and resumed again while a click was on its way.
        tab.before = m::freeze;
        refused("request_cancelled", () -> m.click(call(), "p1", BUY), "what was running does not");
        Call old = new Call("agent", task, soon(), () -> true);
        refused("paused", () -> m.click(old, "p1", BUY), "nor what arrived before the pause");
        eq(1L, count(tab, "click Buy"), "neither clicked");

        begin("viewer", "");
        world.paused = true;
        m.freeze();
        refused("paused", () -> m.ownerFrame("viewer", 0, soon()), "a pause stops the owner's viewer too");
        world.paused = false;
        refused("owner_control", () -> m.ownerFrame("viewer", 0, soon()), "a resume brings back no handoff");
        m.ownerEnd("", 0);
        that(!world.saved.locked(), "local end clears the owner hold");

        task = "";
        engine.duringLoad = () -> {
            world.paused = true;
            m.freeze();
        };
        refused("paused", this::open, "paused while the first page loads");
        world.paused = false;
        eq(State.IDLE, state(), "leaves no task that nobody knows");
        that(engine.last().closed, "and no tab");
        task = "";
        open();
    }

    private void failedLoads() throws Exception {
        engine.failLoad = BrowserException.failed("navigation_failed", "no");
        refused("navigation_failed", this::open, "the first page does not load");
        eq(State.IDLE, state(), "no task");
        that(engine.last().closed, "no tab");
        task = "";
        open();
        engine.failLoad = BrowserException.failed("navigation_failed", "no");
        refused("navigation_failed", this::open, "the second one");
        eq(List.of("p1"), labels(m.tabs(call())), "costs only its own tab");
        engine.failLoad = BrowserException.failed("navigation_failed", "no");
        refused("navigation_failed", () -> m.goTo(call(), "p1", URL), "a failed address");
        eq(List.of("p1"), labels(m.tabs(call())), "keeps the tab");
        open();
        eq(List.of("p1", "p3"), labels(m.tabs(call())), "a failed tab's label is used up");
    }

    private void revocation() throws Exception {
        FakeTab tab = open();
        m.revoked("other");
        m.snapshot(call(), "p1");
        m.revoked("agent");
        that(tab.closed && state() == State.IDLE, "the task ends");
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "at once");
        String next = m.open(call("next", ""), URL, Mode.DESKTOP).task();
        m.release(call("next", next));
        restart();
        task = "";
        open();
        begin("viewer", "");
        m.ownerOpen("viewer", URL, Mode.DESKTOP, soon());
        FakeTab owners = engine.last();
        m.freeze();
        m.revoked(null);
        that(!owners.closed, "what the owner has open stays");
        eq(State.DISCONNECTED, state(), "for the owner to see again");
        begin("viewer", "");
        refused("no_agent", () -> m.ownerReturn("viewer", "p1", 0, soon()), "but not to return");
        m.ownerEnd("viewer", 0);
        eq(State.IDLE, state(), "only to end");
        m.revoked(null);
    }

    private void fullStorage() throws Exception {
        world.full = true;
        refused("storage_error", this::open, "recording use of site data must succeed");
        world.full = false;
        FakeTab tab = open();
        world.full = true;
        refused("storage_error", () -> begin("viewer", ""), "a lock that cannot be saved");
        eq(null, tab.frames, "shows the owner nothing");
        refused("waiting_for_owner", () -> m.snapshot(call(), "p1"), "and the agent stays out");
        world.full = false;
        begin("viewer", "");
        world.full = true;
        refused("storage_error", () -> m.ownerReturn("viewer", "p1", 0, soon()), "a return that cannot be saved");
        refused("owner_control", () -> m.snapshot(call(), "p1"), "is none");
        eq(State.OWNER, state(), "the owner keeps control");
        refused("storage_error", () -> m.ownerEnd("viewer", 0), "nor an end");
        that(!tab.closed, "which closes nothing yet");
    }

    private void crashedPage() throws Exception {
        FakeTab tab = open();
        PageView seen = m.snapshot(call(), "p1");
        tab.listener.onCrashed(tab);
        refused("page_crashed", () -> m.snapshot(call(), "p1"), "nothing to read");
        refused("page_crashed", () -> m.click(call(), "p1", BUY), "nothing to click");
        eq(1, m.tabs(call()).size(), "the tab is still there");
        m.reload(call(), "p1");
        stale(seen, "a page that was loaded again");
        m.snapshot(call(), "p1");
        begin("viewer", "");
        m.ownerReturn("viewer", "p1", 0, soon());
        tab.listener.onCrashed(tab);
        m.reload(call(), "p1");
    }

    private void oneAtATime() throws Exception {
        FakeTab tab = open();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        tab.before = () -> {
            running.countDown();
            try {
                go.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        Thread slow = new Thread(() -> failure(() -> m.snapshot(call(), "p1")));
        slow.start();
        that(running.await(5, TimeUnit.SECONDS), "running");
        refused("busy", () -> m.click(call(), "p1", BUY), "a second call is turned away");
        eq(1, m.tabs(call()).size(), "but can still ask for the tabs");
        refused("busy", () -> begin("viewer", "", world.now() + 50), "control only without a call in flight");
        refused("waiting_for_owner", () -> m.snapshot(call(), "p1"), "and the agent does not go on meanwhile");
        go.countDown();
        slow.join(5_000);
        begin("viewer", "");
    }

    private void waiting() throws Exception {
        FakeTab tab = open();
        m.waitFor(call(), "p1", BUY, true, 1_000);
        refused("wait_timeout", () -> m.waitFor(call(), "p1", Target.css("dialog"), true, 30), "never appears");
        refused("wait_timeout", () -> m.waitFor(call(), "p1", BUY, false, 30), "never goes");
        Target buy = Target.ref(ref(m.snapshot(call(), "p1"), "Buy"));
        tab.nodes.remove(1);
        m.waitFor(call(), "p1", buy, false, 1_000);
        Thread later = new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            synchronized (tab) {
                tab.put("dialog", "Done", true);
            }
        });
        later.start();
        m.waitFor(call(), "p1", Target.css("dialog"), true, 5_000);
        later.join();
        Call brief = new Call("agent", task, world.now() + 40, () -> false);
        String code = failure(() -> m.waitFor(brief, "p1", Target.css("nothing"), true, 60_000)).code;
        that(code.equals("wait_timeout") || code.equals("deadline_exceeded"), "ends with the call: " + code);
    }

    private void stopping() throws Exception {
        FakeTab tab = open();
        m.stopped();
        that(tab.closed && state() == State.IDLE, "DroidPod stops, and the agent's task with it");
        that(!world.saved.locked(), "which is no reason to lock");
        task = "";
        open();
        begin("viewer", "");
        m.stopped();
        eq(State.DISCONNECTED, state(), "the owner's stays");
    }

    /** A viewer whose turn is over asks, late, to end the task and let the client back in. */
    private void staleViewerNeverUnlocks() throws Exception {
        open();
        begin("old", "");
        m.ownerDisconnect("old");
        refused("owner_control", () -> m.ownerEnd("old", 0), "a lost connection ends nothing");
        eq(State.DISCONNECTED, state(), "the task waits for the owner");
        that(world.saved.locked(), "and stays closed to the client");

        begin("new", "");
        refused("owner_control", () -> m.ownerEnd("old", 0), "nor in somebody else's turn");
        long now = m.takeover("new");
        refused("owner_control", () -> m.ownerEnd("new", now - 1), "nor with the number of an earlier turn");
        refused("owner_control", () -> m.ownerReturn("new", "p1", now - 1, soon()), "which returns nothing either");
        m.ownerEnd("new", now);
        that(!world.saved.locked() && state() == State.IDLE, "ended");

        refused("owner_control", () -> m.ownerEnd("new", 0), "the same request once more");
        refused("owner_control", () -> m.ownerEnd("old", 0), "or the old viewer's");
        restart();
        refused("owner_control", () -> m.ownerEnd("new", 0), "a restart cannot restore a viewer");

        // An agent's next task is not an earlier viewer's to end.
        task = "";
        open();
        refused("owner_control", () -> m.ownerEnd("new", 0), "nor is a task it never had");
        eq(State.READY, state(), "which goes on");
        refused("owner_control", () -> m.takeover("new"), "it has no turn");
    }

    /** What the owner agreed to is what the owner gets, or nothing. */
    private void claimIsForOneTask() throws Exception {
        open();
        BrowserSessionManager.OwnerStatus seen = m.ownerStatus();
        eq(task, seen.task(), "the owner is shown the task");
        that(seen.prepare().length() >= 16, "with a token for it");
        eq(0L, seen.takeover(), "and no turn yet");
        m.release(call());
        eq("", m.ownerStatus().prepare(), "no task, no token");
        task = "";
        FakeTab tab = open();

        refused("task_not_found", () -> m.ownerPrepare("viewer", "", seen.task(), "", soon()), "an earlier task's id");
        refused("stale_input", () -> m.ownerPrepare("viewer", "", "", seen.prepare(), soon()), "an earlier task's token");
        refused("page_not_found", () -> m.ownerPrepare("viewer", "p9", "", "", soon()), "a page that is not there");
        eq(State.READY, state(), "none of which stops the agent");
        eq(0, tab.stops, "or its pages");
        m.snapshot(call(), "p1");

        String token = m.ownerStatus().prepare();
        m.ownerInvite("");
        eq(token, m.ownerStatus().prepare(), "the token outlives the invitation it was asked for with");
        BrowserSessionManager.Prepared ready = m.ownerPrepare("viewer", "", task, token, soon());
        long number = ++turns;
        eq(number, m.ownerBegin("viewer", "", ready, number, soon()).takeover(), "this turn has a number");
        that(!m.ownerStatus().prepare().equals(token), "a token is good for one turn");
        refused("stale_input", () -> m.ownerPrepare("viewer", "", "", token, soon()), "not for another");
        eq(State.OWNER, state(), "and a refusal ends no turn");
        m.ownerInput("viewer", "p1", currentDocument(tab), 1, OwnerInput.key(Key.TAB), soon());

        String second = m.ownerStatus().prepare();
        m.ownerDisconnect("viewer");
        refused("stale_input", () -> m.ownerPrepare("viewer", "", "", second, soon()), "a lost turn's token is used up");
        begin("viewer", "");
        String third = m.ownerStatus().prepare();
        m.ownerReturn("viewer", "p1", 0, soon());
        refused("stale_input", () -> m.ownerPrepare("viewer", "", "", third, soon()), "so is a returned one's");
        eq(State.READY, state(), "the agent goes on");
        that(m.status("agent").task() != null, "the client learns of no token: " + m.status("agent"));
        that(!m.status("agent").toString().contains(m.ownerStatus().prepare()), "not in its status");
    }

    private long currentDocument(FakeTab tab) throws BrowserException {
        tab.picture("now");
        return m.ownerFrame("viewer", 0, soon()).document();
    }

    private void activeViewerIsNotReplaced() throws Exception {
        FakeTab tab = open();
        begin("first", "");
        tab.picture("a");
        long document = m.ownerFrame("first", 0, soon()).document();
        BrowserException e = failure(() -> begin("second", ""));
        eq("owner_control", e == null ? "no failure" : e.code, "nobody takes a turn away from a viewer");
        that(e.getMessage().contains("disconnected"), "and is told what has to happen first");
        eq(document, m.ownerFrame("first", 0, soon()).document(), "which goes on undisturbed");
        m.ownerInput("first", "p1", document, 1, OwnerInput.key(Key.TAB), soon());
        begin("first", "");
        eq(State.OWNER, state(), "the same viewer may begin again");
        m.ownerDisconnect("first");
        begin("second", "");
        refused("owner_control", () -> m.ownerFrame("first", 0, soon()), "after a lost connection another one may");
    }

    private void nothingBetweenPrepareAndBegin() throws Exception {
        open();
        BrowserSessionManager.Prepared ready = m.ownerPrepare("viewer", "", "", "", soon());
        eq(State.WAITING, state(), "the agent is stopped");
        refused("stale_input", () -> m.ownerBegin("other", "", ready, 1, soon()), "prepared for one viewer");
        // The task ends and the client starts another before the owner's turn begins.
        m.inviteEnded();
        refused("task_not_found", () -> m.ownerBegin("viewer", "", ready, 1, soon()), "nothing to take over");
        task = "";
        open();
        refused("stale_input", () -> m.ownerBegin("viewer", "", ready, 1, soon()), "never the next task instead");
        eq(State.READY, state(), "which goes on");
        that(!world.saved.locked(), "with nothing locked");
        BrowserSessionManager.Prepared again = m.ownerPrepare("viewer", "", "", "", soon());
        m.freeze();
        refused("stale_input", () -> m.ownerBegin("viewer", "", again, 1, soon()), "nor across a pause or a revocation");
    }

    /** A picture takes time to encode, and the page does not wait for it. */
    private void stalePictures() throws Exception {
        FakeTab tab = open();
        begin("viewer", "");
        Runnable desktop = tab.capture("1440 wide");
        m.ownerResize("viewer", "p1", Mode.MOBILE, soon());
        desktop.run();
        eq(null, m.ownerFrame("viewer", 0, world.now() + 30), "a picture of the page at its old size is dropped");
        tab.picture("390 wide");
        OwnerFrame small = m.ownerFrame("viewer", 0, soon());
        eq("390 wide", new String(small.image().bytes()), "the next one is of the new size");
        m.ownerInput("viewer", "p1", small.document(), 1, OwnerInput.touch(Phase.DOWN, 10, 10, 0), soon());

        // The size changes on the engine's thread after the manager heard of the wish. Only then is the old one gone.
        AtomicReference<Runnable> between = new AtomicReference<>();
        tab.before = () -> between.set(tab.capture("still 390 wide"));
        m.ownerResize("viewer", "p1", Mode.DESKTOP, soon());
        between.get().run();
        eq(null, m.ownerFrame("viewer", 0, world.now() + 30), "nor is one from just before the change");
        refused("stale_input", () -> m.ownerInput("viewer", "p1", small.document(), 2,
                OwnerInput.touch(Phase.DOWN, 10, 10, 0), soon()), "a tap on the old picture hits nothing");

        Runnable old = tab.capture("the last page");
        tab.url = "https://bank.example/";
        tab.listener.onDocument(tab, true);
        old.run();
        eq(null, m.ownerFrame("viewer", 0, world.now() + 30), "nor the page before, as if it were this one");
        Runnable elsewhere = tab.capture("under another address");
        tab.url = "https://other.example/";
        elsewhere.run();
        eq(null, m.ownerFrame("viewer", 0, world.now() + 30), "nor one whose address does not fit");

        Runnable earlier = tab.capture("an earlier turn");
        m.ownerDisconnect("viewer");
        earlier.run();
        begin("viewer", "");
        earlier.run();
        eq(null, m.ownerFrame("viewer", 0, world.now() + 30), "nor one of the turn before");
        FakeTab popup = tab.popup("https://login.example/");
        Runnable opener = tab.capture("the opener");
        m.ownerSelect("viewer", "p2", soon());
        opener.run();
        eq(null, m.ownerFrame("viewer", 0, world.now() + 30), "nor one of a tab that is not in view");
        popup.picture("the window");
        eq("p2", m.ownerFrame("viewer", 0, soon()).page(), "but the one that is");
    }

    /** The page changes after an input was accepted and before it is delivered. */
    private void ownerInputRaces() throws Exception {
        FakeTab tab = open();
        begin("viewer", "");
        long first = currentDocument(tab);
        tab.before = () -> tab.listener.onDocument(tab, false);
        refused("stale_input", () -> m.ownerInput("viewer", "p1", first, 1, OwnerInput.touch(Phase.DOWN, 1, 1, 0), soon()),
                "a tap for the page as it was");
        tab.before = () -> tab.listener.onDocument(tab, false);
        m.ownerInput("viewer", "p1", first, 2, OwnerInput.commit("x"), soon());
        tab.before = () -> tab.listener.onDocument(tab, true);
        refused("stale_input", () -> m.ownerInput("viewer", "p1", first, 3, OwnerInput.commit("secret"), soon()),
                "a password for the page before");
        long second = currentDocument(tab);
        FakeTab popup = tab.popup("https://login.example/");
        m.ownerSelect("viewer", "p2", soon());
        refused("stale_input", () -> m.ownerInput("viewer", "p1", second, 4, OwnerInput.commit("x"), soon()),
                "a page that is not in view");
        long third = currentDocument(popup);
        popup.before = m::freeze;
        refused("owner_control", () -> m.ownerInput("viewer", "p2", third, 5, OwnerInput.commit("x"), soon()),
                "a turn that has just ended");
        eq(List.of("load", "owner COMMIT"), tab.done, "one was delivered");
        eq(List.of(), popup.done, "and none to the window");
    }

    /** The page navigates between finding an element and acting on it. */
    private void referenceRaces() throws Exception {
        FakeTab tab = open();
        Target buy = Target.ref(ref(m.snapshot(call(), "p1"), "Buy"));
        tab.before = () -> tab.listener.onDocument(tab, true);
        refused("stale_ref", () -> m.click(call(), "p1", buy), "the next document has a button of that name too");
        Target field = Target.ref(ref(m.snapshot(call(), "p1"), "Search"));
        tab.before = () -> tab.listener.onDocument(tab, true);
        refused("stale_ref", () -> m.type(call(), "p1", field, "x"), "and a field");
        Target again = Target.ref(ref(m.snapshot(call(), "p1"), "Buy"));
        tab.before = () -> tab.listener.onDocument(tab, false);
        refused("stale_ref", () -> m.scroll(call(), "p1", true, again), "and something to scroll");
        tab.before = () -> tab.listener.onDocument(tab, false);
        refused("stale_ref", () -> m.scroll(call(), "p1", true, null), "or is another page to scroll");
        Target read = Target.ref(ref(m.snapshot(call(), "p1"), "Search"));
        tab.before = () -> tab.listener.onDocument(tab, true);
        refused("stale_ref", () -> m.readField(call(), "p1", read), "what the next page holds is not this one's");
        eq(List.of("load"), tab.done, "nothing reached the new page");
        // By name: found in one document, clicked in the next.
        engine.last().before = () -> tab.before = () -> tab.listener.onDocument(tab, true);
        refused("stale_ref", () -> m.click(call(), "p1", BUY), "nor by its name");
        eq(List.of("load"), tab.done, "still nothing");
        BrowserException e = failure(() -> {
            tab.before = () -> tab.listener.onDocument(tab, true);
            m.click(call(), "p1", Target.ref(ref(m.find(call(), "p1", BUY), "Buy")));
        });
        eq("page_changed", e == null ? "no failure" : e.code, "nor is anything found in a page that has just left");
    }

    private void stopsThePages() throws Exception {
        FakeTab tab = open();
        FakeTab second = tab.popup("https://login.example/");
        m.freeze();
        eq(1, tab.stops, "a pause stops what a page is loading");
        eq(1, second.stops, "in every tab");
        m.interruptAgent();
        eq(2, tab.stops, "so does the owner's turn on the phone");

        tab.stuck = true;
        refused("busy", () -> begin("viewer", ""), "no turn while something of the agent's is still under way");
        eq(3, tab.stops, "though it was told to stop");
        eq(State.WAITING, state(), "the agent stays out");
        refused("waiting_for_owner", () -> m.snapshot(call(), "p1"), "of everything");
        that(!world.saved.locked() && tab.frames == null, "and the owner has seen nothing");
        tab.stuck = false;
        AtomicReference<State> during = new AtomicReference<>();
        tab.draining = () -> during.set(state());
        begin("viewer", "");
        eq(State.WAITING, during.get(), "the pages are quiet before control begins");

        m.ownerDisconnect("viewer");
        second.draining = m::freeze;
        refused("owner_control", () -> begin("viewer", ""), "a pause meanwhile ends the attempt");
        m.ownerEnd("", 0);
        int before = tab.stops;
        m.freeze();
        eq(before, tab.stops, "a closed tab is left alone");
    }

    private void revocationWithFullStorage() throws Exception {
        FakeTab tab = open();
        world.full = true;
        m.revoked("agent");
        that(tab.closed && m.ownerStatus().client().isEmpty(), "revocation needs no profile write");
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "old id is invalid");
        restart();
        refused("task_not_found", () -> m.snapshot(call(), "p1"), "including after restart");
    }

    /** The owner opens a tab at the moment a site opens windows. */
    private void tabsNeverExceedTheLimit() throws Exception {
        for (int round = 0; round < 200; round++) {
            BrowserSessionManagerTest t = new BrowserSessionManagerTest();
            FakeTab first = t.open();
            first.popup("https://login.example/");
            t.begin("viewer", "");
            // Two tabs, a third that is being opened, and windows that wait for the smallest gap.
            java.util.concurrent.atomic.AtomicBoolean over = new java.util.concurrent.atomic.AtomicBoolean();
            CountDownLatch busy = new CountDownLatch(2);
            Thread[] sites = new Thread[2];
            for (int i = 0; i < sites.length; i++) {
                sites[i] = new Thread(() -> {
                    while (!over.get()) {
                        first.listener.onPopup(first, t.engine.new FakeTab(Mode.DESKTOP, first.listener), URL, false);
                        busy.countDown();
                    }
                });
            }
            t.engine.duringOpen = () -> {
                for (Thread site : sites) site.start();
                try {
                    busy.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
            };
            t.m.ownerOpen("viewer", URL, Mode.DESKTOP, t.soon());
            over.set(true);
            for (Thread site : sites) site.join();
            List<TabInfo> tabs = t.m.ownerStatus().tabs();
            that(tabs.size() <= 5, "at most three popups per task window");
            that(tabs.stream().anyMatch(tab -> tab.openedBy() == OpenedBy.OWNER), "owner keeps the reserved slot");
        }
        open();
        begin("viewer", "");
        engine.failLoad = BrowserException.failed("navigation_failed", "no");
        refused("navigation_failed", () -> m.ownerOpen("viewer", URL, Mode.DESKTOP, soon()), "an address that does not load");
        eq(2, m.ownerStatus().tabs().size(), "leaves the owner's tab open");
    }

    private void sensitiveScreenshot() throws Exception {
        FakeTab tab = open();
        tab.sensitive = true;
        refused("sensitive_field", () -> m.screenshot(call(), "p1", false), "no picture of a sign-in page");
        tab.sensitive = false;
        m.screenshot(call(), "p1", false);
        tab.before = () -> tab.listener.onDocument(tab, true);
        refused("page_changed", () -> m.screenshot(call(), "p1", false), "nor of one that came while it was taken");
        begin("viewer", "");
        tab.sensitive = true;
        tab.picture("the owner's");
        that(m.ownerFrame("viewer", 0, soon()) != null, "the owner sees every page");
    }

    private void switchedOff() throws Exception {
        FakeTab tab = open();
        world.disabled = true;
        BrowserSessionManager.Status status = m.status("agent");
        that(!status.available() && status.reason().equals("disabled_by_owner"), "the status says why");
        that(!m.ownerStatus().available() && m.ownerStatus().reason().equals("disabled_by_owner"), "to the owner too");
        for (Step step : List.<Step>of(() -> m.open(call(), URL, Mode.DESKTOP), () -> m.snapshot(call(), "p1"),
                () -> m.click(call(), "p1", BUY), () -> m.tabs(call()), () -> m.goTo(call(), "p1", URL),
                () -> m.open(call("agent", ""), URL, Mode.DESKTOP), () -> begin("viewer", ""))) {
            refused("browser_unavailable", step, "nothing works while it is off");
        }
        eq(List.of("load"), tab.done, "nothing reached the page");
        m.ownerEnd("", 0);
        that(tab.closed && !world.saved.locked(), "ending still does");
        m.clearProfile();
        m.revoked("agent");
        world.disabled = false;
        restart();
        task = "";
        open();
        m.snapshot(call(), "p1");
    }

    private Reply evaluate(String script) throws BrowserException {
        return m.evaluate(call(), "p1", script, null);
    }

    private Reply cdp(String method) throws BrowserException {
        return m.cdp(call(), "p1", method, null, "{}");
    }

    private static void pageExpressions() {
        for (String source : List.of("url.replace(/^https?:\\/\\//, '')", "path.split(/\\//)", "a / b / c",
                "x => x", "function f(x){return x}", "/['/]/.test(s)", "`escaped \\${await f()}`")) {
            eq(new PageExpression(source, false), PageExpression.parse(source + "; // trailing await"), source);
            eq(new PageExpression(source, false), PageExpression.parse(source + "; /* comment */"), source);
        }
        for (String source : List.of("`v=${await f()}`", "s.replace(/'/g,'') + (await f())",
                "`v=${({a:`${await f()}`}).a}`", "x / (await f())", "s.split(/\\//) / (await f())")) {
            eq(new PageExpression(source, true), PageExpression.parse(source), source);
        }
    }

    private void scripts() throws Exception {
        refused("task_not_found", () -> evaluate("1"), "a script needs a task");
        FakeTab tab = open();
        PageView seen = m.snapshot(call(), "p1");
        eq("\"done\"", m.evaluate(call(), "p1", "x => x", "[1]").json(), "its result");
        eq("x => x [1]", tab.script + " " + tab.arg, "as it was written");
        eq("\"done\"", m.cdp(call(), "p1", "DOM.getDocument", null, "{\"depth\":1}").json(), "a method's result");
        eq("DOM.getDocument {\"depth\":1}", tab.script + " " + tab.arg, "on that page");
        m.click(call(), "p1", Target.ref(ref(seen, "Buy")));
        eq(List.of("load", "evaluate", "cdp", "click Buy"), tab.done, "what was seen stays good on the same document");
        tab.after = () -> tab.listener.onDocument(tab, true);
        evaluate("location.reload()");
        stale(seen, "a script that loads another document");

        tab.reply = Reply.failed("evaluate_failed", "Error: no");
        eq("evaluate_failed", evaluate("x").error(), "what it throws is an answer");
        refused("task_not_found", () -> m.evaluate(call("other", task), "p1", "1", null), "not for another client");
        refused("page_not_found", () -> m.evaluate(call(), "p9", "1", null), "nor a page that is not there");
        refused("page_not_found", () -> m.cdp(call(), "p9", "DOM.enable", null, "{}"), "for either");

        int sent = tab.done.size();
        String most = "x".repeat(BrowserSessionManager.MAX_SCRIPT);
        for (String bad : new String[] {null, "", " \n", most + "x", "한".repeat(BrowserSessionManager.MAX_SCRIPT / 3 + 1)}) {
            refused("invalid_args", () -> evaluate(bad), "a script of the wrong size");
        }
        refused("invalid_args", () -> m.evaluate(call(), "p1", "x", most + "x"), "nor an argument");
        refused("invalid_args", () -> m.cdp(call(), "p1", "DOM.enable", null, most + "x"), "nor parameters");
        eq(sent, tab.done.size(), "reaches the page");
        m.evaluate(call(), "p1", most, most);
        m.cdp(call(), "p1", "DOM.enable", null, most);

        tab.listener.onCrashed(tab);
        refused("page_crashed", () -> evaluate("1"), "nothing runs in a crashed page");
        refused("page_crashed", () -> cdp("DOM.enable"), "either way");
        m.reload(call(), "p1");
        Call late = new Call("agent", task, world.now() - 1, () -> false);
        refused("deadline_exceeded", () -> m.evaluate(late, "p1", "1", null), "nor after the deadline");
        tab.closed = true;
        refused("page_closed", () -> evaluate("1"), "nor in a closed one");
    }

    private void scriptsAndTheOwner() throws Exception {
        for (boolean method : new boolean[] {false, true}) {
            restart();
            Step step = method ? () -> cdp("DOM.enable") : () -> evaluate("1");
            task = "";
            FakeTab tab = open();
            world.paused = true;
            refused("paused", step, "not while paused");
            world.paused = false;
            tab.before = m::freeze;
            BrowserException e = failure(step);
            eq(BrowserException.Outcome.NOT_SENT, e.outcome, "stopped before it went out");
            tab.before = null;
            tab.after = m::freeze;
            e = failure(step);
            eq(BrowserException.Outcome.UNKNOWN, e.outcome, "stopped while it ran, and its result is not handed over");
            m.invite(call(), "p1");
            refused("waiting_for_owner", step, "not once the owner was asked");
            begin("viewer", "");
            int sent = tab.done.size();
            refused("owner_control", step, "not while the owner has control");
            m.ownerDisconnect("viewer");
            refused("owner_control", step, "nor when the connection is lost");
            begin("viewer", "");
            m.ownerReturn("viewer", "p1", 0, soon());
            refused("snapshot_required", step, "nor before the agent has looked again");
            eq(sent, tab.done.size(), "nothing reached the page");
            m.snapshot(call(), "p1");
            step.run();
            world.disabled = true;
            refused("browser_unavailable", step, "nor while the browser is off");
            world.disabled = false;
            m.revoked("agent");
            refused("task_not_found", step, "nor after a revocation");
        }
    }

    private void devTools() throws Exception {
        FakeTab tab = open();
        for (String bad : new String[] {null, "", "enable", "DOM", "DOM.", ".enable", "dom.enable", "DOM.Enable", "DOM.enable ",
                " DOM.enable", "DOM.enable\n", "DOM..enable", "DOM.a.b", "DOM.get-it", "DOM.\"x\"", "D".repeat(60) + ".a"}) {
            refused("invalid_args", () -> cdp(bad), "no method: " + bad);
        }
        for (String method : new String[] {"Page.navigate", "Target.createTarget"}) {
            String[][] cases = {{"https://phone.tail1.ts.net/manage", "protected_ui"},
                    {"http://127.0.0.1:18787/", "blocked_address"}, {"http://[::1]/", "blocked_address"},
                    {"file:///data/", "blocked_scheme"}, {"chrome://crash", "blocked_scheme"}, {"shop.example", "invalid_url"},
                    {null, "invalid_url"}};
            for (String[] each : cases) {
                refused(each[1], () -> m.cdp(call(), "p1", method, each[0], "{}"), method + " " + each[0]);
            }
        }
        for (String beyond : new String[] {"Browser.close", "Browser.crash", "Browser.grantPermissions", "Browser.setDownloadBehavior",
                "DeviceAccess.enable", "Page.waitForDebugger", "Network.emulateNetworkConditions",
                "Network.emulateNetworkConditionsByRule", "Network.overrideNetworkState",
                "Emulation.setCPUThrottlingRate", "Page.captureScreenshot", "Emulation.setDeviceMetricsOverride", "Debugger.pause",
                "HeapProfiler.enable", "Profiler.start", "Page.crash", "Emulation.setVirtualTimePolicy",
                "Page.setDownloadBehavior", "Page.close", "DOM.setFileInputFiles", "Input.dispatchDragEvent", "Target.getTargets",
                "Target.attachToTarget", "Target.sendMessageToTarget", "Fetch.enable", "Fetch.continueRequest",
                "Network.setRequestInterception", "Network.loadNetworkResource", "Security.setIgnoreCertificateErrors",
                "Tracing.start", "Tethering.bind", "SystemInfo.getInfo", "Extensions.loadUnpacked"}) {
            refused("unsupported", () -> cdp(beyond), beyond);
        }
        refused("unsupported", () -> m.cdp(call(), "p1", "Target.createTarget", URL, "{}"), "no tab that DroidPod does not know");
        eq(List.of("load"), tab.done, "none of them reached the page");
        for (String fine : new String[] {"DOM.enable", "Runtime.evaluate", "Accessibility.getFullAXTree",
                "Input.dispatchMouseEvent", "Network.getCookies", "Emulation.setTimezoneOverride", "CSS.getComputedStyleForNode"}) {
            cdp(fine);
        }
        m.cdp(call(), "p1", "Page.navigate", URL, "{}");
        m.cdp(call(), "p1", "Network.setCookie", "about:blank", "{}");
        eq(10, tab.done.size(), "the rest does");
    }

    private static void urls() {
        String[] good = {"https://example.com", "http://example.com:8080/a?b#c", "HTTPS://Example.COM/",
                "https://xn--9n2bp8q.kr/", "https://한글.kr/", "https://192.168.0.10/", "https://8.8.8.8/",
                "https://[2606:4700::1111]/", "https://user:pw@example.com/", "https://localhost.example/",
                "https://127.example.com/"};
        for (String url : good) eq(null, code(url), "may be opened: " + url);
        String[][] bad = {
                {null, "invalid_url"}, {"", "invalid_url"}, {"example.com", "invalid_url"}, {"https:", "invalid_url"},
                {"https:/example.com", "invalid_url"}, {"https:///example.com", "invalid_url"}, {"https://", "invalid_url"},
                {"https://exa mple.com/", "invalid_url"}, {"https://example.com\\@evil", "invalid_url"},
                {"https://example.com/\n", "invalid_url"}, {" https://example.com/", "invalid_url"},
                {"file:///sdcard/x", "blocked_scheme"}, {"content://x/y", "blocked_scheme"},
                {"javascript:alert(1)", "blocked_scheme"}, {"JavaScript:alert(1)", "blocked_scheme"},
                {"data:text/html,x", "blocked_scheme"}, {"blob:https://example.com/1", "blocked_scheme"},
                {"about:blank", "blocked_scheme"}, {"chrome://settings", "blocked_scheme"},
                {"devtools://devtools/x", "blocked_scheme"}, {"view-source:https://example.com", "blocked_scheme"},
                {"intent://x#Intent;end", "blocked_scheme"}, {"ftp://example.com/", "blocked_scheme"},
                {"ws://example.com/", "blocked_scheme"}, {"tel:123", "blocked_scheme"},
                {"http://localhost:18787/", "blocked_address"}, {"http://LOCALHOST./", "blocked_address"},
                {"http://a.localhost/", "blocked_address"}, {"http://127.0.0.1/", "blocked_address"},
                {"http://127.1/", "blocked_address"}, {"http://2130706433/", "blocked_address"},
                {"http://0x7f.0.0.1/", "blocked_address"}, {"http://0177.0.0.1/", "blocked_address"},
                {"http://0/", "blocked_address"}, {"http://0.0.0.0/", "blocked_address"},
                {"http://%31%32%37.0.0.1/", "blocked_address"}, {"http://１２７.0.0.1/", "blocked_address"},
                {"http://169.254.169.254/latest", "blocked_address"}, {"http://[::1]/", "blocked_address"},
                {"http://[::]/", "blocked_address"}, {"http://[::ffff:127.0.0.1]/", "blocked_address"},
                {"http://[fe80::1]/", "blocked_address"}, {"http://x@127.0.0.1/", "blocked_address"},
                {"https://phone.tail1.ts.net/manage", "protected_ui"}, {"https://phone.tail1.ts.net:443/", "protected_ui"},
                {"https://a@phone.tail1.ts.net/", "protected_ui"}, {"https://phone.tail1.ts.net./", "protected_ui"},
                {"https://%70hone.tail1.ts.net/", "protected_ui"}, {"https://PHONE.tail1.ts.net/", "protected_ui"},
                {"https://phone\u3002tail1\u3002ts\u3002net/", "protected_ui"},
                {"https://phone%E3%80%82tail1.ts.net/", "protected_ui"},
                {"https://ph\u00adone.tail1.ts.net/", "protected_ui"},
                {"https://\uff50hone.tail1.ts.net/", "protected_ui"},
                {"https://\uff50h%6fne.tail1.ts.net/", "protected_ui"},
                {"https://\ud83c\udd3fhone.tail1.ts.net/", "protected_ui"},
                {"http://local\u2064host/", "blocked_address"}, {"http://\u2460\u2461\u2466.1/", "blocked_address"},
        };
        for (String[] each : bad) eq(each[1], code(each[0]), "must not be opened: " + each[0]);
        eq(null, BrowserUrls.refusal("about:blank", true, OWN), "a new window starts empty");
        eq(null, BrowserUrls.refusal("about:srcdoc", true, OWN), "a frame written by its page");
        eq(null, BrowserUrls.refusal("data:image/png;base64,x", false, OWN), "an image in the page");
        eq("blocked_scheme", BrowserUrls.refusal("data:text/html,x", true, OWN), "but no page");
        eq(null, BrowserUrls.refusal("blob:https://example.com/1", false, OWN), "a picture the page made");
        eq("blocked_scheme", BrowserUrls.refusal("blob:https://example.com/1", true, OWN), "but no page without a host");
        eq("blocked_scheme", BrowserUrls.refusal("BLOB:https://example.com/1", true, OWN), "however it is written");
        eq(null, BrowserUrls.refusal("wss://example.com/s", false, OWN), "a page's own connection");
        eq("blocked_scheme", BrowserUrls.refusal("wss://example.com/s", true, OWN), "is no page either");
        for (String scheme : new String[] {"filesystem", "file", "content", "javascript", "view-source", "chrome-extension",
                "devtools", "intent", "ftp"}) {
            eq("blocked_scheme", BrowserUrls.refusal(scheme + ":https://example.com/1", true, OWN), scheme + " page");
            eq("blocked_scheme", BrowserUrls.refusal(scheme + ":https://example.com/1", false, OWN), scheme + " in a page");
        }
        eq("blocked_scheme", BrowserUrls.refusal("chrome://version", true, OWN), "nor the engine's");
        eq("blocked_address", BrowserUrls.refusal("http://127.0.0.1:18788/x", false, OWN), "nor the local links");
        eq("https://example.com:8443", BrowserUrls.origin("https://u:p@example.com:8443/a?token=1"), "origin only");
        eq("", BrowserUrls.origin("about:blank"), "none");
        that(!BrowserUrls.refused("protected_ui").getMessage().contains("ts.net"), "a refusal names no host");
    }

    private static final java.util.function.Predicate<String> OWN = url -> {
        // Strict on purpose: BrowserUrls has to ask with the host in its plain form as well.
        String host = url.substring(url.indexOf("://") + 3);
        return host.equals("phone.tail1.ts.net");
    };

    private static String code(String url) {
        try {
            BrowserUrls.requireOpenable(url, OWN);
            return null;
        } catch (BrowserException e) {
            return e.code;
        }
    }
}
