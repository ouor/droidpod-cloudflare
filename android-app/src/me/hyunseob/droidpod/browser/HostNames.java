package me.hyunseob.droidpod.browser;

import java.io.ByteArrayOutputStream;
import java.net.IDN;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;

/**
 * The host of an address the way a browser compares it. Everything that has to
 * recognize DroidPod's own host, or the phone itself, asks here, so a host can
 * not be written in a way that one check knows and another does not.
 */
public final class HostNames {
    private HostNames() {
    }

    /**
     * A host name in its plain ASCII form: percent escapes decoded, characters
     * that show nothing dropped, full-width and other look-alike forms mapped to
     * what they stand for, every kind of dot made a full stop, international
     * labels in Punycode, no trailing dot. Null when it is no host name a
     * browser would open. Not for IPv6 addresses in brackets.
     */
    public static String canonical(String host) {
        String decoded = percentDecode(host);
        if (decoded == null) return null;
        String ascii;
        try {
            ascii = IDN.toASCII(fold(decoded), IDN.ALLOW_UNASSIGNED).toLowerCase(Locale.ROOT);
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return null;
        }
        while (ascii.endsWith(".")) ascii = ascii.substring(0, ascii.length() - 1);
        if (ascii.isEmpty()) return null;
        for (int i = 0; i < ascii.length(); i++) {
            char c = ascii.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '.' || c == '_')) return null;
        }
        return ascii;
    }

    /** Like {@link #canonical}, but keeps what is left of a host that is none, for a comparison that must not fail open. */
    public static String comparable(String host) {
        String ascii = canonical(host);
        if (ascii != null) return ascii;
        String decoded = percentDecode(host);
        String rest = fold(decoded == null ? host : decoded);
        while (rest.endsWith(".")) rest = rest.substring(0, rest.length() - 1);
        return rest;
    }

    /** What Unicode's IDNA mapping (UTS 46) does to a name, for every character that can end up as plain ASCII. */
    private static String fold(String host) {
        String s = Normalizer.normalize(withoutInvisible(host), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        s = withoutInvisible(Normalizer.normalize(s, Normalizer.Form.NFKC));
        // The ideographic full stop and its half-width form; NFKC has made the full-width one plain.
        return s.replace('\u3002', '.').replace('\uff61', '.');
    }

    private static String withoutInvisible(String s) {
        StringBuilder out = new StringBuilder(s.length());
        s.codePoints().filter(c -> !invisible(c)).forEach(out::appendCodePoint);
        return out.toString();
    }

    /** Unicode's default-ignorable code points, which a browser drops from a host or refuses. */
    private static boolean invisible(int c) {
        return c == 0x00ad || c == 0x034f || c == 0x061c || c == 0x115f || c == 0x1160 || c == 0x17b4 || c == 0x17b5
                || c >= 0x180b && c <= 0x180f || c >= 0x200b && c <= 0x200f || c >= 0x202a && c <= 0x202e
                || c >= 0x2060 && c <= 0x206f || c == 0x3164 || c >= 0xfe00 && c <= 0xfe0f || c == 0xfeff
                || c == 0xffa0 || c >= 0xfff0 && c <= 0xfff8 || c >= 0x1bca0 && c <= 0x1bca3
                || c >= 0x1d173 && c <= 0x1d17a || c >= 0xe0000 && c <= 0xe0fff;
    }

    /** Null for an escape that is none. What is written plainly and what is escaped may stand side by side. */
    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        byte[] in = s.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        for (int i = 0; i < in.length; i++) {
            if (in[i] != '%') {
                out.write(in[i]);
                continue;
            }
            int hi = i + 2 < in.length ? Character.digit((char) (in[i + 1] & 0xff), 16) : -1;
            int lo = hi < 0 ? -1 : Character.digit((char) (in[i + 2] & 0xff), 16);
            if (lo < 0) return null;
            out.write(hi * 16 + lo);
            i += 2;
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
