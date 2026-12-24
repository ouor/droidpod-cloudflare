package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** The Cloudflare Tunnel card on the Settings tab, and what its settings and errors do. */
@RunWith(RobolectricTestRunner.class)
public class CloudflareScreenTest {
    private static final int TOKEN = 0;
    private static final int HOSTNAME = 1;
    private static final String TUNNEL_TOKEN =
            "eyJhIjoiYWNjb3VudCIsInQiOiJ0dW5uZWwiLCJzIjoic2VjcmV0c2VjcmV0c2VjcmV0In0=";

    @Before
    public void installedAndSetUp() {
        CloudflareUi.shownInTest = true;
        TestApp.reset();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
    }

    @After
    public void upstreamsCardAgain() {
        CloudflareUi.shownInTest = false;
    }

    @Test
    public void theCardReplacesTheTailscaleSettings() {
        Screen s = Screen.launch(new Transcript());
        s.tap("Settings");
        assertTrue(shows(s, R.string.cf_token_label));
        assertTrue("diagnostics stay", shows(s, R.string.diag_title));
        for (int id : new int[] {R.string.mode_tailnet_only, R.string.settings_hostname_label,
                R.string.settings_reset_tailscale_title, R.string.settings_network_mode_hint}) {
            assertFalse(text(id), shows(s, id));
        }
        // PhoneAccessibilityService leaves password fields out of what a client reads.
        assertEquals(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                fields(s).get(TOKEN).getInputType() & InputType.TYPE_MASK_VARIATION);
    }

    @Test
    public void savingChecksWhatWasTyped() {
        Screen s = Screen.launch(new Transcript());
        s.tap("Settings");
        s.tap("Save & Restart");
        assertFalse("nothing typed", CloudflareTunnel.hasToken(TestApp.app()));
        s.type(TOKEN, "tskey-auth-something-else-entirely-that-is-long-enough");
        s.tap("Save & Restart");
        assertFalse("not a token", CloudflareTunnel.hasToken(TestApp.app()));

        s.type(TOKEN, "cloudflared service install " + TUNNEL_TOKEN);
        s.type(HOSTNAME, "phone");
        s.tap("Save & Restart");
        assertFalse("not a hostname", CloudflareTunnel.hasToken(TestApp.app()));

        s.type(HOSTNAME, "https://Phone.example.com/mcp");
        s.tap("Save & Restart");
        assertEquals("the token is not shown again", "", fields(s).get(TOKEN).getText().toString());
        assertEquals("phone.example.com", fields(s).get(HOSTNAME).getText().toString());
        assertEnv(TUNNEL_TOKEN, "phone.example.com");

        s.type(HOSTNAME, "");
        s.tap("Save & Restart");
        assertEnv(TUNNEL_TOKEN, "");
    }

    @Test
    public void tailnetOnlyFromUpstreamsAppIsLeft() {
        TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_TAILNET).commit();
        assertEnv("", "");
        assertEquals(Prefs.MODE_FUNNEL, Prefs.networkMode(TestApp.app()));
    }

    @Test
    public void anErrorSaysWhatToDo() {
        Screen s = Screen.launch(new Transcript());
        s.state("rejected", bs -> CloudflareRules.apply(bs, "token_rejected"));
        assertTrue(shows(s, R.string.cf_error_token_rejected));
        s.state("up again", bs -> TsEvents.apply(bs, "MCP_URL=https://phone.example.com/mcp", false, 1L,
                AndroidStrings.of(TestApp.app())));
        assertFalse(shows(s, R.string.cf_error_token_rejected));
    }

    @Test
    public void anErrorOfUpstreamKeepsItsText() {
        Screen s = Screen.launch(new Transcript());
        s.state("reset failed", bs -> CloudflareRules.apply(bs, TsEvents.ERR_RESET_FAILED));
        assertFalse(shows(s, R.string.cf_error_register_failed));
        assertTrue(shows(s, R.string.ts_step_start_error_reset_desc));
    }

    private static boolean shows(Screen s, int id) {
        return ScreenDump.of(s.activity).contains(text(id));
    }

    private static String text(int id) {
        return TestApp.app().getString(id);
    }

    private static void assertEnv(String token, String hostname) {
        Map<String, String> env = new HashMap<>();
        env.put("TS_MODE", "tailnet");
        CloudflareTunnel.putEnv(TestApp.app(), env);
        assertEquals("funnel", env.get("TS_MODE"));
        assertEquals(token, env.get("TUNNEL_TOKEN"));
        assertEquals(hostname, env.get("TUNNEL_HOSTNAME"));
    }

    /** The visible fields, in the order Screen.type counts them. */
    private static List<EditText> fields(Screen s) {
        List<EditText> out = new ArrayList<>();
        collect(s.activity.getWindow().getDecorView(), out);
        return out;
    }

    private static void collect(View v, List<EditText> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof EditText) out.add((EditText) v);
        if (!(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
    }
}
