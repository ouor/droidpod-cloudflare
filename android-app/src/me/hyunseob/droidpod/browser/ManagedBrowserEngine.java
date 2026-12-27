package me.hyunseob.droidpod.browser;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * What DroidPod needs from a browser engine, and all it may know about one.
 * {@link BrowserSessionManager} owns tasks, labels, references and who has
 * control; an engine only opens tabs and does to a page what it is told.
 * {@link CefriumBrowserEngine} is the one place that names a real engine.
 *
 * <p>Agent and remote tabs are off screen. Only a foreground local owner
 * may supply a surface host. No operation wakes or unlocks the phone.
 *
 * <p>Unless it says otherwise, a method blocks until it is done, is called off
 * the engine's thread, and asks {@link Op#check} while it waits.
 */
public interface ManagedBrowserEngine {
    /** Android 10. Older phones keep every phone tool and have no managed browser. */
    int MIN_ANDROID_API = 29;

    /** The page's size, chosen before it is opened. One CSS pixel is one pixel of a frame. */
    enum Mode {
        DESKTOP("desktop", 1440, 900),
        MOBILE("mobile", 390, 844);

        public final String id;
        public final int width;
        public final int height;

        Mode(String id, int width, int height) {
            this.id = id;
            this.width = width;
            this.height = height;
        }

        /** The mode with this id, or null. */
        public static Mode of(String id) {
            for (Mode mode : values()) {
                if (mode.id.equals(id)) return mode;
            }
            return null;
        }
    }

    /** Whether this phone can run the engine; {@code reason} is a fixed code when it cannot. */
    record Availability(boolean available, String reason) {
        public static final Availability YES = new Availability(true, "");
    }

    /** One caller's operation: how long it may take, and whether it is still wanted. */
    interface Op {
        /** On the clock of {@link BrowserSessionManager.Host#now}. */
        long deadline();

        /** Throws once the operation was interrupted. Any thread. */
        void check() throws BrowserException;

        /**
         * The last question before an input reaches the page, asked on the
         * engine's thread right before it is delivered. From here on a failure
         * means that the input may have arrived.
         */
        void commit() throws BrowserException;
    }

    /** Read once on the phone, after checking the destination. Never part of a receipt. */
    interface PasteSource {
        String read() throws BrowserException;
    }

    /** What pages may load. Asked for every request, on any thread, so it has to be fast. */
    interface UrlPolicy {
        /** Null to allow, otherwise a fixed code. {@code document} is true for a page or a frame. */
        String refusal(String url, boolean document);
    }

    /** Implemented only by the private viewer. No Android dependency in the session manager. */
    interface SurfaceHost {
        boolean active();
    }

    record EditorFocus(TextInput mode, long generation) {}

    /** Identity is significant, even when reattaching the same renderer to the same host. */
    record Presentation(SurfaceHost host, Tab tab, long turn, long document, EditorFocus editor) {}

    /** What happens to tabs on its own. Called on the engine's thread; must not block. */
    interface TabListener {
        /**
         * Nothing seen before may be used again. {@code loaded} is true for
         * another document, false when the page changed its own address, as
         * pages do that show something else without loading.
         */
        void onDocument(Tab tab, boolean loaded);

        /** A visual cue only. Coordinates are in the current viewport, never input text. */
        default void onPointer(Tab tab, int x, int y, int scroll) {}

        /** The page opened a window. True keeps it; false closes it, and it must not load in the opener. */
        boolean onPopup(Tab opener, Tab popup, String target, boolean gesture);

        /** The page closed its own window. */
        void onClosed(Tab tab);

        /** The page's process ended. The tab stays and can be loaded again. */
        void onCrashed(Tab tab);
    }

    /** Takes the pictures of a tab. Called on the engine's thread; must not block. */
    interface FrameListener {
        /**
         * The page's pixels are being taken right now, to be encoded later. What
         * this returns comes back with the picture; null means that none is wanted.
         */
        Object onCapture();

        void onFrame(Object capture, Frame frame);
    }

    enum TextInput { NONE, TEXT, PASSWORD, TEL, URL, EMAIL, NUMBER, DECIMAL, SEARCH }

    /** Borrowed on the engine's UI thread only. Never retain the buffer past this call. */
    interface LocalFrameListener {
        void pixels(int width, int height, ByteBuffer bgra);
        default void pixels(int width, int height, ByteBuffer bgra, long revision) { pixels(width, height, bgra); }
        default void keyboard(TextInput mode) { keyboard(mode, 0); }
        default void keyboard(TextInput mode, long focus) { keyboard(mode, focus, mode != TextInput.NONE); }
        default void keyboard(TextInput mode, long focus, boolean show) {}
    }

    /** Something on a page. {@code handle} is the engine's own, or null for what cannot be acted on. */
    record Node(String role, String name, Object handle, Boolean checked, Boolean disabled, String href, String value) {
        public Node(String role, String name, Object handle) {
            this(role, name, handle, null, null, null, null);
        }
    }

    record Snapshot(List<Node> nodes, boolean truncated) {
    }

    /** How to find elements: by exact role and accessible name, or by CSS selector. The other is null. */
    record Locator(String role, String name, String css) {
    }

    /** An encoded image. */
    record Frame(byte[] bytes, String mimeType, int width, int height) {
    }

    /**
     * What came of a script or a DevTools method of the agent's. {@code json} is
     * its result as the engine wrote it, or null when it has none. {@code error}
     * is empty, or a fixed code when it failed; {@code message} then says why in
     * the page's or the engine's own words, for the agent and for no log.
     */
    record Reply(String json, String error, String message) {
        public static Reply of(String json) {
            return new Reply(json, "", "");
        }

        public static Reply failed(String error, String message) {
            return new Reply(null, error, message);
        }

        /** Never the text: these objects may end up in a log. */
        @Override
        public String toString() {
            return "Reply[" + error + "]";
        }
    }

    /** Input of the owner's, already bound to the document it was meant for. */
    record OwnerInput(Kind kind, Phase phase, float x, float y, float dx, float dy, int pointer, Key key, String text) {
        public enum Kind { TOUCH, MOUSE, WHEEL, KEY, COMPOSE, COMMIT, FINISH_COMPOSING, CANCEL_COMPOSING }

        public enum Phase { DOWN, MOVE, UP, CANCEL }

        /** Keys that do something other than write; text goes through COMPOSE and COMMIT. */
        public enum Key {
            ENTER, TAB, BACKSPACE, DELETE, ESCAPE, LEFT, RIGHT, UP, DOWN, HOME, END, PAGE_UP, PAGE_DOWN, SPACE
        }

        public static OwnerInput touch(Phase phase, float x, float y, int pointer) {
            return new OwnerInput(Kind.TOUCH, phase, x, y, 0, 0, pointer, null, null);
        }

        public static OwnerInput mouse(Phase phase, float x, float y) {
            return new OwnerInput(Kind.MOUSE, phase, x, y, 0, 0, 0, null, null);
        }

        /** Positive {@code dy} moves down the page, as in a web page's own wheel events. */
        public static OwnerInput wheel(float x, float y, float dx, float dy) {
            return new OwnerInput(Kind.WHEEL, null, x, y, dx, dy, 0, null, null);
        }

        public static OwnerInput key(Key key) {
            return new OwnerInput(Kind.KEY, null, 0, 0, 0, 0, 0, key, null);
        }

        /** Text that is still being put together, such as a Korean syllable; replaces the one before. */
        public static OwnerInput compose(String text) {
            return new OwnerInput(Kind.COMPOSE, null, 0, 0, 0, 0, 0, null, text);
        }

        /** Finished text; ends a composition and takes its place. */
        public static OwnerInput commit(String text) {
            return new OwnerInput(Kind.COMMIT, null, 0, 0, 0, 0, 0, null, text);
        }

        /** Keeps the text being composed as it is, or drops it. */
        public static OwnerInput endComposing(boolean keep) {
            return new OwnerInput(keep ? Kind.FINISH_COMPOSING : Kind.CANCEL_COMPOSING, null, 0, 0, 0, 0, 0, null, null);
        }

        /** Whether it lands at a place on the page, which has to be the one the owner sees. */
        public boolean pointed() {
            return kind == Kind.TOUCH || kind == Kind.MOUSE || kind == Kind.WHEEL;
        }

        /** Never the text: these objects may end up in a log. */
        @Override
        public String toString() {
            return "OwnerInput[" + kind + "]";
        }
    }

    /** One tab. After {@link #close} every other method fails with {@code page_closed}. */
    interface Tab {
        /** The address of the tab's page, for the owner and for {@link UrlPolicy}'s sake; never logged. */
        String url();

        default String title() { return ""; }

        Mode mode();
        default boolean surface() { return false; }
        default boolean parked() { return false; }
        /** Nonblocking. A close callback can race with history capture. */
        default boolean closed() { return false; }
        default boolean canGoBack() { return false; }
        default boolean canGoForward() { return false; }
        default int progress() { return 100; }
        default void configurationChanged() {}
        default void exitFullscreen() {}
        default void tabLimit() {}
        default void flush(Op op) throws BrowserException { op.check(); }

        /** Opaque, process-local history. A missing or rejected state falls back to load(). */
        default byte[] serializeNavigationState(Op op) throws BrowserException { return null; }
        default boolean restoreNavigationState(byte[] state, String url, Op op) throws BrowserException {
            return false;
        }

        /** UI thread only. The platform container stays opaque to the plain Java session. */
        default Object present(Presentation presentation) { return null; }
        /** UI thread. Current focused field type for reattaching without forcing the keyboard open. */
        default EditorFocus editorFocus() { return new EditorFocus(TextInput.NONE, 0); }
        /** Any thread. Unbind only this host, without destroying an off-screen renderer. */
        default void hide(SurfaceHost host, boolean destroy) {}

        /** Opens an address that was already checked. Only off-screen callers wait for the page. */
        void load(String url, Op op) throws BrowserException;

        /** Fails with {@code no_history} when there is no page to go back to. */
        void back(Op op) throws BrowserException;

        void forward(Op op) throws BrowserException;

        void reload(Op op) throws BrowserException;

        /**
         * Changes the page's size. The page stays, but {@link TabListener#onDocument}
         * is told at the moment the size changes: no place on it is where it was.
         */
        void resize(Mode mode, Op op) throws BrowserException;

        /** What the page shows, in reading order, omitting sensitive fields’ values. */
        Snapshot snapshot(int maxNodes, Op op) throws BrowserException;

        /** The visible elements that match, at most {@code limit}. */
        List<Node> find(Locator locator, int limit, Op op) throws BrowserException;

        /** Whether an element is still in the page and still what it was. */
        boolean present(Node node, Op op) throws BrowserException;

        /** A field's value or an element's text. Fails with {@code sensitive_field} for a password or a code. */
        String readField(Node node, Op op) throws BrowserException;

        /**
         * Clicks one element. Fails with {@code stale_ref} when it is gone or is
         * something else by now, and with {@code obscured} when it is covered.
         */
        void click(Node node, Op op) throws BrowserException;

        /** Replaces what a field holds, or picks the option of a list with this text. */
        void type(Node node, String text, boolean submit, Op op) throws BrowserException;

        /** Inserts at the selection. A null node means the currently focused editor. */
        void paste(Node node, PasteSource source, boolean guarded, Op op) throws BrowserException;

        void press(OwnerInput.Key key, Op op) throws BrowserException;

        /** Scrolls the page, or what scrolls around {@code node}. False when it was at the end. */
        boolean scroll(boolean down, Node node, Op op) throws BrowserException;

        /** Fails with {@code sensitive_field} while the page shows a field for a password, a code or a card. */
        Frame screenshot(boolean png, Op op) throws BrowserException;

        /**
         * Runs a script of the agent's as the page's own scripts run: an expression,
         * or a function that is called with {@code arg}, which is JSON or null for
         * none. A promise is waited for. What the script throws is a {@link Reply}
         * and no exception, and so is a result of more than {@code maxResult} bytes.
         */
        Reply evaluate(String script, String arg, int maxResult, Op op) throws BrowserException;

        /** Calls a method of the DevTools protocol on this page that {@link DevToolsRules} allows. */
        Reply cdp(String method, String params, int maxResult, Op op) throws BrowserException;

        /** Starts sending pictures of the page as it changes, or stops with null. Does not wait. */
        void setFrameListener(FrameListener listener);

        /** Independent of the encoded stream. Attaching requests a fresh repaint, never changes focus. */
        default void setLocalListener(LocalFrameListener listener) { setLocalListener(listener, false); }
        void setLocalListener(LocalFrameListener listener, boolean interactive);

        /** Release unfinished input after a failure. Post to the UI thread if necessary. */
        default void resetInput() {}

        void input(OwnerInput input, Op op) throws BrowserException;

        /**
         * Stops what the page is loading and lifts what is pressed on it. For a
         * pause and for the moment before the owner takes over. Any thread; does not wait.
         */
        void stop();

        /**
         * Returns once nothing that was asked of the page before is still under
         * way in it: no load, no call, no input. What a script of the agent's has
         * left in the page, such as a timer or a promise, is the page's own by then.
         * Fails with {@code busy} when the page does not get there in time. A page
         * that has crashed or was closed has nothing under way. After {@link #stop}.
         */
        void drain(Op op) throws BrowserException;

        /** Does not wait. Safe to call twice. */
        void close();
    }

    /** Answers at once, without starting anything. */
    Availability availability();

    /**
     * Starts the engine unless it runs, which can take seconds. {@code profile}
     * is the only one to keep: what is left of others is deleted here.
     */
    void start(String profile, UrlPolicy policy, Op op) throws BrowserException;

    /** Opens an empty tab that keeps its cookies and site data in {@code profile}. */
    Tab openTab(String profile, Mode mode, TabListener listener, Op op) throws BrowserException;

    /** Only for an already persisted, local owner turn. */
    Tab openSurface(SurfaceHost host, String profile, Mode mode, TabListener listener, Op op) throws BrowserException;

    /**
     * Deletes a profile that no tab uses: now, or before the engine starts the
     * next time if it still holds the files. Never called again with a name that
     * is used later. Does not wait.
     */
    void deleteProfile(String profile);
}
