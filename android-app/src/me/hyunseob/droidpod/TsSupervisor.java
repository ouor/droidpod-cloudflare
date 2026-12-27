package me.hyunseob.droidpod;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.util.Log;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * Keeps tsfunnel running for as long as the service runs: launches it, reads
 * the events it prints, and tells it when the phone's network changes.
 */
final class TsSupervisor {
    private static final String TAG = "DroidPod";
    private final BridgeService svc;

    TsSupervisor(BridgeService svc) {
        this.svc = svc;
    }

    /** What a line of tsfunnel's output starts with when it is an event and not log text. */
    private static final String EVENT_PREFIX = "@" + LocalLink.eventTag(BridgeService.localSecret) + " ";
    private final Object tsProcessLock = new Object();
    private volatile Process tsProcess;
    private final Object networkPushLock = new Object();
    private ScheduledFuture<?> pendingNetworkPush;
    private String lastPushedNetworkKey = "";
    private ConnectivityManager.NetworkCallback networkCallback;

    void startTsFunnelSupervisor() {
        Thread t = new Thread(() -> {
            while (svc.running) {
                BridgeState.update(bs -> bs.funnelReady = false);
                try {
                    File bin = new File(svc.getApplicationInfo().nativeLibraryDir, "libtsfunnel.so");
                    if (!bin.exists()) {
                        Diagnostics.record(svc, Diagnostics.Event.CHILD_FAILED);
                        svc.updateStatus(svc.getString(R.string.status_missing_binary, bin.getAbsolutePath()));
                        BridgeService.sleepMs(5000);
                        continue;
                    }
                    File stateDir = new File(svc.getFilesDir(), "tsnet-state");
                    if (Prefs.isPendingTsReset(svc)) {
                        boolean authCleared = svc.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE)
                                .edit().remove(Prefs.KEY_AUTHKEY).commit();
                        boolean stateCleared = clearTailscaleState(stateDir);
                        boolean flagCleared = authCleared && stateCleared && Prefs.setPendingTsReset(svc, false);
                        Log.i(TAG, "Cleared Tailscale node state (authCleared=" + authCleared
                                + " stateCleared=" + stateCleared + " flagCleared=" + flagCleared + ")");
                        if (!flagCleared) {
                            BridgeState.update(bs -> {
                                bs.funnelReady = false;
                                bs.tsOnline = false;
                                bs.authUrl = "";
                                bs.tsStartError = TsEvents.ERR_RESET_FAILED;
                            });
                            svc.updateStatus(svc.getString(R.string.status_reset_tailscale_failed));
                            BridgeService.sleepMs(5000);
                            continue;
                        }
                    }
                    if (!stateDir.exists()) stateDir.mkdirs();

                    SharedPreferences sp = svc.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
                    String hostname = sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME);
                    String authKey = sp.getString(Prefs.KEY_AUTHKEY, "");
                    String mode = Prefs.networkMode(svc);

                    ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath());
                    pb.redirectErrorStream(true);
                    Map<String, String> env = pb.environment();
                    // Keep ProcessBuilder's stdin pipe open for the child's lifetime.
                    // Its EOF tells tsfunnel that Android has ended this app process.
                    env.put("DROIDPOD_SUPERVISED", "1");
                    env.put("TS_HOSTNAME", hostname);
                    env.put("TS_STATE_DIR", stateDir.getAbsolutePath());
                    env.put("LOCAL_RPC_URL", "http://127.0.0.1:" + BridgeService.LOCAL_RPC_PORT + "/rpc");
                    env.put("LOCAL_SECRET", BridgeService.localSecret);
                    env.put("DROIDPOD_AUTH_GEN", Long.toString(BrowserRpc.nextGeneration(svc)));
                    env.put("LOCAL_CONTROL_ADDR", "127.0.0.1:" + BridgeService.LOCAL_CONTROL_PORT);
                    env.put("TS_MODE", mode);
                    CloudflareTunnel.putEnv(svc, env);
                    // The kill switch has to hold across every restart of the child.
                    InputPauseGuard pause = InputPauseGuard.capture(svc);
                    env.put("DROIDPOD_PAUSE_EPOCH", Long.toString(pause.epoch));
                    if (pause.pausedAtArrival) env.put("DROIDPOD_PAUSED", "1");
                    else env.remove("DROIDPOD_PAUSED");
                    if (TakeControl.browserHeld(svc)) env.put("DROIDPOD_BROWSER_HELD", "1");
                    else env.remove("DROIDPOD_BROWSER_HELD");
                    if (TakeControl.blocked(svc)) env.put("DROIDPOD_TAKE_BLOCKED", "1");
                    else env.remove("DROIDPOD_TAKE_BLOCKED");
                    env.put("HOME", svc.getFilesDir().getAbsolutePath());
                    env.put("TMPDIR", svc.getCacheDir().getAbsolutePath());
                    NetworkSnapshot netSnap = snapshotActiveNetwork(svc);
                    if (!netSnap.ifaces.isEmpty()) env.put("ANDROID_IFACES", netSnap.ifaces);
                    else env.remove("ANDROID_IFACES");
                    if (!netSnap.defaultIface.isEmpty()) env.put("ANDROID_DEFAULT_IFACE", netSnap.defaultIface);
                    else env.remove("ANDROID_DEFAULT_IFACE");
                    if (!netSnap.dns.isEmpty()) env.put("ANDROID_DNS", netSnap.dns);
                    else env.remove("ANDROID_DNS");
                    synchronized (networkPushLock) {
                        lastPushedNetworkKey = netSnap.key();
                    }
                    if (authKey != null && !authKey.isEmpty()) {
                        env.put("TS_AUTHKEY", authKey);
                    }

                    BridgeState.update(bs -> {
                        bs.authUrl = "";
                        bs.setupError = "";
                        bs.funnelHelpUrl = "";
                        bs.certProvisioning = false;
                        bs.certProvisioningSince = 0L;
                        bs.certError = "";
                    });
                    svc.updateStatus(svc.getString(R.string.status_starting_hostname, hostname));
                    Log.i(TAG, "Launching " + bin.getAbsolutePath() + " hostname=" + hostname + " mode=" + mode);
                    Process proc = pb.start();
                    long started = System.currentTimeMillis();
                    boolean abortForReset;
                    synchronized (tsProcessLock) {
                        tsProcess = proc;
                        abortForReset = Prefs.isPendingTsReset(svc);
                        if (abortForReset) {
                            try {
                                proc.destroy();
                            } catch (Exception ignored) {
                            }
                        }
                    }

                    BridgeState.update(bs -> {
                        bs.childStartedAt = started;
                        bs.childFunnel = Prefs.MODE_FUNNEL.equals(mode);
                        bs.controlCheckedAt = bs.controlOkAt = 0;
                        bs.controlResult = null;
                        bs.hasListenerSample = false;
                    });
                    Diagnostics.record(svc, Prefs.MODE_FUNNEL.equals(mode)
                            ? Diagnostics.Event.FUNNEL_START : Diagnostics.Event.TAILNET_START);

                    try (BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            // The log repeats text that remote callers choose,
                            // so only tagged lines can change any state.
                            if (line.startsWith(EVENT_PREFIX)) {
                                String event = line.substring(EVENT_PREFIX.length());
                                Log.i(TAG, "[tsfunnel] " + SafeUrls.forLog(event));
                                svc.handleTsEvent(event);
                            } else {
                                Log.i(TAG, "[tsfunnel] " + SafeUrls.forLog(line));
                            }
                        }
                    }
                    int code = proc.waitFor();
                    Diagnostics.record(svc, code == 0 ? Diagnostics.Event.CHILD_EXIT : Diagnostics.Event.CHILD_ERROR);
                    synchronized (tsProcessLock) {
                        if (tsProcess == proc) tsProcess = null;
                    }
                    BridgeState.update(bs -> {
                        if (bs.childStartedAt == started) bs.childStartedAt = 0;
                        bs.funnelReady = false;
                        bs.certProvisioning = false;
                        bs.certProvisioningSince = 0L;
                        bs.certError = "";
                    });
                    if (abortForReset || Prefs.isPendingTsReset(svc)) {
                        continue;
                    }
                    svc.updateStatus(svc.getString(R.string.status_ts_stopped, code));
                } catch (Exception e) {
                    BridgeState.update(bs -> {
                        bs.funnelReady = false;
                        bs.childStartedAt = 0;
                    });
                    Diagnostics.record(svc, Diagnostics.Event.CHILD_FAILED);
                    Log.e(TAG, "tsfunnel supervisor error", e);
                    svc.updateStatus(svc.getString(R.string.status_supervisor_error, e.getMessage()));
                }
                if (!Prefs.isPendingTsReset(svc)) {
                    BridgeService.sleepMs(3000);
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    void resetTsStateAndRestart() {
        restartTsProcess();
    }

    /**
     * Deletes tsnet's own node state (machine keys, cached TLS certs, etc.)
     * inside {@code stateDir} while preserving DroidPod's OAuth client/token
     * and pairing-lockout store ({@code mcp-state.json} and its backups).
     */
    static boolean clearTailscaleState(File stateDir) {
        if (stateDir == null || !stateDir.exists() || !stateDir.isDirectory()) return true;
        File[] children = stateDir.listFiles();
        if (children == null) return false;
        boolean ok = true;
        for (File child : children) {
            if (isOwnStateFile(child.getName())) continue;
            if (!deleteRecursively(child)) ok = false;
        }
        return ok;
    }

    /** What tsfunnel itself keeps next to the Tailscale node's files: a node reset is not meant for these. */
    private static final String[] OWN_STATE_FILES = {"mcp-state.json", "scripts.json", "mcp-activity.jsonl"};

    /** Whether name is one of them, or a copy tsfunnel put aside or was writing. */
    static boolean isOwnStateFile(String name) {
        for (String own : OWN_STATE_FILES) {
            if (name.equals(own) || name.startsWith(own + ".")) return true;
        }
        return false;
    }

    private static boolean deleteRecursively(File f) {
        if (f.isDirectory() && !Files.isSymbolicLink(f.toPath())) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File child : children) {
                    if (!deleteRecursively(child)) return false;
                }
            }
        }
        return f.delete() || !f.exists();
    }

    void restartTsProcess() {
        synchronized (tsProcessLock) {
            Process p = tsProcess;
            if (p != null) {
                try {
                    p.destroy();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static final int MAX_DNS_SERVERS = 8;

    private static final class NetworkSnapshot {
        final String ifaces;
        final String defaultIface;
        final String dns;
        final boolean online;

        NetworkSnapshot(String ifaces, String defaultIface, String dns, boolean online) {
            this.ifaces = ifaces;
            this.defaultIface = defaultIface;
            this.dns = dns;
            this.online = online;
        }

        String key() {
            return online + "|" + defaultIface + "|" + ifaces + "|" + dns;
        }
    }

    /**
     * Formats Android's LinkProperties DNS servers into a semicolon-separated
     * list for tsfunnel. Link-local addresses are skipped because Go's IPv6
     * zone lookup invokes NETLINK_ROUTE even for numeric scope IDs, which
     * Android SELinux denies on API 30+.
     */
    static String formatDnsServers(List<InetAddress> servers) {
        if (servers == null || servers.isEmpty()) return "";
        Set<String> seen = new LinkedHashSet<>();
        for (InetAddress addr : servers) {
            if (addr == null || addr.isLoopbackAddress() || addr.isAnyLocalAddress()
                    || addr.isMulticastAddress() || addr.isLinkLocalAddress()) {
                continue;
            }
            String host = addr.getHostAddress();
            if (host == null) continue;
            host = host.trim();
            if (host.isEmpty() || host.indexOf('%') >= 0) continue;
            seen.add(host);
            if (seen.size() >= MAX_DNS_SERVERS) break;
        }
        StringBuilder sb = new StringBuilder();
        for (String s : seen) {
            if (sb.length() > 0) sb.append(';');
            sb.append(s);
        }
        return sb.toString();
    }

    private static NetworkSnapshot snapshotActiveNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return new NetworkSnapshot("", "", "", true);
            Network active = cm.getActiveNetwork();
            if (active == null) return new NetworkSnapshot("", "", "", false);
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            boolean online = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
            LinkProperties lp = cm.getLinkProperties(active);
            if (lp == null) return new NetworkSnapshot("", "", "", online);

            String iface = lp.getInterfaceName() == null ? "" : lp.getInterfaceName().trim();
            StringBuilder sb = new StringBuilder();
            if (!iface.isEmpty()) {
                for (LinkAddress la : lp.getLinkAddresses()) {
                    InetAddress addr = la.getAddress();
                    if (addr == null || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                            || addr.isAnyLocalAddress()) {
                        continue;
                    }
                    String host = addr.getHostAddress();
                    if (host == null || host.isEmpty()) continue;
                    int scopeIdx = host.indexOf('%');
                    if (scopeIdx > 0) host = host.substring(0, scopeIdx);
                    if (sb.length() > 0) sb.append(';');
                    sb.append(iface).append('=').append(host).append('/').append(la.getPrefixLength());
                }
            }
            String dns = formatDnsServers(lp.getDnsServers());
            return new NetworkSnapshot(sb.toString(), iface, dns, online);
        } catch (Exception e) {
            Log.w(TAG, "snapshotActiveNetwork failed: " + e.getClass().getSimpleName());
            return new NetworkSnapshot("", "", "", true);
        }
    }

    void registerNetworkCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) svc.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    scheduleNetworkPush("available", true);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    scheduleNetworkPush("link_changed", false);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    scheduleNetworkPush("capabilities_changed", false);
                }

                @Override
                public void onLost(Network network) {
                    scheduleNetworkPush("lost", true);
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Exception e) {
            Log.w(TAG, "Could not register NetworkCallback: " + e);
            networkCallback = null;
        }
    }

    void unregisterNetworkCallback() {
        if (networkCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) svc.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(networkCallback);
            } catch (Exception ignored) {
            }
            networkCallback = null;
        }
    }

    private void scheduleNetworkPush(String reason, boolean force) {
        if (!svc.running) return;
        synchronized (networkPushLock) {
            if (pendingNetworkPush != null) pendingNetworkPush.cancel(false);
            pendingNetworkPush = svc.monitorScheduler.schedule(
                    () -> pushNetworkSnapshot(reason, force), 500, TimeUnit.MILLISECONDS);
        }
    }

    private void pushNetworkSnapshot(String reason, boolean force) {
        if (!svc.running) return;
        NetworkSnapshot snap = snapshotActiveNetwork(svc);
        String key = snap.key();
        synchronized (networkPushLock) {
            if (!force && key.equals(lastPushedNetworkKey)) return;
            lastPushedNetworkKey = key;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("ifaces", snap.ifaces);
            body.put("default_iface", snap.defaultIface);
            body.put("dns", snap.dns);
            body.put("online", snap.online);
            body.put("reason", reason);
            ControlClient.controlCall("POST", "/control/network", body, 4000);
            Log.i(TAG, "Network update pushed (" + reason + "): online=" + snap.online
                    + " iface=" + snap.defaultIface + " dns=" + (snap.dns.isEmpty() ? "none" : "set"));
        } catch (Exception e) {
            // tsfunnel may still be starting; clear the cached key so the next
            // callback retries.
            synchronized (networkPushLock) {
                lastPushedNetworkKey = "";
            }
        }
    }
}
