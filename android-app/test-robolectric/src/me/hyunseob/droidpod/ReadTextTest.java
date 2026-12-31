package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
public class ReadTextTest {
    private static final String PKG = "com.example.notes";
    private A11y a;

    @Before public void setup() {
        TestApp.reset();
        A11y.reset();
        a = new A11y();
    }

    private JSONObject read(String options) throws Exception {
        return a.service.readText(new JSONObject(options), Long.MAX_VALUE);
    }

    private JSONObject first() throws Exception {
        return a.service.captureScreen(new JSONObject("{format:'json'}")).getJSONArray("nodes").getJSONObject(0);
    }

    @Test public void expandsPreviewByIdAndSelectorWithoutReplacingTree() throws Exception {
        String body = "😀".repeat(4000) + "끝";
        a.app("Notes", Node.of(PKG, "TextView", 0, 0, 300, 300).text(body).id(PKG + ":id/body").desc("Note"));
        JSONObject preview = first();
        assertEquals(301, preview.getString("text").length());
        int id = preview.getInt("node_id");
        JSONObject cut = read("{node_id:" + id + "}");
        assertEquals("😀".repeat(4000), cut.getString("text"));
        assertTrue(cut.getBoolean("truncated"));
        JSONObject full = read("{res_id:'body',max_text_len:4001}");
        assertEquals(body, full.getString("text"));
        assertFalse(full.getBoolean("truncated"));
        assertEquals("Note", read("{node_id:" + id + ",take:'desc'}").getString("text"));
        assertEquals("😀", read("{node_id:" + id + ",max_text_len:1}").getString("text"));
        first();
        PhoneAccessibilityService.instance = a.service;
        JSONObject stale = new RpcDispatcher(TestApp.app()).dispatch("read_text",
                new JSONObject().put("node_id", id), Long.MAX_VALUE, "test", 0);
        assertEquals("stale_node", stale.getString("error_code"));
        assertFalse(stale.has("screen"));
        assertFalse(stale.has("outcome"));
    }

    @Test public void foldedRowMustStillShowTheSameLabels() throws Exception {
        Node child = Node.of(PKG, "TextView", 0, 50, 300, 100).text("a".repeat(600));
        Node row = Node.of(PKG, "FrameLayout", 0, 0, 300, 300).click().desc("Note").hint("Original").add(child);
        a.app("Notes", row);
        int id = first().getInt("node_id");
        assertEquals("a".repeat(600), read("{node_id:" + id + "}").getString("text"));
        assertEquals("Original", read("{node_id:" + id + ",take:'hint'}").getString("text"));
        assertEquals("Note", read("{node_id:" + id + ",take:'desc'}").getString("text"));
        child.text("Other note");
        row.hint("Replacement");
        for (String take : new String[]{"text", "hint", "desc"}) {
            String target = "{node_id:" + id + ",take:'" + take + "'}";
            BridgeException error = assertThrows(take, BridgeException.class, () -> read(target));
            assertEquals("stale_node", error.code);
            assertFalse(error.attachScreen);
        }
    }

    @Test public void protectedNotificationsDoNotOccupyReadablePositions() throws Exception {
        Set<String> hidden = new HashSet<>();
        GuardText.add(hidden, "Your code is 493817");
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts", GuardText.freeze(hidden));
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        String ui = "com.android.systemui";
        String id = ui + ":id/body";
        a.app("Shade", Node.of(ui, "FrameLayout", 0, 0, 320, 470).add(
                Node.of(ui, "TextView", 0, 0, 300, 50).id(id).text("Your code is 493817"),
                Node.of(ui, "TextView", 0, 50, 300, 100).id(id).text("First public"),
                Node.of(ui, "TextView", 0, 100, 300, 150).id(id).text("Second public")));
        a.service.guardScreen(false);
        assertEquals("First public", read("{res_id:'body'}").getString("text"));
        assertEquals("First public", read("{res_id:'body',index:0}").getString("text"));
        assertEquals("Second public", read("{res_id:'body',index:1}").getString("text"));
        assertEquals("no_match", assertThrows(BridgeException.class, () -> read("{res_id:'body',index:2}")).code);
        assertEquals("no_match", assertThrows(BridgeException.class, () -> read("{text:'493817'}")).code);
    }

    @Test public void readsOnlyChosenFieldAndRefusesPasswords() throws Exception {
        a.app("Notes", Node.of(PKG, "FrameLayout", 0, 0, 300, 300).add(
                Node.of(PKG, "EditText", 0, 0, 300, 50).edit().password().text("private").id(PKG + ":id/password"),
                Node.of(PKG, "EditText", 0, 50, 300, 100).edit().hint("Note").id(PKG + ":id/body")));
        assertEquals("Note", read("{class:'EditText',index:1,take:'hint'}").getString("text"));
        assertEquals("", read("{res_id:'body'}").getString("text"));
        assertEquals("sensitive_field", assertThrows(BridgeException.class, () -> read("{res_id:'password'}")).code);
        assertEquals("no_match", assertThrows(BridgeException.class, () -> read("{text:'missing'}")).code);
    }

    @Test public void dispatcherRechecksProtectionEvenForKnownIds() throws Exception {
        PhoneAccessibilityService.instance = a.service;
        RpcDispatcher rpc = new RpcDispatcher(TestApp.app());
        a.app("Notes", Node.of(PKG, "TextView", 0, 0, 300, 300).text("a".repeat(8193)));
        JSONObject target = new JSONObject().put("node_id", first().getInt("node_id")).put("max_text_len", 8192);
        JSONObject result = rpc.dispatch("read_text", target, Long.MAX_VALUE, "test", 0);
        assertEquals(8192, result.getString("text").length());
        assertTrue(result.getBoolean("truncated"));
        Prefs.saveSensitiveApps(TestApp.app(), SensitiveApps.of(PKG));
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SENSITIVE_GUARD, true).commit();
        JSONObject blocked = rpc.dispatch("read_text", target, Long.MAX_VALUE, "test", 0);
        assertEquals("blocked_app", blocked.getString("error_code"));
        assertFalse(blocked.has("text"));
    }

    @Test public void redactsSecretsBeforeApplyingTheLimit() throws Exception {
        String pkg = BridgeService.PACKAGE;
        String code = Prefs.getPairingCode(TestApp.app());
        a.app("DroidPod", Node.of(pkg, "TextView", 0, 0, 300, 300)
                .id(pkg + ":id/status").text("a".repeat(600) + code));
        assertEquals("a".repeat(600) + "[hidden]", read("{res_id:'status'}").getString("text"));
        assertEquals("a".repeat(600) + "[hi", read("{res_id:'status',max_text_len:603}").getString("text"));
    }

    @Test public void ownerOnlyViewsCannotBeSelected() throws Exception {
        String pkg = BridgeService.PACKAGE;
        a.app("DroidPod", Node.of(pkg, "TextView", 0, 0, 300, 300)
                .id(pkg + ":id/activity_log").text("private"));
        assertEquals("no_match", assertThrows(BridgeException.class, () -> read("{res_id:'activity_log'}")).code);
    }

    @Test public void rejectsBadOptionsBeforeLookup() {
        for (String options : new String[]{"{}", "{node_id:0}", "{node_id:1,index:0}", "{node_id:1,text:'x'}",
                "{text:'x',take:'all'}", "{text:'x',max_text_len:null}", "{text:'x',max_text_len:0}",
                "{text:'x',max_text_len:8193}", "{text:'x',max_text_len:1.5}", "{text:'x',unknown:true}"}) {
            assertEquals(options, "invalid_args", assertThrows(BridgeException.class, () -> read(options)).code);
        }
    }
}
