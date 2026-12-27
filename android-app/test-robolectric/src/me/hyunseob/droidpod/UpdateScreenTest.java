package me.hyunseob.droidpod;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.util.ReflectionHelpers;

/** The card on Home that announces a new version, and the Updates card in Settings. */
@RunWith(RobolectricTestRunner.class)
public class UpdateScreenTest {
    private final FakeReleases github = new FakeReleases();
    private ShadowPackageManager packages;

    @Before
    public void installedFromARelease() {
        TestApp.reset();
        TestApp.allow(true, true, true, true);
        TestApp.prefs().edit().putBoolean(Prefs.KEY_SETUP_COMPLETED, true).commit();
        BridgeState.update(e -> {
            e.funnelReady = true;
            e.mcpUrl = "https://droidpod.tail1234.ts.net/mcp";
            e.clientCount = 0;
            // Another test's scripts and activity do not belong on this screen.
            e.savedScripts = null;
            e.activityLastAt = 0L;
        });
        ReflectionHelpers.setStaticField(Updater.class, "net", github);
        packages = shadowOf(TestApp.app().getPackageManager());
        packages.getInternalMutablePackageInfo(TestApp.app().getPackageName()).signingInfo =
                UpdaterTest.signedWith(UpdaterTest.releaseCert());
        packages.setCanRequestPackageInstalls(true);
    }

    @Test
    public void whatTheCardsSay() {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        s.showAll("no new version");
        s.state("99.0.0 is out", e -> e.updateLatest = "99.0.0").show("announced on Home");
        s.state("downloading", e -> {
            e.updatePhase = UpdateRules.DOWNLOADING;
            e.updatePercent = 42;
        }).show("nothing to tap while it runs");
        s.state("installing", e -> e.updatePhase = UpdateRules.INSTALLING).show("installing");
        s.state("Android asks", e -> e.updatePhase = UpdateRules.CONFIRM).show("the question can be brought back");
        s.state("the file was not genuine", e -> {
            e.updatePhase = UpdateRules.IDLE;
            e.updateError = UpdateRules.VERIFY_FAILED;
        }).show("why it ended");
        s.tap("Settings").show("the same in Settings");
        s.state("the update is in", e -> {
            e.updateLatest = "";
            e.updateError = "";
        }).show("no new version");
        s.note("android: DroidPod may not install apps");
        packages.setCanRequestPackageInstalls(false);
        s.refresh().show("Settings offers the permission");
        Golden.check("screen-updates", log.text());
    }

    @Test
    public void updateAsksForThePermissionFirst() {
        Transcript log = new Transcript();
        Screen s = Screen.launch(log);
        packages.setCanRequestPackageInstalls(false);
        s.state("99.0.0 is out", e -> e.updateLatest = "99.0.0");
        s.tap("Update");
        assertTrue(log.text(), log.text().contains("Permission to install updates"));
        s.dismissDialog();
        assertFalse(log.text().contains("MANAGE_UNKNOWN_APP_SOURCES"));
        s.tap("Update");
        s.confirmDialog();
        assertTrue(log.text(), log.text().contains(
                "opens: android.settings.MANAGE_UNKNOWN_APP_SOURCES package:me.hyunseob.droidpod"));
        assertTrue("nothing is downloaded without it", github.asked.isEmpty());

        packages.setCanRequestPackageInstalls(true);
        s.tap("Update");
        assertFalse("now it starts", github.asked.isEmpty());
    }

    @Test
    public void theOwnersSwitches() {
        Screen s = Screen.launch(new Transcript());
        s.tap("Settings").tap("Check now");
        assertEquals(1, github.asked.size());
        s.tap("Look for new versions").tap("Let agents update DroidPod");
        assertFalse(Prefs.updateChecksEnabled(TestApp.app()));
        assertFalse(Prefs.agentUpdatesEnabled(TestApp.app()));
        s.tap("Look for new versions").tap("Let agents update DroidPod");
        assertTrue(Prefs.updateChecksEnabled(TestApp.app()));
        assertTrue(Prefs.agentUpdatesEnabled(TestApp.app()));
    }
}
