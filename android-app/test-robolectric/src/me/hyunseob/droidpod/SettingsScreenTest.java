package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import me.hyunseob.droidpod.browser.FakeBrowserEngine;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/** The Settings tab: network mode, hostname, the notification webhook and the system checks. */
@RunWith(RobolectricTestRunner.class)
public class SettingsScreenTest {
    // The order of the fields on the Settings tab.
    private static final int HOSTNAME = 0;
    private static final int WEBHOOK_URL = 1;
    private static final int WEBHOOK_SECRET = 2;
    private static final int WEBHOOK_APPS = 3;

    @Before
    public void installedSetUpAndLive() {
        TestApp.reset();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://droidpod.tail1234.ts.net/mcp";
            e.lastStatus = "Serving MCP over Tailscale Funnel.";
            e.clientCount = 0;
        });
    }

    @Test
    public void networkAndChecks() {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.tap("Settings").showAll("Settings, everything in order");

        s.tap("System checks").show("checks opened");
        s.tap("System checks").show("checks closed");
        s.allow(true, false, true, false).show("two checks fail: they open by themselves");
        s.allow(true, true, true, true).show("and close again");
        s.listenerNotConnected().show("notification access is on but not connected");
        s.allow(true, true, true, true).show("connected again");

        s.tap("Public Funnel").show("the mode that is already on");
        s.tap("Tailnet Only").show("Tailnet Only");
        s.tap("Public Funnel").show("Public Funnel again");

        s.type(HOSTNAME, " My Phone_2! ");
        s.tap("Save & Restart").show("a hostname is cleaned before it is saved");
        s.type(HOSTNAME, "---");
        s.tap("Save & Restart").show("a hostname with nothing usable in it");

        s.state("the listener is down", e -> e.funnelReady = false).show("the Tailscale check opens while it is not live");

        s.note("preference: a saved Tailscale auth key");
        TestApp.prefs().edit().putString(Prefs.KEY_AUTHKEY, "tskey-auth-stale").commit();
        s.tap("Reset");
        s.dismissDialog();
        s.tap("Reset");
        s.confirmDialog().show("resetting the Tailscale node clears state and restarts");

        s.back().show("back goes Home");
        s.back();

        Golden.check("screen-settings", log.text());
    }

    @Test
    public void webhook() throws Exception {
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            Transcript log = new Transcript(tsfunnel);
            Screen s = Screen.launch(log);
            s.tap("Settings").showAll("Settings, webhook off");

            s.tap("Send Test").show("a test with no URL");
            s.type(WEBHOOK_URL, "example.com/hook");
            s.tap("Save").show("a URL without http or https");
            s.type(WEBHOOK_URL, "  https://hooks.example.com/droidpod?token=abc123  ");
            s.type(WEBHOOK_SECRET, " s3cret-value ");
            s.type(WEBHOOK_APPS, "com.whatsapp  com.kakao.talk,,org.telegram.*");
            s.tap("Save").show("saved");

            s.state("a notification was delivered", e -> {
                e.webhookLast = "Last notification: 200 OK · 08:15";
                e.webhookLastOk = true;
            }).show("the last delivery, accepted");
            s.state("a notification was refused", e -> {
                e.webhookLast = "Last notification failed: 503 Service Unavailable · 08:16";
                e.webhookLastOk = false;
            }).show("the last delivery, refused");
            s.note("preference: paused");
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
            s.refresh().show("paused, with a last delivery");
            s.state("no delivery yet", e -> {
                e.webhookLast = "";
                e.webhookLastOk = true;
            }).show("paused, nothing delivered");
            s.note("preference: not paused");
            TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false).commit();
            s.refresh().show("active again");

            tsfunnel.answer("/control/webhook", 200, "{\"ok\":true,\"status\":204}").hold("/control/webhook");
            s.tap("Send Test").show("while the test is on its way");
            tsfunnel.release();
            s.then("the receiver accepts it").show("test accepted");

            tsfunnel.answer("/control/webhook", 200, "{\"ok\":false,\"status\":500,\"error\":\"500 Internal Server Error\"}");
            s.tap("Send Test").show("test refused by the receiver");
            tsfunnel.answer("/control/webhook", 200, "{\"ok\":false}");
            s.tap("Send Test").show("test with no answer from the receiver");
            tsfunnel.close();
            s.note("tsfunnel stops");
            s.tap("Send Test").show("test while the server is down");

            s.type(WEBHOOK_URL, "");
            s.tap("Save").show("an empty URL turns the webhook off");

            Golden.check("screen-settings-webhook", log.text());
        }
    }

    /** The switch, Stop and Clear work on the browser itself, with no server to ask. */
    @Test
    public void managedBrowser() throws Exception {
        FakeBrowserEngine engine = new FakeBrowserEngine();
        BrowserRpc.replace(new BrowserRpc(TestApp.app(), engine));
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.tap("Settings").refresh().show("never used");
        assertTrue(s.canTap("Floating browser preview"));
        assertTrue(s.canTap("Open browser"));
        s.tap("Let agents use the browser").show("switched off");
        assertFalse(s.canTap("Floating browser preview"));
        assertFalse(s.canTap("Open browser"));
        browser("agent", "browser_open", "{\"url\":\"https://shop.example/\"}", "browser_unavailable");
        s.tap("Let agents use the browser").show("and on again");

        browser("agent", "browser_open", "{\"url\":\"https://shop.example/\"}", "");
        s.note("an agent opens a page").refresh().show("an agent at work");
        s.tap("Stop");
        s.dismissDialog().show("Stop asks first");
        s.tap("Stop");
        s.confirmDialog().refresh().show("stopped");
        assertTrue(engine.last().closed);
        browser("other", "browser_open", "{\"url\":\"https://shop.example/\"}", "");
        s.tap("Clear");
        s.confirmDialog().refresh().show("cleared");
        assertEquals("[managed-1]", engine.deleted.toString());

        browser("agent", "browser_open", "{\"url\":\"https://shop.example/\"}", "");
        browser("agent", "browser_invite", "{\"task_id\":\"" + task + "\",\"page\":\"p1\"}", "");
        s.note("the agent asks for the owner").refresh().show("waiting for the owner");
        browser("", "browser_owner_begin", "{\"session\":\"viewer\"}", "");
        s.note("the owner takes over").refresh().show("the owner has control");
        browser("", "browser_owner_disconnect", "{\"session\":\"viewer\"}", "");
        s.note("the owner's viewer is gone").refresh().show("nobody has control");
        s.tap("Let agents use the browser").refresh().show("switched off, which ends it all");
        assertTrue(engine.last().closed);
        assertFalse(TakeControl.blocked(TestApp.app()));
        Golden.check("screen-settings-browser", log.text());
    }

    private static String task;

    /** One call as tsfunnel makes it; {@code code} is what it is refused with, or empty. */
    private static void browser(String client, String action, String params, String code) throws Exception {
        JSONObject p = new JSONObject(params);
        if (!client.isEmpty()) p.put("_caller_id", client);
        JSONObject answer = new RpcDispatcher(TestApp.service())
                .dispatch(action, p, android.os.SystemClock.uptimeMillis() + 5_000, "", 0);
        assertEquals(answer.toString(), code, answer.optString("error_code"));
        JSONObject about = answer.optJSONObject("task");
        if (about != null) task = about.getString("task_id");
    }

    @Test
    @Config(sdk = 28)
    public void android9HasNoManagedBrowser() {
        BrowserRpc.replace(null);
        Screen s = Screen.launch(new Transcript());
        s.tap("Settings").refresh();
        assertFalse(s.canTap("Let agents use the browser"));
        assertFalse(s.canTap("Floating browser preview"));
        assertFalse(s.canTap("Open browser"));
        String shown = ScreenDump.of(s.activity);
        assertTrue(shown, shown.contains("Requires Android 10+"));
        assertFalse(shown, shown.contains("Cookies and site data") || shown.contains("The browser engine did not start"));
    }

    /** The bundled licenses and notices can be read in the app. */
    @Test
    public void licenses() throws Exception {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.tap("Settings");
        String[][] texts = {{"LGPL-3.0-or-later", "libcef.so", "libtsgo v0.2.0", "LIBTSGO_NOTICE.txt"},
                {"GNU LESSER GENERAL PUBLIC LICENSE", "Version 3, 29 June 2007"},
                {"GNU GENERAL PUBLIC LICENSE", "END OF TERMS AND CONDITIONS"},
                {"License notice for The Chromium Project", "License notice for ffmpeg"},
                {"Apache License", "Version 2.0, January 2004", "END OF TERMS AND CONDITIONS"},
                {"NOTICES AND INFORMATION", "Microsoft Corporation", "parcel-bundler/watcher"}};
        for (int i = 0; i < texts.length; i++) {
            s.tap("View");
            pick(log, s, i, "a license");
            s.then("it is read");
            StringBuilder all = new StringBuilder();
            android.widget.ListAdapter rows = findList(log.dialog().getWindow().getDecorView()).getAdapter();
            for (int r = 0; r < rows.getCount(); r++) all.append(rows.getItem(r)).append('\n');
            for (String text : texts[i]) assertTrue(text, all.toString().toLowerCase().contains(text.toLowerCase()));
            log.dialog().dismiss();
        }
    }

    private static android.widget.ListView findList(android.view.View v) {
        if (v instanceof android.widget.ListView) return (android.widget.ListView) v;
        if (!(v instanceof android.view.ViewGroup)) return null;
        android.view.ViewGroup g = (android.view.ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) {
            android.widget.ListView found = findList(g.getChildAt(i));
            if (found != null) return found;
        }
        return null;
    }

    private static final String DAILY = "{\"name\":\"daily-total\",\"description\":\"Reads the card total\","
            + "\"created_by\":\"Claude\",\"run_count\":3,"
            + "\"code_hash\":\"d41y0000\"}";
    private static final String TIDY = "{\"name\":\"tidy\",\"description\":\"\",\"created_by\":\"\","
            + "\"run_count\":0,\"code_hash\":\"71d10000\"}";

    private static void pick(Transcript log, Screen s, int item, String what) {
        android.app.AlertDialog d = log.dialog();
        if (d == null || !d.isShowing()) throw new AssertionError("no dialog is open");
        log.step("pick \"" + what + "\" in the dialog");
        d.getListView().performItemClick(d.getListView().getChildAt(item), item, item);
        s.then("the choice is applied");
    }

    private static String scriptsStatus(String... scripts) {
        return "{\"paused\":false,\"client_count\":0,\"scripts\":[" + String.join(",", scripts) + "]}";
    }

    @Test
    public void scripts() throws Exception {
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.status(scriptsStatus(DAILY, TIDY));
            tsfunnel.answer("/control/pause", 200, "{\"ok\":true}");
            Transcript log = new Transcript(tsfunnel);
            Screen s = Screen.launch(log);
            s.tap("Settings");
            ControlClient.pollControl(TestApp.app());
            s.then("tsfunnel reports two saved scripts").refresh().showAll("Settings, scripts listed");

            tsfunnel.answer("/control/script-stop", 200, "{\"ok\":true,\"stopped\":1}");
            s.tap("Stop all running scripts").then("only running scripts stop").show("saved scripts stay");
            tsfunnel.answer("/control/script-stop", 200, "{\"ok\":true,\"stopped\":0}");
            s.tap("Stop all running scripts").then("nothing is running");

            tsfunnel.answer("/control/script-get", 500, "{}");
            s.tap("tidy").then("the code cannot be read").show("Delete stays off without the code");
            org.junit.Assert.assertFalse("no deletion without the code on screen",
                    log.dialog().getButton(android.app.AlertDialog.BUTTON_NEGATIVE).isEnabled());
            log.dialog().dismiss();

            tsfunnel.answer("/control/script-get", 200,
                    "{\"ok\":true,\"script\":{\"name\":\"tidy\",\"code\":\"click('OK');\\nreturn 2;\"},"
                            + "\"code_hash\":\"71d1c4a6\"}");
            s.tap("tidy").then("the new code arrives").show("Delete available once the code is shown");
            org.junit.Assert.assertTrue(log.dialog().getButton(android.app.AlertDialog.BUTTON_NEGATIVE).isEnabled());
            tsfunnel.answer("/control/script-delete", 409, "{\"ok\":false,\"error\":\"script_changed\"}");
            s.dismissDialog().show("delete asks first");
            s.confirmDialog().then("tsfunnel refuses the stale hash").refresh().show("nothing deleted");

            tsfunnel.answer("/control/script-delete", 200, "{\"ok\":true}");
            tsfunnel.status(scriptsStatus(TIDY));
            tsfunnel.answer("/control/script-get", 200,
                    "{\"ok\":true,\"script\":{\"name\":\"daily-total\",\"code\":\"return read('#total');\"},"
                            + "\"code_hash\":\"d41y0000\"}");
            s.tap("daily-total").then("the code arrives");
            s.dismissDialog().show("delete asks first");
            s.confirmDialog().then("tsfunnel deletes it").refresh().show("deleted");

            Golden.check("screen-settings-scripts", log.text());
        }
    }
}
