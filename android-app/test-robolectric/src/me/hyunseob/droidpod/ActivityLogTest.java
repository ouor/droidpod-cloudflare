package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

/** The activity log names the tools of 1.0 and, on a phone that was updated, those before. */
@RunWith(RobolectricTestRunner.class)
public class ActivityLogTest {
    @Before
    public void setup() {
        TestApp.reset();
    }

    private static String title(String tool, String detail) throws Exception {
        JSONObject entry = new JSONObject().put("id", 1).put("kind", "call").put("tool", tool).put("detail", detail)
                .put("count", 1);
        return ActivityLog.title(TestApp.app(),
                ActivityLog.parse(new JSONObject().put("entries", new JSONArray().put(entry))).get(0));
    }

    @Test
    public void toolsHaveTheSameTextByEitherName() throws Exception {
        String[][] names = {{"run", "phone_run_script", "Ran a script"}, {"run", "phone_script", "Ran a script"},
                {"screenshot", "phone_screenshot", "Took a screenshot"}, {"status", "phone_status", "Checked phone status"},
                {"scripts", "phone_scripts", "Viewed saved scripts"},
                {"request_control", "phone_request_control", "Asked you to take control"},
                {"release", "phone_release", "Finished using the screen"},
                {"files", "phone_files", "Copied a file to phone storage"}, {"update", "phone_update", "Updated DroidPod"}};
        for (String[] each : names) {
            assertEquals(each[2], title(each[0], ""));
            assertEquals(each[2], title(each[1], ""));
        }
        assertEquals("Looked up how to use the tools", title("help", ""));
        for (String detail : new String[] {"write", "list", "get", "upload", "download"}) {
            assertEquals(title("phone_files", detail), title("files", detail));
            assertNotEquals(title("files", ""), title("files", detail));
        }
        assertEquals("Saved a script", title("scripts", "save"));
        assertEquals("Deleted a script", title("scripts", "delete"));
        assertEquals("Called an unknown tool", title("phone_nothing", ""));
    }
}
