package me.hyunseob.droidpod;

import me.hyunseob.droidpod.browser.BrowserSessionManagerTest;
import me.hyunseob.droidpod.browser.FramePumpTest;

/** Runs the plain-JVM tests: android-app/test.sh. */
public final class Tests {
    public static void main(String[] args) throws Exception {
        LocalLinkTest.run();
        SafeUrlsTest.run();
        SetupExtrasTest.run();
        GuardTextTest.run();
        SensitiveAppsTest.run();
        OperationLogTest.run();
        BridgeStateTest.run();
        RulesTest.run();
        UpdateRulesTest.run();
        MainUiTest.run();
        VolumePauseTest.run();
        SelectorTest.run();
        ListMergeTest.run();
        FileRulesTest.run();
        BrowserViewportTest.run();
        BrowserSessionManagerTest.run();
        FramePumpTest.run();
        System.out.println(Check.checks + " checks, " + Check.failures + " failed");
        if (Check.failures > 0) System.exit(1);
    }
}
