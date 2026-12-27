package me.hyunseob.droidpod.browser;

import org.json.JSONException;

/**
 * Reads JSON from start to end without keeping it. What Chromium tells about a
 * large page is megabytes of text, and as {@code JSONObject}s it would take
 * most of the memory an app may have.
 *
 * <p>Only for what the engine writes: it checks no more than it needs to find
 * its way. {@code android.util.JsonReader} would do, but takes the page driver
 * off the plain JVM, where it is tested against a real Chromium.
 */
final class JsonReader {
    private final String text;
    private int at;

    JsonReader(String text) {
        this.text = text;
    }

    /** The reader inside the value of the first member with this name, at the top level; null when there is none. */
    static JsonReader member(String text, String name) throws JSONException {
        JsonReader in = new JsonReader(text);
        in.beginObject();
        for (String key; (key = in.nextKey()) != null; in.skip()) {
            if (key.equals(name)) return in;
        }
        return null;
    }

    void beginObject() throws JSONException {
        take('{');
    }

    void beginArray() throws JSONException {
        take('[');
    }

    /** The next member's name, or null after the last one. */
    String nextKey() throws JSONException {
        char c = peek();
        if (c == ',') {
            at++;
            c = peek();
        }
        if (c == '}') {
            at++;
            return null;
        }
        String key = nextString();
        take(':');
        return key;
    }

    /** Whether the array goes on. */
    boolean more() throws JSONException {
        char c = peek();
        if (c == ',') at++;
        if (c != ']') return true;
        at++;
        return false;
    }

    boolean isObject() throws JSONException {
        return peek() == '{';
    }

    boolean isString() throws JSONException {
        return peek() == '"';
    }

    boolean nextBoolean() throws JSONException {
        return bare().equals("true");
    }

    int nextInt() throws JSONException {
        return (int) nextDouble();
    }

    double nextDouble() throws JSONException {
        try {
            return Double.parseDouble(bare());
        } catch (NumberFormatException e) {
            throw new JSONException("number");
        }
    }

    String nextString() throws JSONException {
        take('"');
        int from = at;
        int end = from;
        while (end < text.length() && text.charAt(end) != '"' && text.charAt(end) != '\\') end++;
        if (end >= text.length()) throw new JSONException("string");
        if (text.charAt(end) == '"') {
            at = end + 1;
            return text.substring(from, end);
        }
        StringBuilder out = new StringBuilder();
        while (at < text.length()) {
            char c = text.charAt(at++);
            if (c == '"') return out.toString();
            if (c != '\\' || at >= text.length()) {
                out.append(c);
                continue;
            }
            c = text.charAt(at++);
            switch (c) {
                case 'n' -> out.append('\n');
                case 't' -> out.append('\t');
                case 'r' -> out.append('\r');
                case 'b' -> out.append('\b');
                case 'f' -> out.append('\f');
                case 'u' -> {
                    if (at + 4 > text.length()) throw new JSONException("string");
                    int code = 0;
                    for (int i = 0; i < 4; i++) code = code * 16 + Character.digit(text.charAt(at++), 16);
                    out.append((char) code);
                }
                default -> out.append(c);
            }
        }
        throw new JSONException("string");
    }

    /** One value as it is written, or null when that takes more than {@code max} characters. */
    String nextRaw(int max) throws JSONException {
        peek();
        int from = at;
        skip();
        return at - from > max ? null : text.substring(from, at);
    }

    /** Passes over one value. */
    void skip() throws JSONException {
        int depth = 0;
        do {
            char c = peek();
            if (c == '"') {
                skipString();
            } else if (c == '{' || c == '[') {
                at++;
                depth++;
            } else if (c == '}' || c == ']') {
                at++;
                depth--;
            } else if (c == ',' || c == ':') {
                at++;
            } else {
                bare();
            }
        } while (depth > 0);
    }

    private void skipString() throws JSONException {
        at++;
        while (at < text.length()) {
            char c = text.charAt(at++);
            if (c == '"') return;
            if (c == '\\') at++;
        }
        throw new JSONException("string");
    }

    /** A number, true, false or null. */
    private String bare() throws JSONException {
        peek();
        int from = at;
        while (at < text.length() && ",]}: \t\r\n".indexOf(text.charAt(at)) < 0) at++;
        if (from == at) throw new JSONException("value");
        return text.substring(from, at);
    }

    private void take(char wanted) throws JSONException {
        if (peek() != wanted) throw new JSONException("structure");
        at++;
    }

    private char peek() throws JSONException {
        while (at < text.length()) {
            char c = text.charAt(at);
            if (c != ' ' && c != '\n' && c != '\t' && c != '\r') return c;
            at++;
        }
        throw new JSONException("end");
    }
}
