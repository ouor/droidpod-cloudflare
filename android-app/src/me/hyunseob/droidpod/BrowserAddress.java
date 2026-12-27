package me.hyunseob.droidpod;

import java.net.URLEncoder;
import java.util.regex.Pattern;
import me.hyunseob.droidpod.browser.HostNames;

/** Display and typing only. BrowserUrls still checks every submitted address and redirect. */
final class BrowserAddress {
    private static final Pattern SCHEME = Pattern.compile("(?i)^[a-z][a-z0-9+.\\-]*:.*");
    private static final Pattern PORT = Pattern.compile("^[^:/?#]+:[0-9]+([/?#].*)?$");

    private static final Pattern RESERVED = Pattern.compile(
            "(?i)^(?:https?|javascript|data|file|blob|about|intent|content|chrome|tel|mailto|sms|ftp|wss?):.*");

    static String normalize(String typed) {
        String url = typed.trim();
        if (url.isEmpty()) return "";
        boolean port = PORT.matcher(url).matches();
        if (SCHEME.matcher(url).matches() && (!port || RESERVED.matcher(url).matches())) return url;
        if (url.codePoints().noneMatch(Character::isWhitespace)) {
            String host = url.split("[:/?#]", 2)[0];
            String canonical = HostNames.canonical(host);
            if (port || url.startsWith("[") || canonical != null && (canonical.contains(".")
                    || canonical.equals("localhost") || canonical.matches("0x[0-9a-f]+|[0-9]{8,}"))) {
                return "https://" + url;
            }
        }
        try {
            return "https://www.google.com/search?q=" + URLEncoder.encode(url, "UTF-8");
        } catch (java.io.UnsupportedEncodingException impossible) {
            throw new AssertionError(impossible);
        }
    }

    static String display(String url) {
        int start = url.indexOf("://");
        if (start < 0) return "";
        String host = url.substring(start + 3).split("[/?#]", 2)[0];
        host = host.substring(host.lastIndexOf('@') + 1);
        return url.startsWith("http://") ? "http://" + host : host;
    }
}
