package me.hyunseob.droidpod.browser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Locator;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Node;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Op;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.PasteSource;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Snapshot;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Reads one Chromium page and acts on it over the DevTools protocol, without
 * knowing how the protocol and the inputs reach the page. What a page shows
 * comes from its accessibility tree; where it shows it, from a layout snapshot.
 *
 * <p>The page's own scripts are never used: helper functions run in a separate
 * world, where the page can neither see nor replace them, and are fixed in
 * this file. Clicks and typed text go in as the engine's native input. Only
 * {@link #evaluate} runs in the page's own world, and what the agent wrote.
 *
 * <p>An element is known by Chromium's id of its node and by the role and name
 * it had when it was seen. Both have to be the same when it is used: pages
 * reuse a node for something else.
 *
 * <p>What a field for a password, a
 * code or a card holds is neither read nor shown, wherever the page repeats it.
 * {@link #SECRET} is the one rule for which fields those are.
 */
final class PageDriver {
    interface Cdp {
        /**
         * Runs a method on the page and gives its result as JSON. Null when the
         * protocol refused it, which mostly means that the node or the document
         * is gone. With {@code commit}, {@link Op#commit} is asked right before.
         */
        String call(String method, String params, boolean commit, Op op) throws BrowserException;

        /**
         * Runs a method on the agent's behalf, after {@link Op#commit}, and tells
         * a refusal's reason as well. One that is given up on is forgotten: a
         * promise that never settles must not keep the page busy.
         */
        Answer ask(String method, String params, Op op) throws BrowserException;
    }

    /** The result of a method, or the protocol's error. */
    record Answer(boolean ok, String json, boolean oversized) {
        Answer(boolean ok, String json) { this(ok, json, false); }
    }

    /** Native input. Every method asks {@link Op#commit} right before it delivers. */
    interface Hand {
        void click(int x, int y, Op op) throws BrowserException;

        /** Puts text in place of the selection; empty text deletes it. */
        void write(String text, Op op) throws BrowserException;

        default void point(int x, int y, int scroll) {}
    }

    /** {@code dom} is acted on; {@code named} is the node that had the role and the name. */
    private record Element(String frame, int dom, int named, String role, String name) {
    }

    private static final String WORLD = "droidpod";
    private static final String GROUP = "droidpod";
    private static final int MAX_FRAMES = 10;
    private static final int MIN_FRAME = 10;
    private static final int MAX_DEPTH = 3;
    private static final int MAX_NAME = 300;
    private static final int MAX_LINE = 1000;
    /** A shorter text that a secret contains, or the other way round, is mere chance. */
    private static final int MIN_SECRET = 4;
    /** What a page may take to describe, in characters. */
    private static final int MAX_JSON = 40_000_000;
    /** What an exception may take to describe, in characters. */
    private static final int MAX_THROWN = 200_000;
    private static final String EVALUATE_FAILED = "evaluate_failed";
    private static final String CDP_FAILED = "cdp_failed";
    private static final long SETTLE_MS = 1000;
    private static final long WRITE_MS = 500;
    private static final long STEP_MS = 40;

    /** What can be clicked, typed into or picked. */
    private static final Set<String> INTERACTIVE = Set.of("button", "link", "textbox", "searchbox", "combobox",
            "checkbox", "radio", "switch", "slider", "spinbutton", "menuitem", "menuitemcheckbox",
            "menuitemradio", "option", "tab", "treeitem", "listbox", "date", "datetime", "time", "color");
    /** What says something about the page by its name alone. */
    private static final Set<String> NAMED = Set.of("heading", "image", "dialog", "alertdialog", "progressbar", "meter");
    /** Fields that are never named after what they hold, unlike a heading somebody can edit. */
    private static final Set<String> FIELDS = Set.of("textbox", "searchbox", "combobox", "spinbutton", "listbox",
            "slider", "date", "datetime", "time", "color");
    /** Chromium's own role names that mean one of the above. */
    private static final Map<String, String> ROLES = Map.of("StaticText", "text", "img", "image",
            "DisclosureTriangle", "button", "DisclosureTriangleGrouped", "button", "PopUpButton", "combobox",
            "Date", "date", "DateTime", "datetime", "InputTime", "time", "ColorWell", "color");

    private final Cdp cdp;
    private final Hand hand;

    PageDriver(Cdp cdp, Hand hand) {
        this.cdp = cdp;
        this.hand = hand;
    }

    // ---- Looking ------------------------------------------------------------------------

    Snapshot snapshot(Mode mode, int maxNodes, Op op) throws BrowserException {
        try {
            List<Layout> documents = layout(op);
            Viewport view = viewport(mode, op);
            Reader reader = new Reader(documents, maxNodes, op);
            reader.read(0, view.visible(), 0, 0, 0);
            return new Snapshot(reader.out, reader.truncated);
        } finally {
            release(op);
        }
    }

    List<Node> find(Locator locator, int limit, Op op) throws BrowserException {
        List<Node> found = new ArrayList<>();
        try {
            for (String frame : frames(op)) {
                if (locator.css() != null) findCss(frame, locator.css(), limit, found, op);
                else findNamed(frame, locator.role(), locator.name(), limit, found, op);
                if (found.size() >= limit) break;
            }
        } finally {
            release(op);
        }
        return found;
    }

    boolean present(Node node, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        return same(e, op) && (e.role.equals("option") || !quads(params("backendNodeId", e.dom), op).isEmpty());
    }

    String readField(Node node, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        try {
            JSONObject answer = value(run(target(e, op), READ, false, op));
            String refused = answer.optString("refused");
            if (!refused.isEmpty()) throw refused(refused);
            return answer.optString("value");
        } finally {
            release(op);
        }
    }

    /**
     * Whether the page asks for a password, a code or card details right now, in
     * view or a scroll away. Pictures of such a page are for the owner only.
     */
    boolean asksForSecret(Op op) throws BrowserException {
        for (String frame : frames(op)) {
            JSONObject answer = call("Runtime.evaluate", params("expression", ASKS,
                    "contextId", world(frame, op), "returnByValue", true), false, op);
            if (value(answer).optBoolean("asks")) return true;
        }
        return false;
    }

    /** Returns once the document has drawn something, or a while after it should have. */
    void shown(Op op) throws BrowserException {
        cdp.call("Runtime.evaluate", SHOWN, false, op);
    }

    /** Returns once the page has worked off the input it got before. */
    void settle(Op op) throws BrowserException {
        call("Runtime.evaluate", params("expression", SETTLED, "contextId", world(mainFrame(op), op),
                "awaitPromise", true), false, op);
    }

    /** Whether the page has been laid out for a viewport of this size. */
    boolean fits(Mode mode, Op op) throws BrowserException {
        JSONObject metrics = need(call("Page.getLayoutMetrics", params(), false, op));
        JSONObject visual = metrics.optJSONObject("cssVisualViewport");
        int width;
        if (visual != null && visual.optDouble("scale", 0) > 0 && visual.optDouble("clientWidth", 0) > 0) {
            // Unscaled mobile pages lay out wider than mode.width and shrink via page scale.
            width = (int) Math.round(visual.optDouble("clientWidth") * visual.optDouble("scale"));
        } else {
            JSONObject layout = metrics.optJSONObject("cssLayoutViewport");
            width = layout == null ? 0 : layout.optInt("clientWidth");
        }
        // A scroll bar may take some of the width.
        return width <= mode.width && width > mode.width - 25;
    }

    // ---- Acting --------------------------------------------------------------------------

    void click(Mode mode, Node node, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        try {
            String target = target(e, op);
            String refused = value(run(target, CLICKABLE, false, op)).optString("refused");
            if (!refused.isEmpty()) throw refused(refused);
            String boxed = result(run(target, BOXED, false, op)).optString("objectId");
            if (boxed.isEmpty()) throw refused("not_visible");
            call("DOM.scrollIntoViewIfNeeded", params("objectId", boxed), false, op);
            List<double[]> places = settled(boxed, op);
            if (places.isEmpty()) throw refused("not_visible");
            Viewport view = viewport(mode, op);
            boolean inView = false;
            for (int[] point : points(places, view.clickArea())) {
                inView = true;
                int clickX = view.clickX(point[0], mode);
                int clickY = view.clickY(point[1], mode);
                // Hit-test the exact CSS coordinate that the rounded OSR viewport pixel maps back to.
                int[] actual = {view.hitCssX(clickX), view.hitCssY(clickY)};
                if (!hits(e, target, actual, view, op)) continue;
                // The layout or the node may have changed while this was found out.
                if (!same(e, op)) throw stale();
                hand.click(clickX, clickY, op);
                return;
            }
            throw refused(inView ? "obscured" : "not_visible");
        } finally {
            release(op);
        }
    }

    void checkKey(Op op) throws BrowserException {
        for (String frame : frames(op)) {
            JSONObject result = call("Runtime.evaluate", params("expression", FOCUSED_SECRET,
                    "contextId", world(frame, op), "returnByValue", true), false, op);
            if (value(result).optBoolean("secret", true)) throw refused("sensitive_field");
        }
    }

    void paste(Node node, PasteSource source, boolean guarded, Op op) throws BrowserException {
        try {
            // Pin the element before Android takes focus. Do not put the clip in a script,
            // a field-value comparison, or any page-supplied error.
            Element e = node == null ? null : (Element) node.handle();
            String editor = e == null ? focusedEditor(op) : target(e, op);
            checkPaste(editor, guarded, e == null, op);
            String text = source.read();
            if (e != null) {
                if (!same(e, op)) throw stale();
                point(value(run(editor, FOCUS_PASTE, true, op)), 0);
            }
            // A focus handler may have moved focus, removed the input or changed its type.
            checkPaste(editor, guarded, true, op);
            need(call("Input.insertText", params("text", text), true, op));
        } finally {
            release(op);
        }
    }

    private String focusedEditor(Op op) throws BrowserException {
        for (String frame : frames(op)) {
            JSONObject active = result(call("Runtime.evaluate", params("expression", ACTIVE_EDITOR,
                    "contextId", world(frame, op), "objectGroup", GROUP), false, op));
            String id = active.optString("objectId");
            if (!id.isEmpty()) return id;
        }
        throw refused("not_editable");
    }

    private void checkPaste(String editor, boolean guarded, boolean focused, Op op) throws BrowserException {
        JSONObject answer = value(run(editor, PASTE_CHECK, false, op, guarded, focused));
        if (!answer.optBoolean("editable")) throw refused(answer.optString("refused", "not_editable"));
    }

    void type(Node node, String text, boolean submit, Op op) throws BrowserException {
        Element e = (Element) node.handle();
        try {
            String target = target(e, op);
            JSONObject field = value(run(target, FIELD, false, op, text, submit));
            String refused = field.optString("refused");
            if (!refused.isEmpty()) throw refused(refused);
            if (!field.optString("kind").equals("text")) {
                // Lists, dates and colors open a picker of the phone's when they are clicked.
                point(value(run(target, SET, true, op, text)), 0);
                return;
            }
            JSONObject focused = value(run(target, FOCUS, true, op));
            if (!focused.optBoolean("focused")) {
                throw BrowserException.failed("not_editable", "The field did not take the focus.");
            }
            point(focused, 0);
            if (text.isEmpty() && !focused.optBoolean("filled")) return;
            hand.write(text, op);
            // Input and script calls take different ways to the page: without
            // this, a click right after could overtake the text.
            long until = System.nanoTime() + WRITE_MS * 1_000_000;
            while (!value(run(target, WRITTEN, false, op, text)).optBoolean("written")
                    && System.nanoTime() < until) {
                sleep(op);
            }
        } finally {
            release(op);
        }
    }

    private void point(JSONObject result, int scroll) {
        if (result.has("x") && result.has("y")) hand.point(result.optInt("x"), result.optInt("y"), scroll);
    }

    boolean scroll(boolean down, Node node, Op op) throws BrowserException {
        try {
            String target;
            if (node != null) {
                target = target((Element) node.handle(), op);
            } else {
                JSONObject document = need(call("Runtime.evaluate", params("expression", "document",
                        "contextId", world(mainFrame(op), op), "objectGroup", GROUP), false, op));
                target = result(document).optString("objectId");
            }
            JSONObject result = value(run(target, SCROLL, true, op, down));
            point(result, down ? 1 : -1);
            return result.optBoolean("moved");
        } finally {
            release(op);
        }
    }

    // ---- What the agent runs itself -----------------------------------------------------------

    /**
     * {@code timeoutMs} ends a script that does not let go of the page. How long
     * its promise takes is up to the operation.
     */
    Reply evaluate(String script, String arg, int maxResult, long timeoutMs, Op op) throws BrowserException {
        Answer answer = cdp.ask("Runtime.evaluate", params("expression", boundedExpression(script, arg, maxResult), "awaitPromise", true,
                "returnByValue", true, "silent", true, "timeout", Math.max(1, timeoutMs)).toString(), op);
        if (answer.oversized()) return bounded(null, maxResult);
        if (!answer.ok()) return Reply.failed(EVALUATE_FAILED, reason(answer.json()));
        try {
            JsonReader thrown = JsonReader.member(answer.json(), "exceptionDetails");
            if (thrown != null) {
                String message = thrown(thrown.nextRaw(MAX_THROWN));
                if (message.contains("DroidPodResultTooLarge")) return bounded(null, maxResult);
                return Reply.failed(EVALUATE_FAILED, message);
            }
            JsonReader result = JsonReader.member(answer.json(), "result");
            if (result == null) throw new JSONException("result");
            result.beginObject();
            for (String key; (key = result.nextKey()) != null; ) {
                if (key.equals("value")) return bounded(result.nextRaw(maxResult), maxResult);
                if (!key.equals("unserializableValue")) {
                    result.skip();
                    continue;
                }
                // What JSON.stringify does with a number that JSON has no word for.
                String number = result.nextString();
                if (number.equals("-0")) return Reply.of(number);
                if (!number.endsWith("n")) return Reply.of("null");
                return Reply.failed(EVALUATE_FAILED, "The result is a BigInt, which JSON cannot hold. Return a string.");
            }
            return Reply.of(null);
        } catch (JSONException e) {
            return Reply.failed(EVALUATE_FAILED, "The result could not be read.");
        }
    }

    Reply cdp(String method, String params, int maxResult, Op op) throws BrowserException {
        Answer answer = cdp.ask(method, params, op);
        if (answer.oversized()) return bounded(null, maxResult);
        if (!answer.ok()) return Reply.failed(CDP_FAILED, reason(answer.json()));
        String json = answer.json();
        return json == null || json.isEmpty() ? Reply.failed(CDP_FAILED, "Missing DevTools response.")
                : bounded(json.length() > maxResult ? null : json, maxResult);
    }

    /**
     * The script stands in a function of its own, so that it can neither see the
     * names used here nor change them. It is not evaluated in the page, which a
     * site's security policy could forbid. The line break ends a comment that the
     * script may end with.
     *
     * <p>Only a script with {@code await} in it gets an async function: what runs
     * after an await is ended by the timeout as well, but without an answer.
     */
    private static String boundedExpression(String script, String arg, int limit) {
        // Serialize once in the renderer. Never send an unbounded value (or a
        // getter that returns different data on a second read) across JNI.
        return String.format(Locale.ROOT, """
                (v => {
                  const pack = x => {
                    if (typeof x === 'string' && x.length > %1$d) throw Error('DroidPodResultTooLarge');
                    const s = JSON.stringify(x);
                    if (s === undefined) return undefined;
                    if (s.length > %1$d || new TextEncoder().encode(s).length > %1$d)
                      throw Error('DroidPodResultTooLarge');
                    return JSON.parse(s);
                  };
                  return v && typeof v.then === 'function' ? Promise.resolve(v).then(pack) : pack(v);
                })(
                """, limit) + expression(script, arg) + "\n)";
    }

    static String expression(String script, String arg) {
        String call = arg == null ? "f()" : "f(JSON.parse(" + JSONObject.quote(arg) + "))";
        String other = arg == null ? "f" : "(() => { throw new TypeError('The script is not a function, so it takes no arg.') })()";
        PageExpression parsed = PageExpression.parse(script);
        boolean waits = parsed.waits();
        String async = waits ? "async " : "";
        return "(" + async + "s => { const f = " + (waits ? "await " : "") + "s(); return typeof f === 'function' ? "
                + call + " : " + other + "; })(" + async + "() => (" + parsed.source() + "\n))";
    }

    private static Reply bounded(String json, int max) {
        if (json != null && json.getBytes(StandardCharsets.UTF_8).length <= max) return Reply.of(json);
        return Reply.failed("output_too_large", "The result is over " + max / 1024 + " KiB. Ask for less of it.");
    }

    /** What an exception says of itself, without where in the script it was. */
    private static String thrown(String details) throws JSONException {
        if (details == null) return "The script threw something too large to tell.";
        JSONObject json = new JSONObject(details);
        JSONObject exception = json.optJSONObject("exception");
        String text = "";
        if (exception != null) {
            text = exception.optString("description");
            if (text.isEmpty() && exception.has("value")) text = exception.optString("value");
        }
        if (text.isEmpty()) text = json.optString("text");
        int trace = text.indexOf("\n    at ");
        return clipped(trace < 0 ? text : text.substring(0, trace), "The script failed.");
    }

    private static String reason(String error) {
        try {
            String message = error == null ? "" : new JSONObject(error).optString("message");
            // All that V8 has to say about a script it has ended.
            if (message.equals("Internal error")) return "Chromium ended it, most likely because it held the page for too long.";
            return clipped(message, "Chromium refused it.");
        } catch (JSONException e) {
            return "Chromium refused it.";
        }
    }

    private static String clipped(String text, String none) {
        String tidy = tidy(text, MAX_LINE);
        return tidy.isEmpty() ? none : tidy;
    }

    // ---- Reading a page ---------------------------------------------------------------------

    /** One node of the accessibility tree. */
    private static final class Ax {
        String id = "";
        boolean isRoot = true;
        String role = "";
        /** Chromium's role and name, to know the node again. */
        String rawRole = "";
        String rawName = "";
        boolean ignored;
        boolean editable;
        /** What it holds, when somebody can type into it. */
        String held = "";
        Boolean checked, disabled;
        String href;
        /** A text that repeats what a secret field holds. */
        boolean secret;
        int dom;
        List<String> childIds = new ArrayList<>(4);
        final List<Ax> children = new ArrayList<>(4);
        private int shown = -1;
        private int holdsField = -1;
    }

    /** One frame's nodes, and what its secret fields hold. */
    private record Tree(Ax root, List<String> secrets) {
    }

    /** Puts together what the viewport shows, in reading order, frames included. */
    private final class Reader {
        final List<Node> out = new ArrayList<>();
        boolean truncated;
        private final List<Layout> documents;
        private final int maxNodes;
        private final Op op;
        private int framesRead;

        // The text that the next piece on the same line is added to.
        private Ax lineParent;
        private double[] lineEnd;
        private StringBuilder line;
        /** The last text, when it was a field's label. */
        private Node label;

        Reader(List<Layout> documents, int maxNodes, Op op) {
            this.documents = documents;
            this.maxNodes = maxNodes;
            this.op = op;
        }

        /** {@code window} is what of the frame can be seen; {@code left} and {@code top}, where the frame is. */
        void read(int document, double[] window, double left, double top, int depth) throws BrowserException {
            Layout layout = document < documents.size() ? documents.get(document) : null;
            if (layout == null || ++framesRead > MAX_FRAMES || depth > MAX_DEPTH) {
                truncated = true;
                return;
            }
            Tree tree = tree(layout.frame, op);
            if (tree == null) {
                if (depth == 0) throw changed();
                return;
            }
            Page page = new Page(layout, window, left, top, tree);
            endLine();
            walk(tree.root, null, "", false, page, layout.frame, depth);
            endLine();
        }

        private void walk(Ax n, Ax parent, String said, boolean inside, Page page, String frame, int depth)
                throws BrowserException {
            if (truncated && out.size() >= maxNodes) return;
            if (!n.ignored) {
                if (n.role.equals("inlinetextbox") || n.role.equals("listmarker") || n.role.equals("linebreak")) return;
                if (n.role.equals("text")) {
                    text(n, parent, said, inside, page, frame);
                    return;
                }
                if (n.role.equals("iframe") || n.role.equals("iframepresentational")) {
                    if (page.box(n.dom) == null || !page.shows(n)) return;
                    Integer child = page.children.get(n.dom);
                    if (child == null) {
                        // A frame of another site runs in a process of its own and cannot be read.
                        add("iframe", clip(n.rawName, MAX_NAME), null);
                    } else {
                        double[] box = page.box(n.dom);
                        read(child, intersect(box, page.window), box[0], box[1], depth + 1);
                    }
                    return;
                }
                boolean acts = n.editable || INTERACTIVE.contains(n.role)
                        || NAMED.contains(n.role) && !inside && page.pointer(n.dom);
                if (acts || NAMED.contains(n.role)) {
                    if (page.shows(n)) {
                        // Keep credentials and their echoes out of names, links and values.
                        String role = n.editable && !INTERACTIVE.contains(n.role) ? "textbox" : n.role;
                        String name = clip(name(n, page.tree), MAX_NAME);
                        if (acts || !name.isEmpty() && !said.contains(name)) {
                            Element handle = acts ? new Element(frame, n.dom, n.dom, n.rawRole, n.rawName) : null;
                            add(role, name, handle);
                            if (handle != null && !out.isEmpty() && last().handle() == handle) {
                                String href = n.href != null && n.href.length() <= 2048 && !tells(n.href, page.tree)
                                        && (n.href.startsWith("https://") || n.href.startsWith("http://")) ? n.href : null;
                                String value = !n.secret && FIELDS.contains(role) && !n.held.isEmpty()
                                        && n.held.length() <= MAX_LINE && !tells(n.held, page.tree) ? n.held : null;
                                out.set(out.size() - 1, new Node(role, name, handle, n.checked, n.disabled, href, value));
                            }
                        }
                        if (!name.isEmpty()) said = name;
                    }
                    if (n.editable) return;
                    inside |= acts;
                }
                parent = n;
            }
            for (Ax child : n.children) walk(child, parent, said, inside, page, frame, depth);
        }

        private void text(Ax n, Ax parent, String said, boolean inside, Page page, String frame) {
            String text = n.rawName;
            if (n.secret || text.isBlank() || !page.shows(n) || tells(text, page.tree)) return;
            if (!said.isEmpty() && said.contains(clip(text, MAX_NAME))) return;
            double[] box = page.box(n.dom);
            if (!inside && page.pointer(n.dom) && page.parents.containsKey(n.dom)) {
                // Not a control, but it looks like one: many pages build theirs from plain text.
                add("text", clip(text, MAX_NAME),
                        new Element(frame, page.parents.get(n.dom), n.dom, n.rawRole, n.rawName));
                return;
            }
            boolean sameLine = line != null && parent == lineParent && box != null && lineEnd != null
                    && Math.min(box[3], lineEnd[3]) - Math.max(box[1], lineEnd[1])
                            > Math.min(box[3] - box[1], lineEnd[3] - lineEnd[1]) / 2;
            if (sameLine && line.length() < MAX_LINE) {
                if (box[0] - lineEnd[2] > 1.5) line.append(' ');
                line.append(text);
            } else {
                endLine();
                line = new StringBuilder(text);
                lineParent = parent;
            }
            lineEnd = box;
        }

        private void endLine() {
            if (line == null) return;
            StringBuilder ended = line;
            line = null;
            lineEnd = null;
            String text = clip(ended.toString(), MAX_LINE);
            boolean isLabel = lineParent != null && lineParent.role.equals("labeltext");
            // The label of a field is the field's name already.
            if (isLabel && !out.isEmpty() && last().handle() != null && last().name().equals(text)) return;
            put("text", text, null);
            label = isLabel ? last() : null;
        }

        private void add(String role, String name, Element handle) {
            endLine();
            if (label != null && handle != null && last() == label && label.name().equals(name)) {
                out.remove(out.size() - 1);
            }
            put(role, name, handle);
        }

        private Node last() {
            return out.get(out.size() - 1);
        }

        private void put(String role, String name, Element handle) {
            if (out.size() >= maxNodes) truncated = true;
            else out.add(new Node(role, name, handle));
        }

        private String clip(String raw, int max) {
            String text = tidy(raw, max);
            // One short of the limit when the cut fell on a space or inside a character.
            if (text.length() >= max - 1) truncated |= tidy(raw, max + 2).length() > text.length();
            return text;
        }
    }

    /** The layout of one document as Chromium reports it: lists that belong together by position. */
    private static final class Layout {
        int frameName = -1;
        String frame = "";
        double scrollX;
        double scrollY;
        /** Per node: Chromium's id, and the position of its parent. */
        int[] ids = {};
        int[] above = {};
        /** Per box: the position of its node, its bounds and the number of its cursor's name. */
        int[] nodes = {};
        double[][] bounds = {};
        int[] cursors = {};
        /** Per frame in the document: the position of its element, and which document it shows. */
        int[] owners = {};
        int[] shown = {};
        int pointer = -1;
    }

    private List<Layout> layout(Op op) throws BrowserException {
        String json = cdp.call("DOMSnapshot.captureSnapshot",
                params("computedStyles", new JSONArray().put("cursor")).toString(), false, op);
        if (json == null) throw changed();
        if (json.length() > MAX_JSON) throw tooLarge();
        List<Layout> documents = new ArrayList<>();
        try {
            JsonReader in = JsonReader.member(json, "documents");
            if (in == null) throw changed();
            for (in.beginArray(); in.more(); ) documents.add(layout(in));
            in = JsonReader.member(json, "strings");
            if (in == null || documents.isEmpty()) throw changed();
            int number = 0;
            for (in.beginArray(); in.more(); number++) {
                String string = in.nextString();
                for (Layout each : documents) {
                    if (each.frameName == number) each.frame = string;
                    if (string.equals("pointer")) each.pointer = number;
                }
            }
        } catch (JSONException e) {
            throw changed();
        }
        return documents;
    }

    private static Layout layout(JsonReader in) throws JSONException {
        Layout out = new Layout();
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; ) {
            switch (key) {
                case "frameId" -> out.frameName = in.nextInt();
                case "scrollOffsetX" -> out.scrollX = in.nextDouble();
                case "scrollOffsetY" -> out.scrollY = in.nextDouble();
                case "nodes" -> {
                    in.beginObject();
                    for (String list; (list = in.nextKey()) != null; ) {
                        switch (list) {
                            case "backendNodeId" -> out.ids = ints(in);
                            case "parentIndex" -> out.above = ints(in);
                            case "contentDocumentIndex" -> {
                                in.beginObject();
                                for (String part; (part = in.nextKey()) != null; ) {
                                    if (part.equals("index")) out.owners = ints(in);
                                    else if (part.equals("value")) out.shown = ints(in);
                                    else in.skip();
                                }
                            }
                            default -> in.skip();
                        }
                    }
                }
                case "layout" -> {
                    in.beginObject();
                    for (String list; (list = in.nextKey()) != null; ) {
                        switch (list) {
                            case "nodeIndex" -> out.nodes = ints(in);
                            case "bounds" -> out.bounds = boxes(in);
                            case "styles" -> out.cursors = firsts(in);
                            default -> in.skip();
                        }
                    }
                }
                default -> in.skip();
            }
        }
        return out;
    }

    private static int[] ints(JsonReader in) throws JSONException {
        int[] out = new int[256];
        int n = 0;
        for (in.beginArray(); in.more(); ) {
            if (n == out.length) out = Arrays.copyOf(out, n * 2);
            out[n++] = in.nextInt();
        }
        return Arrays.copyOf(out, n);
    }

    /** The first number of each list, or -1. */
    private static int[] firsts(JsonReader in) throws JSONException {
        int[] out = new int[256];
        int n = 0;
        for (in.beginArray(); in.more(); ) {
            if (n == out.length) out = Arrays.copyOf(out, n * 2);
            int first = -1;
            int k = 0;
            for (in.beginArray(); in.more(); k++) {
                int value = in.nextInt();
                if (k == 0) first = value;
            }
            out[n++] = first;
        }
        return Arrays.copyOf(out, n);
    }

    private static double[][] boxes(JsonReader in) throws JSONException {
        List<double[]> out = new ArrayList<>();
        for (in.beginArray(); in.more(); ) {
            double[] box = new double[4];
            int k = 0;
            for (in.beginArray(); in.more(); k++) {
                double value = in.nextDouble();
                if (k < 4) box[k] = value;
            }
            out.add(box);
        }
        return out.toArray(new double[0][]);
    }

    /** What of one document is in view, and where, in the pixels of the whole page's viewport. */
    private static final class Page {
        final double[] window;
        final Tree tree;
        final Map<Integer, Integer> parents = new HashMap<>();
        final Map<Integer, Integer> children = new HashMap<>();
        private final Map<Integer, double[]> boxes = new HashMap<>();
        private final Set<Integer> pointers = new HashSet<>();

        Page(Layout layout, double[] window, double left, double top, Tree tree) throws BrowserException {
            this.window = window;
            this.tree = tree;
            int boxCount = layout.nodes.length;
            if (layout.above.length != layout.ids.length || layout.bounds.length != boxCount
                    || layout.cursors.length != boxCount || layout.owners.length != layout.shown.length) {
                throw changed();
            }
            double dx = left - layout.scrollX;
            double dy = top - layout.scrollY;
            for (int i = 0; i < boxCount; i++) {
                double[] b = layout.bounds[i];
                double[] box = {b[0] + dx, b[1] + dy, b[0] + dx + b[2], b[1] + dy + b[3]};
                int node = layout.nodes[i];
                if (node < 0 || node >= layout.ids.length || empty(intersect(box, window))) continue;
                int id = layout.ids[node];
                boxes.putIfAbsent(id, box);
                int up = layout.above[node];
                if (up >= 0 && up < layout.ids.length) parents.put(id, layout.ids[up]);
                if (layout.cursors[i] >= 0 && layout.cursors[i] == layout.pointer) pointers.add(id);
            }
            for (int i = 0; i < layout.owners.length; i++) {
                if (layout.owners[i] < layout.ids.length) children.put(layout.ids[layout.owners[i]], layout.shown[i]);
            }
        }

        /** Null when it is out of view or takes up no space. */
        double[] box(int dom) {
            return boxes.get(dom);
        }

        boolean pointer(int dom) {
            if (pointers.contains(dom)) return true;
            Integer up = parents.get(dom);
            return up != null && pointers.contains(up);
        }

        /** Whether any of it is in view. An element without a box of its own is where its content is. */
        boolean shows(Ax n) {
            if (n.shown < 0) {
                boolean shown = boxes.containsKey(n.dom);
                for (int i = 0; !shown && i < n.children.size(); i++) shown = shows(n.children.get(i));
                n.shown = shown ? 1 : 0;
            }
            return n.shown == 1;
        }
    }

    /** The accessibility tree of one frame, or null when the frame is gone. */
    private Tree tree(String frame, Op op) throws BrowserException {
        // A SPA can replace a sensitive field while Chromium is taking the tree.
        Set<Integer> fields = new HashSet<>();
        Set<Integer> texts = new HashSet<>();
        if (!collectSecrets(frame, fields, texts, op)) return null;
        String json = cdp.call("Accessibility.getFullAXTree", params("frameId", frame).toString(), false, op);
        if (json == null) return null;
        if (json.length() > MAX_JSON) throw tooLarge();
        if (!collectSecrets(frame, fields, texts, op)) return null;
        Map<String, Ax> byId = new HashMap<>();
        Ax root = null;
        try {
            JsonReader in = JsonReader.member(json, "nodes");
            if (in == null) return null;
            for (in.beginArray(); in.more(); ) {
                Ax ax = ax(in);
                byId.put(ax.id, ax);
                if (root == null && ax.isRoot) root = ax;
            }
        } catch (JSONException e) {
            throw changed();
        }
        for (Ax ax : byId.values()) {
            for (String id : ax.childIds) {
                Ax child = byId.get(id);
                if (child != null && child != ax) ax.children.add(child);
            }
            ax.childIds = List.of();
        }
        return root == null ? null : new Tree(root, conceal(byId.values(), fields, texts));
    }

    /** False if the frame is gone and its tree must be discarded. */
    private boolean collectSecrets(String frame, Set<Integer> fields, Set<Integer> texts, Op op) throws BrowserException {
        JSONObject world = worldOrNull(frame, op);
        if (world == null) return false;
        for (JSONObject node : describe(call("Runtime.evaluate", params("expression", SECRETS,
                "contextId", world.optInt("executionContextId"), "objectGroup", GROUP), false, op), op)) {
            (node.optInt("nodeType") == 3 ? texts : fields).add(node.optInt("backendNodeId"));
        }
        return true;
    }

    /** Marks what repeats a secret, and returns what the secret fields hold, for the names that contain it. */
    private List<String> conceal(Iterable<Ax> nodes, Set<Integer> fields, Set<Integer> texts) {
        List<String> held = new ArrayList<>();
        if (fields.isEmpty()) return held;
        for (Ax ax : nodes) {
            ax.secret = texts.contains(ax.dom) || fields.contains(ax.dom);
            String value = fields.contains(ax.dom) ? bare(ax.held) : "";
            if (value.length() >= MIN_SECRET) held.add(value);
        }
        return held;
    }

    /** The nodes in a list that a helper function returned, as the protocol describes them. */
    private List<JSONObject> describe(JSONObject answer, Op op) throws BrowserException {
        List<JSONObject> out = new ArrayList<>();
        String id = result(answer).optString("objectId");
        if (id.isEmpty()) return out;
        JSONArray entries = need(call("Runtime.getProperties",
                params("objectId", id, "ownProperties", true), false, op)).optJSONArray("result");
        for (int i = 0; entries != null && i < entries.length(); i++) {
            JSONObject entry = entries.optJSONObject(i);
            JSONObject value = entry == null ? null : entry.optJSONObject("value");
            if (value == null || !"node".equals(value.optString("subtype"))) continue;
            JSONObject about = call("DOM.describeNode", params("objectId", value.optString("objectId")), false, op);
            JSONObject node = about == null ? null : about.optJSONObject("node");
            if (node == null) throw changed();
            try {
                out.add(node.put("objectId", value.optString("objectId")));
            } catch (JSONException e) {
                throw changed();
            }
        }
        return out;
    }

    private static Ax ax(JsonReader in) throws JSONException {
        Ax ax = new Ax();
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; ) {
            switch (key) {
                case "nodeId" -> ax.id = in.nextString();
                case "parentId" -> ax.isRoot = in.nextString().isEmpty();
                case "ignored" -> ax.ignored = in.nextBoolean();
                case "backendDOMNodeId" -> ax.dom = in.nextInt();
                case "role" -> ax.rawRole = value(in);
                case "name" -> ax.rawName = value(in);
                case "value" -> ax.held = value(in);
                case "childIds" -> {
                    for (in.beginArray(); in.more(); ) ax.childIds.add(in.nextString());
                }
                case "properties" -> {
                    for (in.beginArray(); in.more(); ) {
                        String name = "";
                        String value = "";
                        in.beginObject();
                        for (String part; (part = in.nextKey()) != null; ) {
                            if (part.equals("name")) name = in.nextString();
                            else if (part.equals("value")) value = propertyValue(in);
                            else in.skip();
                        }
                        if (name.equals("url")) ax.href = value;
                        if ("true".equals(value) || "false".equals(value)) {
                            if (name.equals("checked")) ax.checked = Boolean.valueOf(value);
                            if (name.equals("disabled")) ax.disabled = Boolean.valueOf(value);
                        }
                        if (name.equals("editable")) ax.editable = value.equals("plaintext") || value.equals("richtext");
                    }
                }
                default -> in.skip();
            }
        }
        ax.role = role(ax.rawRole);
        return ax;
    }

    /** The string in an object's {@code value}; empty for anything else. */
    private static String propertyValue(JsonReader in) throws JSONException {
        String value = "";
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; ) {
            if (!key.equals("value")) in.skip();
            else if (in.isString()) value = in.nextString();
            else value = in.nextRaw(8);
        }
        return value;
    }

    private static String value(JsonReader in) throws JSONException {
        String value = "";
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; ) {
            if (key.equals("value") && in.isString()) value = in.nextString();
            else in.skip();
        }
        return value;
    }

    /**
     * What an element is called. Chromium puts the value of a field into the
     * name of what surrounds it, so such a name is made again without it.
     */
    private static String name(Ax n, Tree tree) {
        String name = n.rawName;
        if (n.editable) {
            if (!FIELDS.contains(n.role)) return "";
        } else if (holdsField(n)) {
            StringBuilder text = new StringBuilder();
            plainText(n, text);
            name = text.toString();
        }
        return tells(name, tree) ? "" : name;
    }

    /** Whether a text gives away what a secret field holds. A name may refer to the field from anywhere. */
    private static boolean tells(String text, Tree tree) {
        if (tree.secrets.isEmpty()) return false;
        String bare = bare(text);
        for (String secret : tree.secrets) if (bare.contains(secret)) return true;
        return false;
    }

    /** Without the spaces and dashes that a page puts into a card number. */
    private static String bare(String text) {
        StringBuilder out = new StringBuilder(text.length());
        text.codePoints().filter(Character::isLetterOrDigit).forEach(out::appendCodePoint);
        return out.toString();
    }

    private static boolean holdsField(Ax n) {
        if (n.holdsField < 0) {
            boolean holds = n.editable || n.secret;
            for (int i = 0; !holds && i < n.children.size(); i++) holds = holdsField(n.children.get(i));
            n.holdsField = holds ? 1 : 0;
        }
        return n.holdsField == 1;
    }

    private static void plainText(Ax n, StringBuilder text) {
        if (n.editable || n.secret || text.length() > MAX_LINE) return;
        if (n.role.equals("text")) text.append(n.rawName).append(' ');
        else for (Ax child : n.children) plainText(child, text);
    }

    // ---- Finding -----------------------------------------------------------------------------

    private void findNamed(String frame, String role, String name, int limit, List<Node> found, Op op)
            throws BrowserException {
        Tree tree = tree(frame, op);
        if (tree != null) collect(tree.root, tree, frame, role, tidy(name, MAX_NAME), limit, found, op);
    }

    private void collect(Ax n, Tree tree, String frame, String role, String name, int limit, List<Node> found, Op op)
            throws BrowserException {
        if (found.size() >= limit) return;
        if (!n.ignored) {
            String is = n.editable && !INTERACTIVE.contains(n.role) ? "textbox" : n.role;
            if (is.equals(role) && n.dom != 0 && tidy(name(n, tree), MAX_NAME).equals(name)
                    && (is.equals("option") || !quads(params("backendNodeId", n.dom), op).isEmpty())) {
                found.add(new Node(is, name, new Element(frame, n.dom, n.dom, n.rawRole, n.rawName)));
            }
            if (n.editable) return;
        }
        for (Ax child : n.children) collect(child, tree, frame, role, name, limit, found, op);
    }

    private void findCss(String frame, String css, int limit, List<Node> found, Op op) throws BrowserException {
        JSONObject answer = call("Runtime.evaluate", params(
                "expression", "(" + FIND + ")(" + JSONObject.quote(css) + "," + (limit - found.size()) + ")",
                "contextId", world(frame, op), "objectGroup", GROUP), false, op);
        if (result(answer).optString("objectId").isEmpty()) {
            throw BrowserException.notSent("invalid_args", "The CSS selector is not valid.");
        }
        for (JSONObject dom : describe(answer, op)) {
            Ax ax = partial(dom.optInt("backendNodeId"), op);
            if (ax == null) throw changed();
            ax.dom = dom.optInt("backendNodeId");
            String role = ax.ignored || ax.role.isEmpty() || ax.role.equals("none") ? "generic"
                    : ax.editable && !INTERACTIVE.contains(ax.role) ? "textbox" : ax.role;
            // A partial tree does not say what is around the element or inside it, so the page is asked.
            JSONObject about = value(run(dom.optString("objectId"), ABOUT, false, op, ax.rawName));
            String name = "";
            boolean named = INTERACTIVE.contains(role) || NAMED.contains(role);
            boolean typed = about.optBoolean("inside") || ax.editable && !FIELDS.contains(ax.role);
            if (named && !typed) {
                if (!ax.editable && about.optBoolean("holds")) name = about.optString("text");
                else if (!about.optBoolean("tells")) name = ax.rawName;
            }
            found.add(new Node(role, tidy(name, MAX_NAME), new Element(frame, ax.dom, ax.dom, ax.rawRole, ax.rawName)));
        }
    }

    /** The frames that can be read, the main one first, without the invisible ones pages are full of. */
    private List<String> frames(Op op) throws BrowserException {
        JSONObject tree = need(call("Page.getFrameTree", params(), false, op)).optJSONObject("frameTree");
        List<String> ids = new ArrayList<>();
        frames(tree, 0, ids, op);
        if (ids.isEmpty()) throw changed();
        return ids;
    }

    private void frames(JSONObject tree, int depth, List<String> ids, Op op) throws BrowserException {
        JSONObject frame = tree == null ? null : tree.optJSONObject("frame");
        if (frame == null || depth > MAX_DEPTH || ids.size() >= MAX_FRAMES) return;
        String id = frame.optString("id");
        if (depth > 0) {
            JSONObject owner = call("DOM.getFrameOwner", params("frameId", id), false, op);
            boolean seen = false;
            if (owner != null) {
                for (double[] box : quads(params("backendNodeId", owner.optInt("backendNodeId")), op)) {
                    seen |= box[2] - box[0] >= MIN_FRAME && box[3] - box[1] >= MIN_FRAME;
                }
            }
            if (!seen) return;
        }
        ids.add(id);
        JSONArray children = tree.optJSONArray("childFrames");
        for (int i = 0; children != null && i < children.length(); i++) {
            frames(children.optJSONObject(i), depth + 1, ids, op);
        }
    }

    private String mainFrame(Op op) throws BrowserException {
        JSONObject tree = need(call("Page.getFrameTree", params(), false, op)).optJSONObject("frameTree");
        JSONObject frame = tree == null ? null : tree.optJSONObject("frame");
        if (frame == null) throw changed();
        return frame.optString("id");
    }

    // ---- One element ---------------------------------------------------------------------------

    /** Whether a node is still what it was seen as. */
    private boolean same(Element e, Op op) throws BrowserException {
        Ax ax = partial(e.named, op);
        return ax != null && ax.rawRole.equals(e.role) && ax.rawName.equals(e.name);
    }

    private Ax partial(int dom, Op op) throws BrowserException {
        String json = cdp.call("Accessibility.getPartialAXTree",
                params("backendNodeId", dom, "fetchRelatives", false).toString(), false, op);
        if (json == null) return null;
        try {
            JsonReader in = JsonReader.member(json, "nodes");
            if (in == null) return null;
            in.beginArray();
            return in.more() ? ax(in) : null;
        } catch (JSONException e) {
            throw changed();
        }
    }

    /** The element as an object of the helper world, after a check that it is still the same. */
    private String target(Element e, Op op) throws BrowserException {
        if (!same(e, op)) throw stale();
        String id = object(e.dom, e.frame, op);
        if (id == null) throw stale();
        return id;
    }

    private String object(int dom, String frame, Op op) throws BrowserException {
        JSONObject world = worldOrNull(frame, op);
        if (world == null) return null;
        JSONObject answer = call("DOM.resolveNode", params("backendNodeId", dom,
                "executionContextId", world.optInt("executionContextId"), "objectGroup", GROUP), false, op);
        JSONObject object = answer == null ? null : answer.optJSONObject("object");
        String id = object == null ? "" : object.optString("objectId");
        return id.isEmpty() ? null : id;
    }

    private int world(String frame, Op op) throws BrowserException {
        return need(worldOrNull(frame, op)).optInt("executionContextId");
    }

    private JSONObject worldOrNull(String frame, Op op) throws BrowserException {
        // Asked again every time: Chromium gives the same world for the same name and document.
        return call("Page.createIsolatedWorld", params("frameId", frame, "worldName", WORLD), false, op);
    }

    /**
     * What of the document the screen shows, and how CSS coordinates map to OSR viewport pixels.
     *
     * <p>{@code DOMSnapshot.captureSnapshot} returns document bounds (shifted by layout scroll to
     * layout-viewport coordinates, where the visible area starts at {@code (offsetX, offsetY)}).
     * {@code DOM.getContentQuads} already accounts for visual-viewport pan, so its quads live in
     * {@code (0, 0)..(width, height)} and convert to document coordinates via {@code (visualPageX, visualPageY)}.
     */
    private record Viewport(double visualPageX, double visualPageY, double offsetX, double offsetY,
                            double width, double height, double scale) {
        double[] visible() {
            return new double[] {offsetX, offsetY, offsetX + width, offsetY + height};
        }

        double[] clickArea() {
            return new double[] {0, 0, width, height};
        }

        int clickX(int visualCssX, Mode mode) {
            if (scale == 1) return visualCssX;
            return Math.max(0, Math.min(mode.width - 1, (int) Math.round(visualCssX * scale)));
        }

        int clickY(int visualCssY, Mode mode) {
            if (scale == 1) return visualCssY;
            return Math.max(0, Math.min(mode.height - 1, (int) Math.round(visualCssY * scale)));
        }

        int hitCssX(int clickX) {
            return scale == 1 ? clickX : (int) Math.round(clickX / scale);
        }

        int hitCssY(int clickY) {
            return scale == 1 ? clickY : (int) Math.round(clickY / scale);
        }
    }

    private Viewport viewport(Mode mode, Op op) throws BrowserException {
        JSONObject metrics = need(call("Page.getLayoutMetrics", params(), false, op));
        JSONObject layout = metrics.optJSONObject("cssLayoutViewport");
        if (layout == null) throw changed();
        JSONObject visual = metrics.optJSONObject("cssVisualViewport");
        double scale = visual == null ? 0 : visual.optDouble("scale", 0);
        double width = visual == null ? 0 : visual.optDouble("clientWidth", 0);
        double height = visual == null ? 0 : visual.optDouble("clientHeight", 0);
        if (!(scale > 0) || !(width > 0) || !(height > 0)) {
            return new Viewport(layout.optDouble("pageX", 0), layout.optDouble("pageY", 0),
                    0, 0, mode.width, mode.height, 1);
        }
        double offsetX = visual.optDouble("offsetX", 0);
        double offsetY = visual.optDouble("offsetY", 0);
        double visualPageX = visual.has("pageX") ? visual.optDouble("pageX", 0)
                : layout.optDouble("pageX", 0) + offsetX;
        double visualPageY = visual.has("pageY") ? visual.optDouble("pageY", 0)
                : layout.optDouble("pageY", 0) + offsetY;
        return new Viewport(visualPageX, visualPageY, offsetX, offsetY, width, height, scale);
    }

    /** Whether a click at a point reaches the element, and nothing else that acts on it first. */
    private boolean hits(Element e, String target, int[] point, Viewport view, Op op) throws BrowserException {
        // Asked in the document's CSS coordinates, while honoring CSS pointer-events: none
        // (ignorePointerEventsNone=true would include transparent pass-through overlays).
        JSONObject hit = call("DOM.getNodeForLocation", params(
                "x", point[0] + (int) Math.round(view.visualPageX),
                "y", point[1] + (int) Math.round(view.visualPageY),
                "ignorePointerEventsNone", false), false, op);
        int dom = hit == null ? 0 : hit.optInt("backendNodeId");
        if (dom == 0) return false;
        if (dom == e.dom) return true;
        // Something on top in another frame has no object in this one's world.
        String id = object(dom, e.frame, op);
        return id != null && value(run(target, REACHES, false, op, new JSONObjectId(id))).optBoolean("reaches");
    }

    /** The boxes of an element once they have stopped moving. */
    private List<double[]> settled(String object, Op op) throws BrowserException {
        long until = System.nanoTime() + SETTLE_MS * 1_000_000;
        List<double[]> before = quads(params("objectId", object), op);
        while (true) {
            sleep(op);
            List<double[]> now = quads(params("objectId", object), op);
            boolean still = now.size() == before.size();
            for (int i = 0; still && i < now.size(); i++) still = Arrays.equals(now.get(i), before.get(i));
            if (still || System.nanoTime() >= until) return now;
            before = now;
        }
    }

    /** The boxes of an element that have a size, as left, top, right and bottom in the viewport. */
    private List<double[]> quads(JSONObject node, Op op) throws BrowserException {
        List<double[]> boxes = new ArrayList<>();
        JSONObject answer = call("DOM.getContentQuads", node, false, op);
        JSONArray quads = answer == null ? null : answer.optJSONArray("quads");
        for (int i = 0; quads != null && i < quads.length(); i++) {
            JSONArray q = quads.optJSONArray(i);
            if (q == null || q.length() < 8) continue;
            double[] box = {Double.MAX_VALUE, Double.MAX_VALUE, -Double.MAX_VALUE, -Double.MAX_VALUE};
            for (int k = 0; k < 8; k += 2) {
                box[0] = Math.min(box[0], q.optDouble(k));
                box[1] = Math.min(box[1], q.optDouble(k + 1));
                box[2] = Math.max(box[2], q.optDouble(k));
                box[3] = Math.max(box[3], q.optDouble(k + 1));
            }
            if (!empty(box)) boxes.add(box);
        }
        return boxes;
    }

    /** Where to try a click: the middle first, then around it, in the first few boxes. */
    private static List<int[]> points(List<double[]> places, double[] view) {
        double[][] spots = {{.5, .5}, {.25, .5}, {.75, .5}, {.5, .25}, {.5, .75}, {.1, .5}, {.9, .5}};
        List<int[]> points = new ArrayList<>();
        for (int i = 0; i < Math.min(3, places.size()); i++) {
            double[] box = intersect(places.get(i), view);
            if (empty(box)) continue;
            for (double[] spot : spots) {
                points.add(new int[] {(int) (box[0] + (box[2] - box[0]) * spot[0]),
                        (int) (box[1] + (box[3] - box[1]) * spot[1])});
            }
        }
        return points;
    }

    // ---- Plumbing ---------------------------------------------------------------------------------

    /** An argument that is an object of the page, not a value. */
    private record JSONObjectId(String id) {
    }

    private JSONObject call(String method, JSONObject params, boolean commit, Op op) throws BrowserException {
        String json = cdp.call(method, params.toString(), commit, op);
        try {
            return json == null ? null : new JSONObject(json);
        } catch (JSONException e) {
            throw changed();
        }
    }

    private JSONObject run(String object, String function, boolean commit, Op op, Object... args)
            throws BrowserException {
        JSONArray arguments = new JSONArray();
        for (Object arg : args) {
            arguments.put(arg instanceof JSONObjectId id ? params("objectId", id.id) : params("value", arg));
        }
        // An element is only wanted as an object, everything else only as a value.
        return call("Runtime.callFunctionOn", params("functionDeclaration", function, "objectId", object,
                "arguments", arguments, "returnByValue", !function.equals(BOXED), "objectGroup", GROUP), commit, op);
    }

    private static JSONObject result(JSONObject answer) throws BrowserException {
        JSONObject result = need(answer).optJSONObject("result");
        if (result == null || answer.has("exceptionDetails")) throw changed();
        return result;
    }

    private static JSONObject value(JSONObject answer) throws BrowserException {
        return need(result(answer).optJSONObject("value"));
    }

    /** The page would keep every object alive that it was asked for. */
    private void release(Op op) {
        try {
            call("Runtime.releaseObjectGroup", params("objectGroup", GROUP), false, op);
        } catch (BrowserException ignored) {
            // The call is over. The next one that works releases them.
        }
    }

    private static void sleep(Op op) throws BrowserException {
        try {
            Thread.sleep(STEP_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw BrowserException.failed("request_cancelled", "The browser call was interrupted.");
        }
        op.check();
    }

    private static JSONObject params(Object... pairs) {
        JSONObject json = new JSONObject();
        try {
            for (int i = 0; i < pairs.length; i += 2) json.put((String) pairs[i], pairs[i + 1]);
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
        return json;
    }

    private static JSONObject need(JSONObject answer) throws BrowserException {
        if (answer == null) throw changed();
        return answer;
    }

    private static String role(String raw) {
        String known = ROLES.get(raw);
        return known != null ? known : raw.toLowerCase(Locale.ROOT);
    }

    /** One line without extra space, at most {@code max} long. */
    private static String tidy(String raw, int max) {
        StringBuilder out = new StringBuilder(Math.min(raw.length(), max));
        boolean space = false;
        for (int i = 0; i < raw.length() && out.length() < max; i++) {
            char c = raw.charAt(i);
            if (Character.isWhitespace(c) || c == 0xa0 || c == 0x200b || c == 0xfeff || Character.isISOControl(c)) {
                space = out.length() > 0;
                continue;
            }
            if (space && out.length() + 1 >= max) break;
            if (space) out.append(' ');
            space = false;
            out.append(c);
        }
        // Never half of a character that takes two.
        int end = out.length();
        if (end > 0 && end == max && Character.isHighSurrogate(out.charAt(end - 1))) out.setLength(end - 1);
        return out.toString();
    }

    private static double[] intersect(double[] a, double[] b) {
        return new double[] {Math.max(a[0], b[0]), Math.max(a[1], b[1]), Math.min(a[2], b[2]), Math.min(a[3], b[3])};
    }

    private static boolean empty(double[] box) {
        return box[2] - box[0] < 1 || box[3] - box[1] < 1;
    }

    // ---- Refusals -----------------------------------------------------------------------------------

    private static BrowserException changed() {
        return BrowserException.failed("page_changed", "The page changed in the meantime. Try again.");
    }

    private static BrowserException tooLarge() {
        return BrowserException.failed("page_too_large", "The page is too large to describe. Use a CSS selector.");
    }

    private static BrowserException stale() {
        return refused("stale_ref");
    }

    /** What the helper functions and the checks here answer with, in words. */
    private static BrowserException refused(String code) {
        String message;
        switch (code) {
            case "stale_ref":
                message = "The element is gone or has become something else. Take a new snapshot.";
                break;
            case "node_disabled":
                message = "The element is disabled.";
                break;
            case "not_editable":
                message = "The element takes no text.";
                break;
            case "not_visible":
                message = "The element has no visible place on the page.";
                break;
            case "obscured":
                message = "Something else covers the element.";
                break;
            case "no_match":
                message = "The list has no option with this text.";
                break;
            case "ambiguous_selector":
                message = "The list has more than one option with this text.";
                break;
            case "invalid_args":
                message = "The field does not take this value. Dates look like 2026-12-31, times like 23:59.";
                break;
            case "sensitive_field":
                message = "Passwords, codes and card details are not read out. "
                        + "Call request_control if the owner has to do this part.";
                break;
            case "use_type":
                return BrowserException.notSent("unsupported", "Pick an option of this list with type and its text.");
            default:
                return BrowserException.notSent("unsupported", "Files cannot be chosen in the managed browser.");
        }
        return BrowserException.notSent(code, message);
    }

    // ---- What runs in the page's helper world -----------------------------------------------------------
    // Every function gets the element as `this` and answers with an object.

    private static final String SELF = """
            const e = this.nodeType === 1 ? this : this.parentElement;
            const off = e => e.matches(':disabled') || !!e.closest('[aria-disabled="true"]');
            """;

    /**
     * Which fields are for a password, a code or a card, and which text on the
     * page repeats what one of them holds. By what a field is and by what the
     * page calls it, in the languages DroidPod speaks and a few more: names are
     * taken apart where the case changes and where digits begin.
     */
    private static final String SECRET = """
            const native = n => /^(input|textarea|select)$/.test(n.localName);
            const up = n => n.assignedSlot || n.parentElement || n.getRootNode().host || null;
            const typed = n => native(n) || n.isContentEditable
                || /^(textbox|searchbox|combobox|spinbutton)$/.test(n.getAttribute('role') || '');
            const words = s => s.normalize('NFKC').replace(/([a-z\\d])([A-Z])/g, '$1 $2')
                .replace(/([A-Z])([A-Z][a-z])/g, '$1 $2').replace(/([A-Za-z])(\\d)/g, '$1 $2')
                .replace(/(\\d)([A-Za-z])/g, '$1 $2').replace(/[^\\p{L}\\p{N}]+/gu, ' ').toLowerCase();
            const ASKED = new RegExp([
                /pass ?(word|wd|code|phrase)|\\b(pwd|pswd|pin|cvn|csc|ssn|mfa|2 ?fa)\\b|\\bt?otp|otp\\b|cvv|cvc/,
                /one ?time|social ?security|(seed|recovery|secret) ?(phrase|key)|private ?key/,
                /(verif\\w*|security|auth\\w*|access|sms|log ?in|sign ?in|recovery|backup) ?(code|pin)\\b/,
                /card ?(num|no\\b|nr\\b|exp|cv|sec|pin|verif)|\\bcc ?(n\\b|num|no\\b|nr\\b|exp|cv|sec)|(credit|debit) ?card/,
                /\\bexp ?(date|month|year|mm|yy|m|y)\\b|expir\\w* ?(month|year|mm|yy)\\b|\\bmm ?yy\\b/,
                /비밀 ?번호|패스워드|인증 ?(번호|코드)|보안 ?(번호|코드)|핀 ?번호|일회용|카드 ?번호|유효 ?기간|주민(등록)? ?번호/,
                /密码|密碼|口令|(验证|驗證|校验|校驗|动态|動態|安全)(码|碼)|卡号|卡號|有效期|身份证|身分證/,
                /contrase[ñn]a|c[óo]digo de (verificaci[óo]n|seguridad|acceso|un solo uso)|(n[úu]mero|vencimiento) de (la )?tarjeta/,
                /passwort|mot de passe|\\bsenha\\b|пароль|パスワード|暗証番号|認証(コード|番号)|カード番号/
            ].map(r => r.source).join('|'));
            const plain = (n, skip) => {
              let text = '';
              const all = document.createTreeWalker(n, NodeFilter.SHOW_TEXT);
              for (let t; text.length < 1000 && (t = all.nextNode());) {
                const p = t.parentElement;
                if (p && !p.isContentEditable && !p.closest('select,textarea,script,style') && !(skip && skip(t))) {
                  text += t.data + ' ';
                }
              }
              return text;
            };
            const told = n => {
              const root = n.getRootNode();
              const by = (n.getAttribute('aria-labelledby') || '').split(/\\s+/)
                  .map(id => id && root.getElementById && root.getElementById(id)).filter(Boolean);
              const said = [...['aria-label', 'placeholder', 'aria-placeholder', 'data-placeholder', 'title']
                  .map(a => n.getAttribute(a)), ...by.map(l => l.getAttribute('aria-label') || plain(l)),
                  ...[...(n.labels || [])].map(l => plain(l))].filter(s => s && s.trim());
              if (said.length || !native(n) && (!n.isContentEditable || n.parentElement?.isContentEditable)) return said;
              // Nothing says what it is for but the text before it.
              for (let p = n, i = 0; p && i < 3; p = p.parentElement, i++) {
                const before = p.previousElementSibling ? plain(p.previousElementSibling).trim() : '';
                if (before) return before.length <= 80 ? [before] : [];
              }
              return [];
            };
            // A code that has a box for each of its characters.
            const boxed = n => {
              for (let p = n.localName === 'input' && n.maxLength === 1 ? n : null, i = 0; p && i < 4; p = p.parentElement, i++) {
                const boxes = p.querySelectorAll('input[maxlength="1"]').length;
                if (boxes >= 4) return boxes <= 10;
              }
              return false;
            };
            const secret = n => {
              if (!typed(n)) return false;
              if (n.localName === 'input') {
                if (/^(checkbox|radio|button|submit|reset|image|range|color|file)$/.test(n.type)) return false;
                if (n.type === 'password') return true;
              }
              const auto = n.getAttribute('autocomplete') || '';
              if (/(^|\\s)(current-password|new-password|one-time-code|cc-\\S+)(\\s|$)/i.test(auto)) return true;
              const hides = getComputedStyle(n).webkitTextSecurity;
              if (hides && hides !== 'none' || boxed(n)) return true;
              const names = words([n.id, n.getAttribute('name') || ''].join(' '));
              return ASKED.test(names) || /\\b(pw|pass)\\b/.test(names) || ASKED.test(words(told(n).join(' ')));
            };
            const all = css => {
              const out = [];
              const roots = [document];
              for (let i = 0; i < roots.length && i < 500; i++) {
                out.push(...roots[i].querySelectorAll(css));
                for (const n of roots[i].querySelectorAll('*')) if (n.shadowRoot) roots.push(n.shadowRoot);
              }
              return out;
            };
            const secrets = () => all('input,textarea,select,[contenteditable],[role=textbox],[role=searchbox],'
                + '[role=combobox],[role=spinbutton]').filter(secret);
            const bare = s => s.replace(/[^\\p{L}\\p{N}]+/gu, '');
            const inside = (a, b) => (a.left + a.right) / 2 >= b.left - 2 && (a.left + a.right) / 2 <= b.right + 2
                && (a.top + a.bottom) / 2 >= b.top - 2 && (a.top + a.bottom) / 2 <= b.bottom + 2;
            const range = document.createRange();
            // A page may draw what is typed itself, on top of the field or elsewhere.
            const teller = fields => {
              const held = fields.map(n => ({box: n.getBoundingClientRect(),
                  value: bare(native(n) ? String(n.value) : n.textContent)})).filter(h => h.value);
              const tells = (text, node) => {
                const t = held.length ? bare(text) : '';
                if (!t) return false;
                let box;
                return held.some(h => h.value.length >= 4 && t.includes(h.value)
                    || h.value.includes(t) && (t.length >= 4
                        || node && inside(box ||= (range.selectNodeContents(node), range.getBoundingClientRect()), h.box)));
              };
              return tells;
            };
            const visible = (n, size) => n.checkVisibility({visibilityProperty: true})
                && [...n.getClientRects()].some(r => r.width >= size && r.height >= size);
            """;

    /** Secret fields of the document and the texts that repeat what they hold, or null when there are no such fields. */
    private static final String SECRETS = "(() => {" + SECRET + """
            const fields = secrets();
            if (!fields.length) return null;
            const tells = teller(fields);
            if (fields.length > 100) throw Error("Too many sensitive fields");
            const out = fields.slice();
            for (const n of all('*')) {
              if (n.isContentEditable || native(n) || out.length >= 400) continue;
              for (const t of n.childNodes) if (t.nodeType === 3 && tells(t.data, t)) out.push(t);
            }
            return out;
            })()""";

    /**
     * Whether a person is asked for a secret here. A frame of another site
     * cannot be looked into, so it goes by what the page calls it.
     */
    private static final String FOCUSED_SECRET = "(() => {" + SECRET + """
            let e = document.activeElement;
            while (e?.shadowRoot?.activeElement) e = e.shadowRoot.activeElement;
            for (; e; e = up(e)) if (secret(e)) return {secret:true};
            return {secret:false};
            })()""";

    private static final String ASKS = "(() => {" + SECRET + """
            const about = f => {
              let from = '';
              try { from = new URL(f.src).hostname + ' ' + new URL(f.src).pathname; } catch (e) {}
              const name = words([f.title, f.name, f.id, f.getAttribute('aria-label') || ''].join(' '));
              return ASKED.test(name) || /\\b(card|payment|checkout)\\b/.test(name) || ASKED.test(words(from))
                  || /\\b(stripe|braintree|adyen|payment|checkout|3 ?ds)\\b/.test(words(from));
            };
            return {asks: secrets().some(n => visible(n, 1))
                || all('iframe,frame').some(f => !f.contentDocument && visible(f, 10) && about(f))};
            })()""";

    /**
     * What a found element may be called: whether it is typed text itself,
     * whether it holds some, so that only {@code text} may name it, and whether
     * its name repeats a secret.
     */
    private static final String ABOUT = "function(name) {" + SELF + SECRET + """
            if (!e || !e.isConnected) return {inside: true};
            const tells = teller(secrets());
            let within = false;
            for (let n = up(e); n && !within; n = up(n)) within = n.isContentEditable || typed(n) && !native(n);
            const fields = 'input:not([type=checkbox],[type=radio],[type=button],[type=submit],[type=reset],[type=image],'
                + '[type=hidden]),textarea,select,[role=textbox],[role=searchbox],[role=combobox],[role=spinbutton]';
            let repeats = false;
            const text = plain(e, t => tells(t.data, t) && (repeats = true));
            const editableChild = [...e.querySelectorAll('[contenteditable]')].some(m => m.isContentEditable);
            return {inside: within, holds: repeats || !!e.querySelector(fields) || editableChild, tells: tells(name),
                text: tells(text) ? '' : text};
            }""";

    /** Two turns of the page after its input was handed to it; a page that is not drawn has no frames to wait for. */
    private static final String SETTLED = """
            new Promise(done => {
              requestAnimationFrame(() => requestAnimationFrame(() => setTimeout(done)));
              setTimeout(done, 300);
            })""";

    /**
     * For {@code Runtime.evaluate}: answers once the document has drawn
     * something, or after a while without. Until then the engine still shows the
     * one before.
     */
    static final String SHOWN = params("awaitPromise", true, "expression", """
            new Promise(done => {
              const began = Date.now();
              const look = () => performance.getEntriesByType('paint').length || Date.now() - began > 1000
                  ? requestAnimationFrame(() => setTimeout(done)) : setTimeout(look, 30);
              look();
            })""").toString();

    private static final String CLICKABLE = "function() {" + SELF + """
            if (!e || !e.isConnected) return {refused: 'stale_ref'};
            if (off(e)) return {refused: 'node_disabled'};
            const c = e.localName === 'label' && e.control || e;
            if (c.localName === 'input' && c.type === 'file') return {refused: 'file'};
            const list = c.localName === 'option' ? c.closest('select') : c;
            if (list && list.localName === 'select' && !list.multiple && list.size < 2) return {refused: 'use_type'};
            return {};
            }""";

    /** The element, or the first thing in it that takes up space when it has no box of its own. */
    private static final String BOXED = "function() {" + SELF + """
            const boxed = n => [...n.getClientRects()].some(r => r.width >= 1 && r.height >= 1);
            if (!e || boxed(e)) return e;
            const all = document.createTreeWalker(e, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
            const range = document.createRange();
            for (let i = 0, n; i < 200 && (n = all.nextNode()); i++) {
              range.selectNodeContents(n);
              if (boxed(n.nodeType === 1 ? n : range)) return n;
            }
            return null;
            }""";

    private static final String REACHES = "function(hit) {" + SELF + """
            const acts = 'a[href],button,input,select,textarea,summary';
            const roles = new Set(['button','link','checkbox','radio','switch','tab','menuitem',
                'menuitemcheckbox','menuitemradio','option','treeitem','combobox','listbox',
                'slider','spinbutton','textbox','searchbox']);
            const hasRole = n => (n.getAttribute('role') || '').trim().toLowerCase().split(/\\s+/).some(r => roles.has(r));
            // Only real CSSPseudoElement objects have .element; HTMLFormElement can expose
            // a named child control as form.element, which would otherwise cycle.
            const pseudo = n => typeof CSSPseudoElement !== 'undefined' && n instanceof CSSPseudoElement
                || !!n && n.nodeType === undefined && n.element && n.element.nodeType === 1;
            const up = n => pseudo(n) ? n.element : (n.assignedSlot || n.parentNode || n.host);
            const editingHost = n => n.isContentEditable && !(n.parentElement && n.parentElement.isContentEditable);
            const interactive = n => editingHost(n) || n.matches(acts) || hasRole(n);
            for (let n = hit, steps = 0; n && steps < 512; n = up(n), steps++) {
              if (n === e) return {reaches: true};
              if (n.nodeType !== 1) continue;
              if (n.localName === 'label' && n.control === e) return {reaches: true};
              if (interactive(n)) return {reaches: false};
            }
            // A non-interactive label with pointer-events: none cannot receive direct clicks
            // itself; clicks at its box always pass through to its clickable cursor: pointer wrapper.
            if (!pseudo(hit) && hit && hit.nodeType === 1 && hit !== document.body && hit !== document.documentElement
                && getComputedStyle(e).pointerEvents === 'none'
                && !e.isContentEditable && !e.matches(acts) && !hasRole(e)
                && !e.hasAttribute('onclick') && !e.matches('[tabindex]:not([tabindex="-1"])')) {
              const er = e.getBoundingClientRect();
              for (let n = up(e), steps = 0; n && steps < 512; n = up(n), steps++) {
                if (n.nodeType !== 1) continue;
                const s = getComputedStyle(n);
                if (/hidden|clip|scroll|auto/.test(s.overflowX + ' ' + s.overflowY)) {
                  const ar = n.getBoundingClientRect();
                  if (er.right <= ar.left || er.left >= ar.right || er.bottom <= ar.top || er.top >= ar.bottom) {
                    return {reaches: false};
                  }
                }
                if (n === hit) return {reaches: s.cursor === 'pointer' && !n.isContentEditable && !n.matches(acts) && !hasRole(n)};
                if (interactive(n) || n.hasAttribute('onclick') || n.matches('[tabindex]:not([tabindex="-1"])')) {
                  return {reaches: false};
                }
              }
            }
            return {reaches: false};
            }""";

    private static final String OPTIONS = """
            const tidy = s => s.replace(/\\s+/g, ' ').trim();
            const options = (list, text) => {
              const all = [...list.options].filter(o => !o.disabled);
              const same = all.filter(o => tidy(o.label) === tidy(text));
              return same.length ? same : all.filter(o => o.value === text);
            };
            """;

    private static final String FIELD = "function(text, submit) {" + SELF + OPTIONS + SECRET + """
            if (!e || !e.isConnected) return {refused: 'stale_ref'};
            if (submit) {
              for (let n = e; n; n = up(n)) if (secret(n)) return {refused: 'sensitive_field'};
            }
            if (off(e)) return {refused: 'node_disabled'};
            if (e.localName === 'select') {
              const n = options(e, text).length;
              return n === 1 ? {kind: 'set'} : {refused: n ? 'ambiguous_selector' : 'no_match'};
            }
            if (e.localName === 'textarea') return e.readOnly ? {refused: 'not_editable'} : {kind: 'text'};
            if (e.localName === 'input') {
              if (e.type === 'file') return {refused: 'file'};
              if (/^(checkbox|radio|button|submit|reset|image|hidden)$/.test(e.type) || e.readOnly) {
                return {refused: 'not_editable'};
              }
              if (!/^(date|time|datetime-local|month|week|color|range)$/.test(e.type)) return {kind: 'text'};
              if (text === '') return /^(color|range)$/.test(e.type) ? {refused: 'invalid_args'} : {kind: 'set'};
              const probe = document.createElement('input');
              probe.type = e.type;
              if (e.type === 'range') { probe.min = e.min; probe.max = e.max; probe.step = e.step; }
              probe.value = text;
              const taken = e.type === 'range' ? Number(probe.value) === Number(text)
                  : e.type === 'color' ? probe.value === text.toLowerCase() : probe.value !== '';
              return taken ? {kind: 'set'} : {refused: 'invalid_args'};
            }
            return e.isContentEditable ? {kind: 'text'} : {refused: 'not_editable'};
            }""";

    // Only geometry crosses back to the viewer. Never report a subframe's local
    // point as a point on the top-level page.
    private static final String POINT = """
            const point = (node, view) => {
              if (view !== view.top) return {};
              const vv = view.visualViewport;
              const scale = vv && vv.scale > 0 ? vv.scale : 1;
              const ox = vv ? vv.offsetLeft : 0, oy = vv ? vv.offsetTop : 0;
              const vw = vv ? vv.width : view.innerWidth, vh = vv ? vv.height : view.innerHeight;
              const r = node && node.getBoundingClientRect();
              const x = r ? (Math.max(ox, r.left) + Math.min(ox + vw, r.right)) / 2 : ox + vw / 2;
              const y = r ? (Math.max(oy, r.top) + Math.min(oy + vh, r.bottom)) / 2 : oy + vh / 2;
              return {x: Math.floor((x - ox) * scale), y: Math.floor((y - oy) * scale)};
            };
            """;

    private static final String ACTIVE_EDITOR = """
            (() => {
              if (!document.hasFocus()) return null;
              let e = document.activeElement;
              while (e?.shadowRoot?.activeElement) e = e.shadowRoot.activeElement;
              return e && !/^(iframe|frame)$/.test(e.localName) ? e : null;
            })()""";

    private static final String PASTE_CHECK = "function(guarded, focused) {" + SELF + SECRET + String.format(Locale.ROOT, """
            if (!e || !e.isConnected) return {refused: 'stale_ref'};
            if (guarded) {
              for (let n = e; n; n = up(n)) if (secret(n)) return {refused: 'sensitive_field'};
            }
            if (off(e)) return {refused: 'node_disabled'};
            if (focused && (%s) !== e) return {refused: 'not_editable'};
            const input = e.localName === 'input' && /^(text|search|url|tel|email|number|password)$/.test(e.type);
            return {editable: (input || e.localName === 'textarea') ? !e.readOnly : e.isContentEditable};
            }""", ACTIVE_EDITOR);

    private static final String FOCUS_PASTE = "function() {" + SELF + POINT + """
            e.focus();
            return point(e, window);
            }""";

    private static final String SET = "function(text) {" + SELF + OPTIONS + POINT + """
            e.focus();
            if (e.localName !== 'select') {
              e.value = text;
            } else {
              const option = options(e, text)[0];
              if (e.multiple) for (const o of e.options) o.selected = o === option;
              else e.selectedIndex = option.index;
            }
            e.dispatchEvent(new Event('input', {bubbles: true, composed: true}));
            e.dispatchEvent(new Event('change', {bubbles: true}));
            return point(e, window);
            }""";

    // What a field held stays in the helper world, on its own view of the element.
    private static final String HELD = """
            const textControl = n => n.localName === 'input' || n.localName === 'textarea';
            const held = () => textControl(e) ? e.value : e.textContent;
            """;

    private static final String FOCUS = "function() {" + SELF + HELD + POINT + """
            let host = e;
            while (!textControl(e) && host.parentElement && host.parentElement.isContentEditable) {
              host = host.parentElement;
            }
            host.focus();
            if (textControl(e)) {
              e.select();
            } else {
              const range = document.createRange();
              range.selectNodeContents(e);
              const selection = getSelection();
              selection.removeAllRanges();
              selection.addRange(range);
            }
            e.droidpodHeld = held();
            return {...point(host, window), focused: host.getRootNode().activeElement === host, filled: e.droidpodHeld !== ''};
            }""";

    private static final String WRITTEN = "function(text) {" + SELF + HELD + """
            const now = held();
            return {written: now === text || now !== e.droidpodHeld};
            }""";

    private static final String READ = "function() {" + SELF + SECRET + """
            if (!e || !e.isConnected) return {refused: 'stale_ref'};
            if (e.localName === 'input' && e.type === 'file') return {refused: 'file'};
            const no = {refused: 'sensitive_field'};
            for (let n = e; n; n = up(n)) if (secret(n)) return no;
            if (e.localName === 'select') return {value: [...e.selectedOptions].map(o => o.label).join('\\n')};
            if (e.localName === 'input' && /^(checkbox|radio)$/.test(e.type)) return {value: String(e.checked)};
            if (native(e)) return {value: e.value};
            const fields = secrets();
            if (fields.some(f => f.isContentEditable && f.textContent.trim() && e.contains(f))) return no;
            const text = e.innerText ?? e.textContent ?? '';
            const tells = teller(fields);
            let repeats = tells(text);
            const inner = document.createTreeWalker(e, NodeFilter.SHOW_TEXT);
            for (let t; !repeats && fields.length && (t = inner.nextNode());) repeats = tells(t.data, t);
            return repeats ? no : {value: text};
            }""";

    private static final String SCROLL = "function(down) {" + POINT + """
            const page = this.nodeType === 9 ? this : this.ownerDocument;
            const view = page.defaultView;
            const root = page.scrollingElement || page.documentElement;
            const style = n => view.getComputedStyle(n).overflowY;
            const scrolls = n => /auto|scroll|overlay/.test(style(n)) && n.scrollHeight > n.clientHeight + 1;
            const around = n => {
              for (; n; n = n.assignedSlot || n.parentElement || n.getRootNode().host) {
                if (n !== root && n !== page.body && scrolls(n)) return n;
              }
              return null;
            };
            const held = /hidden|clip/.test(style(page.documentElement)) || page.body && /hidden|clip/.test(style(page.body));
            let to;
            if (this !== page) {
              to = around(this.nodeType === 1 ? this : this.parentElement) || root;
            } else if (!held && root.scrollHeight > root.clientHeight + 1) {
              to = root;
            } else {
              const size = n => n.clientWidth * n.clientHeight;
              to = around(page.elementFromPoint(view.innerWidth / 2, view.innerHeight / 2))
                  || [...page.querySelectorAll('*')].filter(scrolls).sort((a, b) => size(b) - size(a))[0] || root;
            }
            const before = to.scrollTop;
            const step = Math.max(40, Math.round((to === root ? view.innerHeight : to.clientHeight) * 0.8));
            to.scrollBy({top: down ? step : -step, behavior: 'instant'});
            return {...point(to === root ? null : to, view), moved: to.scrollTop !== before};
            }""";

    /** Visible matches in the document. Hidden ones are not there for a person either. */
    private static final String FIND = """
            (css, limit) => {
            let all;
            try { all = document.querySelectorAll(css); } catch (e) { return null; }
            const seen = n => n.checkVisibility({visibilityProperty: true})
                && [n, ...n.querySelectorAll('*')].slice(0, 200)
                    .some(m => [...m.getClientRects()].some(r => r.width >= 1 && r.height >= 1));
            const out = [];
            for (const n of all) {
              if (out.length >= limit) break;
              if (seen(n.localName === 'option' ? n.closest('select') || n : n)) out.push(n);
            }
            return out;
            }""";
}
