package me.hyunseob.droidpod;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import java.util.Map;

/**
 * The Cloudflare Tunnel settings, and how they reach tsfunnel. This class,
 * {@link CloudflareRules} and {@link CloudflareUi} hold everything this fork
 * adds to the app; the other classes only call them (docs/cloudflare.md).
 */
final class CloudflareTunnel {
    private static final String KEY_TOKEN = "cf_tunnel_token";
    private static final String KEY_HOSTNAME = "cf_tunnel_hostname";

    private CloudflareTunnel() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
    }

    /**
     * The package name this build is installed under. The build renames it, and
     * the guard of DroidPod's own screens compares against it, so it is asked
     * from Android. The app's process has the package's name; those of the
     * browser engine have a suffix after a colon.
     */
    static String appId() {
        String process = Application.getProcessName();
        int colon = process.indexOf(':');
        return colon < 0 ? process : process.substring(0, colon);
    }

    static boolean hasToken(Context ctx) {
        return !prefs(ctx).getString(KEY_TOKEN, "").isEmpty();
    }

    static String hostname(Context ctx) {
        return prefs(ctx).getString(KEY_HOSTNAME, "");
    }

    /** Hands the settings to the tsfunnel process that is about to start. The token is never logged. */
    static void putEnv(Context ctx, Map<String, String> env) {
        SharedPreferences sp = prefs(ctx);
        // An install that used to run upstream's app may have Tailnet Only
        // stored, which does not exist here.
        if (Prefs.MODE_TAILNET.equals(Prefs.networkMode(ctx))) {
            sp.edit().putString(Prefs.KEY_NETWORK_MODE, Prefs.MODE_FUNNEL).commit();
        }
        env.put("TS_MODE", Prefs.MODE_FUNNEL);
        env.put("TUNNEL_TOKEN", sp.getString(KEY_TOKEN, ""));
        env.put("TUNNEL_HOSTNAME", sp.getString(KEY_HOSTNAME, ""));
    }

    /** Applies a TUNNEL_ERROR event. False for any other event, which is left to {@link TsEvents}. */
    static boolean handleEvent(BridgeService svc, String event) {
        String code = CloudflareRules.errorCode(event);
        if (code == null) return false;
        BridgeState after = BridgeState.update(bs -> CloudflareRules.apply(bs, code));
        if (!after.funnelReady) svc.updateStatus(message(svc, code));
        Diagnostics.record(svc, Diagnostics.Event.TS_FAILED);
        BridgeService.refreshAlertNotification(svc);
        return true;
    }

    /** What the owner can do about a TUNNEL_ERROR code. */
    static String message(Context ctx, String code) {
        return ctx.getString(messageId(code));
    }

    private static int messageId(String code) {
        switch (code) {
            case "token_missing": return R.string.cf_error_token_missing;
            case "token_invalid": return R.string.cf_error_token_invalid;
            case "token_rejected": return R.string.cf_error_token_rejected;
            case "tunnel_not_found": return R.string.cf_error_tunnel_not_found;
            case "connection_limit": return R.string.cf_error_connection_limit;
            case "dns_failed": return R.string.cf_error_dns_failed;
            case "edge_unreachable": return R.string.cf_error_edge_unreachable;
            case "hostname_missing": return R.string.cf_error_hostname_missing;
            case "hostname_ambiguous": return R.string.cf_error_hostname_ambiguous;
            case "hostname_not_routed": return R.string.cf_error_hostname_not_routed;
            default: return R.string.cf_error_register_failed;
        }
    }

    /** Saves the settings and restarts tsfunnel with them. An empty token keeps the saved one. */
    static void save(Context ctx, String token, String hostname) {
        SharedPreferences.Editor e = prefs(ctx).edit().putString(KEY_HOSTNAME, hostname);
        if (!token.isEmpty()) e.putString(KEY_TOKEN, token);
        e.commit();
        BridgeState.update(bs -> {
            bs.mcpUrl = "";
            bs.funnelReady = false;
            bs.tsStartError = "";
        });
        ctx.startForegroundService(new Intent(ctx, BridgeService.class)
                .putExtra(BridgeService.EXTRA_FORCE_RESTART, true));
    }
}
