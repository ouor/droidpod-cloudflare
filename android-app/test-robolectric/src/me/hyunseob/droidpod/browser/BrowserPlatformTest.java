package me.hyunseob.droidpod.browser;

import static org.junit.Assert.*;
import android.content.ContentResolver;
import android.net.Uri;
import android.os.LocaleList;
import android.provider.MediaStore;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.util.Locale;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
public class BrowserPlatformTest {
    @Test public void orderedAcceptLanguages() throws Exception {
        LocaleList korean = new LocaleList(Locale.KOREA, Locale.US);
        for (boolean desktop : new boolean[] {false, true}) {
            var params = new org.json.JSONObject(CefriumBrowserEngine.userAgentParams("test", desktop, korean));
            assertEquals("ko-KR,ko,en-US,en", params.getString("acceptLanguage"));
            assertEquals(!desktop, params.getJSONObject("userAgentMetadata").getBoolean("mobile"));
        }
    }

    @Test public void desktopScaleMapsPhysicalEdgesThroughAndroidDensity() {
        for (float density : new float[] {1, 2, 2.5625f, 3.5f}) {
            double scale = CefriumBrowserEngine.desktopScale(1080, density);
            assertEquals(1440, 1080 / density / scale, .001);
            assertEquals(720, 540 / density / scale, .001);
        }
    }

    @Test public void fieldTypesSelectTheOwnerKeyboardWithoutPassingPageText() {
        assertEquals(ManagedBrowserEngine.TextInput.PASSWORD, CefriumBrowserEngine.fieldType("PASSWORD"));
        assertEquals(ManagedBrowserEngine.TextInput.TEXT, CefriumBrowserEngine.fieldType(null));
        assertEquals(ManagedBrowserEngine.TextInput.NONE, CefriumBrowserEngine.fieldType("date"));
        for (String type : new String[]{"tel", "number", "email", "url", "search"}) {
            assertEquals(type, CefriumBrowserEngine.fieldType(type).name().toLowerCase(Locale.ROOT));
        }
    }

    @Test public void progressCannotFinishAheadOfLoadingState() {
        assertEquals(99, CefriumBrowserEngine.visibleProgress(true, 100));
        assertEquals(38, CefriumBrowserEngine.visibleProgress(true, 38));
        assertEquals(100, CefriumBrowserEngine.visibleProgress(false, 100));
    }

    @Test public void historyWithPostDataNeverReachesNativeRestore() {
        var policy = new CefriumBrowserEngine.HistoryPolicy();
        policy.resource(false, true, "POST");
        policy.resource(true, false, "POST"); // sendBeacon from the main frame
        policy.resource(true, true, "GET");
        assertTrue(policy.canSave());
        policy.resource(true, true, "POST");
        assertFalse(policy.canSave());
        policy.navigation("GET");
        assertFalse(policy.canSave());
    }

    @Test public void stoppedOffscreenTabRecoversOnExplicitNavigationWithoutPolling() {
        var history = new CefriumBrowserEngine.BootstrapHistory();
        ManagedBrowserEngine.UrlPolicy allow = (url, doc) -> null;
        String next = "https://site.test/";
        history.installed();
        history.stop();
        assertFalse(history.restore(1, "about:blank", next, allow));
        assertFalse(history.restore(0, "about:blank", next, allow));

        // No viewer polls index 1 before the page sends the tab back to blank.
        history.navigated();
        assertTrue(history.restore(0, "about:blank", next, allow));
        assertFalse(history.restore(0, "about:blank", next, allow));
        history.navigated();
        assertTrue(history.restore(0, "about:blank", next, allow));
    }

    @Test public void dialogMustMatchTheCallingFramesSecurityOrigin() {
        var origin = new CefriumBrowserEngine.DialogOrigin();
        origin.event("Page.frameNavigated", "{frame:{id:'main',securityOrigin:'https://site.test'}}");
        origin.event("Page.frameNavigated", "{frame:{id:'frame',parentId:'main',securityOrigin:'https://embed.test:1234'}}");
        origin.event("Page.javascriptDialogOpening", "{frameId:'frame',url:'https://embed.test:1234/path?q=secret'}");
        assertEquals("https://embed.test:1234", origin.consume());
        assertEquals("", origin.consume());
        for (String event : new String[] {"{frameId:'frame',url:'https://site.test'}", "{frameId:'frame',url:'data:,x'}",
                "{url:'https://site.test'}", "{frameId:'main',url:''}"}) {
            origin.event("Page.javascriptDialogOpening", event);
            assertEquals("", origin.consume());
        }
        origin.event("Page.frameDetached", "{frameId:'frame'}");
        origin.event("Page.javascriptDialogOpening", "{frameId:'frame',url:'https://embed.test:1234'}");
        assertEquals("", origin.consume());
    }

    @Test public void cacheCleanupOnlyDeletesPrivateDownloadStagingFiles() throws Exception {
        var cache = RuntimeEnvironment.getApplication().getCacheDir().toPath();
        String name = "browser-" + java.util.UUID.randomUUID();
        var stale = Files.createFile(cache.resolve(name));
        var partial = Files.createFile(cache.resolve(name + ".crdownload"));
        var keep = Files.createFile(cache.resolve(name + ".txt"));
        try {
            BrowserDownloads.cleanCache(cache.toFile());
            assertFalse(Files.exists(stale));
            assertFalse(Files.exists(partial));
            assertTrue(Files.exists(keep));
        } finally {
            Files.deleteIfExists(keep);
        }
    }

    @Test public void downloadsAreStagedAndPublishedWithoutPathComponents() throws Exception {
        assertEquals("download", BrowserDownloads.name("../escape"));
        assertEquals("image.png", BrowserDownloads.name("image.png"));
        ContentResolver resolver = RuntimeEnvironment.getApplication().getContentResolver();
        var file = Files.createTempFile("browser", ".test");
        try {
            Files.write(file, "OK".getBytes());
            var dest = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "1");
            var output = new ByteArrayOutputStream();
            shadowOf(resolver).registerOutputStreamSupplier(dest, () -> output);
            assertTrue(BrowserDownloads.publish(resolver, file.toFile(), "file.txt", "text/plain"));
            assertEquals("OK", output.toString());
            assertEquals(1, shadowOf(resolver).getInsertStatements().get(0).getContentValues().getAsInteger(MediaStore.MediaColumns.IS_PENDING).intValue());
            assertEquals(0, shadowOf(resolver).getUpdateStatements().get(0).getContentValues().getAsInteger(MediaStore.MediaColumns.IS_PENDING).intValue());
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
