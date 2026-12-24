package me.hyunseob.droidpod;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the owner may enter for the Cloudflare Tunnel, and what tsfunnel's
 * TUNNEL_ERROR event does to the state. Nothing here touches Android, so that
 * cloudflare/test.sh can run it on a plain JVM.
 */
final class CloudflareRules {
    static final String EVENT = "TUNNEL_ERROR=";

    /** A tunnel token is base64 of a JSON object, so it always begins like this. */
    private static final Pattern TOKEN = Pattern.compile("(?<![A-Za-z0-9_\\-+/=])eyJ[A-Za-z0-9_\\-+/]{40,4000}={0,2}");
    private static final Pattern LABEL = Pattern.compile("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?");

    private CloudflareRules() {
    }

    /** The token in what the owner pasted: the token alone, or the whole command the dashboard shows. "" when there is none. */
    static String token(String pasted) {
        if (pasted == null) return "";
        Matcher m = TOKEN.matcher(pasted);
        return m.find() ? m.group() : "";
    }

    /** The host name in what the owner typed, also from a full URL. "" when it is not a name with a domain. */
    static String hostname(String typed) {
        String s = typed == null ? "" : typed.trim().toLowerCase(Locale.US);
        if (s.startsWith("https://")) s = s.substring("https://".length());
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        if (s.length() > 253) return "";
        String[] labels = s.split("\\.", -1);
        if (labels.length < 2) return "";
        for (String label : labels) {
            if (!LABEL.matcher(label).matches()) return "";
        }
        // The last label of an address is a number; that of a domain never is.
        return labels[labels.length - 1].matches("\\d+") ? "" : s;
    }

    /** The code of a TUNNEL_ERROR event, or null for any other event. */
    static String errorCode(String event) {
        return event.startsWith(EVENT) ? event.substring(EVENT.length()) : null;
    }

    /** Whether the tunnel comes back by itself once the network or Cloudflare does. */
    static boolean passing(String code) {
        return code.equals("dns_failed") || code.equals("edge_unreachable") || code.equals("register_failed");
    }

    static void apply(BridgeState.Editor bs, String code) {
        bs.tsStartError = code;
        // A tunnel that was up and lost the network is "reconnecting", which
        // the next TS_ONLINE ends. The rest needs the owner.
        if (!passing(code)) {
            bs.funnelReady = false;
            bs.tsOnline = false;
        }
    }
}
