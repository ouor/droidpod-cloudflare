package me.hyunseob.droidpod;

import static org.junit.Assert.*;

import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
public class DiagnosticsTest {
    private Context ctx;
    private static final String STATUS = "{\"clients\":[{\"client_id\":\"secret-id\",\"client_name\":\"Private\"}],"
            + "\"tailscale\":{\"backend_state\":\"Running\",\"online\":true,\"relay\":\"Private\"},"
            + "\"transport\":{\"accepted_at\":1000,\"ok\":3,\"ok_at\":2000,\"failed\":2,\"failed_at\":3000,"
            + "\"timeouts\":1,\"http_at\":4000,\"mcp_at\":5000,\"extra\":\"Private\"}}";

    @Before public void running() {
        TestApp.reset();
        ctx = TestApp.app();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).putString(Prefs.KEY_HOSTNAME, "Private")
                .putString(Prefs.KEY_WEBHOOK_URL, "https://private.invalid/secret").commit();
        BridgeState.update(s -> {
            s.childStartedAt = 100;
            s.childFunnel = s.serviceRunning = s.rpcListening = s.funnelReady = true;
            s.mcpUrl = "https://private.invalid/mcp";
            s.lastStatus = "Private 123456 tskey-secret";
            s.certError = "Private 192.0.2.1";
        });
    }

    private String report() {
        String r = Diagnostics.report(ctx, BridgeState.get());
        for (String forbidden : new String[]{"Private", "private.invalid", "secret", "123456", "https:", "192.0.2.1"})
            assertFalse(r, r.contains(forbidden));
        return r;
    }

    @Test public void closeFinishesAcceptBeforeTheNextControlPoll() throws Exception {
        FakeTsfunnel server = new FakeTsfunnel().status(STATUS);
        try (server) {
            ControlClient.syncControl(ctx);
            assertTrue(BridgeState.get().hasListenerSample);
        }
        assertFalse(server.acceptThread.isAlive());
        ControlClient.syncControl(ctx);
        BridgeState disconnected = BridgeState.get();
        assertEquals("connect", disconnected.controlResult);
        assertFalse(disconnected.hasListenerSample);
        assertTrue(report().contains("Saved sample"));
    }

    @Test public void lastSampleSurvivesControlFailureExitAndNewLaunch() throws Exception {
        TestApp.prefs().edit().putString(Prefs.KEY_UPDATE_FROM, "0.8.1").commit();
        Diagnostics.appStarted(ctx);
        Diagnostics.event(ctx, "READY Funnel listening on https://private.invalid/mcp");
        Diagnostics.event(ctx, "CERT_ERROR=Private 192.0.2.1");
        try (FakeTsfunnel server = new FakeTsfunnel().status(STATUS)) {
            ControlClient.syncControl(ctx);
            String live = report();
            assertTrue(live, live.contains("TLS successes 3") && live.contains("TLS failures 2"));
            assertTrue(live.contains("Last MCP request 1970-01-01 00:00:05"));
            assertTrue(live.contains("Updated from · 0.8.1"));
            assertTrue(live.contains("Tailscale · Online"));
            server.status("{}");
            ControlClient.syncControl(ctx);
            assertTrue(report().contains("Saved sample"));
            assertTrue(report().contains("TLS successes 3"));
        }
        ControlClient.syncControl(ctx);
        assertTrue(report().contains("Could not connect"));
        assertTrue(report().contains("Saved sample"));
        Diagnostics.record(ctx, Diagnostics.Event.CHILD_ERROR);
        BridgeState.update(s -> { s.childStartedAt = 0; s.funnelReady = false; });
        assertTrue(report().contains("nonzero"));
        TestApp.reset();
        Diagnostics.appStarted(ctx);
        assertTrue(report().contains("TLS failures 2"));
        assertTrue(report().contains("Saved sample"));
        assertTrue(report().contains("Listener ready ·"));
    }

    @Test public void unchangedTrafficKeepsLatestObservationAfterDisconnectAndRestart() throws Exception {
        JSONObject status = new JSONObject(STATUS);
        assertTrue(Diagnostics.sample(ctx, BridgeState.get(), status.getJSONObject("transport"),
                status.getJSONObject("tailscale"), 1000L));
        assertTrue(report().contains("Public Funnel · 1970-01-01 00:00:01"));
        try (FakeTsfunnel server = new FakeTsfunnel().status(STATUS)) {
            ControlClient.syncControl(ctx);
        }
        long last = BridgeState.get().controlOkAt;
        assertTrue(last > 1000);
        ControlClient.syncControl(ctx);
        assertTrue(report().contains("Saved sample"));
        TestApp.reset();
        assertEquals(last, ctx.getSharedPreferences("connection_history", Context.MODE_PRIVATE).getLong("sample", 0));
        assertFalse(report().contains("Public Funnel · 1970-01-01 00:00:01"));
        assertTrue(report().contains("TLS successes 3"));
    }

    @Test public void onlineRequiresARunningBackendAndValidKey() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel()) {
            for (String[] pair : new String[][]{{"Starting", "Starting…"}, {"Stopped", "Stopped"},
                    {"NeedsLogin", "Sign-in required"}, {"Private", "Unknown"}, {"Running", "Online"}}) {
                server.status(STATUS.replace("Running", pair[0]));
                ControlClient.syncControl(ctx);
                assertTrue(report().contains("Tailscale · " + pair[1]));
            }
            server.status(STATUS.replace("\"online\":true", "\"online\":true,\"key_expired\":true"));
            ControlClient.syncControl(ctx);
            assertTrue(report().contains("Tailscale · Key expired"));
        }
    }

    @Test public void historyIsBoundedAndRevalidatesPersistedStrings() {
        for (int i = 0; i < 30; i++) Diagnostics.record(ctx, Diagnostics.Event.APP);
        assertEquals(24, report().split("App started", -1).length - 1);
        SharedPreferences p = ctx.getSharedPreferences("connection_history", Context.MODE_PRIVATE);
        p.edit().putString("event1", "Private").putString("version0", "https://private.invalid")
                .putLong("check_run", 100).putString("check", "Private").commit();
        assertTrue(report().contains("Check unavailable"));
    }

    @Test public void checkOnlyRunsForCurrentPublicListener() throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().answer("/control/funnel-check", 200,
                "{\"result\":\"tls\",\"elapsed_ms\":4200,\"body\":\"Private\"}")) {
            Diagnostics.check(ctx, 99);
            TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_TAILNET).commit();
            Diagnostics.check(ctx, 100);
            TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_FUNNEL).commit();
            BridgeState.update(s -> s.childFunnel = false);
            Diagnostics.check(ctx, 100);
            assertEquals("", server.takeRequests());
            BridgeState.update(s -> s.childFunnel = true);
            Diagnostics.check(ctx, 100);
            assertEquals("  sent to tsfunnel: POST /control/funnel-check {}\n", server.takeRequests());
            assertTrue(report().contains("TLS handshake failed · 4200 ms"));
            BridgeState.update(s -> s.childStartedAt = 200);
            assertFalse(report().contains("4200 ms"));
        }
    }

    private static String ingress(int ok, int tcp, int tls, int http, boolean unreachable) {
        return "{\"ok\":" + ok + ",\"tcp\":" + tcp + ",\"tls\":" + tls + ",\"http\":" + http
                + ",\"unreachable\":" + unreachable + ",\"address\":\"192.0.2.1\"}";
    }

    private String checked(String reply) throws Exception {
        try (FakeTsfunnel server = new FakeTsfunnel().answer("/control/funnel-check", 200, reply)) {
            Diagnostics.check(ctx, 100);
        }
        return report();
    }

    @Test public void partialIngressIsNotAPhoneFailure() throws Exception {
        String r = checked("{\"result\":\"partial\",\"elapsed_ms\":10020,\"connected_ms\":50,\"secure_ms\":230,\"ipv4\":"
                + ingress(2, 0, 2, 0, false) + ",\"ipv6\":" + ingress(1, 1, 0, 2, false) + ",\"host\":\"private.invalid\"}");
        assertTrue(r, r.contains("Partial Funnel outage · This phone answered through some Tailscale ingress endpoints but not others · 10020 ms"));
        assertTrue(r, r.contains("TCP 50 ms · TLS 230 ms\n"
                + "IPv4 ingress · 2 of 4 responded · Failed at TCP 0, TLS 2, HTTP 0\n"
                + "IPv6 ingress · 1 of 4 responded · Failed at TCP 1, TLS 0, HTTP 2\n"));

        // A later check without an answer must not show the earlier counts.
        Diagnostics.check(ctx, 100);
        r = report();
        assertTrue(r, r.contains("Local control did not answer"));
        assertFalse(r, r.contains(" ingress · "));
    }

    @Test public void aMissingIpFamilyIsNotAnOutage() throws Exception {
        String r = checked("{\"result\":\"ok\",\"elapsed_ms\":240,\"connected_ms\":50,\"secure_ms\":230,\"ipv4\":"
                + ingress(4, 0, 0, 0, false) + ",\"ipv6\":" + ingress(0, 4, 0, 0, true) + "}");
        assertTrue(r, r.contains("HTTPS responded on this phone · 240 ms"));
        assertTrue(r, r.contains("IPv4 ingress · 4 of 4 responded"));
        assertTrue(r, r.contains("IPv6 ingress · No TCP connection (4 tried) · Not counted as an outage"));
        assertFalse(r, r.contains("Partial"));

        // tsfunnel sends zeros for a family without addresses.
        r = checked("{\"result\":\"tls\",\"elapsed_ms\":10000,\"connected_ms\":50,\"secure_ms\":-1,\"ipv4\":"
                + ingress(0, 0, 4, 0, false) + ",\"ipv6\":" + ingress(0, 0, 0, 0, false) + "}");
        assertTrue(r, r.contains("TLS handshake failed · 10000 ms"));
        assertTrue(r, r.contains("IPv4 ingress · 0 of 4 responded · Failed at TCP 0, TLS 4, HTTP 0"));
        assertFalse(r, r.contains("IPv6 ingress"));
    }

    @Test public void implausibleIngressCountsAreLeftOut() throws Exception {
        String r = checked("{\"result\":\"partial\",\"elapsed_ms\":9,\"ipv4\":{\"ok\":\"Private\",\"tls\":2},\"ipv6\":\"Private\"}");
        assertTrue(r, r.contains("Partial Funnel outage"));
        assertFalse(r, r.contains(" ingress · "));

        SharedPreferences p = ctx.getSharedPreferences("connection_history", Context.MODE_PRIVATE);
        for (int[] bad : new int[][]{{-1, 2, 0, 0}, {17, 0, 0, 0}, {9, 8, 0, 0}, {Integer.MAX_VALUE, Integer.MAX_VALUE, 2, 0}}) {
            p.edit().putInt("v4_ok", bad[0]).putInt("v4_tcp", bad[1]).putInt("v4_tls", bad[2]).putInt("v4_http", bad[3]).commit();
            assertFalse(report().contains("IPv4 ingress"));
        }
        // "Not counted" is believed only where nothing got past TCP.
        p.edit().putInt("v4_ok", 1).putInt("v4_tcp", 1).putInt("v4_tls", 0).putInt("v4_http", 0)
                .putBoolean("v4_unreachable", true).commit();
        assertTrue(report().contains("IPv4 ingress · 1 of 2 responded · Failed at TCP 1, TLS 0, HTTP 0"));
    }

    @Test @Config(sdk = {28, 35}) public void checkAndCopyRequireTapsAndClipboardIsProtected() throws Exception {
        ClipboardManager clipboard = ctx.getSystemService(ClipboardManager.class);
        try (FakeTsfunnel server = new FakeTsfunnel().status(STATUS)
                .answer("/control/funnel-check", 200, "{\"result\":\"ok\",\"elapsed_ms\":240,\"connected_ms\":50,\"secure_ms\":230}")) {
            Transcript log = new Transcript();
            Screen screen = Screen.launch(log).tap("Settings").tap("Connection diagnostics");
            ViewGroup box = log.dialog().findViewById(R.id.connection_diagnostics);
            assertFalse(server.takeRequests().contains("funnel-check"));
            assertFalse(clipboard.hasPrimaryClip());
            assertTrue(box.getChildAt(1).performClick());
            TestApp.settle();
            screen.refresh();
            assertTrue(server.takeRequests().contains("POST /control/funnel-check {}"));
            assertFalse(clipboard.hasPrimaryClip());
            assertTrue(box.getChildAt(2).performClick());
            String copied = clipboard.getPrimaryClip().getItemAt(0).getText().toString();
            assertEquals(((TextView) box.getChildAt(3)).getText().toString(), copied);
            assertTrue(copied, copied.contains("HTTPS responded on this phone"));
            assertTrue(copied.contains("TCP 50 ms · TLS 230 ms"));
            assertFalse(copied.contains("Private"));
            try {
                ClipboardActivity.readFocused(ctx);
                fail("MCP read the diagnostics clip");
            } catch (BridgeException expected) {
                assertEquals("clipboard_protected", expected.code);
            }
            screen.confirmDialog();
        }
    }

    @Test public void tailnetOffersNoPublicCheck() {
        TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_TAILNET).commit();
        Transcript log = new Transcript();
        Screen screen = Screen.launch(log).tap("Settings").tap("Connection diagnostics");
        ViewGroup box = log.dialog().findViewById(R.id.connection_diagnostics);
        assertEquals(View.GONE, box.getChildAt(1).getVisibility());
        screen.confirmDialog();
    }

    @Test public void slowRpcDiagnosticsExcludeSecretsAndRevalidatePersistedFields() {
        assertFalse(report().contains("Last slow RPC"));
        Diagnostics.recordSlowRpc(ctx, "get_tree", "steady", 15400L, true, 4, 2, 480, 2);
        String r = report();
        assertTrue(r, r.contains("Last slow RPC · "));
        assertTrue(r, r.contains("get_tree · 15400 ms · phase steady · root unavailable 2 · over budget 1 total"));

        // A fast normal RPC with transient null roots must not overwrite the real slow RPC record.
        Diagnostics.RpcTrace fast = Diagnostics.beginRpc("status", 15_000L);
        fast.rootCalls = 3;
        fast.rootNulls = 2;
        fast.slowRootNulls = 0;
        fast.finish(ctx);
        String afterFast = report();
        assertTrue(afterFast, afterFast.contains("get_tree · 15400 ms · phase steady · root unavailable 2 · over budget 1 total"));

        SharedPreferences p = ctx.getSharedPreferences("connection_history", Context.MODE_PRIVATE);
        p.edit()
                .putString("rpc_slow_action", "https://private.invalid/secret")
                .putString("rpc_slow_phase", "Private")
                .commit();
        String sanitized = report();
        assertTrue(sanitized, sanitized.contains("other · 15400 ms · phase none · root unavailable 2 · over budget 1 total"));
    }
}
