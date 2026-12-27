package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Before;
import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * The manifest that ends up in the APK. The browser engine brings one of its
 * own, and a new version of it could add a permission or an exported component
 * without a line changing in this repository.
 */
public class MergedManifestTest {
    private static final String ANDROID = "http://schemas.android.com/apk/res/android";
    private static final String P = "android.permission.";
    private Element manifest;
    private Element app;

    @Before
    public void read() throws Exception {
        Properties build = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/com/android/tools/test_config.properties")) {
            build.load(in);
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        manifest = factory.newDocumentBuilder().parse(new File(build.getProperty("android_merged_manifest")))
                .getDocumentElement();
        app = (Element) manifest.getElementsByTagName("application").item(0);
    }

    private static String get(Element e, String name) {
        return e.getAttributeNS(ANDROID, name);
    }

    private static List<Element> children(Element of, String... tags) {
        List<Element> out = new ArrayList<>();
        NodeList all = of.getChildNodes();
        for (int i = 0; i < all.getLength(); i++) {
            Node node = all.item(i);
            if (node instanceof Element e && List.of(tags).contains(e.getTagName())) out.add(e);
        }
        return out;
    }

    private List<Element> components() {
        return children(app, "activity", "activity-alias", "service", "receiver", "provider");
    }

    @Test
    public void permissions() {
        Set<String> found = new TreeSet<>();
        for (Element e : children(manifest, "uses-permission", "uses-permission-sdk-23")) found.add(get(e, "name"));
        assertEquals(new TreeSet<>(List.of(
                P + "ACCESS_NETWORK_STATE",
                P + "CREDENTIAL_MANAGER_QUERY_CANDIDATE_CREDENTIALS",
                P + "FOREGROUND_SERVICE",
                P + "FOREGROUND_SERVICE_MEDIA_PROJECTION",
                P + "FOREGROUND_SERVICE_SPECIAL_USE",
                P + "INTERNET",
                P + "POST_NOTIFICATIONS",
                P + "QUERY_ALL_PACKAGES",
                P + "RECEIVE_BOOT_COMPLETED",
                P + "REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
                P + "REQUEST_INSTALL_PACKAGES",
                P + "TURN_SCREEN_ON",
                P + "UPDATE_PACKAGES_WITHOUT_USER_ACTION",
                P + "WAKE_LOCK",
                P + "WRITE_EXTERNAL_STORAGE",
                "me.hyunseob.droidpod.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")), found);
    }

    @Test
    public void whatOtherAppsCanReach() {
        Set<String> exported = new TreeSet<>();
        for (Element e : components()) {
            String name = get(e, "name");
            assertTrue(name + " must say whether it is exported", List.of("true", "false").contains(get(e, "exported")));
            if (get(e, "exported").equals("true")) exported.add(name.replace("me.hyunseob.droidpod.", ""));
        }
        assertEquals(Set.of("BootReceiver", "MainActivity", "NotificationBridgeService", "PhoneAccessibilityService",
                "ShareReceiverActivity", "BrowserLauncherActivity"), exported);
    }

    @Test
    public void launcherAndPrivateBrowserUseSeparateTasks() {
        Element viewer = children(app, "activity").stream()
                .filter(e -> get(e, "name").endsWith(".BrowserActivity")).findFirst().orElseThrow();
        assertEquals("false", get(viewer, "exported"));
        assertEquals("singleTask", get(viewer, "launchMode"));
        assertEquals("me.hyunseob.droidpod.browser", get(viewer, "taskAffinity"));
        assertFalse("true".equals(get(viewer, "excludeFromRecents")));
        assertEquals("@string/browser_app_name", get(viewer, "label"));
        assertTrue(children(viewer, "intent-filter").isEmpty());

        Element launcher = children(app, "activity").stream()
                .filter(e -> get(e, "name").endsWith(".BrowserLauncherActivity")).findFirst().orElseThrow();
        assertEquals(get(viewer, "label"), get(launcher, "label"));
        assertEquals("true", get(launcher, "noHistory"));
        assertEquals("true", get(launcher, "excludeFromRecents"));
        Element filter = children(launcher, "intent-filter").get(0);
        assertEquals("android.intent.action.MAIN", get(children(filter, "action").get(0), "name"));
        assertEquals("android.intent.category.LAUNCHER", get(children(filter, "category").get(0), "name"));
        assertTrue(children(filter, "data").isEmpty());
    }

    @Test
    public void theEnginesOwnComponents() {
        Set<String> found = new TreeSet<>();
        int renderers = 0;
        for (Element e : components()) {
            String name = get(e, "name");
            if (name.startsWith("me.hyunseob.droidpod.")) continue;
            if (name.startsWith("com.cefrium.ChildServices$Sandboxed")) {
                assertEquals(name + " runs pages", "true", get(e, "isolatedProcess"));
                renderers++;
            } else {
                found.add(name);
            }
        }
        assertTrue(renderers > 0);
        assertEquals(Set.of("com.cefrium.CefriumFileProvider", "com.cefrium.ChildServices$Privileged0",
                "com.cefrium.ChildServices$Privileged1", "com.cefrium.ChildServices$Privileged2"), found);
    }

    @Test
    public void theAppItself() {
        assertEquals("me.hyunseob.droidpod.DroidPodApplication", get(app, "name"));
        assertEquals("false", get(app, "allowBackup"));
        assertEquals("@xml/data_extraction_rules", get(app, "dataExtractionRules"));
        assertEquals("true", get(app, "extractNativeLibs"));
        assertFalse(get(app, "debuggable").equals("true"));
        // Keeps DroidPodApplication out of the processes that run pages.
        assertEquals("com.cefrium.CefriumAppComponentFactory", get(app, "appComponentFactory"));
        Element levels = children(manifest, "uses-sdk").get(0);
        assertEquals("28", get(levels, "minSdkVersion"));
        assertEquals("36", get(levels, "targetSdkVersion"));
    }
}
