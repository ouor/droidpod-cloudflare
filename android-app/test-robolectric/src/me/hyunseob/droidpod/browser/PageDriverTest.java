package me.hyunseob.droidpod.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import me.hyunseob.droidpod.browser.BrowserException.Outcome;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Locator;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Node;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Op;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Snapshot;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * What the driver makes of Chromium's answers, and when it refuses to act.
 * The answers here have the form of the real ones; what the helper functions
 * do inside a page needs a browser: {@link PageDriverChromiumTest}.
 */
@RunWith(RobolectricTestRunner.class)
public class PageDriverTest {
    /** A page of boxes under each other, 100 pixels high, as the DevTools protocol describes it. */
    private static final class Chromium implements PageDriver.Cdp, PageDriver.Hand {
        final JSONArray ax = new JSONArray();
        final Map<Integer, double[]> boxes = new HashMap<>();
        final Set<Integer> pointers = new HashSet<>();
        final List<String> done = new ArrayList<>();
        /** Methods the protocol refuses. */
        final Set<String> refuses = new HashSet<>();
        /** Answers of the helper functions, by a word that only one of them holds. */
        final Map<String, String> helpers = new HashMap<>();
        /** What comes of the agent's own scripts and methods. */
        PageDriver.Answer said;
        boolean secretBefore, secretAfter, treeRead;
        /** Optional iframe at the end of the page, and which world lookup loses it. */
        Chromium child;
        int childChecks, vanishAt;
        int scrollY;
        /** Optional visual viewport metrics for scaled mobile layouts. */
        JSONObject visualViewport;
        /** Last parameters passed to DOM.getNodeForLocation. */
        JSONObject lastLocationParams;
        /** What is on top everywhere, or 0. */
        int cover;

        Chromium() throws JSONException {
            node(1, 0, "RootWebArea", "Shop");
        }

        Chromium node(int id, int parent, String role, String name, String... editable) throws JSONException {
            JSONObject node = new JSONObject().put("nodeId", "" + id).put("ignored", false).put("backendDOMNodeId", id)
                    .put("role", new JSONObject().put("type", "role").put("value", role))
                    .put("name", new JSONObject().put("type", "computedString").put("value", name))
                    .put("childIds", new JSONArray());
            if (parent > 0) {
                node.put("parentId", "" + parent);
                find(parent).getJSONArray("childIds").put("" + id);
            }
            if (editable.length > 0) {
                node.put("properties", new JSONArray().put(new JSONObject().put("name", "editable")
                        .put("value", new JSONObject().put("type", "token").put("value", editable[0]))));
            }
            ax.put(node);
            boxes.put(id, new double[] {0, (id - 1) * 100, 200, 50});
            return this;
        }

        JSONObject find(int id) throws JSONException {
            for (int i = 0; i < ax.length(); i++) {
                if (ax.getJSONObject(i).getInt("backendDOMNodeId") == id) return ax.getJSONObject(i);
            }
            return null;
        }

        void rename(int id, String name) throws JSONException {
            find(id).getJSONObject("name").put("value", name);
        }

        @Override
        public String call(String method, String params, boolean commit, Op op) throws BrowserException {
            if (commit) op.commit();
            else op.check();
            if (refuses.contains(method)) return null;
            try {
                return answer(method, new JSONObject(params));
            } catch (JSONException e) {
                throw new AssertionError(method, e);
            }
        }

        @Override
        public PageDriver.Answer ask(String method, String params, Op op) throws BrowserException {
            op.commit();
            done.add(method + " " + params);
            return said;
        }

        private String answer(String method, JSONObject p) throws JSONException {
            switch (method) {
                case "Page.getFrameTree":
                    if (child != null) {
                        return "{\"frameTree\":{\"frame\":{\"id\":\"F\"},\"childFrames\":[{\"frame\":{\"id\":\"C\"}}]}}";
                    }
                    return "{\"frameTree\":{\"frame\":{\"id\":\"F\",\"url\":\"https://shop.example/\"}}}";
                case "DOM.getFrameOwner":
                    int owner = ax.getJSONObject(ax.length() - 1).getInt("backendDOMNodeId");
                    return new JSONObject().put("backendNodeId", owner).toString();
                case "Page.createIsolatedWorld":
                    if ("C".equals(p.getString("frameId")) && ++childChecks == vanishAt) return null;
                    return "{\"executionContextId\":7}";
                case "Page.getLayoutMetrics": {
                    JSONObject metrics = new JSONObject().put("cssLayoutViewport",
                            new JSONObject().put("pageX", 0).put("pageY", scrollY).put("clientWidth", 1425));
                    if (visualViewport != null) metrics.put("cssVisualViewport", visualViewport);
                    return metrics.toString();
                }
                case "Accessibility.getFullAXTree":
                    if ("C".equals(p.getString("frameId"))) return new JSONObject().put("nodes", child.ax).toString();
                    treeRead = true;
                    return new JSONObject().put("nodes", ax).toString();
                case "Accessibility.getPartialAXTree": {
                    JSONObject node = find(p.getInt("backendNodeId"));
                    return node == null ? null : new JSONObject().put("nodes", new JSONArray().put(node)).toString();
                }
                case "DOMSnapshot.captureSnapshot":
                    return layout();
                case "DOM.resolveNode":
                    return find(p.getInt("backendNodeId")) == null ? null
                            : "{\"object\":{\"type\":\"object\",\"objectId\":\"" + p.getInt("backendNodeId") + "\"}}";
                case "DOM.getContentQuads": {
                    double[] b = boxes.get(p.has("objectId") ? p.getInt("objectId") : p.getInt("backendNodeId"));
                    if (b == null) return "{\"quads\":[]}";
                    double left = b[0] - (visualViewport == null ? 0 : visualViewport.optDouble("pageX", 0));
                    double top = b[1] - (visualViewport == null ? scrollY : visualViewport.optDouble("pageY", scrollY));
                    return "{\"quads\":[[" + left + "," + top + "," + (left + b[2]) + "," + top + "," + (left + b[2]) + ","
                            + (top + b[3]) + "," + left + "," + (top + b[3]) + "]]}";
                }
                case "DOM.getNodeForLocation": {
                    lastLocationParams = p;
                    // In the document's coordinates, as Chromium takes them.
                    if (cover > 0) return "{\"backendNodeId\":" + cover + "}";
                    for (Map.Entry<Integer, double[]> e : boxes.entrySet()) {
                        double[] b = e.getValue();
                        if (p.getInt("x") >= b[0] && p.getInt("x") < b[0] + b[2] && p.getInt("y") >= b[1]
                                && p.getInt("y") < b[1] + b[3]) return "{\"backendNodeId\":" + e.getKey() + "}";
                    }
                    return null;
                }
                case "DOM.scrollIntoViewIfNeeded": {
                    double[] b = boxes.get(p.getInt("objectId"));
                    if (b != null && (b[1] < scrollY || b[1] + b[3] > scrollY + 900)) scrollY = (int) b[1] - 400;
                    return "{}";
                }
                case "Runtime.callFunctionOn": {
                    if (!p.getBoolean("returnByValue")) {
                        return "{\"result\":{\"type\":\"object\",\"objectId\":\"" + p.getString("objectId") + "\"}}";
                    }
                    String code = p.getString("functionDeclaration");
                    for (Map.Entry<String, String> e : helpers.entrySet()) {
                        if (code.contains(e.getKey())) {
                            done.add(e.getKey());
                            return "{\"result\":{\"type\":\"object\",\"value\":" + e.getValue() + "}}";
                        }
                    }
                    return "{\"result\":{\"type\":\"object\",\"value\":{}}}";
                }
                case "Runtime.evaluate":
                    if (treeRead ? secretAfter : secretBefore) return "{\"result\":{\"objectId\":\"fields\"}}";
                    return "{\"result\":{\"type\":\"object\",\"subtype\":\"null\",\"value\":null}}";
                case "Runtime.getProperties":
                    return "{\"result\":[{\"value\":{\"subtype\":\"node\",\"objectId\":\"field\"}}]}";
                case "DOM.describeNode":
                    return "{\"node\":{\"nodeType\":1,\"backendNodeId\":4}}";
                case "Runtime.releaseObjectGroup":
                    return "{}";
                default:
                    throw new AssertionError(method);
            }
        }

        private String layout() throws JSONException {
            JSONArray documents = new JSONArray().put(document(0));
            if (child != null) documents.put(child.document(3));
            return new JSONObject().put("documents", documents)
                    .put("strings", new JSONArray(List.of("F", "auto", "pointer", "C"))).toString();
        }

        private JSONObject document(int frame) throws JSONException {
            JSONArray ids = new JSONArray();
            JSONArray above = new JSONArray();
            JSONArray index = new JSONArray();
            JSONArray bounds = new JSONArray();
            JSONArray styles = new JSONArray();
            for (int i = 0; i < ax.length(); i++) {
                int id = ax.getJSONObject(i).getInt("backendDOMNodeId");
                ids.put(id);
                above.put(i == 0 ? -1 : 0);
                double[] b = boxes.get(id);
                if (b == null) continue;
                index.put(i);
                bounds.put(new JSONArray(b));
                styles.put(new JSONArray().put(pointers.contains(id) ? 2 : 1));
            }
            JSONObject nodes = new JSONObject().put("backendNodeId", ids).put("parentIndex", above)
                    .put("contentDocumentIndex", new JSONObject("{\"index\":[],\"value\":[]}"));
            if (child != null) {
                JSONObject frames = nodes.getJSONObject("contentDocumentIndex");
                frames.getJSONArray("index").put(ax.length() - 1);
                frames.getJSONArray("value").put(1);
            }
            return new JSONObject().put("frameId", frame).put("scrollOffsetX", 0).put("scrollOffsetY", scrollY)
                    .put("nodes", nodes).put("layout", new JSONObject().put("nodeIndex", index).put("bounds", bounds)
                            .put("styles", styles));
        }

        @Override
        public void click(int x, int y, Op op) throws BrowserException {
            op.commit();
            done.add("click " + x + "," + y);
        }

        @Override
        public void write(String text, Op op) throws BrowserException {
            op.commit();
            done.add("write " + text);
        }
    }

    private static final class Free implements Op {
        boolean stopped;
        boolean takeover;

        @Override
        public long deadline() {
            return Long.MAX_VALUE;
        }

        @Override
        public void check() throws BrowserException {
            if (stopped) throw BrowserException.failed("paused", "Paused.");
            if (takeover) throw BrowserException.notSent("waiting_for_owner", "Taking over.");
        }

        @Override
        public void commit() throws BrowserException {
            check();
        }
    }

    @Test
    public void anIdlePromiseAndCdpHaveIndependentWallClockDeadlines() throws Exception {
        for (String method : List.of("Runtime.evaluate", "Network.getCookies")) {
            Op bounded = CefriumBrowserEngine.scriptDeadline(op);
            bounded.check();
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(4000));
            assertEquals(method, "deadline_exceeded", assertThrows(BrowserException.class, bounded::check).code);
            CefriumBrowserEngine.scriptDeadline(op).check();
        }
    }

    @Test
    public void onlyTheDeadlineRetiresAnUnansweredScript() throws Exception {
        java.util.concurrent.CompletableFuture<PageDriver.Answer> pending = new java.util.concurrent.CompletableFuture<>();
        List<String> closed = new ArrayList<>();
        Op bounded = CefriumBrowserEngine.scriptDeadline(op);
        op.stopped = true;
        fails("paused", () -> CefriumBrowserEngine.awaitScript(pending, bounded, () -> closed.add("paused")));
        op.stopped = false;
        op.takeover = true;
        fails("waiting_for_owner", () -> CefriumBrowserEngine.awaitScript(pending, bounded, () -> closed.add("owner")));
        assertTrue(closed.isEmpty());
        op.takeover = false;
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(4000));
        fails("deadline_exceeded", () -> CefriumBrowserEngine.awaitScript(pending, bounded, () -> closed.add("hung")));
        assertEquals(List.of("hung"), closed);
    }

    @Test
    public void navigationFailuresUseTheCurrentChromiumError() {
        assertEquals(-105, CefriumBrowserEngine.navigationError("{\"errorText\":\"net::ERR_NAME_NOT_RESOLVED\"}"));
        assertEquals(-201, CefriumBrowserEngine.navigationError("{\"errorText\":\"net::ERR_CERT_DATE_INVALID\"}"));
        assertEquals(-102, CefriumBrowserEngine.navigationError("{\"errorText\":\"net::ERR_CONNECTION_REFUSED\"}"));
        assertEquals(-2, CefriumBrowserEngine.navigationError("{}"));
    }

    private Chromium page;
    private PageDriver driver;
    private final Free op = new Free();

    @Before
    public void shop() throws Exception {
        page = new Chromium().node(2, 1, "heading", "Orders").node(3, 1, "button", "Buy")
                .node(4, 1, "textbox", "Card number", "plaintext").node(5, 1, "StaticText", "Thanks")
                .node(20, 1, "link", "Far below");
        driver = new PageDriver(page, page);
    }

    private static String lines(Snapshot seen) {
        StringBuilder out = new StringBuilder();
        for (Node node : seen.nodes()) {
            out.append(node.handle() != null ? "*" : "").append(node.role()).append(' ').append(node.name()).append('\n');
        }
        return out.toString();
    }

    private Snapshot look() throws BrowserException {
        return driver.snapshot(Mode.DESKTOP, 400, op);
    }

    private Node node(String name) throws BrowserException {
        return look().nodes().stream().filter(n -> n.name().equals(name)).findFirst().orElseThrow();
    }

    private BrowserException fails(String code, ThrowingRunnable step) {
        BrowserException e = assertThrows(BrowserException.class, step);
        assertEquals(code, e.code);
        return e;
    }

    @Test
    public void aSensitiveFieldOnEitherSideOfTheAxReadLosesItsValue() throws Exception {
        page.find(4).put("value", new JSONObject().put("value", "123456"));
        assertEquals("123456", node("Card number").value());
        page.treeRead = false;
        page.secretBefore = true;
        assertNull(node("Card number").value());
        page.treeRead = false;
        page.secretBefore = false;
        page.secretAfter = true;
        assertNull(node("Card number").value());
    }

    @Test
    public void aSnapshotIsWhatIsInView() throws Exception {
        page.node(6, 4, "StaticText", "4111 1111 1111 1111").node(7, 1, "StaticText", "Details");
        page.pointers.add(7);
        assertEquals("heading Orders\n*button Buy\n*textbox Card number\ntext Thanks\n*text Details\n", lines(look()));
        assertFalse(look().truncated());
        page.scrollY = 1500;
        assertEquals("*link Far below\n", lines(look()));
        page.scrollY = 0;
        Snapshot cut = driver.snapshot(Mode.DESKTOP, 2, op);
        assertTrue(cut.truncated());
        assertEquals("heading Orders\n*button Buy\n", lines(cut));
    }

    @Test
    public void namesAreOneLineAndNotTooLong() throws Exception {
        page.rename(3, "  Buy \n\t now\u00a0 ");
        page.rename(2, "x".repeat(299) + "\ud83d\ude00");
        assertEquals("heading " + "x".repeat(299) + "\n*button Buy now\n*textbox Card number\ntext Thanks\n", lines(look()));
        assertTrue(look().truncated());
    }

    @Test
    public void aNameNeverHoldsWhatWasTyped() throws Exception {
        page.node(8, 1, "button", "Search my secret").node(9, 8, "StaticText", "Search")
                .node(10, 8, "textbox", "", "plaintext").node(11, 10, "StaticText", "my secret");
        assertFalse(lines(look()), lines(look()).contains("secret"));
        assertTrue(lines(look()).contains("*button Search\n"));
    }

    @Test
    public void aClickGoesToTheMiddleOfTheElement() throws Exception {
        driver.click(Mode.DESKTOP, node("Buy"), op);
        assertEquals("[click 100,225]", page.done.toString());
        page.done.clear();
        Node far = driver.find(new Locator("link", "Far below", null), 10, op).get(0);
        driver.click(Mode.DESKTOP, far, op);
        assertEquals("scrolled into view first", "[click 100,425]", page.done.toString());
    }

    @Test
    public void nothingIsClickedOnAnElementThatChanged() throws Exception {
        Node buy = node("Buy");
        page.rename(3, "Delete account");
        assertEquals(Outcome.NOT_SENT, fails("stale_ref", () -> driver.click(Mode.DESKTOP, buy, op)).outcome);
        assertFalse(driver.present(buy, op));
        page.rename(3, "Buy");
        assertTrue(driver.present(buy, op));
        page.boxes.remove(3);
        fails("not_visible", () -> driver.click(Mode.DESKTOP, buy, op));
        page.refuses.add("Accessibility.getPartialAXTree");
        fails("stale_ref", () -> driver.click(Mode.DESKTOP, buy, op));
        assertEquals("[]", page.done.toString());
    }

    @Test
    public void nothingIsClickedThroughSomethingElse() throws Exception {
        Node buy = node("Buy");
        page.cover = 2;
        page.helpers.put("reaches", "{\"reaches\":false}");
        assertEquals(Outcome.NOT_SENT, fails("obscured", () -> driver.click(Mode.DESKTOP, buy, op)).outcome);
        page.helpers.put("reaches", "{\"reaches\":true}");
        page.done.clear();
        driver.click(Mode.DESKTOP, buy, op);
        assertEquals("[reaches, click 100,225]", page.done.toString());
        page.cover = 0;
        page.helpers.put("use_type", "{\"refused\":\"node_disabled\"}");
        fails("node_disabled", () -> driver.click(Mode.DESKTOP, buy, op));
    }

    @Test
    public void hitTestHonorsPointerEventsNone() throws Exception {
        driver.click(Mode.DESKTOP, node("Buy"), op);
        assertNotNull(page.lastLocationParams);
        assertFalse("ignorePointerEventsNone must stay false",
                page.lastLocationParams.optBoolean("ignorePointerEventsNone", false));
    }

    @Test
    public void unscaledMobileViewportMapsSnapshotClickAndFits() throws Exception {
        // Matches real Cefrium OSR layout metrics for a 390x844 mobile page without <meta name=viewport>.
        page.visualViewport = new JSONObject().put("offsetX", 0).put("offsetY", 0)
                .put("pageX", 0).put("pageY", 0)
                .put("clientWidth", 1000.0).put("clientHeight", 2164.0).put("scale", 0.39);
        page.node(9, 1, "button", "Wide");
        page.boxes.put(9, new double[] {500, 200, 200, 80});
        assertTrue("scaled visual viewport fits mobile width", driver.fits(Mode.MOBILE, op));
        Snapshot seen = driver.snapshot(Mode.MOBILE, 400, op);
        Node wide = seen.nodes().stream().filter(n -> "Wide".equals(n.name())).findFirst().orElseThrow();
        driver.click(Mode.MOBILE, wide, op);
        // Hit-test checks the exact CSS coordinate that the rounded DIP click (234,94) maps back to.
        assertEquals(600, page.lastLocationParams.getInt("x"));
        assertEquals(241, page.lastLocationParams.getInt("y"));
        assertEquals("[click 234,94]", page.done.toString());

        // Panned visual viewport: quads already subtract visual pageX/pageY, so click must not subtract offset again.
        page.done.clear();
        page.visualViewport = new JSONObject().put("offsetX", 505).put("offsetY", 1321)
                .put("pageX", 505).put("pageY", 1321)
                .put("clientWidth", 390.0).put("clientHeight", 844.0).put("scale", 0.5);
        page.node(10, 1, "button", "Panned");
        page.boxes.put(10, new double[] {650, 1693, 100, 100});
        Node panned = driver.snapshot(Mode.MOBILE, 400, op).nodes().stream()
                .filter(n -> "Panned".equals(n.name())).findFirst().orElseThrow();
        driver.click(Mode.MOBILE, panned, op);
        assertEquals(701, page.lastLocationParams.getInt("x"));
        assertEquals(1743, page.lastLocationParams.getInt("y"));
        assertEquals("[click 98,211]", page.done.toString());
    }

    @Test
    public void textReplacesWhatAFieldHolds() throws Exception {
        Node field = node("Card number");
        page.helpers.put("probe", "{\"kind\":\"text\"}");
        page.helpers.put("droidpodHeld = ", "{\"focused\":true,\"filled\":true}");
        page.helpers.put("written:", "{\"written\":true}");
        driver.type(field, "한글", false, op);
        assertEquals("[probe, droidpodHeld = , write 한글, written:]", page.done.toString());
        page.done.clear();
        page.helpers.put("droidpodHeld = ", "{\"focused\":false,\"filled\":false}");
        fails("not_editable", () -> driver.type(field, "x", false, op));
        page.helpers.put("probe", "{\"refused\":\"not_editable\"}");
        assertEquals(Outcome.NOT_SENT, fails("not_editable", () -> driver.type(field, "x", false, op)).outcome);
        assertFalse(page.done.toString().contains("write"));
    }

    @Test
    public void aRefusalOfTheHelperIsTheAnswer() throws Exception {
        Node field = node("Card number");
        page.helpers.put("selectedOptions", "{\"refused\":\"sensitive_field\"}");
        assertTrue(fails("sensitive_field", () -> driver.readField(field, op)).getMessage().contains("request_control"));
        page.helpers.put("selectedOptions", "{\"value\":\"2 pairs\"}");
        assertEquals("2 pairs", driver.readField(field, op));
    }

    @Test
    public void findingNamesExactlyWhatWasAskedFor() throws Exception {
        page.node(12, 1, "button", "Buy").node(13, 1, "button", "Buy now").node(14, 1, "button", "Buy");
        page.boxes.remove(14);
        assertEquals(2, driver.find(new Locator("button", "Buy", null), 10, op).size());
        assertEquals(1, driver.find(new Locator("button", "Buy", null), 1, op).size());
        assertEquals(0, driver.find(new Locator("link", "Buy", null), 10, op).size());
    }

    @Test
    public void aChildThatVanishesOnEitherSideOfTheAxReadIsSkipped() throws Exception {
        String main = lines(look());
        page.node(6, 1, "Iframe", "Ad");
        page.child = new Chromium().node(7, 1, "button", "Buy");
        page.child.boxes.put(7, new double[] {0, 0, 100, 30});
        page.boxes.put(7, new double[] {0, 500, 100, 30});
        Locator buy = new Locator("button", "Buy", null);
        assertEquals(main + "*button Buy\n", lines(look()));
        assertEquals(2, driver.find(buy, 10, op).size());
        for (int check : List.of(1, 2)) {
            page.vanishAt = check;
            page.childChecks = 0;
            assertEquals(main, lines(look()));
            assertEquals(check, page.childChecks);
            page.childChecks = 0;
            assertEquals(1, driver.find(buy, 10, op).size());
            assertEquals(check, page.childChecks);
        }
    }

    @Test
    public void aPageThatGoesAwayIsNotAnEmptyOne() throws Exception {
        for (String method : new String[] {"DOMSnapshot.captureSnapshot", "Page.createIsolatedWorld", "Accessibility.getFullAXTree"}) {
            page.refuses.add(method);
            fails("page_changed", this::look);
            page.refuses.clear();
        }
        op.stopped = true;
        fails("paused", this::look);
    }

    private Reply said(boolean ok, String json) throws BrowserException {
        page.said = new PageDriver.Answer(ok, json);
        return driver.evaluate("1", null, 10, 1000, op);
    }

    @Test @Config(sdk = 33)
    public void scriptLimitsUseAsciiDigitsInEveryLocale() throws Exception {
        Locale previous = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.forLanguageTag("ar-EG-u-nu-arab"));
            said(true, "{\"result\":{\"value\":1}}");
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, previous);
        }
        JSONObject asked = new JSONObject(page.done.get(0).substring("Runtime.evaluate ".length()));
        String script = asked.getString("expression");
        assertTrue(script, script.contains("x.length > 10)"));
        assertTrue(script, script.contains("s.length > 10 || new TextEncoder().encode(s).length > 10)"));
    }

    @Test
    public void aScriptIsAskedForOnceAndAnswered() throws Exception {
        page.said = new PageDriver.Answer(true, "{\"result\":{\"type\":\"string\",\"value\":\"a\"}}");
        assertEquals("\"a\"", driver.evaluate("document.title;\n", null, 10, -5, op).json());
        assertEquals(1, page.done.size());
        JSONObject asked = new JSONObject(page.done.get(0).substring("Runtime.evaluate ".length()));
        assertTrue(asked.toString(), asked.getBoolean("awaitPromise") && asked.getBoolean("returnByValue")
                && asked.getBoolean("silent"));
        assertEquals("a script is always ended", 1, asked.getInt("timeout"));
        assertTrue(asked.getString("expression"), asked.getString("expression").contains("(document.title\n)"));
        op.stopped = true;
        fails("paused", () -> driver.evaluate("1", null, 10, 1000, op));
        fails("paused", () -> driver.cdp("DOM.enable", "{}", 10, op));
        assertEquals("nothing goes out after a pause", 1, page.done.size());
    }

    @Test
    public void whatAScriptComesTo() throws Exception {
        assertNull("undefined", said(true, "{\"result\":{\"type\":\"undefined\"}}").json());
        assertEquals("null", said(true, "{\"result\":{\"type\":\"object\",\"subtype\":\"null\",\"value\":null}}").json());
        assertEquals("null", said(true, "{\"result\":{\"type\":\"number\",\"unserializableValue\":\"NaN\"}}").json());
        assertEquals("evaluate_failed", said(true, "{\"result\":{\"type\":\"bigint\",\"unserializableValue\":\"1n\"}}").error());
        assertEquals("evaluate_failed", said(true, "{}{").error());
        assertEquals("[1,\"]\"]", said(true, "{\"result\":{\"type\":\"object\",\"value\":[1,\"]\"]}}").json());
        assertEquals("\"12345678\"", said(true, "{\"result\":{\"value\":\"12345678\"}}").json());
        assertEquals("output_too_large", said(true, "{\"result\":{\"value\":\"123456789\"}}").error());
        assertEquals("counted in bytes", "output_too_large", said(true, "{\"result\":{\"value\":\"한글이\"}}").error());
        Reply thrown = said(true, "{\"result\":{\"type\":\"object\"},\"exceptionDetails\":{\"text\":\"Uncaught\",\"exception\":"
                + "{\"type\":\"object\",\"description\":\"Error: no\\n    at <anonymous>:1:7\"}}}");
        assertEquals("evaluate_failed", thrown.error());
        assertEquals("Error: no", thrown.message());
        assertNull(thrown.json());
        assertFalse("no text of a page's in a log", thrown.toString().contains("Error: no"));
        Reply gone = said(false, "{\"code\":-32000,\"message\":\"Inspected target navigated or closed\"}");
        assertEquals("evaluate_failed", gone.error());
        assertEquals("Inspected target navigated or closed", gone.message());
        assertEquals("Chromium refused it.", said(false, null).message());
    }

    @Test
    public void whatAMethodComesTo() throws Exception {
        page.said = new PageDriver.Answer(true, "{\"nodeId\":7}");
        assertEquals("{\"nodeId\":7}", driver.cdp("DOM.querySelector", "{\"selector\":\"a\"}", 20, op).json());
        assertEquals("[DOM.querySelector {\"selector\":\"a\"}]", page.done.toString());
        assertEquals("output_too_large", driver.cdp("DOM.querySelector", "{}", 11, op).error());
        page.said = new PageDriver.Answer(true, "");
        assertEquals("cdp_failed", driver.cdp("DOM.enable", "{}", 11, op).error());
        page.said = new PageDriver.Answer(true, null, true);
        assertEquals("output_too_large", driver.cdp("DOM.enable", "{}", 11, op).error());
        page.said = new PageDriver.Answer(false, "{\"code\":-32601,\"message\":\"'DOM.nothing' wasn't found\"}");
        Reply refused = driver.cdp("DOM.nothing", "{}", 11, op);
        assertEquals("cdp_failed", refused.error());
        assertEquals("'DOM.nothing' wasn't found", refused.message());
    }

    @Test
    public void anInterruptedClickIsNotSent() throws Exception {
        Node buy = node("Buy");
        page.helpers.put("use_type", "{}");
        PageDriver late = new PageDriver(page, new PageDriver.Hand() {
            @Override
            public void click(int x, int y, Op o) throws BrowserException {
                op.stopped = true;
                page.click(x, y, o);
            }

            @Override
            public void write(String text, Op o) {
                throw new AssertionError();
            }
        });
        fails("paused", () -> late.click(Mode.DESKTOP, buy, op));
        assertFalse(page.done.toString().contains("click"));
    }
}
