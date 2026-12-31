package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.KeyguardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * What BridgeService answers to each RPC before the accessibility service
 * comes into it: the gates (paused, busy, a service that is not enabled),
 * the arguments it refuses, phone_status, and the journal of inputs.
 */
@RunWith(RobolectricTestRunner.class)
public class BridgeDispatchTest {
    @Before
    public void freshInstall() {
        TestApp.reset();
        TestApp.prefs().edit().putString(Prefs.KEY_GUARD_APPS, "com.x8bit.bitwarden, keepass2android.*").commit();
    }

    @Test
    public void nothingEnabled() {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("no accessibility service, no notification access");
        b.call("pairing_code", "{}");
        b.call("get_tree", "{}");
        b.call("screenshot", "{}");
        b.call("wait", "{\"text\":\"Done\"}");
        b.call("get_notifications", "{}");
        b.call("reply_notification", "{\"key\":\"k1\",\"message\":\"On my way\"}");
        b.call("reply_notification", "{\"key\":\"k1\",\"message\":\"On my way\",\"operation_id\":\"op-0123456789-0123456789-0123456789-0123456789\"}");
        b.call("list_apps", "{}");
        b.call("list_apps", "{\"query\":\"maps\"}");
        b.call("reboot", "{}");
        b.call("", "{}");

        log.title("inputs: refused, and what the journal keeps of each");
        b.call("click", "{\"node_id\":12}");
        b.call("click", "{\"text\":\"Send\"}");
        b.call("click", "{\"text\":\"A label that is a good deal longer than forty characters\",\"res_id\":\"com.app:id/send\"}");
        b.call("click", "{\"res_id\":\"com.app:id/send\",\"long_click\":true}");
        b.call("click", "{\"x\":540,\"y\":1200}");
        b.call("click", "{}");
        b.call("type", "{\"text\":\"a secret message\"}");
        b.call("type", "{\"text\":\"more\",\"append\":true,\"node_id\":7,\"submit\":true}");
        b.call("type", "{}");
        b.call("type", "{\"text\":null}");
        b.call("scroll", "{}");
        b.call("scroll", "{\"direction\":\"up\",\"until_text\":\"Terms of service\"}");
        b.call("scroll", "{\"x1\":100,\"y1\":1500,\"x2\":100,\"y2\":300}");
        b.call("global_action", "{\"action\":\"back\"}");
        b.call("global_action", "{}");

        log.title("a failed input without its screen");
        b.call("click", "{\"text\":\"Send\",\"return_tree\":false}");
        Golden.check("rpc-nothing-enabled", log.text());
    }

    @Test
    public void openAppAndUrl() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("open_app with no apps installed");
        b.call("open_app", "{}");
        b.call("open_app", "{\"app\":\"  \"}");
        b.call("open_app", "{\"app\":\"Maps\"}");
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        b.call("open_app", "{\"app\":\" com.x8bit.bitwarden \"}");
        b.call("open_app", "{\"app\":\"keepass2android.keepass2android\"}");

        log.title("open_url");
        b.call("open_url", "{}");
        b.call("open_url", "{\"url\":\"example.com/page\"}");
        b.call("open_url", "{\"url\":\"https://\"}");
        b.call("open_url", "{\"url\":\"intent://scan/#Intent;scheme=zxing;end\"}");
        b.call("open_url", "{\"url\":\"JavaScript:alert(1)\"}");
        b.call("open_url", "{\"url\":\"file:///sdcard/Download/a.pdf\",\"allow_deep_link\":true}");
        b.call("open_url", "{\"url\":\"content://media/external/images/1\"}");
        b.call("open_url", "{\"url\":\"tel:+15550100\"}");
        b.call("open_url", "{\"url\":\"tel:+15550100\",\"allow_deep_link\":true}");
        b.call("open_url", "{\"url\":\"  HTTPS://Example.com/Path?q=1#top  \"}");
        b.call("open_url", "{\"url\":\"http://example.com\"}");

        log.title("the same with the phone locked");
        KeyguardManager km = (KeyguardManager) TestApp.app().getSystemService(Context.KEYGUARD_SERVICE);
        shadowOf(km).setKeyguardLocked(true);
        shadowOf(km).setIsDeviceLocked(true);
        b.call("open_url", "{\"url\":\"https://example.com\"}");
        b.call("open_url", "{\"url\":\"example.com\"}");
        b.call("open_app", "{\"app\":\"Maps\"}");
        shadowOf(km).setKeyguardLocked(false);
        shadowOf(km).setIsDeviceLocked(false);

        log.title("Sensitive App Guard off");
        Prefs.setSensitiveGuard(TestApp.app(), false);
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        Golden.check("rpc-open", log.text());
    }

    @Test
    public void openUrlNeverOpensDroidPodsOwnPages() throws Exception {
        Bridge b = new Bridge(new Transcript());
        BridgeState.update(e -> e.mcpUrl = "https://pixel.tail1234.ts.net/mcp");
        for (String url : new String[] {
                "https://pixel.tail1234.ts.net/manage",
                "HTTPS://Pixel.Tail1234.ts.net./approve?id=1",
                "https://agent@pixel.tail1234.ts.net:443/oauth/authorize",
        }) {
            JSONObject r = b.dispatch("open_url", new JSONObject().put("url", url).toString());
            assertEquals(url, "protected_ui", r.optString("error_code"));
            assertEquals(url, BridgeException.NOT_SENT, r.optString("outcome"));
        }
        JSONObject other = b.dispatch("open_url", "{\"url\":\"https://other.tail1234.ts.net/manage\"}");
        assertNotEquals("protected_ui", other.optString("error_code"));
    }

    @Test
    public void phoneAppLaunchCannotStartAPrivateBrowserTurn() throws Exception {
        Bridge bridge = new Bridge(new Transcript());
        String shortcut = TestApp.app().getString(R.string.browser_app_name);
        assertEquals(0, bridge.dispatch("list_apps", new JSONObject().put("query", shortcut).toString()).getInt("count"));
        assertEquals("app_not_found", bridge.dispatch("open_app",
                new JSONObject().put("app", shortcut).toString()).getString("error_code"));
        for (String app : new String[]{"DroidPod", TestApp.app().getPackageName()}) {
            JSONObject reply = bridge.dispatch("open_app", new JSONObject().put("app", app).toString());
            assertEquals(reply.toString(), "sent", reply.getString("outcome"));
            Intent launch = shadowOf(TestApp.app()).getNextStartedActivity();
            assertEquals(MainActivity.class.getName(), launch.getComponent().getClassName());
        }
    }

    @Test
    public void installedApps() throws Exception {
        launcher("com.google.android.apps.maps", "MapsActivity");
        launcher("com.example.maps.offline", "Main");
        launcher("com.whatsapp", "Main");
        launcher("com.x8bit.bitwarden", "MainActivity");
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("four apps on the launcher, one of them protected");
        b.call("list_apps", "{}");
        b.call("list_apps", "{\"query\":\" MAPS \"}");
        b.call("list_apps", "{\"query\":\"nothing\"}");
        b.call("open_app", "{\"app\":\"maps\"}");
        b.call("open_app", "{\"app\":\"com.whatsapp\"}");
        b.call("open_app", "{\"app\":\"whatsapp\"}");
        b.call("open_app", "{\"app\":\"bitwarden\"}");
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        b.call("open_app", "{\"app\":\"telegram\"}");
        log.title("Sensitive App Guard off");
        Prefs.setSensitiveGuard(TestApp.app(), false);
        b.call("open_app", "{\"app\":\"bitwarden\"}");
        Golden.check("rpc-installed-apps", log.text());
    }

    private static void launcher(String pkg, String activity) throws Exception {
        ComponentName name = new ComponentName(pkg, pkg + "." + activity);
        shadowOf(TestApp.app().getPackageManager()).addActivityIfNotPresent(name);
        IntentFilter filter = new IntentFilter(Intent.ACTION_MAIN);
        filter.addCategory(Intent.CATEGORY_LAUNCHER);
        shadowOf(TestApp.app().getPackageManager()).addIntentFilterForActivity(name, filter);
    }

    @Test
    public void status() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("phone_status on a fresh install");
        b.callPretty("status", "{}");

        log.title("after three inputs, live, with everything it can report");
        b.call("click", "{\"text\":\"Send\"}");
        b.call("open_app", "{\"app\":\"com.x8bit.bitwarden\"}");
        b.call("open_url", "{\"url\":\"https://example.com/a\"}");
        TestApp.allow(true, false, false, true);
        TestApp.prefs().edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_TAILNET).commit();
        long now = System.currentTimeMillis() / 1000L;
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://pixel.tail1234.ts.net/mcp";
            e.tsKeyExpiringSoon = true;
            e.tsKeyExpiryAt = now + 3 * 86400L - 3600L;
            e.recentBackgroundKillNotice = "Android stopped DroidPod in the background 2 hours ago.";
            e.setupError = "MagicDNS is off";
        });
        PhoneAccessibilityService.lastPackage = "com.x8bit.bitwarden";
        b.callPretty("status", "{}");

        log.title("key expired, offline, guard off");
        Prefs.setSensitiveGuard(TestApp.app(), false);
        BridgeState.update(e -> {
            e.funnelReady = false;
            e.tsOnline = false;
            e.tsKeyExpired = true;
            e.recentBackgroundKillNotice = "";
            e.setupError = "";
        });
        b.callPretty("status", "{}");

        log.title("the journal keeps the last five inputs");
        for (int i = 1; i <= 6; i++) b.call("click", "{\"node_id\":" + i + "}");
        JSONArray journal = ReflectionHelpers.callStaticMethod(RpcDispatcher.class, "journalJson",
                ReflectionHelpers.ClassParameter.from(String.class, "client"));
        JSONArray others = ReflectionHelpers.callStaticMethod(RpcDispatcher.class, "journalJson",
                ReflectionHelpers.ClassParameter.from(String.class, "other"));
        org.junit.Assert.assertEquals(0, others.length());
        org.junit.Assert.assertEquals("run", journal.getJSONObject(0).getString("tool"));
        for (String line : Bridge.stable(journal.toString(2)).split("\n")) log.text("  " + line);

        log.title("status issues, every service enabled and every permission granted");
        BridgeState.update(e -> {
            e.tsKeyExpired = false;
            e.tsKeyExpiringSoon = false;
            e.tsKeyExpiryAt = 0L;
        });
        log.text("  " + issues(true, true, true, true));
        log.title("status issues, one missing at a time");
        log.text("  " + issues(false, true, true, true));
        log.text("  " + issues(true, false, true, true));
        log.text("  " + issues(true, true, false, true));
        log.text("  " + issues(true, true, true, false));
        log.title("status issues, granted but not connected");
        log.text("  " + issues(true, false, true, true, true));
        log.title("status issues, revoked but still connected");
        log.text("  " + issues(true, true, false, true, true));
        log.title("status issues, expiring soon without a date");
        BridgeState.update(e -> e.tsKeyExpiringSoon = true);
        log.text("  " + issues(true, true, true, true));
        log.title("status issues, expiring within the hour");
        BridgeState.update(e -> e.tsKeyExpiryAt = now + 3600L);
        log.text("  " + issues(true, true, true, true));
        log.title("status issues, expiry date already passed");
        BridgeState.update(e -> e.tsKeyExpiryAt = now - 60L);
        log.text("  " + issues(true, true, true, true));
        Golden.check("rpc-status", log.text());
    }

    private static String issues(boolean accessibility, boolean listener, boolean battery, boolean notifications) {
        return issues(accessibility, listener, listener, battery, notifications);
    }

    private static String issues(boolean accessibility, boolean listener, boolean granted,
            boolean battery, boolean notifications) {
        JSONArray issues = ReflectionHelpers.callStaticMethod(RpcDispatcher.class, "collectStatusIssues",
                ClassParameter.from(boolean.class, accessibility), ClassParameter.from(Boolean.class, accessibility),
                ClassParameter.from(boolean.class, listener),
                ClassParameter.from(boolean.class, granted),
                ClassParameter.from(boolean.class, battery), ClassParameter.from(boolean.class, notifications));
        return issues.toString();
    }

    @Test
    public void listenerGrantedButNotConnected() throws Exception {
        Bridge b = new Bridge(new Transcript());
        // Access granted, Android has not connected the listener (post-update).
        TestApp.setListenerGranted(true);
        JSONObject status = b.dispatch("status", "{}");
        assertEquals(false, status.optBoolean("notification_listener_enabled", true));
        assertEquals(true, status.optBoolean("notification_listener_granted", false));
        assertEquals("notification_listener_unbound",
                status.optJSONArray("issues").optJSONObject(1).optString("code"));
        assertEquals("notification_listener_unbound",
                b.dispatch("get_notifications", "{}").optString("error_code"));
        JSONObject reply = b.dispatch("reply_notification",
                "{\"key\":\"k1\",\"message\":\"On my way\"}");
        assertEquals("notification_listener_unbound", reply.optString("error_code"));
        assertEquals(BridgeException.NOT_SENT, reply.optString("outcome"));

        // Revoked while still connected: the tools work, nothing to report.
        TestApp.allow(false, false, true, false);
        TestApp.setListenerGranted(false);
        status = b.dispatch("status", "{}");
        assertEquals(true, status.optBoolean("notification_listener_enabled", false));
        assertEquals(false, status.has("notification_listener_granted"));
        for (int i = 0; i < status.optJSONArray("issues").length(); i++) {
            String code = status.optJSONArray("issues").optJSONObject(i).optString("code");
            assertNotEquals("notification_listener_unbound", code);
            assertNotEquals("notification_listener_disabled", code);
        }
    }

    @Test
    public void pausedAndBusy() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("paused: everything is refused except the consent page's code lookup");
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, true).commit();
        log.effects();
        for (String action : new String[] {"status", "get_tree", "screenshot", "wait", "list_apps", "get_notifications",
            "click", "type", "scroll", "global_action", "open_app", "open_url", "reply_notification", "reboot"}) {
            b.call(action, "{}");
        }
        b.call("pairing_code", "{}");
        TestApp.prefs().edit().putBoolean(Prefs.KEY_PAUSED, false).commit();
        log.effects();

        log.title("another input is still running");
        Lock inputLock = ReflectionHelpers.getStaticField(RpcDispatcher.class, "inputLock");
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        Thread other = new Thread(() -> {
            inputLock.lock();
            try {
                ReflectionHelpers.setStaticField(RpcDispatcher.class, "busyWith", "scroll");
                locked.countDown();
                finish.await();
            } catch (InterruptedException e) {
                // The test is over.
            } finally {
                ReflectionHelpers.setStaticField(RpcDispatcher.class, "busyWith", "");
                inputLock.unlock();
            }
        });
        other.start();
        locked.await();
        try {
            for (String action : new String[] {"click", "type", "scroll", "global_action", "open_app", "open_url",
                "reply_notification"}) {
                b.call(action, "{}");
            }
            b.call("get_tree", "{}");
            b.call("get_notifications", "{}");
            log.step("status names the input that is running");
            log.text("  busy_with: " + b.dispatch("status", "{}").optString("busy_with", "(absent)"));
        } finally {
            finish.countDown();
            other.join();
        }
        log.step("the input ends");
        log.text("  busy_with: " + b.dispatch("status", "{}").optString("busy_with", "(absent)"));
        b.call("click", "{}");
        Golden.check("rpc-paused-and-busy", log.text());
    }

    @Test
    public void rpcOverTheLocalLink() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        log.title("the RPC port, as tsfunnel calls it over the sealed link");
        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket sock = server.accept();
                        Thread one = new Thread(() -> ReflectionHelpers.callInstanceMethod(b.service, "handleLocalHttp",
                                ClassParameter.from(Socket.class, sock)));
                        one.setDaemon(true);
                        one.start();
                    } catch (Exception e) {
                        // Closed.
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();
            String base = "http://127.0.0.1:" + server.getLocalPort();
            LocalLink tsfunnel = new LocalLink(TestApp.linkSecret());

            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"pairing_code\"}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"click\",\"params\":{\"text\":\"Send\"},"
                    + "\"caller_id\":\"c1\",\"caller_name\":\"Claude\",\"deadline_ms\":5000,\"lease_ttl_ms\":30000}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"get_notifications\",\"params\":{\"limit\":5}}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "{\"action\":\"list_apps\",\"params\":\"not an object\"}");
            rpc(log, tsfunnel, base, "POST", "/rpc", "not json");
            rpc(log, tsfunnel, base, "POST", "/rpc", "");
            rpc(log, tsfunnel, base, "POST", "/rpc", "[1,2]");
            assertNotEquals(0L, BridgeState.get().rpcLastAt);
            BridgeState.update(s -> s.rpcLastAt = 0);
            rpc(log, tsfunnel, base, "GET", "/rpc", "");
            rpc(log, tsfunnel, base, "POST", "/", "{\"action\":\"pairing_code\"}");
            rpc(log, tsfunnel, base, "POST", "/rpc/extra", "{\"action\":\"pairing_code\"}");
            rpc(log, tsfunnel, base, "POST", "/control/status", "{}");

            log.title("a caller without this launch's secret");
            rpc(log, new LocalLink("0000000000000000000000000000000000000000000000000000000000000000"), base,
                    "POST", "/rpc", "{\"action\":\"pairing_code\"}");
            rpc(log, new LocalLink(""), base, "POST", "/rpc", "{\"action\":\"pairing_code\"}");
            assertEquals(0L, BridgeState.get().rpcLastAt);
            for (String path : new String[]{LocalLink.FILE_UPLOAD_PATH, LocalLink.FILE_DOWNLOAD_PATH}) {
                BridgeState.update(s -> s.rpcLastAt = 0);
                // An authenticated arrival counts even if its file arguments are rejected.
                tsfunnel.call(base, "POST", path, "{}".getBytes(StandardCharsets.UTF_8), 1500, 5000);
                assertNotEquals(path, 0L, BridgeState.get().rpcLastAt);
            }
        }
        log.effects();
        Golden.check("rpc-local-link", log.text());
    }

    private static void rpc(Transcript log, LocalLink from, String base, String method, String path, String body) {
        log.step(method + " " + path + " " + body);
        try {
            LocalLink.Answer a = from.call(base, method, path, body.getBytes(StandardCharsets.UTF_8), 1500, 5000);
            log.text("  answers: " + a.status + " " + Bridge.stable(new String(a.body, StandardCharsets.UTF_8)));
        } catch (LocalLink.LinkException e) {
            log.text("  refused: " + e.getMessage() + (e.sent ? " (the request was sent)" : " (nothing was sent)"));
        }
    }

    /**
     * A loopback caller that keeps one TCP connection open and sends sealed
     * LocalLink requests over it, the way tsfunnel reuses a keep-alive edge.
     */
    private static final class KeepAliveLink implements AutoCloseable {
        private final Socket sock;
        private final InputStream in;
        private final OutputStream out;
        private final LocalLink link;
        private String peer;

        KeepAliveLink(int port, String secret) throws Exception {
            this(port, secret, true);
        }

        /**
         * Without the hello, the first request on the new socket is the caller's
         * own; it then names the app's instance id, which it read elsewhere.
         */
        KeepAliveLink(int port, String secret, boolean hello) throws Exception {
            sock = new Socket(InetAddress.getByName("127.0.0.1"), port);
            sock.setSoTimeout(5000);
            sock.setTcpNoDelay(true);
            in = new BufferedInputStream(sock.getInputStream());
            out = sock.getOutputStream();
            link = new LocalLink(secret);
            if (!hello) return;
            String nonce = LocalLink.randomHex(16);
            Map<String, String> h = new HashMap<>();
            h.put("X-Link-Nonce", nonce);
            Response r = send(LocalLink.HELLO_PATH, h, new byte[0]);
            assertEquals("hello over the kept-alive connection", 200, r.httpStatus);
            peer = new String(link.open("v1|hello|" + nonce, r.body), StandardCharsets.UTF_8);
        }

        /** One sealed RPC on this same TCP connection; the decoded JSON the app answered. */
        JSONObject rpc(String json) throws Exception {
            String id = writeRpc(peer, json);
            Response r = read();
            assertEquals("sealed answer", 200, r.httpStatus);
            assertEquals("reused connection stays open", "keep-alive", r.connection);
            return decode(peer, id, r);
        }

        /** Writes one sealed RPC without waiting for its answer; returns the id the answer is bound to. */
        String writeRpc(String instance, String json) throws Exception {
            String id = LocalLink.randomHex(16);
            String ts = String.valueOf(System.currentTimeMillis());
            byte[] sealed = link.seal(LocalLink.requestAad(instance, id, ts, "POST", "/rpc"),
                    json.getBytes(StandardCharsets.UTF_8));
            Map<String, String> h = new HashMap<>();
            h.put("X-Link-Id", id);
            h.put("X-Link-Ts", ts);
            h.put("X-Link-Method", "POST");
            write("/rpc", h, sealed);
            return id;
        }

        /** Waits for the answer to a written request and returns the decoded JSON. */
        JSONObject readAnswer(String instance, String id) throws Exception {
            Response r = read();
            assertEquals("sealed answer", 200, r.httpStatus);
            return decode(instance, id, r);
        }

        private JSONObject decode(String instance, String id, Response r) throws Exception {
            int status = Integer.parseInt(r.linkStatus);
            return new JSONObject(new String(link.open(LocalLink.answerAad(instance, id, status), r.body),
                    StandardCharsets.UTF_8));
        }

        private static final class Response {
            int httpStatus;
            String connection;
            String linkStatus;
            byte[] body;
        }

        private Response send(String path, Map<String, String> headers, byte[] sealed) throws Exception {
            write(path, headers, sealed);
            return read();
        }

        private void write(String path, Map<String, String> headers, byte[] sealed) throws Exception {
            StringBuilder sb = new StringBuilder();
            sb.append("POST ").append(path).append(" HTTP/1.1\r\n");
            sb.append("Host: 127.0.0.1\r\n");
            for (Map.Entry<String, String> e : headers.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
            sb.append("Content-Type: application/octet-stream\r\n");
            sb.append("Content-Length: ").append(sealed.length).append("\r\n");
            sb.append("Connection: keep-alive\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            out.write(sealed);
            out.flush();
        }

        private Response read() throws Exception {
            ByteArrayOutputStream head = new ByteArrayOutputStream();
            int state = 0;
            while (true) {
                int b = in.read();
                if (b == -1) throw new EOFException("connection closed before the answer");
                head.write(b);
                if (state == 0 && b == '\r') state = 1;
                else if (state == 1 && b == '\n') state = 2;
                else if (state == 2 && b == '\r') state = 3;
                else if (state == 3 && b == '\n') break;
                else state = b == '\r' ? 1 : 0;
            }
            String[] lines = head.toString("US-ASCII").split("\r\n");
            Response r = new Response();
            r.httpStatus = Integer.parseInt(lines[0].split(" ")[1]);
            int len = 0;
            for (int i = 1; i < lines.length; i++) {
                int idx = lines[i].indexOf(':');
                if (idx <= 0) continue;
                String k = lines[i].substring(0, idx).trim().toLowerCase(Locale.ROOT);
                String v = lines[i].substring(idx + 1).trim();
                if ("content-length".equals(k)) len = Integer.parseInt(v);
                if ("connection".equals(k)) r.connection = v;
                if ("x-link-status".equals(k)) r.linkStatus = v;
            }
            r.body = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(r.body, off, len - off);
                if (n == -1) throw new EOFException("answer cut short");
                off += n;
            }
            return r;
        }

        @Override public void close() throws IOException {
            sock.close();
        }
    }

    /**
     * A pause guard captured when the socket was accepted must not stick to the
     * connection: a request that arrives after pause and resume on a reused
     * keep-alive connection is a fresh request and is allowed, while a request
     * that arrives during the pause is still refused.
     */
    @Test
    public void keepAliveConnectionReadsPauseStateAgainForEachRequest() throws Exception {
        Bridge b = new Bridge(new Transcript());
        AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            Thread accept = new Thread(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket sock = server.accept();
                        accepted.incrementAndGet();
                        // The same wrapper the RPC accept loop puts around each connection.
                        Runnable serve = InputPauseGuard.atArrival(b.service,
                                () -> ReflectionHelpers.callInstanceMethod(b.service, "handleLocalHttp",
                                        ClassParameter.from(Socket.class, sock)));
                        Thread one = new Thread(serve);
                        one.setDaemon(true);
                        one.start();
                    } catch (Exception e) {
                        // Closed.
                    }
                }
            });
            accept.setDaemon(true);
            accept.start();
            try (KeepAliveLink caller = new KeepAliveLink(server.getLocalPort(), TestApp.linkSecret())) {
                JSONObject first = caller.rpc("{\"action\":\"status\"}");
                assertTrue(first.toString(), first.getBoolean("ok"));
                assertNotEquals("a new connection is not paused", "paused",
                        first.getJSONObject("result").optString("error_code"));

                InputPauseGuard.setPaused(b.service, true);
                JSONObject whilePaused = caller.rpc("{\"action\":\"status\"}");
                assertTrue(whilePaused.toString(), whilePaused.getBoolean("ok"));
                assertEquals("a request on the reused connection is refused while paused", "paused",
                        whilePaused.getJSONObject("result").optString("error_code"));

                InputPauseGuard.setPaused(b.service, false);
                JSONObject afterResume = caller.rpc("{\"action\":\"status\"}");
                assertTrue(afterResume.toString(), afterResume.getBoolean("ok"));
                assertNotEquals("a fresh request after resume on the reused connection must be allowed",
                        "paused", afterResume.getJSONObject("result").optString("error_code"));
                assertEquals("all three requests used the one kept-alive connection", 1, accepted.get());
            }
        }
    }

    /**
     * The first request on a newly accepted socket keeps the pause guard captured
     * at accept time: if its bytes were already waiting before a pause and a
     * quick resume, the worker that reads them afterwards must still refuse it
     * as paused, as main did when a fresh connection was read by its own worker.
     */
    @Test
    public void firstRequestQueuedBeforePauseIsRefusedAfterResume() throws Exception {
        Bridge b = new Bridge(new Transcript());
        String instance = BridgeService.localLink.instance();
        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch accepted = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            Socket[] serverSide = new Socket[1];
            Thread accept = new Thread(() -> {
                try {
                    Socket sock = server.accept();
                    serverSide[0] = sock;
                    // What the RPC accept loop does when it accepts a connection:
                    // the guard is captured here, before the worker reads anything.
                    Runnable worker = InputPauseGuard.atArrival(b.service,
                            () -> ReflectionHelpers.callInstanceMethod(b.service, "handleLocalHttp",
                                    ClassParameter.from(Socket.class, sock)));
                    accepted.countDown();
                    release.await();
                    Thread one = new Thread(worker);
                    one.setDaemon(true);
                    one.start();
                } catch (Exception e) {
                    // Closed.
                }
            });
            accept.setDaemon(true);
            accept.start();
            try (KeepAliveLink caller = new KeepAliveLink(server.getLocalPort(), TestApp.linkSecret(), false)) {
                accepted.await();
                // The sealed status RPC waits on the socket before the worker starts.
                String id = caller.writeRpc(instance, "{\"action\":\"status\"}");
                InputStream waiting = serverSide[0].getInputStream();
                long until = System.currentTimeMillis() + 2000;
                while (waiting.available() == 0 && System.currentTimeMillis() < until) Thread.sleep(5);
                assertTrue("the request bytes are waiting on the accepted socket", waiting.available() > 0);

                // Accepted before the pause; paused and resumed before the worker reads it.
                InputPauseGuard.setPaused(b.service, true);
                InputPauseGuard.setPaused(b.service, false);
                release.countDown();

                JSONObject answer = caller.readAnswer(instance, id);
                assertTrue(answer.toString(), answer.getBoolean("ok"));
                assertEquals("a first request already queued before the pause must be refused as paused",
                        "paused", answer.getJSONObject("result").optString("error_code"));
            }
        }
    }
}
