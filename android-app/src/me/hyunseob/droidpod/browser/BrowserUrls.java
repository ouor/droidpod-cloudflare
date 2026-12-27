package me.hyunseob.droidpod.browser;

import java.util.Locale;
import java.util.function.Predicate;

/**
 * Which addresses the managed browser may open. Pages never reach DroidPod's
 * own pages, which act for the phone's owner, nor anything that listens on the
 * phone itself, nor the engine's and Android's own schemes.
 *
 * <p>An address an agent or the owner types is read strictly here, and the
 * engine asks again for every navigation, redirect and request, by then in the
 * form Chromium made of it.
 */
final class BrowserUrls {
    static final int MAX_LENGTH = 8192;

    private BrowserUrls() {
    }

    /** Refuses an address that a tab may not be sent to. */
    static void requireOpenable(String url, Predicate<String> ownHost) throws BrowserException {
        String code = typedRefusal(url, ownHost);
        if (code != null) throw refused(code);
    }

    static BrowserException refused(String code) {
        String message;
        switch (code) {
            case "invalid_url":
                message = "A full http or https address with a host is required.";
                break;
            case "blocked_scheme":
                message = "The browser opens http and https addresses only.";
                break;
            case "protected_ui":
                message = "DroidPod's own pages cannot be opened in the managed browser.";
                break;
            default:
                message = "Addresses on the phone itself or its local link cannot be opened.";
        }
        return BrowserException.notSent(code, message);
    }

    private static String typedRefusal(String url, Predicate<String> ownHost) {
        if (url == null || url.isEmpty() || url.length() > MAX_LENGTH) return "invalid_url";
        for (int i = 0; i < url.length(); i++) {
            char c = url.charAt(i);
            // Browsers drop or rewrite these, so what is checked would not be what opens.
            if (c <= 0x20 || c == 0x7f || c == '\\') return "invalid_url";
        }
        int colon = url.indexOf(':');
        if (colon <= 0) return "invalid_url";
        String scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            for (int i = 0; i < scheme.length(); i++) {
                char c = scheme.charAt(i);
                if (!(c >= 'a' && c <= 'z' || i > 0 && (c >= '0' && c <= '9' || c == '+' || c == '-' || c == '.'))) {
                    return "invalid_url";
                }
            }
            return "blocked_scheme";
        }
        if (!url.startsWith("//", colon + 1) || url.startsWith("/", colon + 3)) return "invalid_url";
        return hostRefusal(url, colon + 3, ownHost);
    }

    /**
     * Why the engine may not go to or load an address on a page's behalf, or
     * null. {@code document} is true for a page or frame, false for what it loads.
     *
     * <p>A page or frame is http, https or empty (about:blank, about:srcdoc). A
     * page made of data: or blob: has no host the owner could judge it by. What
     * a page loads into itself may also be ws, wss, data: or blob:. BROWSER_RPC.md
     * lists the same.
     */
    static String refusal(String url, boolean document, Predicate<String> ownHost) {
        if (url == null) return "invalid_url";
        int colon = url.indexOf(':');
        if (colon <= 0) return "invalid_url";
        String scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
        switch (scheme) {
            case "about":
                return url.equals("about:blank") || url.startsWith("about:blank#")
                        || url.equals("about:srcdoc") ? null : "blocked_scheme";
            case "blob":
            case "data":
                return document ? "blocked_scheme" : null;
            case "ws":
            case "wss":
                if (document) return "blocked_scheme";
                break;
            case "http":
            case "https":
                break;
            default:
                return "blocked_scheme";
        }
        if (!url.startsWith("//", colon + 1)) return "invalid_url";
        return hostRefusal(url, colon + 3, ownHost);
    }

    /** Scheme and host with its port, for the owner to see whose page this is; empty when there is none. */
    static String origin(String url) {
        if (url == null) return "";
        int colon = url.indexOf("://");
        if (colon <= 0) return "";
        String scheme = url.substring(0, colon).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return "";
        String authority = authority(url, colon + 3);
        return scheme + "://" + authority.substring(authority.lastIndexOf('@') + 1);
    }

    private static String authority(String url, int from) {
        int end = url.length();
        for (int i = from; i < end; i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#' || c == '\\') {
                end = i;
                break;
            }
        }
        return url.substring(from, end);
    }

    private static String hostRefusal(String url, int from, Predicate<String> ownHost) {
        String authority = authority(url, from);
        // A name in the address is how one site is made to look like another.
        String host = authority.substring(authority.lastIndexOf('@') + 1);
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            if (end < 0) return "invalid_url";
            return localV6(host.substring(1, end)) ? "blocked_address" : null;
        }
        int port = host.indexOf(':');
        if (port >= 0) {
            String digits = host.substring(port + 1);
            if (!isDigits(digits) || digits.length() > 5 || Integer.parseInt(digits) > 65535) return "invalid_url";
            host = host.substring(0, port);
        }
        host = HostNames.canonical(host);
        if (host == null) return "invalid_url";
        if (ownHost.test(url) || ownHost.test("https://" + host)) return "protected_ui";
        if (host.equals("localhost") || host.endsWith(".localhost") || host.equals("localhost.localdomain")
                || host.equals("ip6-localhost") || host.equals("ip6-loopback")) {
            return "blocked_address";
        }
        int last = host.lastIndexOf('.');
        String label = host.substring(last + 1);
        if (isDigits(label) || label.startsWith("0x")) {
            // Browsers read any such host as an IPv4 address: 127.1, 0x7f000001 or 2130706433.
            long address = ipv4(host);
            if (address < 0) return "invalid_url";
            if (local(address)) return "blocked_address";
        }
        return null;
    }

    private static boolean isDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) < '0' || s.charAt(i) > '9') return false;
        }
        return true;
    }

    /** The WHATWG IPv4 parser: 1 to 4 parts, each decimal, 0-octal or 0x-hexadecimal; -1 when it is none. */
    private static long ipv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length > 4) return -1;
        long address = 0;
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            long value;
            try {
                if (p.startsWith("0x")) value = p.length() == 2 ? 0 : Long.parseLong(p.substring(2), 16);
                else if (p.length() > 1 && p.startsWith("0")) value = Long.parseLong(p.substring(1), 8);
                else value = Long.parseLong(p);
            } catch (NumberFormatException e) {
                return -1;
            }
            boolean lastPart = i == parts.length - 1;
            long limit = lastPart ? 1L << (8 * (5 - parts.length)) : 256;
            if (value < 0 || value >= limit) return -1;
            address = lastPart ? address + value : address + (value << (8 * (3 - i)));
        }
        return address;
    }

    /** Loopback, "this host" and link-local. */
    private static boolean local(long v4) {
        long first = v4 >> 24;
        return first == 127 || first == 0 || v4 >> 16 == (169L << 8 | 254);
    }

    private static boolean localV6(String text) {
        try {
            String address = text;
            if (address.indexOf('%') >= 0) return true;
            if (!address.matches("[0-9A-Fa-f:.]+") || address.indexOf(':') < 0) return true;
            byte[] b = java.net.InetAddress.getByName(address).getAddress();
            if (b.length == 4) return local(v4(b, 0));
            boolean zeros = true;
            for (int i = 0; i < 10; i++) zeros &= b[i] == 0;
            // ::, ::1, and IPv4 written as IPv6 (::ffff:127.0.0.1, ::127.0.0.1)
            if (zeros && (b[10] == 0 && b[11] == 0 || (b[10] & b[11] & 0xff) == 0xff)) return local(v4(b, 12));
            // 64:ff9b::/96 leads to the IPv4 address in its last bytes.
            if (b[0] == 0 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) return local(v4(b, 12));
            return (b[0] & 0xff) == 0xfe && (b[1] & 0xc0) == 0x80;
        } catch (java.net.UnknownHostException e) {
            return true;
        }
    }

    private static long v4(byte[] b, int at) {
        return (b[at] & 0xffL) << 24 | (b[at + 1] & 0xffL) << 16 | (b[at + 2] & 0xffL) << 8 | b[at + 3] & 0xffL;
    }
}
