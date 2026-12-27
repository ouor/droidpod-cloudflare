package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.FakeBrowserEngine;
import me.hyunseob.droidpod.browser.FakeBrowserEngine.FakeTab;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Reply;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.shadows.ShadowSystemClock;

/** The browser_* actions as tsfunnel sends them, with an engine that has no browser. */
@RunWith(RobolectricTestRunner.class)
public class BrowserRpcTest {
    private static final String URL = "https://shop.example/orders?token=url-secret";

    private Context ctx;
    private FakeBrowserEngine engine;
    private RpcDispatcher rpc;
    private String task;
    private Thread clock;

    /** Android's clock stands still under Robolectric, and calls here wait for it. */
    private static void tick() {
        try {
            while (true) {
                Thread.sleep(5);
                ShadowSystemClock.advanceBy(Duration.ofMillis(5));
            }
        } catch (InterruptedException e) {
            // The test is over.
        }
    }

    @Before
    public void setup() {
        clock = new Thread(BrowserRpcTest::tick, "test-clock");
        clock.start();
        TestApp.reset();
        A11y.reset();
        ctx = TestApp.app();
        BridgeState.update(bs -> bs.mcpUrl = "https://phone.tail1.ts.net/mcp");
        rpc = new RpcDispatcher(TestApp.service());
        newProcess();
    }

    @After
    public void forget() throws Exception {
        BrowserRpc.replace(null);
        clock.interrupt();
        clock.join();
    }

    private void newProcess() {
        engine = new FakeBrowserEngine();
        BrowserRpc.replace(new BrowserRpc(ctx, engine));
    }

    private JSONObject call(String client, String action, String params) throws Exception {
        JSONObject p = new JSONObject(params.replace('\'', '"').replace("$T", String.valueOf(task)));
        if (!client.isEmpty()) p.put("_caller_id", client);
        return rpc.dispatch(action, p, SystemClock.uptimeMillis() + 5_000, "", 0);
    }

    private JSONObject agent(String action, String params) throws Exception {
        return call("agent", action, params);
    }

    private JSONObject owner(String action, String params) throws Exception {
        return ok(call("", action, params));
    }

    private static JSONObject ok(JSONObject answer) {
        assertTrue(answer.toString(), answer.optBoolean("ok"));
        return answer;
    }

    private static void refused(JSONObject answer, String code) {
        assertEquals(answer.toString(), code, answer.optString("error_code"));
        assertFalse(answer.toString(), answer.has("task") || answer.has("base64") || answer.has("nodes"));
    }

    private FakeTab open() throws Exception {
        task = ok(agent("browser_open", "{'url':'" + URL + "'}")).getJSONObject("task").getString("task_id");
        return engine.last();
    }

    private static void same(String want, JSONObject got) throws Exception {
        assertEquals(new JSONObject(want.replace('\'', '"')).toString(2), got.toString(2));
    }

    @Test
    public void largeTasksBoundReceiptsAndKeepAnExplicitInventory() throws Exception {
        open();
        for (int i = 1; i < 500; i++) {
            ok(agent("browser_open", "{'task_id':'$T','url':'https://example.org/'}"));
        }
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));
        JSONObject status = ok(agent("browser_status", "{}")).getJSONObject("task");
        assertEquals(500, status.getInt("tab_count"));
        assertEquals(50, status.getJSONArray("tabs").length());
        assertEquals("p1", status.getJSONArray("tabs").getJSONObject(0).getString("label"));
        assertFalse(status.toString().contains("url-secret"));
        assertEquals(500, ok(agent("browser_tabs", "{'task_id':'$T'}")).getJSONArray("tabs").length());
        assertEquals(4, engine.peakLive);
    }

    @Test
    public void ownerFramesStaySmallAndTabPagesAreBoundToTheViewer() throws Exception {
        FakeTab first = open();
        first.title = "<".repeat(512);
        first.popup("https://example.org/").title = "🙂".repeat(512);
        for (int i = 2; i < 6; i++) {
            ok(agent("browser_open", "{'task_id':'$T','url':'https://example.org/'}"));
            engine.last().title = "<".repeat(512);
        }
        JSONObject status = owner("browser_owner_status", "{}");
        assertEquals("p6", status.getString("page"));
        assertEquals("<".repeat(32), status.getJSONArray("tabs").getJSONObject(0).getString("title"));
        assertEquals("🙂".repeat(32), status.getJSONArray("tabs").getJSONObject(1).getString("title"));
        for (int i = 6; i < 405; i++) ok(agent("browser_open", "{'task_id':'$T','url':'https://example.org/'}"));
        JSONObject begun = owner("browser_owner_begin", "{'session':'viewer'}");
        assertEquals("p405", begun.getString("page"));
        assertFalse(begun.has("tabs"));
        engine.last().picture("shown");
        JSONObject frame = owner("browser_owner_frame", "{'session':'viewer'}");
        assertFalse(frame.has("tabs"));
        assertEquals(405, frame.getInt("tab_count"));
        assertTrue(frame.toString().length() < 1024);
        JSONObject last = owner("browser_owner_tabs", "{'session':'viewer','offset':-1}");
        assertEquals(400, last.getInt("offset"));
        assertEquals(5, last.getJSONArray("tabs").length());
        assertEquals(frame.getLong("tabs_version"), last.getLong("tabs_version"));
        assertEquals(200, owner("browser_owner_tabs", "{'session':'viewer','offset':0}").getJSONArray("tabs").length());
        refused(call("", "browser_owner_tabs", "{'session':'wrong'}"), "owner_control");
        refused(call("", "browser_owner_tabs", "{'session':'viewer','offset':10000}"), "invalid_args");
        engine.last().title = "new";
        JSONObject idle = owner("browser_owner_frame", "{'session':'viewer','after':" + frame.getLong("id") + ",'wait_ms':0}");
        assertTrue(idle.getBoolean("unchanged"));
        assertFalse(idle.has("tabs"));
        assertTrue(idle.getLong("tabs_version") > frame.getLong("tabs_version"));
    }

    @Test
    public void mobileDefaultAndExplicitDesktop() throws Exception {
        assertEquals("mobile", open().mode.id);
        ok(agent("browser_open", "{'task_id':'$T','url':'https://example.org/','mode':'desktop'}"));
        assertEquals("desktop", engine.last().mode.id);
    }

    @Test
    public void pasteUsesOneLocalClipAndOnlyReturnsMetadata() throws Exception {
        FakeTab tab = open();
        PhoneAccessibilityService.instance = new A11y().service;
        ClipboardManager clipboard = ctx.getSystemService(ClipboardManager.class);
        String focused = "{'task_id':'$T','page':'p1'}";
        String targeted = "{'task_id':'$T','page':'p1','target':{'css':'textbox'}}";
        String secret = "private-clip-value";
        ClipData clip = ClipData.newPlainText("", secret);
        clipboard.setPrimaryClip(clip);
        tab.sensitive = true;
        for (String args : List.of(focused, targeted)) {
            JSONObject answer = agent("browser_paste", args);
            assertEquals("sensitive_field", answer.optString("error_code"));
            assertEquals("not_sent", answer.optString("outcome"));
            assertFalse(answer.toString().contains(secret));
        }
        tab.sensitive = false;
        var extras = new android.os.PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        clipboard.setPrimaryClip(clip);
        JSONObject refusal = agent("browser_paste", focused);
        assertEquals("clipboard_protected", refusal.optString("error_code"));
        assertFalse(refusal.toString().contains(secret));
        assertEquals(List.of("load"), tab.done);
        Prefs.setSensitiveGuard(ctx, false);
        tab.sensitive = true;
        for (String args : List.of(focused, targeted)) {
            JSONObject answer = agent("browser_paste", args);
            assertFalse(answer.toString().contains(secret));
            same("{'ok':true,'popups':[],'task':{'task_id':'" + task + "','state':'ready',"
                    + "'tabs':[{'label':'p1','openedBy':'agent'}]},'outcome':'sent'}", answer);
            assertTrue(secret.equals(tab.value));
        }
        assertEquals(List.of("load", "paste focused", "paste Search"), tab.done);
        for (ShadowLog.LogItem line : ShadowLog.getLogs()) {
            assertFalse(String.valueOf(line.msg).contains(secret));
        }
        for (String bad : List.of("'target':null", "'target':false", "'target':{'css':'textbox','text':'x'}",
                "'text':'x'", "'submit':false", "'guarded':false")) {
            refused(agent("browser_paste", "{'task_id':'$T','page':'p1'," + bad + "}"), "invalid_args");
        }
    }

    private android.content.Intent startClipboardRead(FutureTask<JSONObject> result) throws Exception {
        new Thread(result).start();
        android.content.Intent launch;
        do {
            Thread.sleep(5);
            launch = shadowOf(TestApp.app()).getNextStartedActivity();
        } while (!result.isDone() && (launch == null
                || !ClipboardActivity.class.getName().equals(launch.getComponent().getClassName())));
        assertTrue(launch != null && ClipboardActivity.class.getName().equals(launch.getComponent().getClassName()));
        return launch;
    }

    private void finishClipboardRead(android.content.Intent launch) {
        var activity = org.robolectric.Robolectric.buildActivity(ClipboardActivity.class, launch).setup();
        activity.get().onWindowFocusChanged(true);
        activity.pause().stop().destroy();
    }

    @Test
    public void pagePasteCannotTakeFocusDuringPhoneInput() throws Exception {
        FakeTab tab = open();
        PhoneAccessibilityService.instance = new A11y().service;
        ClipboardManager clipboard = ctx.getSystemService(ClipboardManager.class);
        clipboard.clearPrimaryClip();
        var phone = new FutureTask<>(() -> call("other", "clipboard", "{'action':'read'}"));
        var launch = startClipboardRead(phone);
        String args = "{'task_id':'$T','page':'p1'}";
        try {
            JSONObject answer = agent("browser_paste", args);
            refused(answer, "busy");
            assertEquals("not_sent", answer.optString("outcome"));
            assertNull(shadowOf(TestApp.app()).getNextStartedActivity());
            assertEquals(List.of("load"), tab.done);
        } finally {
            clipboard.setPrimaryClip(ClipData.newPlainText("", "ready"));
            finishClipboardRead(launch);
        }
        assertEquals("sent", phone.get(3, TimeUnit.SECONDS).optString("outcome"));
        assertEquals("sent", agent("browser_paste", args).optString("outcome"));
    }

    @Test
    public void missingClipboardIsCheckedWithWindowFocus() throws Exception {
        FakeTab tab = open();
        PhoneAccessibilityService.instance = new A11y().service;
        ctx.getSystemService(ClipboardManager.class).clearPrimaryClip();
        var result = new FutureTask<>(() -> agent("browser_paste", "{'task_id':'$T','page':'p1'}"));
        var launch = startClipboardRead(result);
        String write = "{'action':'write','text':'later'}";
        try {
            refused(call("other", "clipboard", write), "busy");
        } finally {
            finishClipboardRead(launch);
        }
        refused(result.get(3, TimeUnit.SECONDS), "clipboard_empty");
        assertEquals("sent", call("other", "clipboard", write).optString("outcome"));
        assertEquals(List.of("load"), tab.done);
    }

    @Test
    public void pasteRejectsEmptyNonTextMultipleAndOversizeClipsAndProtectsOwnSecrets() throws Exception {
        FakeTab tab = open();
        PhoneAccessibilityService.instance = new A11y().service;
        ClipboardManager clipboard = ctx.getSystemService(ClipboardManager.class);
        String args = "{'task_id':'$T','page':'p1'}";
        clipboard.setPrimaryClip(ClipData.newPlainText("", ""));
        refused(agent("browser_paste", args), "clipboard_empty");
        ClipData many = ClipData.newPlainText("", "a");
        many.addItem(new ClipData.Item("b"));
        for (ClipData invalid : List.of(many, ClipData.newRawUri("", android.net.Uri.parse("content://test/a")),
                ClipData.newPlainText("", "é".repeat(32769)))) {
            clipboard.setPrimaryClip(invalid);
            refused(agent("browser_paste", args), "invalid_state");
        }
        Prefs.setSensitiveGuard(ctx, false);
        for (String text : List.of("tskey-example", Prefs.getPairingCode(ctx))) {
            clipboard.setPrimaryClip(ClipData.newPlainText("", text));
            JSONObject answer = agent("browser_paste", args);
            assertEquals("clipboard_protected", answer.optString("error_code"));
            assertFalse(answer.toString().contains(text));
        }
        assertEquals(List.of("load"), tab.done);
        clipboard.setPrimaryClip(ClipData.newPlainText("", "é".repeat(32768)));
        assertEquals("sent", agent("browser_paste", args).optString("outcome"));
    }

    @Test
    public void browserKeysAndNavigation() throws Exception {
        FakeTab tab = open();
        ok(agent("browser_type", "{'task_id':'$T','page':'p1','target':{'css':'textbox'},'text':'날씨','submit':true}"));
        assertEquals("press ENTER", tab.done.get(tab.done.size() - 1));
        assertEquals("sent", ok(agent("browser_press",
                "{'task_id':'$T','page':'p1','key':'ArrowDown'}")).getString("outcome"));
        assertEquals("press DOWN", tab.done.get(tab.done.size() - 1));
        refused(agent("browser_press", "{'task_id':'$T','page':'p1','key':'enter'}"), "invalid_args");
        refused(agent("browser_type", "{'task_id':'$T','page':'p1','text':'x','submit':null}"), "invalid_args");
        JSONObject location = ok(agent("browser_goto", "{'task_id':'$T','page':'p1','url':'https://a.example/'}"));
        assertEquals("https://a.example/", location.getString("url"));
        assertTrue(location.has("title"));
    }

    @Test
    public void objectRefsUseTheSameSnapshotAsStringRefs() throws Exception {
        FakeTab tab = open();
        PhoneAccessibilityService.instance = new A11y().service;
        ctx.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("", "clip"));
        String page = "{'task_id':'$T','page':'p1'";
        String button = page + ",'target':{'ref':'@1'}}";
        String field = page + ",'target':{'ref':'@2'}";
        ok(agent("browser_snapshot", page + "}"));
        ok(agent("browser_click", button));
        ok(agent("browser_type", field + ",'text':'x'}"));
        assertEquals("x", ok(agent("browser_read_field", field + "}")).getString("value"));
        assertEquals(1, ok(agent("browser_find", button)).getJSONArray("nodes").length());
        ok(agent("browser_wait", button));
        ok(agent("browser_scroll", field + ",'direction':'down'}"));
        ok(agent("browser_paste", field + "}"));
        assertEquals(List.of("load", "click Buy", "type Search", "down", "paste Search"), tab.done);
        ok(agent("browser_snapshot", page + "}"));
        assertEquals("stale_ref", agent("browser_click", button).getString("error_code"));
        assertEquals("stale_ref", agent("browser_click", page + ",'target':'@1'}").getString("error_code"));
    }

    @Test
    public void whatAnAgentIsAnswered() throws Exception {
        same("{'ok':true,'available':true,'busy':false,'state':'idle'}",
                agent("browser_status", "{}"));
        FakeTab tab = open();
        String ready = "'task':{'task_id':'" + task + "','state':'ready','tabs':[{'label':'p1','openedBy':'agent'}]}";
        same("{'ok':true,'available':true,'busy':false,'state':'ready'," + ready + "}",
                agent("browser_status", "{}"));
        same("{'ok':true,'page':'p1','nodes':[{'role':'heading','name':'Title'},{'role':'button','name':'Buy','ref':'@1'},"
                        + "{'role':'textbox','name':'Search','ref':'@2'}],'truncated':false,'url':'" + URL + "','title':''," + ready + "}",
                agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));
        same("{'ok':true,'popups':[]," + ready + ",'outcome':'sent'}",
                agent("browser_click", "{'task_id':'$T','page':'p1','target':'@1'}"));
        same("{'ok':true,'popups':[]," + ready + ",'outcome':'sent'}", agent("browser_type",
                "{'task_id':'$T','page':'p1','target':{'role':'textbox','name':'Search'},'text':'한글'}"));
        same("{'ok':true,'value':'한글','truncated':false," + ready + "}",
                agent("browser_read_field", "{'task_id':'$T','page':'p1','target':{'css':'textbox'}}"));
        same("{'ok':true,'popups':[],'moved':true," + ready + ",'outcome':'sent'}",
                agent("browser_scroll", "{'task_id':'$T','page':'p1','direction':'down'}"));
        same("{'ok':true,'mime_type':'image/png','base64':'AQID','image_width':390,'image_height':844," + ready + "}",
                agent("browser_screenshot", "{'task_id':'$T','page':'p1','format':'png'}"));
        tab.after = () -> tab.popup("https://login.example/");
        JSONObject clicked = agent("browser_click", "{'task_id':'$T','page':'p1','target':{'css':'button'}}");
        assertEquals("[{\"label\":\"p2\",\"openedBy\":\"site\",\"opener\":\"p1\"}]", clicked.getJSONArray("popups").toString());
        assertEquals("[\"p2\"]", clicked.getJSONObject("task").getJSONArray("newPages").toString());
        for (String each : new String[] {
                "browser_wait {'task_id':'$T','page':'p1','target':{'css':'button'}}",
                "browser_goto {'task_id':'$T','page':'p1','url':'https://a.example/'}",
                "browser_back {'task_id':'$T','page':'p1'}", "browser_reload {'task_id':'$T','page':'p1'}",
                "browser_resize {'task_id':'$T','page':'p1','mode':'mobile'}", "browser_tabs {'task_id':'$T'}",
                "browser_find {'task_id':'$T','page':'p1','target':{'css':'button'}}",
                "browser_close {'task_id':'$T','page':'p2'}"}) {
            String[] parts = each.split(" ", 2);
            assertFalse(parts[0], ok(agent(parts[0], parts[1])).has("outcome"));
        }
        same("{'ok':true,'owner_tabs':0}", agent("browser_release", "{'task_id':'$T'}"));
        refused(agent("browser_tabs", "{'task_id':'$T'}"), "task_not_found");
    }

    @Test
    public void whatAScriptComesTo() throws Exception {
        FakeTab tab = open();
        String ready = "'task':{'task_id':'" + task + "','state':'ready','tabs':[{'label':'p1','openedBy':'agent'}]}";
        tab.reply = Reply.of("[1.50,\"a\"]");
        same("{'ok':true,'json':'[1.50,\\\"a\\\"]'," + ready + ",'outcome':'sent'}",
                agent("browser_evaluate", "{'task_id':'$T','page':'p1','script':'document.title'}"));
        assertEquals("document.title", tab.script);
        assertNull(tab.arg);
        String[][] args = {{"null", "null"}, {"'a/b'", null}, {"-1.5", "-1.5"}, {"true", "true"}, {"[1,{'b':null}]", "[1,{\"b\":null}]"}};
        for (String[] each : args) {
            ok(agent("browser_evaluate", "{'task_id':'$T','page':'p1','script':'x => x','arg':" + each[0] + "}"));
            if (each[1] != null) assertEquals(each[1], tab.arg);
            else assertEquals("a/b", new JSONArray("[" + tab.arg + "]").getString(0));
        }
        tab.reply = Reply.of(null);
        JSONObject none = ok(agent("browser_evaluate", "{'task_id':'$T','page':'p1','script':'undefined'}"));
        assertFalse(none.has("json"));
        same("{'ok':true," + ready + ",'outcome':'sent'}",
                agent("browser_cdp", "{'task_id':'$T','page':'p1','method':'DOM.enable'}"));
        assertEquals("DOM.enable {}", tab.script + " " + tab.arg);
        ok(agent("browser_cdp", "{'task_id':'$T','page':'p1','method':'DOM.getDocument','params':{'depth':1}}"));
        assertEquals("{\"depth\":1}", tab.arg);

        // What it threw is an answer: it ran, and the agent may go on.
        tab.after = () -> tab.popup("https://login.example/");
        tab.reply = Reply.failed("evaluate_failed", "Error: no");
        same("{'error_code':'evaluate_failed','error':'Error: no','outcome':'sent'}",
                agent("browser_evaluate", "{'task_id':'$T','page':'p1','script':'x'}"));
        same("{'ok':true}", agent("browser_touch", "{'task_id':'$T'}"));
        refused(call("other", "browser_touch", "{'task_id':'$T'}"), "task_not_found");
        assertEquals("the popup is told with the next answer", "[\"p2\"]",
                ok(agent("browser_tabs", "{'task_id':'$T'}")).getJSONObject("task").getJSONArray("newPages").toString());
        tab.reply = Reply.failed("cdp_failed", "Not found");
        same("{'error_code':'cdp_failed','error':'Not found','outcome':'sent'}",
                agent("browser_cdp", "{'task_id':'$T','page':'p1','method':'DOM.nothing'}"));
        tab.reply = Reply.of("1");
        for (String each : new String[] {"browser_evaluate {'task_id':'$T','page':'p1','script':'1'}",
                "browser_cdp {'task_id':'$T','page':'p1','method':'DOM.enable'}"}) {
            String[] parts = each.split(" ", 2);
            tab.after = BrowserRpc::freeze;
            JSONObject interrupted = agent(parts[0], parts[1]);
            assertEquals("unknown", interrupted.getString("outcome"));
            assertFalse(interrupted.has("json"));
            tab.listener.onCrashed(tab);
            refused(agent(parts[0], parts[1]), "page_crashed");
            ok(agent("browser_reload", "{'task_id':'$T','page':'p1'}"));
        }
    }

    @Test
    public void devToolsStayOnThePage() throws Exception {
        FakeTab tab = open();
        String[][] refused = {
                {"'method':'Page.navigate','params':{'url':'https://phone.tail1.ts.net/manage'}", "protected_ui"},
                {"'method':'Page.navigate','params':{'url':'http://127.0.0.1:18787/'}", "blocked_address"},
                {"'method':'Page.navigate','params':{'url':'http://2130706433/'}", "blocked_address"},
                {"'method':'Page.navigate','params':{'url':'file:///data/data/x'}", "blocked_scheme"},
                {"'method':'Page.navigate','params':{'url':7}", "invalid_url"},
                {"'method':'Page.navigate'", "invalid_url"},
                {"'method':'Target.createTarget','params':{'url':'https://PHONE.tail1.ts.net./approve/1'}", "protected_ui"},
                {"'method':'Target.createTarget','params':{'url':'http://localhost/'}", "blocked_address"},
                {"'method':'Target.createTarget','params':{'url':'https://a.example/'}", "unsupported"},
                {"'method':'DOM.setFileInputFiles','params':{'files':['/data/data/x']}", "unsupported"},
                {"'method':'Browser.close'", "unsupported"}};
        for (String[] each : refused) {
            JSONObject answer = agent("browser_cdp", "{'task_id':'$T','page':'p1'," + each[0] + "}");
            refused(answer, each[1]);
            assertEquals(each[0], "not_sent", answer.getString("outcome"));
        }
        assertEquals("nothing reached the page", "[load]", tab.done.toString());
        ok(agent("browser_cdp", "{'task_id':'$T','page':'p1','method':'Page.navigate','params':{'url':'https://a.example/'}}"));
    }

    @Test
    public void anInputSaysWhetherItArrived() throws Exception {
        FakeTab tab = open();
        JSONObject missing = agent("browser_click", "{'task_id':'$T','page':'p1','target':{'css':'dialog'}}");
        refused(missing, "no_match");
        assertEquals("not_sent", missing.getString("outcome"));
        String click = "{'task_id':'$T','page':'p1','target':{'css':'button'}}";
        tab.after = BrowserRpc::freeze;
        assertEquals("unknown", agent("browser_click", click).getString("outcome"));
        tab.after = () -> {
            throw new IllegalStateException(URL);
        };
        JSONObject broken = agent("browser_click", click);
        assertEquals("unknown", broken.getString("outcome"));
        assertEquals("internal_error", broken.getString("error_code"));
        assertFalse(broken.toString().contains("secret"));
        engine.failLoad = BrowserException.failed("navigation_failed", "The page did not load.");
        JSONObject failed = agent("browser_goto", "{'task_id':'$T','page':'p1','url':'https://a.example/'}");
        refused(failed, "navigation_failed");
        assertFalse(failed.has("outcome"));
    }

    @Test
    public void argumentsAreTakenLiterally() throws Exception {
        open();
        String[] wrong = {
                "browser_open {'task_id':'$T'}", "browser_open {'task_id':'$T','url':5}",
                "browser_open {'task_id':'$T','url':'https://a.example/','mode':'tablet'}",
                "browser_open {'task_id':'$T','url':'https://a.example/','incognito':true}",
                "browser_click {'task_id':'$T','page':'p1'}", "browser_click {'task_id':'$T','page':1,'target':'@1'}",
                "browser_click {'task_id':'$T','page':'p1','target':1}",
                "browser_click {'task_id':'$T','page':'p1','target':{}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'name':'Buy'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'css':'button','name':'Buy'}}",
                "browser_click {'task_id':'$T','page':'p1','target':'Buy'}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':'bad'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':'5'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':'@05'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':'@0'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':5}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':null}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':'@5','css':'a'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':'@5','role':'button','name':'Buy'}}",
                "browser_click {'task_id':'$T','page':'p1','target':{'ref':'@5','_caller_id':'agent'}}",
                "browser_type {'task_id':'$T','page':'p1','target':{'ref':'@5','_auth_gen':1},'text':'x'}",
                "browser_type {'task_id':'$T','page':'p1','target':{'css':'textbox'}}",
                "browser_type {'task_id':'$T','page':'p1','target':{'css':'textbox'},'text':7}",
                "browser_scroll {'task_id':'$T','page':'p1','direction':'left'}",
                "browser_wait {'task_id':'$T','page':'p1','target':{'css':'a'},'timeout_ms':30001}",
                "browser_wait {'task_id':'$T','page':'p1','target':{'css':'a'},'state':'gone'}",
                "browser_screenshot {'task_id':'$T','page':'p1','format':'webp'}",
                "browser_evaluate {'task_id':'$T','page':'p1'}", "browser_evaluate {'task_id':'$T','page':'p1','script':''}",
                "browser_evaluate {'task_id':'$T','page':'p1','script':1}",
                "browser_evaluate {'task_id':'$T','page':'p1','script':'1','timeout_ms':5}",
                "browser_cdp {'task_id':'$T','page':'p1'}", "browser_cdp {'task_id':'$T','page':'p1','method':''}",
                "browser_cdp {'task_id':'$T','page':'p1','method':'enable'}",
                "browser_cdp {'task_id':'$T','page':'p1','method':'DOM.enable','params':[]}",
                "browser_cdp {'task_id':'$T','page':'p1','method':'DOM.enable','params':null}",
                "browser_cdp {'task_id':'$T','page':'p1','method':'DOM.enable','url':'https://a.example/'}",
                "browser_resize {'task_id':'$T','page':'p1'}"};
        for (String each : wrong) {
            String[] parts = each.split(" ", 2);
            JSONObject answer = agent(parts[0], parts[1]);
            assertEquals(each + " " + answer, "invalid_args", answer.optString("error_code"));
        }
        assertEquals("nothing reached the page", "[load]", engine.last().done.toString());
        assertEquals(1, engine.tabs.size());
    }

    @Test
    public void ownersAndAgentsHaveTheirOwnActions() throws Exception {
        open();
        for (String action : new String[] {"browser_owner_status", "browser_owner_invite", "browser_invite_end",
                "browser_owner_begin", "browser_owner_frame", "browser_owner_tabs", "browser_owner_input", "browser_owner_tab",
                "browser_owner_disconnect", "browser_owner_return", "browser_owner_end",
                "browser_revoke", "browser_clear_profile", "browser_nothing"}) {
            refused(agent(action, "{'session':'viewer','client_id':'agent'}"), "owner_control");
        }
        for (String action : new String[] {"browser_status", "browser_open", "browser_snapshot", "browser_click", "browser_paste",
                "browser_evaluate", "browser_cdp"}) {
            refused(call("", action, "{'task_id':'$T','page':'p1'}"), "owner_control");
        }
        refused(call("other", "browser_snapshot", "{'task_id':'$T','page':'p1'}"), "task_not_found");
        refused(call("other", "browser_open", "{'url':'https://a.example/'}"), "busy");
        assertEquals("ready", owner("browser_owner_status", "{}").getString("state"));
    }

    @Test
    public void ownAddressesStayClosed() throws Exception {
        open();
        for (String url : new String[] {"https://phone.tail1.ts.net/manage", "https://PHONE.tail1.ts.net./approve/1"}) {
            refused(agent("browser_open", "{'task_id':'$T','url':'" + url + "'}"), "protected_ui");
            refused(agent("browser_goto", "{'task_id':'$T','page':'p1','url':'" + url + "'}"), "protected_ui");
            assertEquals("protected_ui", engine.policy.refusal(url, true));
        }
        refused(agent("browser_open", "{'task_id':'$T','url':'http://127.0.0.1:18787/'}"), "blocked_address");
        refused(agent("browser_open", "{'task_id':'$T','url':'file:///data/data/x'}"), "blocked_scheme");
        assertEquals(1, engine.tabs.size());
    }

    @Test
    public void pauseStopsEverything() throws Exception {
        open();
        BridgeService.setPaused(ctx, true);
        for (String each : new String[] {"browser_status {}", "browser_tabs {'task_id':'$T'}",
                "browser_open {'url':'https://a.example/'}", "browser_snapshot {'task_id':'$T','page':'p1'}",
                "browser_paste {'task_id':'$T','page':'p1'}",
                "browser_evaluate {'task_id':'$T','page':'p1','script':'1'}",
                "browser_cdp {'task_id':'$T','page':'p1','method':'DOM.enable'}",
                "browser_click {'task_id':'$T','page':'p1','target':{'css':'button'}}"}) {
            String[] parts = each.split(" ", 2);
            refused(agent(parts[0], parts[1]), "paused");
        }
        refused(call("", "browser_owner_begin", "{'session':'viewer'}"), "paused");
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("[load]", engine.last().done.toString());
        BridgeService.setPaused(ctx, false);
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));
    }

    @Test
    public void ownerControlKeepsAgentsOutOfThePhoneToo() throws Exception {
        FakeTab tab = open();
        PhoneAccessibilityService.instance = org.robolectric.Robolectric.buildService(PhoneAccessibilityService.class).get();
        shadowOf((PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).turnScreenOn(false);
        JSONObject begun = owner("browser_owner_begin", "{'session':'viewer'}");
        assertEquals("owner_active", begun.getString("state"));
        assertEquals("https://shop.example", begun.getString("origin"));
        assertTrue(TakeControl.blocked(ctx));
        assertFalse("the display is left alone",
                ((PowerManager) ctx.getSystemService(Context.POWER_SERVICE)).isInteractive());
        for (String action : new String[] {"screenshot", "get_tree", "click", "get_notifications", "clipboard", "files"}) {
            refused(agent(action, "{}"), "owner_control");
        }
        same("{'take_blocked':true}", agent("status", "{}"));
        refused(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"), "owner_control");
        refused(agent("browser_evaluate", "{'task_id':'$T','page':'p1','script':'1'}"), "owner_control");
        refused(agent("browser_paste", "{'task_id':'$T','page':'p1'}"), "owner_control");
        refused(agent("browser_cdp", "{'task_id':'$T','page':'p1','method':'DOM.enable'}"), "owner_control");
        same("{'ok':true,'available':true,'busy':false,'state':'owner_active','take_blocked':true}",
                agent("browser_status", "{}"));

        tab.picture("shown");
        JSONObject frame = owner("browser_owner_frame", "{'session':'viewer'}");
        assertEquals("c2hvd24=", frame.getString("base64"));
        assertEquals(390, frame.getInt("image_width"));
        assertEquals(844, frame.getInt("image_height"));
        long document = frame.getLong("document");
        assertTrue(owner("browser_owner_frame", "{'session':'viewer','after':" + frame.getLong("id") + ",'wait_ms':20}")
                .getBoolean("unchanged"));
        String at = "{'session':'viewer','page':'p1','document':" + document + ",'seq':";
        String[] inputs = {"'kind':'touch','phase':'down','x':10,'y':20.5", "'kind':'touch','phase':'up','x':10,'y':20.5",
                "'kind':'mouse','phase':'move','x':1,'y':2", "'kind':'wheel','x':1,'y':2,'dx':0,'dy':120",
                "'kind':'key','key':'enter'", "'kind':'compose','text':'하'", "'kind':'commit','text':'한'",
                "'kind':'finish_composing'", "'kind':'cancel_composing'"};
        for (int i = 0; i < inputs.length; i++) {
            assertEquals("sent", owner("browser_owner_input", at + (i + 1) + "," + inputs[i] + "}").getString("outcome"));
        }
        assertEquals("[load, owner TOUCH, owner TOUCH, owner MOUSE, owner WHEEL, owner KEY, owner COMPOSE, owner COMMIT,"
                + " owner FINISH_COMPOSING, owner CANCEL_COMPOSING]", tab.done.toString());
        refused(call("", "browser_owner_input", at + "9," + inputs[4] + "}"), "stale_input");
        for (String bad : new String[] {"'kind':'touch','phase':'down','x':'10','y':2", "'kind':'key','key':'f12'",
                "'kind':'commit'", "'kind':'paste','text':'x'", "'kind':'touch','phase':'tap','x':1,'y':2"}) {
            refused(call("", "browser_owner_input", at + "90," + bad + "}"), "invalid_args");
        }
        JSONObject opened = owner("browser_owner_tab", "{'session':'viewer','op':'open','url':'https://b.example/'}");
        assertFalse(opened.has("tabs"));
        JSONObject tabs = owner("browser_owner_tabs", "{'session':'viewer'}");
        assertEquals("{\"label\":\"p2\",\"openedBy\":\"owner\"}", tabs.getJSONArray("tabs").get(1).toString());
        assertEquals("p2", opened.getString("page"));
        for (String op : new String[] {"'select'", "'goto','url':'https://c.example/'", "'back'", "'reload'",
                "'resize','mode':'desktop'"}) {
            owner("browser_owner_tab", "{'session':'viewer','page':'p2','op':" + op + "}");
        }
        owner("browser_owner_return", "{'session':'viewer','page':'p2'}");
        assertFalse(TakeControl.blocked(ctx));
        JSONObject back = ok(agent("browser_tabs", "{'task_id':'$T'}")).getJSONObject("task");
        assertEquals("p2", back.getString("returnedPage"));
        refused(agent("browser_close", "{'task_id':'$T','page':'p2'}"), "snapshot_required");
        refused(agent("browser_evaluate", "{'task_id':'$T','page':'p2','script':'1'}"), "snapshot_required");
        refused(agent("browser_cdp", "{'task_id':'$T','page':'p2','method':'DOM.enable'}"), "snapshot_required");
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p2'}"));
        refused(agent("browser_close", "{'task_id':'$T','page':'p2'}"), "owner_tab");
        assertEquals(1, ok(agent("browser_release", "{'task_id':'$T'}")).getInt("owner_tabs"));
    }

    @Test
    public void endClosesTabsAndAllowsAnotherPairedClient() throws Exception {
        open();
        owner("browser_owner_begin", "{'session':'viewer'}");
        JSONObject ended = owner("browser_owner_end", "{'session':'viewer'}");
        assertFalse(ended.getBoolean("locked"));
        assertFalse(TakeControl.blocked(ctx));
        refused(agent("browser_tabs", "{'task_id':'$T'}"), "task_not_found");
        newProcess();
        ok(call("other", "browser_open", "{'url':'https://a.example/'}"));
        BrowserRpc.clearProfile(ctx, SystemClock.uptimeMillis() + 5_000);
        assertEquals("[managed-1]", engine.deleted.toString());
        assertEquals("the settings hold no address", 0,
                TestApp.prefs().getAll().values().stream().filter(v -> v.toString().contains("example")).count());
    }

    @Test
    public void aRestartGivesNothingBack() throws Exception {
        open();
        owner("browser_owner_begin", "{'session':'viewer'}");
        newProcess();
        assertTrue(TakeControl.blocked(ctx));
        refused(agent("screenshot", "{}"), "owner_control");
        assertEquals("owner_disconnected", agent("browser_status", "{}").getString("state"));
        // The owner ends it on the phone, where no viewer is left to name.
        ok(call("", "take_end", "{}"));
        assertFalse(TakeControl.blocked(ctx));
        ok(agent("browser_open", "{'url':'https://a.example/'}"));
    }

    @Test
    public void aHandoffOfThePhoneIsAnotherOne() throws Exception {
        open();
        ok(call("", "take_begin", "{'session':'phone'}"));
        refused(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"), "owner_control");
        owner("browser_owner_begin", "{'session':'viewer'}");
        ok(call("", "take_end", "{'session':'phone'}"));
        assertTrue("the browser is still the owner's", TakeControl.blocked(ctx));
        owner("browser_owner_return", "{'session':'viewer','page':'p1'}");
        assertFalse(TakeControl.blocked(ctx));
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));
    }

    @Test
    public void aFailedStartHoldsNothing() throws Exception {
        refused(call("", "browser_owner_begin", "{'session':'viewer'}"), "task_not_found");
        assertFalse(TakeControl.blocked(ctx));
        refused(call("", "browser_owner_begin", "{}"), "owner_control");
        FakeTab tab = open();
        tab.stuck = true;
        refused(call("", "browser_owner_begin", "{'session':'viewer'}"), "busy");
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("the page was told to stop", 1, tab.stops);
        tab.stuck = false;

        // The phone is taken, and then the browser itself says no: a freeze came
        // while the takeover waited for a phone tool of the agent's.
        AtomicBoolean running = new AtomicBoolean();
        AtomicBoolean drained = new AtomicBoolean();
        Thread takeover = Thread.currentThread();
        Thread tool = new Thread(() -> {
            running.set(TakeControl.enterAgent(ctx));
            while (!drained.get() || takeover.getState() != Thread.State.TIMED_WAITING) Thread.yield();
            BrowserRpc.freeze();
            TakeControl.exitAgent();
        });
        tool.start();
        while (!running.get()) Thread.yield();
        tab.draining = () -> drained.set(true);
        refused(call("", "browser_owner_begin", "{'session':'viewer'}"), "stale_input");
        tool.join();
        assertFalse(TakeControl.blocked(ctx));
        assertEquals("waiting_for_owner", owner("browser_owner_status", "{}").getString("state"));
        owner("browser_owner_begin", "{'session':'viewer'}");
        owner("browser_owner_return", "{'session':'viewer','page':'p1'}");
        assertFalse(TakeControl.blocked(ctx));
    }

    /** What a page was opened for is what the owner confirms, not whatever is there by then. */
    @Test
    public void aTakeoverIsOfTheTaskThatWasShown() throws Exception {
        FakeTab tab = open();
        JSONObject shown = owner("browser_owner_status", "{}");
        assertEquals(task, shown.getString("task_id"));
        String token = shown.getString("prepare_token");
        assertFalse(shown.has("takeover"));
        assertFalse("an agent learns nothing of it", agent("browser_status", "{}").toString().contains(token));

        refused(call("", "browser_owner_begin", "{'session':'viewer','task_id':'task-of-before'}"), "task_not_found");
        refused(call("", "browser_owner_begin", "{'session':'viewer','prepare_token':'token-of-before'}"), "stale_input");
        refused(call("", "browser_owner_begin", "{'session':'viewer','page':'p9'}"), "page_not_found");
        assertEquals("and the agent was not disturbed", 0, tab.stops);
        ok(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"));

        JSONObject begun = owner("browser_owner_begin",
                "{'session':'viewer','page':'p1','task_id':'$T','prepare_token':'" + token + "'}");
        assertTrue(begun.getLong("takeover") > 0);
        assertFalse("a token is for one takeover", begun.getString("prepare_token").equals(token));
        refused(call("", "browser_owner_begin", "{'session':'other'}"), "owner_control");
        owner("browser_owner_disconnect", "{'session':'viewer'}");
        refused(call("", "browser_owner_begin", "{'session':'other','prepare_token':'" + token + "'}"), "stale_input");
        assertTrue(TakeControl.blocked(ctx));
        JSONObject back = owner("browser_owner_begin", "{'session':'other','task_id':'$T','prepare_token':'"
                + owner("browser_owner_status", "{}").getString("prepare_token") + "'}");
        assertTrue(back.getLong("takeover") > begun.getLong("takeover"));
    }

    /** A viewer from before cannot unlock the profile, nor let agents back to the phone, whatever it sends. */
    @Test
    public void onlyTheTurnThatHasThePhoneGivesItBack() throws Exception {
        open();
        long first = owner("browser_owner_begin", "{'session':'first'}").getLong("takeover");
        owner("browser_owner_disconnect", "{'session':'first','takeover':" + first + "}");
        String[] late = {"browser_owner_return {'session':'first','page':'p1'}",
                "browser_owner_end {'session':'first'}", "browser_owner_disconnect {'session':'first'}"};
        for (String each : late) refused(call("", each.split(" ", 2)[0], each.split(" ", 2)[1]), "owner_control");
        assertTrue(TakeControl.blocked(ctx));
        // The same connection comes back; what it had sent before does not count for its new turn.
        long second = owner("browser_owner_begin", "{'session':'first'}").getLong("takeover");
        for (String each : late) {
            refused(call("", each.split(" ", 2)[0], each.split(" ", 2)[1].replace("}", ",'takeover':" + first + "}")),
                    "owner_control");
        }
        assertTrue(TakeControl.blocked(ctx));
        assertEquals("owner_active", owner("browser_owner_status", "{}").getString("state"));
        JSONObject ended = owner("browser_owner_end", "{'session':'first','takeover':" + second + "}");
        assertFalse(ended.getBoolean("locked"));
        assertFalse(TakeControl.blocked(ctx));
        assertFalse(ended.has("takeover") || ended.has("prepare_token"));

        // Once it is over, or after a restart, no name opens the profile either.
        open();
        owner("browser_owner_begin", "{'session':'first'}");
        assertFalse("local owner ended the task", owner("browser_owner_end", "{}").getBoolean("locked"));
        refused(call("", "browser_owner_end", "{'session':'first'}"), "owner_control");
        newProcess();
        refused(call("", "browser_owner_end", "{'session':'first'}"), "owner_control");
        assertFalse(owner("browser_owner_status", "{}").getBoolean("locked"));
    }

    @Test
    public void aTurnCannotLetGoOfTheNextOne() throws Exception {
        long soon = SystemClock.uptimeMillis() + 5_000;
        TakeControl.BrowserHold first = TakeControl.holdForBrowser(ctx, soon);
        TakeControl.BrowserHold second = TakeControl.holdForBrowser(ctx, soon);
        assertTrue(first.fresh() && !second.fresh() && second.turn() > first.turn());
        TakeControl.undoBrowserHold(ctx, first, soon);
        assertTrue("its start failed late", TakeControl.blocked(ctx));
        AtomicBoolean ran = new AtomicBoolean();
        try {
            TakeControl.endBrowserTurn(ctx, first.turn(), soon, () -> {
                ran.set(true);
                return null;
            });
            throw new AssertionError("ended another turn");
        } catch (BridgeException e) {
            assertEquals("owner_control", e.code);
        }
        assertFalse("not even the browser was told", ran.get());
        assertTrue(TakeControl.blocked(ctx));

        // A reconnection that fails leaves the turn before it as it was.
        TakeControl.undoBrowserHold(ctx, second, soon);
        assertTrue(TakeControl.blocked(ctx));
        assertEquals(first.turn(), TakeControl.browserTurn());
        // A step that fails keeps the phone too.
        try {
            TakeControl.endBrowserTurn(ctx, first.turn(), soon, () -> {
                throw BrowserException.failed("storage_error", "no");
            });
            throw new AssertionError("ended without the browser");
        } catch (BrowserException e) {
            assertTrue(TakeControl.blocked(ctx));
        }
        assertEquals("done", TakeControl.endBrowserTurn(ctx, first.turn(), soon, () -> "done"));
        assertFalse(TakeControl.blocked(ctx));
        assertTrue("numbers are not used again",
                TakeControl.holdForBrowser(ctx, soon).turn() > second.turn());
    }

    /**
     * Two connections and the phone's own button take over, return, disconnect
     * and end as fast as they can. While the browser says that a turn is on, no
     * agent may get at the phone, whatever another turn is doing at that moment.
     */
    @Test
    public void whoeverHasTheBrowserHasThePhone() throws Exception {
        open();
        AtomicReference<String> wrong = new AtomicReference<>();
        AtomicBoolean over = new AtomicBoolean();
        AtomicInteger turns = new AtomicInteger();
        AtomicInteger checks = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (String name : new String[] {"a", "b", ""}) {
            threads.add(new Thread(() -> {
                Random random = new Random(name.hashCode());
                String session = "{'session':'" + name + "'";
                while (!over.get()) {
                    try {
                        if (name.isEmpty()) {
                            // Ends it all now and then, and lets the agent start anew.
                            Thread.sleep(random.nextInt(8));
                            if (random.nextInt(4) == 0) call("", random.nextBoolean() ? "browser_owner_end" : "take_end", "{}");
                            call("agent", "browser_open", "{'url':'https://a.example/'}");
                            continue;
                        }
                        if (call("", "browser_owner_begin", session + "}").has("takeover")) turns.incrementAndGet();
                        switch (random.nextInt(4)) {
                            case 0 -> call("", "browser_owner_disconnect", session + "}");
                            case 1 -> call("", "browser_owner_end", session + "}");
                            default -> call("", "browser_owner_return", session + ",'page':'p1'}");
                        }
                    } catch (Exception | AssertionError e) {
                        wrong.compareAndSet(null, String.valueOf(e));
                    }
                }
            }, "connection-" + name));
        }
        threads.add(new Thread(() -> {
            while (!over.get()) {
                try {
                    JSONObject before = call("", "browser_owner_status", "{}");
                    boolean blocked = TakeControl.blocked(ctx);
                    boolean entered = TakeControl.enterAgent(ctx);
                    if (entered) TakeControl.exitAgent();
                    JSONObject after = call("", "browser_owner_status", "{}");
                    // The same turn on both sides of the look: it was on all the time.
                    if (!before.optString("state").equals("owner_active") || !after.optString("state").equals("owner_active")
                            || before.getLong("takeover") != after.getLong("takeover")) continue;
                    checks.incrementAndGet();
                    if (!blocked || entered) wrong.compareAndSet(null, "agents were let in during turn " + before);
                } catch (Exception e) {
                    wrong.compareAndSet(null, String.valueOf(e));
                }
            }
        }, "agent"));
        for (Thread thread : threads) thread.start();
        // Exercise the race for at least four seconds. On a busy host the
        // preference commits can take longer. Keep the same coverage floor
        // and stop immediately on a violation, even during the extra time.
        long start = System.nanoTime();
        long exercise = Duration.ofSeconds(4).toNanos();
        long limit = Duration.ofSeconds(30).toNanos();
        while (wrong.get() == null) {
            long elapsed = System.nanoTime() - start;
            if (elapsed >= limit || (elapsed >= exercise && turns.get() > 50 && checks.get() > 50)) break;
            Thread.sleep(20);
        }
        over.set(true);
        for (Thread thread : threads) thread.join();
        assertNull(wrong.get(), wrong.get());
        assertTrue(turns + " turns, " + checks + " checks", turns.get() > 50 && checks.get() > 50);
        owner("browser_owner_end", "{}");
        assertFalse(TakeControl.blocked(ctx));
        open();
    }

    @Test
    public void picturesOfASignInAreTheOwners() throws Exception {
        open().sensitive = true;
        refused(agent("browser_screenshot", "{'task_id':'$T','page':'p1'}"), "sensitive_field");
    }

    @Test
    public void theOwnersSwitchClosesTheBrowser() throws Exception {
        FakeTab tab = open();
        owner("browser_owner_begin", "{'session':'viewer'}");
        BrowserRpc.setEnabled(ctx, false, SystemClock.uptimeMillis() + 5_000);
        assertTrue(tab.closed);
        assertFalse("the phone is free again", TakeControl.blocked(ctx));
        same("{'ok':true,'available':false,'busy':false,'reason':'disabled_by_owner','state':'idle'}",
                agent("browser_status", "{}"));
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "browser_unavailable");
        refused(agent("browser_snapshot", "{'task_id':'$T','page':'p1'}"), "browser_unavailable");
        refused(call("", "browser_owner_begin", "{'session':'viewer'}"), "browser_unavailable");
        assertEquals("disabled_by_owner", owner("browser_owner_status", "{}").getString("reason"));
        newProcess();
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "browser_unavailable");
        // Nothing but the phone's own screen turns it on again.
        for (String action : new String[] {"browser_enable", "browser_set_enabled"}) {
            refused(call("", action, "{}"), "owner_control");
        }
        BrowserRpc.setEnabled(ctx, true, SystemClock.uptimeMillis() + 5_000);
        ok(agent("browser_open", "{'url':'https://a.example/'}"));
        BrowserRpc.setEnabled(ctx, false, SystemClock.uptimeMillis() + 5_000);
        BrowserRpc.clearProfile(ctx, SystemClock.uptimeMillis() + 5_000);
        BrowserRpc.setEnabled(ctx, true, SystemClock.uptimeMillis() + 5_000);
        open();
    }

    @Test
    public void theOwnerEndsAndClearsItOnThePhone() throws Exception {
        FakeTab tab = open();
        assertEquals(new BrowserRpc.Glance("", me.hyunseob.droidpod.browser.BrowserSessionManager.State.READY, false, true),
                BrowserRpc.glance(ctx));
        BrowserRpc.endAll(ctx, SystemClock.uptimeMillis() + 5_000);
        assertTrue(tab.closed);
        assertFalse(BrowserRpc.glance(ctx).locked());
        ok(agent("browser_open", "{'url':'https://a.example/'}"));
        BrowserRpc.clearProfile(ctx, SystemClock.uptimeMillis() + 5_000);
        assertEquals("[managed-1]", engine.deleted.toString());
        tab = open();
        owner("browser_owner_begin", "{'session':'viewer'}");
        BrowserRpc.clearProfile(ctx, SystemClock.uptimeMillis() + 5_000);
        assertTrue(tab.closed);
        assertFalse(TakeControl.blocked(ctx));
        assertEquals(new BrowserRpc.Glance("", me.hyunseob.droidpod.browser.BrowserSessionManager.State.IDLE, false, false),
                BrowserRpc.glance(ctx));
        assertEquals("[managed-1, managed-2]", engine.deleted.toString());
    }

    @Test
    public void oldClientBindingDoesNotSurviveUpgrade() throws Exception {
        TestApp.prefs().edit().putString("browser_client", "revoked").putBoolean("browser_locked", true)
                .putBoolean("browser_used", true).commit();
        newProcess();
        ok(call("other", "browser_open", "{'url':'https://a.example/'}"));
        assertTrue(agent("browser_status", "{}").getBoolean("busy"));
        assertFalse(agent("browser_status", "{}").has("task"));
    }

    @Test
    public void revocationEndsTheTask() throws Exception {
        FakeTab tab = open();
        // tsfunnel does not answer here. The phone cuts the client off all the same.
        try {
            ControlClient.revokeClient(ctx, "agent");
        } catch (Exception expected) {
            // No tsfunnel.
        }
        assertTrue(tab.closed);
        refused(agent("browser_tabs", "{'task_id':'$T'}"), "task_not_found");
        BrowserRpc.clearProfile(ctx, SystemClock.uptimeMillis() + 5_000);
        refused(agent("browser_open", "{'url':'https://a.example/'}"), "task_not_found");
        newProcess();
        tab = open();
        try {
            ControlClient.revokeAll(ctx);
        } catch (Exception expected) {
            // No tsfunnel.
        }
        assertTrue(tab.closed);
        BrowserRpc.clearProfile(ctx, SystemClock.uptimeMillis() + 5_000);
        tab = open();
        owner("browser_revoke", "{'client_id':'agent'}");
        assertTrue(tab.closed);
    }

    @Test
    @Config(sdk = 28)
    public void android9HasNoBrowserAndEverythingElse() throws Exception {
        BrowserRpc.replace(null);
        same("{'ok':true,'available':false,'busy':false,'reason':'android_version','state':'idle'}",
                agent("browser_status", "{}"));
        JSONObject refusal = agent("browser_open", "{'url':'https://a.example/'}");
        refused(refusal, "browser_unavailable");
        assertTrue(refusal.toString(), refusal.getString("error").contains("Android 10"));
        assertFalse(agent("status", "{}").has("error_code"));
        assertFalse(agent("get_notifications", "{}").toString().contains("browser"));
    }

    @Test
    public void nothingOfAPageIsLogged() throws Exception {
        FakeTab tab = open();
        tab.put("button", "name-secret", true);
        tab.value = "value-secret";
        agent("browser_snapshot", "{'task_id':'$T','page':'p1'}");
        agent("browser_read_field", "{'task_id':'$T','page':'p1','target':{'css':'textbox'}}");
        agent("browser_type", "{'task_id':'$T','page':'p1','target':{'css':'textbox'},'text':'typed-secret'}");
        agent("browser_click", "{'task_id':'$T','page':'p1','target':{'css':'css-secret'}}");
        String evaluate = "{'task_id':'$T','page':'p1','script':'script-secret','arg':{'arg-secret':1}}";
        String cdp = "{'task_id':'$T','page':'p1','method':'DOM.secret','params':{'params-secret':1}}";
        tab.reply = Reply.of("\"result-secret\"");
        agent("browser_evaluate", evaluate);
        agent("browser_cdp", cdp);
        tab.reply = Reply.failed("evaluate_failed", "Error: message-secret");
        agent("browser_evaluate", evaluate);
        agent("browser_cdp", cdp);
        agent("browser_cdp", "{'task_id':'$T','page':'p1','method':'secret'}");
        agent("browser_cdp", "{'task_id':'$T','page':'p1','method':'Page.navigate','params':{'url':'http://127.0.0.1/secret'}}");
        for (String action : new String[] {"browser_snapshot", "browser_evaluate", "browser_cdp"}) {
            tab.before = () -> {
                throw new IllegalStateException("thrown-secret");
            };
            agent(action, action.equals("browser_cdp") ? cdp : action.equals("browser_evaluate") ? evaluate
                    : "{'task_id':'$T','page':'p1'}");
            tab.before = null;
        }
        owner("browser_owner_begin", "{'session':'viewer-secret'}");
        for (ShadowLog.LogItem line : ShadowLog.getLogs()) {
            String text = line.msg + " " + line.throwable;
            assertFalse(text, text.contains("secret") || text.contains("shop.example"));
        }
        JSONArray journal = new JSONObject(agent("status", "{}").toString()).optJSONArray("last_actions");
        assertNull(journal);
    }

    @Test
    public void theProcessorIsKeptAwakeOnlyDuringACall() throws Exception {
        ShadowPowerManager.clearWakeLocks();
        FakeTab tab = open();
        boolean[] held = {false};
        tab.before = () -> held[0] = ShadowPowerManager.getLatestWakeLock().isHeld();
        agent("browser_snapshot", "{'task_id':'$T','page':'p1'}");
        assertTrue(held[0]);
        assertFalse(ShadowPowerManager.getLatestWakeLock().isHeld());
    }
}
