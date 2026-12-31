package me.hyunseob.droidpod.browser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** An engine without a browser, for the plain-JVM and the Robolectric tests. */
public final class FakeBrowserEngine implements ManagedBrowserEngine {
    public Availability availability = Availability.YES;
    public final List<FakeTab> tabs = new ArrayList<>();
    public final List<String> profiles = new ArrayList<>();
    public final List<String> deleted = new ArrayList<>();
    public int starts;
    public int historySize = 128;
    public boolean rejectRestore;
    public int peakLive;

    /** Let the desktop integration test send the actual call through PageDriver. */
    interface DevTools {
        Reply call(String method, String params, int maxResult, Op op) throws BrowserException;
    }
    DevTools devTools;

    public int liveCount() {
        return (int) tabs.stream().filter(tab -> !tab.closed).count();
    }
    public java.util.function.Function<SurfaceHost, Object> container = host -> null;
    public UrlPolicy policy;
    /** Thrown once by the next load. */
    public BrowserException failLoad;
    /** Runs once while the next tab is being opened. */
    public Runnable duringOpen;
    /** Runs once inside the next load. */
    public Runnable duringLoad;
    public long loadDeadline;

    @Override
    public Availability availability() {
        return availability;
    }

    @Override
    public void start(String profile, UrlPolicy policy, Op op) throws BrowserException {
        op.check();
        starts++;
        this.policy = policy;
    }

    @Override
    public Tab openTab(String profile, Mode mode, TabListener listener, Op op) throws BrowserException {
        op.check();
        FakeTab tab = new FakeTab(mode, listener);
        Runnable hook = duringOpen;
        duringOpen = null;
        if (hook != null) hook.run();
        tabs.add(tab);
        peakLive = Math.max(peakLive, liveCount());
        profiles.add(profile);
        return tab;
    }

    @Override
    public Tab openSurface(SurfaceHost host, String profile, Mode mode, TabListener listener, Op op)
            throws BrowserException {
        FakeTab tab = (FakeTab) openTab(profile, mode, listener, op);
        tab.host = host;
        return tab;
    }

    @Override
    public void deleteProfile(String profile) {
        deleted.add(profile);
    }

    public FakeTab last() {
        return tabs.get(tabs.size() - 1);
    }

    public final class FakeTab implements Tab {
        public Mode mode;
        public SurfaceHost host, localHost;
        public boolean interactive;
        public final List<OwnerInput> inputs = new java.util.concurrent.CopyOnWriteArrayList<>();
        private Object view;
        public int flushes, inputResets;
        @Override public void resetInput() { inputResets++; }
        public boolean back, forward, visible, noHistory;
        public int progress = 100, fullscreenExits, tabLimits;
        @Override public int progress() { return progress; }
        @Override public void exitFullscreen() { fullscreenExits++; }
        @Override public void tabLimit() { tabLimits++; }

        @Override public Mode mode() { return mode; }
        @Override public boolean surface() { return host != null; }
        @Override public boolean closed() { return closed; }
        @Override public boolean parked() { return surface() && closed; }
        @Override public boolean canGoBack() { return back; }
        @Override public boolean canGoForward() { return forward; }
        public Runnable whileFlushing;
        public Runnable onListen;
        @Override public void flush(Op op) throws BrowserException {
            op.check();
            if (whileFlushing != null) whileFlushing.run();
            if (closed && !parked()) throw BrowserException.notSent("page_closed", "closed");
            flushes++;
        }
        public int serialized, restored;
        public String previous = "";

        @Override public byte[] serializeNavigationState(Op op) throws BrowserException {
            op.check();
            serialized++;
            if (flushes == 0) throw new AssertionError("cookies not flushed");
            byte[] data = (url + "\n" + previous).getBytes(StandardCharsets.UTF_8);
            return java.util.Arrays.copyOf(data, Math.max(historySize, data.length));
        }

        @Override public boolean restoreNavigationState(byte[] state, String target, Op op) throws BrowserException {
            op.check();
            restored++;
            if (rejectRestore) return false;
            String[] entries = new String(state, StandardCharsets.UTF_8).trim().split("\n", 2);
            if (!target.equals(entries[0])) throw new AssertionError("history for another page");
            url = entries[0];
            previous = entries.length > 1 ? entries[1] : "";
            listener.onDocument(this, true);
            return true;
        }

        public Presentation presentation;
        public boolean delayHide;
        public EditorFocus editor = new EditorFocus(TextInput.NONE, 0);
        @Override public EditorFocus editorFocus() { return editor; }
        @Override public Object present(Presentation binding) {
            presentation = binding;
            SurfaceHost host = binding.host();
            visible = true;
            localHost = host;
            if (!surface()) return null;
            if (this.host != host || view == null) view = container.apply(host);
            this.host = host;
            return view;
        }
        @Override public void hide(SurfaceHost host, boolean destroy) {
            if (delayHide) return;
            if (localHost == host) {
                presentation = null;
                localHost = null;
                visible = false;
            }
            if (destroy && this.host == host) close();
        }
        public final TabListener listener;
        public String url = "";
        public String title = "";
        @Override public String title() { return title; }
        public volatile boolean closed;
        public volatile FrameListener frames;
        public volatile LocalFrameListener local;

        @Override public void setLocalListener(LocalFrameListener listener, boolean interactive) {
            this.interactive = interactive;
            local = listener;
        }

        @Override public void forward(Op op) throws BrowserException {
            enter(op);
            done.add("forward");
            listener.onDocument(this, true);
        }
        /** Everything that reached the page, in order. */
        public final List<String> done = new ArrayList<>();
        /** What is on the page. A node that was removed is gone. */
        public final List<Node> nodes = new ArrayList<>();
        public String value = "value";
        /** What the next scripts and DevTools methods come to, and what the last one was. */
        public Reply reply = Reply.of("\"done\"");
        public String script;
        public String arg;
        /** The page asks for a password. */
        public boolean sensitive;
        public volatile int stops;
        /** What was asked of the page does not come to an end. */
        public volatile boolean stuck;
        /** Runs once inside the next drain. */
        public Runnable draining;
        /** Run once in the next operation, before or after its input went out. */
        public Runnable before;
        public Runnable after;

        FakeTab(Mode mode, TabListener listener) {
            this.mode = mode;
            this.listener = listener;
            put("heading", "Title", false);
            put("button", "Buy", true);
            put("textbox", "Search", true);
        }

        public Node put(String role, String name, boolean acts) {
            Node node = new Node(role, name, acts ? new Object() : null);
            nodes.add(node);
            return node;
        }

        /** The page opens a window; null when it was not kept. */
        public FakeTab popup(String target) {
            return popup(target, false, true);
        }

        public FakeTab popup(String target, boolean gesture, boolean committed) {
            FakeTab popup = new FakeTab(mode, listener);
            popup.url = committed ? target : "about:blank";
            popup.host = host;
            if (!listener.onPopup(this, popup, target, gesture)) return null;
            tabs.add(popup);
            return popup;
        }

        public void picture(String content) {
            capture(content).run();
        }

        /** Takes the page's pixels now; running the result hands over the encoded picture. */
        public Runnable capture(String content) {
            FrameListener to = frames;
            Object capture = to == null ? null : to.onCapture();
            Frame frame = new Frame(content.getBytes(StandardCharsets.UTF_8), "image/jpeg", mode.width, mode.height);
            return () -> {
                if (capture != null) to.onFrame(capture, frame);
            };
        }

        private void enter(Op op) throws BrowserException {
            if (closed) throw BrowserException.notSent("page_closed", "closed");
            Runnable hook = before;
            before = null;
            if (hook != null) hook.run();
            op.check();
        }

        private void send(String what, Op op) throws BrowserException {
            op.commit();
            done.add(what);
            Runnable hook = after;
            after = null;
            if (hook != null) hook.run();
        }

        @Override
        public String url() {
            return url;
        }

        @Override
        public void load(String target, Op op) throws BrowserException {
            enter(op);
            loadDeadline = op.deadline();
            Runnable hook = duringLoad;
            duringLoad = null;
            if (hook != null) hook.run();
            BrowserException fail = failLoad;
            failLoad = null;
            if (fail != null) throw fail;
            op.check();
            previous = url;
            url = target;
            done.add("load");
            listener.onDocument(this, true);
        }

        @Override
        public void back(Op op) throws BrowserException {
            enter(op);
            done.add("back");
            if (!previous.isEmpty()) url = previous;
            if (noHistory) throw BrowserException.notSent("no_history", "Nothing to go back to.");
            listener.onDocument(this, true);
        }

        @Override
        public void reload(Op op) throws BrowserException {
            enter(op);
            done.add("reload");
            listener.onDocument(this, true);
        }

        @Override
        public void resize(Mode mode, Op op) throws BrowserException {
            enter(op);
            this.mode = mode;
            listener.onDocument(this, true);
        }

        @Override
        public Snapshot snapshot(int maxNodes, Op op) throws BrowserException {
            enter(op);
            return new Snapshot(List.copyOf(nodes), false);
        }

        @Override
        public List<Node> find(Locator locator, int limit, Op op) throws BrowserException {
            enter(op);
            List<Node> found = new ArrayList<>();
            for (Node node : nodes) {
                boolean match = locator.css() != null ? locator.css().equals(node.role())
                        : locator.role().equals(node.role()) && locator.name().equals(node.name());
                if (match && node.handle() != null && found.size() < limit) found.add(node);
            }
            return found;
        }

        private void requirePresent(Node node) throws BrowserException {
            if (!nodes.contains(node)) throw BrowserException.notSent("stale_ref", "gone");
        }

        @Override
        public boolean present(Node node, Op op) throws BrowserException {
            enter(op);
            return nodes.contains(node);
        }

        @Override
        public String readField(Node node, Op op) throws BrowserException {
            enter(op);
            requirePresent(node);
            return value;
        }

        @Override
        public void click(Node node, Op op) throws BrowserException {
            enter(op);
            requirePresent(node);
            send("click " + node.name(), op);
        }

        @Override
        public void type(Node node, String text, boolean submit, Op op) throws BrowserException {
            enter(op);
            requirePresent(node);
            send("type " + node.name(), op);
            value = text;
        }

        @Override
        public void paste(Node node, PasteSource source, boolean guarded, Op op) throws BrowserException {
            enter(op);
            if (node != null) requirePresent(node);
            if (guarded && sensitive) throw BrowserException.notSent("sensitive_field", "Protected field.");
            String text = source.read();
            send(node == null ? "paste focused" : "paste " + node.name(), op);
            value = text;
        }

        @Override
        public void press(OwnerInput.Key key, Op op) throws BrowserException {
            enter(op);
            send("press " + key, op);
        }

        @Override
        public boolean scroll(boolean down, Node node, Op op) throws BrowserException {
            enter(op);
            send(down ? "down" : "up", op);
            return down;
        }

        @Override
        public Frame screenshot(boolean png, Op op) throws BrowserException {
            enter(op);
            if (sensitive) throw BrowserException.notSent("sensitive_field", "The page asks for a password.");
            return new Frame(new byte[] {1, 2, 3}, png ? "image/png" : "image/jpeg", mode.width, mode.height);
        }

        @Override
        public Reply evaluate(String script, String arg, int maxResult, Op op) throws BrowserException {
            enter(op);
            this.script = script;
            this.arg = arg;
            send("evaluate", op);
            return reply;
        }

        @Override
        public Reply cdp(String method, String params, int maxResult, Op op) throws BrowserException {
            enter(op);
            script = method;
            arg = params;
            if (devTools != null) return devTools.call(method, params, maxResult, op);
            send("cdp", op);
            return reply;
        }

        @Override
        public void setFrameListener(FrameListener listener) {
            Runnable hook = onListen;
            onListen = null;
            if (hook != null) hook.run();
            frames = listener;
        }

        @Override
        public void input(OwnerInput input, Op op) throws BrowserException {
            enter(op);
            send("owner " + input.kind(), op);
            inputs.add(input);
        }

        @Override
        public void stop() {
            stops++;
        }

        @Override
        public void drain(Op op) throws BrowserException {
            Runnable hook = draining;
            draining = null;
            if (hook != null) hook.run();
            op.check();
            if (stuck) throw BrowserException.notSent("busy", "stuck");
        }

        @Override
        public void close() {
            closed = true;
            frames = null;
        }
    }
}
