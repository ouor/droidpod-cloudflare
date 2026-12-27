package me.hyunseob.droidpod.browser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.json.JSONException;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class JsonReaderTest {
    @Test
    public void walksThroughAnObject() throws Exception {
        String json = "{ \"skipped\" : {\"a\":[1,{\"b\":\"}]\\\"\"}],\"c\":null} , \"list\":[1, -2,3.5e2],\"yes\":true,"
                + "\"text\":\"\\ud55c\\uAE00 \\\"q\\\" \\\\ \\/ \\n\\t 글\",\"empty\":[],\"last\":{}}";
        JsonReader in = JsonReader.member(json, "list");
        in.beginArray();
        in.more();
        assertEquals(1, in.nextInt());
        in.more();
        assertEquals(-2, in.nextInt());
        in.more();
        assertEquals(350, in.nextDouble(), 0);
        assertEquals(false, in.more());
        assertEquals("yes", in.nextKey());
        assertEquals(true, in.nextBoolean());
        assertEquals("text", in.nextKey());
        assertEquals("한글 \"q\" \\ / \n\t 글", in.nextString());
        assertEquals("empty", in.nextKey());
        in.beginArray();
        assertEquals(false, in.more());
        assertEquals("last", in.nextKey());
        in.skip();
        assertNull(in.nextKey());
        assertNull(JsonReader.member(json, "b"));
    }

    @Test
    public void readsWhatTheLibraryWrites() throws Exception {
        StringBuilder all = new StringBuilder();
        for (char c = 0; c < 0x250; c++) all.append(c);
        all.append("\u2028\u200b\ud83d\ude00한");
        String json = new JSONObject().put("name", all).toString();
        assertEquals(all.toString(), JsonReader.member(json, "name").nextString());
    }

    @Test
    public void brokenTextIsAnErrorAndNotALoop() {
        for (String json : new String[] {"", "{", "{\"a\"", "{\"a\":", "{\"a\":[1,", "{\"a\":\"x", "{\"a\":\"\\u12", "[1]", "null",
                "{\"a\":{\"b\":1}", "{\"a\":\"\\"}) {
            assertThrows(json, JSONException.class, () -> {
                JsonReader in = new JsonReader(json);
                in.beginObject();
                while (in.nextKey() != null) in.skip();
            });
        }
    }
}
