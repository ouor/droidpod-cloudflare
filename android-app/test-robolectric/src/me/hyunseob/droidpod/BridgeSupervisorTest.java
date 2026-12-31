package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.io.File;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * How BridgeService runs tsfunnel and tells it about the network: what it
 * hands the process it launches, which of the lines the process prints it
 * acts on, what it does when the process ends, and what it sends when
 * Android reports a change of the network.
 *
 * tsfunnel here is a shell script that writes down what it was given and
 * prints lines when the test tells it to.
 */
@RunWith(RobolectricTestRunner.class)
public class BridgeSupervisorTest {
    private static final String BASE = "https://pixel.tail1234.ts.net";
    /** A fixed place, because the service puts the path in its status when the binary is missing. */
    private static final File LIB = new File("/tmp/droidpod-test-native");
    private static final File RUN = new File("/tmp/droidpod-test-run");

    @Before
    public void freshInstall() throws Exception {
        TestApp.reset();
        for (File dir : new File[] {LIB, RUN}) {
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) f.delete();
            dir.mkdirs();
        }
    }

    @Test
    public void launch() throws Exception {
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        b.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
        TestApp.prefs().edit()
                .putString(Prefs.KEY_HOSTNAME, "pixel")
                .putString(Prefs.KEY_AUTHKEY, "tskey-auth-example")
                .commit();
        Set<Thread> before = Thread.getAllStackTraces().keySet();

        log.title("the service starts and the tsfunnel binary is not there");
        b.running(true).startSupervisor();
        await("the status to say the binary is missing",
                () -> BridgeState.get().lastStatus.startsWith("Missing libtsfunnel.so"));
        log.effects();

        log.title("the binary is there: the next try, 5 seconds after the last, launches it");
        installFakeTsfunnel();
        await("the first launch", () -> new File(RUN, "started.1").exists());
        log.effects();
        log.text(given(1));

        log.title("tsfunnel prints lines: only those with this launch's tag count, from either stream");
        new File(RUN, "go.1").createNewFile();
        await("the last line to be read", () -> BridgeState.get().lastStatus.startsWith("Serving MCP"));
        log.effects();

        log.title("the process ends with code 7");
        new File(RUN, "exit.1").createNewFile();
        await("the status to say it stopped",
                () -> BridgeState.get().lastStatus.startsWith("Tailscale process stopped"));
        log.effects();

        log.title("3 seconds later it is launched again, with what the settings say by then");
        TestApp.prefs().edit()
                .putString(Prefs.KEY_HOSTNAME, "pixel-two")
                .remove(Prefs.KEY_AUTHKEY)
                .putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_TAILNET)
                .putBoolean(Prefs.KEY_PAUSED, true)
                .commit();
        await("the second launch", () -> new File(RUN, "started.2").exists());
        log.effects();
        log.text(given(2));

        log.title("the service stops: the loop ends after the process does");
        b.running(false);
        new File(RUN, "go.2").createNewFile();
        new File(RUN, "exit.2").createNewFile();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
            t.join(20_000);
            if (t.isAlive()) throw new AssertionError("the loop did not end");
        }
        log.effects();
        log.text("  launches: " + new String(Files.readAllBytes(new File(RUN, "count").toPath()),
                StandardCharsets.UTF_8).trim() + "\n");
        Golden.check("supervisor-launch", log.text());
    }

    private static final String NETWORK_OK = "{\"ok\":true,\"rebound\":true}";

    private static void settleNetwork(Bridge b) throws Exception {
        b.service.monitorScheduler.schedule(() -> {}, 700, TimeUnit.MILLISECONDS).get(10, TimeUnit.SECONDS);
    }

    @Test
    public void sameCellularRouteAfterLoss() throws Exception {
        ConnectivityManager cm = TestApp.app().getSystemService(ConnectivityManager.class);
        Network net = cm.getActiveNetwork();
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR);
        shadowOf(cm).setNetworkCapabilities(net, caps);
        LinkProperties lp = new LinkProperties();
        lp.setInterfaceName("rmnet0");
        lp.setLinkAddresses(List.of(address("10.0.0.8", 32)));
        shadowOf(cm).setLinkProperties(net, lp);
        Bridge b = new Bridge(new Transcript()).running(true);
        try (FakeTsfunnel f = new FakeTsfunnel()) {
            f.answer("/control/network", 200, NETWORK_OK);
            b.pushNetwork("available", true);
            assertTrue(f.takeRequests().contains("\"online\":true"));
            b.service.supervisor.registerNetworkCallback();
            ConnectivityManager.NetworkCallback cb = ReflectionHelpers.getField(b.service.supervisor, "networkCallback");
            cb.onLost(net);
            cb.onAvailable(net);
            cb.onCapabilitiesChanged(net, caps);
            cb.onLinkPropertiesChanged(net, lp);
            settleNetwork(b);
            String burst = f.takeRequests();
            assertEquals(1, burst.lines().count());
            assertTrue(burst.contains("rmnet0"));
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            shadowOf(cm).setNetworkCapabilities(net, caps);
            cb.onCapabilitiesChanged(net, caps);
            settleNetwork(b);
            assertTrue(f.takeRequests().contains("\"validated\":true"));

            // A brief loss of validation need not change the default network
            // or any address. The final snapshot alone misses the outage.
            shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            cb.onCapabilitiesChanged(net, caps);
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            cb.onCapabilitiesChanged(net, caps);
            cb.onLinkPropertiesChanged(net, lp);
            settleNetwork(b);
            String restored = f.takeRequests();
            assertEquals(1, restored.lines().count());
            assertTrue(restored.contains("\"validated\":true"));
            cb.onCapabilitiesChanged(net, caps);
            settleNetwork(b);
            assertEquals("", f.takeRequests());

            cb.onBlockedStatusChanged(net, true);
            settleNetwork(b);
            assertTrue(f.takeRequests().contains("\"online\":false"));
            cb.onBlockedStatusChanged(net, false);
            settleNetwork(b);
            assertTrue(f.takeRequests().contains("\"online\":true"));
        } finally {
            b.running(false).service.supervisor.unregisterNetworkCallback();
        }
    }

    @Test
    public void retryFailedAndSuppressedRebindsWithoutAnotherCallback() throws Exception {
        ConnectivityManager cm = TestApp.app().getSystemService(ConnectivityManager.class);
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        shadowOf(cm).setNetworkCapabilities(cm.getActiveNetwork(), caps);
        Bridge b = new Bridge(new Transcript()).running(true);
        try (FakeTsfunnel f = new FakeTsfunnel()) {
            f.answer("/control/network", 502, "{\"ok\":false,\"rebound\":true}");
            b.pushNetwork("available", true);
            assertTrue(f.takeRequests().contains("available"));
            f.answer("/control/network", 200, "{\"ok\":true,\"rebound\":false}");
            await("retry after 502", () -> f.takeRequests().contains("retry"));
            f.answer("/control/network", 200, NETWORK_OK);
            await("retry after cooldown", () -> f.takeRequests().contains("retry"));
            settleNetwork(b);
            b.pushNetwork("link_changed", false);
            assertEquals("", f.takeRequests());
        } finally {
            b.running(false).service.supervisor.unregisterNetworkCallback();
        }
    }

    @Test
    public void networkUpdates() throws Exception {
        ConnectivityManager cm = (ConnectivityManager) TestApp.app().getSystemService(Context.CONNECTIVITY_SERVICE);
        Network active = cm.getActiveNetwork();
        StringBuilder all = new StringBuilder();
        Bridge b;
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.answer("/control/network", 200, NETWORK_OK);
            Transcript log = new Transcript(tsfunnel);
            b = new Bridge(log);

            log.title("the service is not running: nothing is sent");
            b.pushNetwork("available", true);
            log.effects();

            log.title("running, and Android knows nothing about the active network");
            b.running(true);
            b.pushNetwork("available", true);
            log.effects();

            log.title("the network has the internet and two usable addresses");
            NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
            shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            shadowOf(cm).setNetworkCapabilities(active, caps);
            LinkProperties lp = new LinkProperties();
            lp.setInterfaceName(" wlan0 ");
            List<LinkAddress> addresses = new ArrayList<>();
            addresses.add(address("192.168.1.5", 24));
            addresses.add(address("127.0.0.1", 8));
            addresses.add(address("fe80::1", 64));
            addresses.add(address("2001:db8::5", 64));
            lp.setLinkAddresses(addresses);
            List<InetAddress> dns = new ArrayList<>();
            dns.add(InetAddress.getByName("164.124.101.2"));
            dns.add(InetAddress.getByName("127.0.0.1"));
            dns.add(InetAddress.getByName("fe80::1"));
            dns.add(Inet6Address.getByAddress(null, InetAddress.getByName("2001:db8::9").getAddress(), 12));
            dns.add(InetAddress.getByName("2001:4860:4860::8888"));
            dns.add(InetAddress.getByName("164.124.101.2"));
            lp.setDnsServers(dns);
            shadowOf(cm).setLinkProperties(active, lp);
            log.step("a change that is not forced");
            b.pushNetwork("link_changed", false);
            log.effects();
            log.step("the same again");
            b.pushNetwork("capabilities_changed", false);
            log.effects();
            log.step("only DNS changes");
            List<InetAddress> dns2 = new ArrayList<>();
            dns2.add(InetAddress.getByName("203.248.252.2"));
            lp.setDnsServers(dns2);
            shadowOf(cm).setLinkProperties(active, lp);
            b.pushNetwork("link_changed", false);
            log.effects();
            log.step("the same, forced");
            b.pushNetwork("available", true);
            log.effects();

            log.title("three changes within half a second are one update, the last");
            b.networkChanged("available", true);
            b.networkChanged("link_changed", false);
            b.networkChanged("lost", true);
            Thread.sleep(1500);
            log.effects();

            log.title("tsfunnel is not there");
            tsfunnel.close();
            log.step("a forced update fails");
            b.pushNetwork("available", true);
            log.effects();
            all.append(log.text());
        }
        try (FakeTsfunnel tsfunnel = new FakeTsfunnel()) {
            tsfunnel.answer("/control/network", 200, NETWORK_OK);
            Transcript log = new Transcript(tsfunnel);
            log.title("tsfunnel is back: the next change is sent though nothing changed, the one after it is not");
            b.pushNetwork("link_changed", false);
            log.effects();
            b.pushNetwork("link_changed", false);
            log.effects();

            log.title("the active network is gone");
            shadowOf(cm).setDefaultNetworkActive(false);
            shadowOf(cm).setActiveNetworkInfo(null);
            b.pushNetwork("lost", true);
            log.effects();
            all.append(log.text());
        }
        b.running(false).service.supervisor.unregisterNetworkCallback();
        Golden.check("supervisor-network", all.toString());
    }

    @Test
    public void resetTailscaleStatePreservesMcpState() throws Exception {
        File stateDir = new File(TestApp.app().getFilesDir(), "tsnet-state");
        File certsDir = new File(stateDir, "certs");
        certsDir.mkdirs();
        File tsState = new File(stateDir, "tailscaled.state");
        File certFile = new File(certsDir, "droidpod.crt");
        File mcpState = new File(stateDir, "mcp-state.json");
        File mcpBackup = new File(stateDir, "mcp-state.json.unreadable-123");
        Files.write(tsState.toPath(), "node-key".getBytes(StandardCharsets.UTF_8));
        Files.write(certFile.toPath(), "cert".getBytes(StandardCharsets.UTF_8));
        Files.write(mcpState.toPath(), "{\"clients\":{}}".getBytes(StandardCharsets.UTF_8));
        Files.write(mcpBackup.toPath(), "corrupt".getBytes(StandardCharsets.UTF_8));
        File scripts = new File(stateDir, "scripts.json");
        File activity = new File(stateDir, "mcp-activity.jsonl");
        Files.write(scripts.toPath(), "{\"scripts\":[]}".getBytes(StandardCharsets.UTF_8));
        Files.write(activity.toPath(), "{\"id\":1}\n".getBytes(StandardCharsets.UTF_8));

        TestApp.prefs().edit()
                .putString(Prefs.KEY_AUTHKEY, "tskey-auth-stale")
                .putString(Prefs.KEY_HOSTNAME, "pixel")
                .commit();
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = BASE + "/mcp";
            e.tsStartError = "could not pick an IPv6 address: no IP available";
        });

        BridgeService.resetTailscaleNode(TestApp.app());

        if (tsState.exists() || certsDir.exists() || certFile.exists()) {
            throw new AssertionError("tsnet state files were not removed");
        }
        if (!mcpState.exists() || !mcpBackup.exists()) {
            throw new AssertionError("mcp-state.json files must be preserved on Tailscale reset");
        }
        if (!scripts.exists() || !activity.exists()) {
            throw new AssertionError("saved scripts and the activity log must be preserved on Tailscale reset");
        }
        if (!TestApp.prefs().getString(Prefs.KEY_AUTHKEY, "").isEmpty()) {
            throw new AssertionError("saved auth key must be cleared on Tailscale reset");
        }
        if (!"pixel".equals(TestApp.prefs().getString(Prefs.KEY_HOSTNAME, ""))) {
            throw new AssertionError("hostname must be preserved on Tailscale reset");
        }
        BridgeState after = BridgeState.get();
        if (after.funnelReady || !after.mcpUrl.isEmpty() || !after.tsStartError.isEmpty()) {
            throw new AssertionError("BridgeState Tailscale fields were not cleared");
        }
        if (Prefs.isPendingTsReset(TestApp.app())) {
            throw new AssertionError("pending reset flag must be cleared after successful deletion");
        }
    }

    @Test
    public void pendingResetSurvivesRestartAndRunsBeforeTsfunnelLaunch() throws Exception {
        File stateDir = new File(TestApp.app().getFilesDir(), "tsnet-state");
        stateDir.mkdirs();
        File tsState = new File(stateDir, "tailscaled.state");
        File mcpState = new File(stateDir, "mcp-state.json");
        Files.write(tsState.toPath(), "stale-node".getBytes(StandardCharsets.UTF_8));
        Files.write(mcpState.toPath(), "{\"clients\":{}}".getBytes(StandardCharsets.UTF_8));

        TestApp.prefs().edit()
                .putString(Prefs.KEY_AUTHKEY, "tskey-auth-stale")
                .putBoolean(Prefs.KEY_PENDING_TS_RESET, true)
                .commit();

        installFakeTsfunnel();
        Transcript log = new Transcript();
        Bridge b = new Bridge(log);
        b.service.getApplicationInfo().nativeLibraryDir = LIB.getPath();
        Set<Thread> before = Thread.getAllStackTraces().keySet();

        b.running(true).startSupervisor();
        await("launch after persisted reset", () -> new File(RUN, "started.1").exists());

        if (tsState.exists()) {
            throw new AssertionError("stale tailscaled.state must be deleted before tsfunnel launches");
        }
        if (!mcpState.exists()) {
            throw new AssertionError("mcp-state.json must survive persisted reset");
        }
        if (Prefs.isPendingTsReset(TestApp.app())) {
            throw new AssertionError("pending reset flag must be cleared once cleanup succeeds");
        }
        String env1 = new String(Files.readAllBytes(new File(RUN, "env.1").toPath()), StandardCharsets.UTF_8);
        if (!env1.contains("TS_AUTHKEY is not set")) {
            throw new AssertionError("stale TS_AUTHKEY must not be passed after reset:\n" + env1);
        }

        b.running(false);
        new File(RUN, "go.1").createNewFile();
        new File(RUN, "exit.1").createNewFile();
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (before.contains(t) || t.getName().startsWith("droidpod-") || !t.getName().startsWith("Thread-")) continue;
            t.join(20_000);
            if (t.isAlive()) throw new AssertionError("the loop did not end");
        }
    }

    @Test
    public void resetFailurePreservesPendingFlagAndSurfacesError() throws Exception {
        File stateDir = new File(TestApp.app().getFilesDir(), "tsnet-state");
        File lockedDir = new File(stateDir, "certs");
        lockedDir.mkdirs();
        File pinned = new File(lockedDir, "locked.crt");
        Files.write(pinned.toPath(), "cert".getBytes(StandardCharsets.UTF_8));
        // Make the parent directory read-only so deleting locked.crt fails.
        if (!lockedDir.setWritable(false)) return;
        try {
            boolean ok = BridgeService.resetTailscaleNode(TestApp.app());
            if (ok) throw new AssertionError("resetTailscaleNode must report false when deletion fails");
            if (!Prefs.isPendingTsReset(TestApp.app())) {
                throw new AssertionError("pending reset flag must remain set after a failed deletion");
            }
            if (!TsEvents.ERR_RESET_FAILED.equals(BridgeState.get().tsStartError)) {
                throw new AssertionError("tsStartError should be reset_failed, got: " + BridgeState.get().tsStartError);
            }
        } finally {
            lockedDir.setWritable(true);
            pinned.delete();
            lockedDir.delete();
        }
    }

    private static LinkAddress address(String host, int prefix) throws Exception {
        return ReflectionHelpers.callConstructor(LinkAddress.class,
                ClassParameter.from(InetAddress.class, InetAddress.getByName(host)),
                ClassParameter.from(int.class, prefix));
    }

    /** What launch n of the fake tsfunnel was given, without the values that differ from run to run. */
    private static String given(int n) throws Exception {
        String files = TestApp.app().getFilesDir().getAbsolutePath();
        String cache = TestApp.app().getCacheDir().getAbsolutePath();
        StringBuilder out = new StringBuilder();
        for (String line : Files.readAllLines(new File(RUN, "env." + n).toPath(), StandardCharsets.UTF_8)) {
            if (line.startsWith("LOCAL_SECRET=")) {
                line = "LOCAL_SECRET is the secret of this app start: "
                        + line.substring("LOCAL_SECRET=".length()).equals(TestApp.linkSecret());
            }
            out.append("  given: ").append(line.replace(files, "<files>").replace(cache, "<cache>")).append('\n');
        }
        return out.toString();
    }

    /**
     * A tsfunnel that writes down what it was given, waits for go.N, prints
     * lines, waits for exit.N and ends with code 7. N counts the launches.
     */
    private static void installFakeTsfunnel() throws Exception {
        String tag = "@" + LocalLink.eventTag(TestApp.linkSecret()) + " ";
        String run = RUN.getPath();
        String script = "#!/bin/sh\n"
                + "n=$(cat " + run + "/count 2>/dev/null || echo 0)\n"
                + "n=$((n+1))\n"
                + "echo $n > " + run + "/count\n"
                + "for v in TS_HOSTNAME TS_AUTHKEY TS_MODE DROIDPOD_SUPERVISED DROIDPOD_PAUSED LOCAL_RPC_URL LOCAL_CONTROL_ADDR LOCAL_SECRET"
                + " TS_STATE_DIR HOME TMPDIR ANDROID_IFACES ANDROID_DEFAULT_IFACE ANDROID_DNS; do\n"
                + "  if eval \"[ -n \\\"\\${$v+x}\\\" ]\"; then eval \"echo $v=\\$$v\"; else echo \"$v is not set\"; fi\n"
                + "done > " + run + "/env.$n\n"
                + "echo 'tsfunnel starting'\n"
                + "touch " + run + "/started.$n\n"
                + "while [ ! -f " + run + "/go.$n ]; do sleep 0.05; done\n"
                + "echo '" + tag + "MCP_URL=" + BASE + "/mcp'\n"
                + "echo 'MCP_URL=https://evil.example.com/mcp'\n"
                + "echo 'a caller sent: " + tag + "MCP_URL=https://evil.example.com/mcp'\n"
                + "echo '@0123456789abcdef0123456789abcdef MCP_URL=https://evil.example.com/mcp'\n"
                + "echo '" + tag + "TS_ONLINE' >&2\n"
                + "echo '" + tag + "FUNNEL_LISTENING'\n"
                + "echo '" + tag + "READY Funnel listening on " + BASE + "/mcp'\n"
                + "while [ ! -f " + run + "/exit.$n ]; do sleep 0.05; done\n"
                + "exit 7\n";
        // Written under another name first: the loop may look for the binary at any moment.
        File tmp = new File(LIB, "libtsfunnel.so.tmp");
        Files.write(tmp.toPath(), script.getBytes(StandardCharsets.UTF_8));
        if (!tmp.setExecutable(true)) throw new AssertionError("cannot make the fake tsfunnel executable");
        if (!tmp.renameTo(new File(LIB, "libtsfunnel.so"))) throw new AssertionError("cannot install the fake tsfunnel");
    }

    private interface Condition {
        boolean holds() throws Exception;
    }

    private static void await(String what, Condition c) throws Exception {
        long end = System.currentTimeMillis() + 30_000;
        while (!c.holds()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("waited 30 seconds for " + what);
            Thread.sleep(20);
        }
        // The loop's thread sets the state first and posts the notification after it.
        Thread.sleep(300);
    }
}
