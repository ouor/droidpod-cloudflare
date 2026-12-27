package me.hyunseob.droidpod;

import java.net.URI;
import java.util.Locale;
import me.hyunseob.droidpod.browser.HostNames;

/**
 * Checks on the links the app opens in a browser on the user's behalf. They
 * come from tsfunnel, which gets them from Tailscale; the check makes sure
 * nothing else can ever be opened by the sign-in and help buttons.
 */
final class SafeUrls {
    private SafeUrls() {
    }

    /** tsnet prints the sign-in link both in its log and in an event for the UI. */
    static String forLog(String line) {
        return line.contains("://") ? line.replaceAll("(?i)https?://\\S+", "[url]") : line;
    }

    /** An https link on tailscale.com or one of its subdomains, with no user info or port. */
    static boolean isTailscale(String url) {
        if (url == null || url.isEmpty() || url.length() > 2048) return false;
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\') return false;
        }
        try {
            URI u = new URI(url);
            if (!"https".equalsIgnoreCase(u.getScheme())) return false;
            if (u.getRawUserInfo() != null || u.getPort() != -1) return false;
            String host = u.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("tailscale.com") || host.endsWith(".tailscale.com");
        } catch (Exception e) {
            return false;
        }
    }

    /** The link, or an empty string when it is not one the app may open. */
    static String tailscaleOrEmpty(String url) {
        return isTailscale(url) ? url : "";
    }

    /**
     * Whether url points at the same host as ownUrl (DroidPod's own server).
     * The pages there (consent and Take Control) act for
     * the phone's owner, so an agent may never open them in the phone's own
     * browser, where a remembered owner session could act on its own
     * requests. Read leniently, the way a browser would: tabs and line breaks
     * dropped, backslashes taken as slashes, user info and port ignored, and
     * the host compared as {@link HostNames} and so the managed browser does.
     */
    static boolean isOwnHost(String url, String ownUrl) {
        String own = hostOf(ownUrl);
        if (own.isEmpty()) return false;
        return own.equals(hostOf(url));
    }

    /** The host part of a URL as a browser reads it, lower case, or "" when there is none. */
    static String hostOf(String url) {
        if (url == null) return "";
        StringBuilder sb = new StringBuilder(url.length());
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            if (c == '\t' || c == '\n' || c == '\r') continue;
            sb.append(c == '\\' ? '/' : c);
        }
        String s = sb.toString().trim();
        int scheme = s.indexOf("://");
        String rest;
        if (scheme >= 0 && scheme < firstOf(s, "/?#")) {
            rest = s.substring(scheme + 3);
        } else if (s.startsWith("//")) {
            rest = s.substring(2);
        } else if (s.indexOf(':') >= 0 && s.indexOf(':') < firstOf(s, "/?#")) {
            // scheme:opaque (mailto:, a deep link without //): no host part.
            int colon = s.indexOf(':');
            String after = s.substring(colon + 1);
            String name = s.substring(0, colon);
            if (name.equalsIgnoreCase("http") || name.equalsIgnoreCase("https")) rest = after; // a browser adds the //
            else if (!after.isEmpty() && Character.isDigit(after.charAt(0))) rest = s; // host:port
            else return "";
        } else {
            rest = s;
        }
        while (rest.startsWith("/")) rest = rest.substring(1);
        String authority = rest.substring(0, firstOf(rest, "/?#"));
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.startsWith("[")) {
            int end = authority.indexOf(']');
            return (end < 0 ? authority : authority.substring(0, end + 1)).toLowerCase(Locale.ROOT);
        }
        int colon = authority.indexOf(':');
        return HostNames.comparable(colon < 0 ? authority : authority.substring(0, colon));
    }

    private static int firstOf(String s, String chars) {
        int best = s.length();
        for (int i = 0; i < chars.length(); i++) {
            int k = s.indexOf(chars.charAt(i));
            if (k >= 0 && k < best) best = k;
        }
        return best;
    }
}
