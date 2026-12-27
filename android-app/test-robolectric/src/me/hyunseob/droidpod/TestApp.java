package me.hyunseob.droidpod;

import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.os.PowerManager;
import java.util.Collection;
import java.util.Collections;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.util.ReflectionHelpers;

/**
 * The app as a test sees it: a fresh install before each test, and switches
 * for what Android would otherwise decide (permissions, enabled services).
 *
 * Robolectric gives every test a new Application and empty preferences, but
 * the app's classes are loaded once, so what they keep in static fields has
 * to be put back by hand. This is the one place that knows those fields.
 */
final class TestApp {
    private TestApp() {}

    /** The pairing code every test starts with; a real install draws a random one. */
    static final String PAIRING_CODE = "123456";

    static Application app() {
        return RuntimeEnvironment.getApplication();
    }

    static SharedPreferences prefs() {
        return app().getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
    }

    /** A fresh install: nothing granted, nothing stored, no service running. */
    static void reset() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        Locale.setDefault(Locale.US);
        settle();
        ReflectionHelpers.setStaticField(BrowserDisplay.class, "restoreAt", 0L);
        ReflectionHelpers.setStaticField(BrowserDisplay.class, "hiddenAtUptimeMs", -40L);
        FileTransferStore.shared().resetForTest();
        InboxStore.clear(app());
        GallerySave.setDownloadsStoreForTest(null);
        prefs().edit().clear().putString(Prefs.KEY_PAIRING_CODE, PAIRING_CODE).commit();
        BridgeState.update(e -> {
            e.funnelReady = false;
            e.mcpUrl = "";
            e.authUrl = "";
            e.lastStatus = "Starting…";
            e.setupError = "";
            e.funnelHelpUrl = "";
            e.tsStartError = "";
            e.certProvisioning = false;
            e.certProvisioningSince = 0L;
            e.certError = "";
            e.serviceRunning = false;
            e.controlCheckedAt = e.controlOkAt = e.childStartedAt = e.rpcLastAt = 0;
            e.controlResult = null;
            e.hasListenerSample = e.childFunnel = e.rpcListening = false;
            e.tsOnline = true;
            e.tsBackendState = "";
            e.tsKeyExpired = false;
            e.tsKeyExpiryAt = 0L;
            e.tsKeyExpiringSoon = false;
            e.powerSaveMode = false;
            e.backgroundDataRestricted = false;
            e.recentBackgroundKillNotice = "";
            e.clientCount = -1;
            e.ownerSessionCount = -1;
            e.passkeyCount = 0;
            e.takeBlocked = false;
            e.clientNames = "";
            e.connectedClients = Collections.<BridgeState.ConnectedClient>emptyList();
            e.pairingLockedUntilElapsed = 0L;
            e.pairingFailures = 0;
            e.webhookLast = "";
            e.webhookLastOk = true;
            e.updateLatest = "";
            e.updateCheckedAt = 0L;
            e.updateChecking = false;
            e.updateCheckFailed = false;
            e.updatePhase = UpdateRules.IDLE;
            e.updatePercent = 0;
            e.updateError = "";
            e.legacyScreenshotReady = false;
            e.legacyConsentPending = false;
            e.savedScripts = Collections.<BridgeState.SavedScript>emptyList();
            e.activityLastAt = 0L;
            e.activityLastClient = "";
        });
        ReflectionHelpers.setStaticField(Updater.class, "job", null);
        ReflectionHelpers.setStaticField(Updater.class, "lastTryElapsed", -1L);
        // No test may reach GitHub.
        ReflectionHelpers.setStaticField(Updater.class, "net", new FakeReleases());
        LegacyScreenCapture.setBackendForTest(null);
        // The real engine has nothing to run on here.
        BrowserRpc.replace(new BrowserRpc(app(), new me.hyunseob.droidpod.browser.FakeBrowserEngine()));
        ReflectionHelpers.setStaticField(BridgeService.class, "lastAlertKey", "");
        ReflectionHelpers.setStaticField(BridgeService.class, "instance", null);
        ReflectionHelpers.setStaticField(ControlClient.class, "webhookLastAt", -1L);
        ReflectionHelpers.setStaticField(RpcDispatcher.class, "busyWith", "");
        ReflectionHelpers.setStaticField(Prefs.class, "pairingCodePattern", null);
        ReflectionHelpers.setStaticField(Prefs.class, "webhookRedactions", new String[0]);
        ReflectionHelpers.<java.util.Map<?, ?>>getStaticField(NotificationBridgeService.class, "shownByKey").clear();
        ReflectionHelpers.setStaticField(NotificationBridgeService.class, "protectedTexts", Collections.<String>emptySet());
        Collection<?> journal = ReflectionHelpers.getStaticField(RpcDispatcher.class, "journal");
        synchronized (journal) {
            journal.clear();
        }
        PhoneAccessibilityService.lastPackage = "";
        allow(false, false, false, false);
    }

    /** What the setup screen checks: notifications, the accessibility service, notification access, battery. */
    static void allow(boolean notifications, boolean accessibility, boolean listener, boolean battery) {
        if (notifications) shadowOf(app()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        else shadowOf(app()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS);
        // The app takes a service as enabled when Android has connected it and it has set its instance.
        PhoneAccessibilityService.instance =
                accessibility ? Robolectric.buildService(PhoneAccessibilityService.class).get() : null;
        NotificationBridgeService.instance =
                listener ? Robolectric.buildService(NotificationBridgeService.class).get() : null;
        setListenerGranted(listener);
        PowerManager pm = (PowerManager) app().getSystemService(Context.POWER_SERVICE);
        shadowOf(pm).setIgnoringBatteryOptimizations(app().getPackageName(), battery);
    }

    /**
     * The system grant alone, apart from whether Android connected the
     * listener: granted with no instance is the post-update state, and an
     * instance with no grant is access revoked while still connected.
     */
    static void setListenerGranted(boolean granted) {
        NotificationManager nm =
                (NotificationManager) app().getSystemService(Context.NOTIFICATION_SERVICE);
        shadowOf(nm).setNotificationListenerAccessGranted(
                new ComponentName(app(), NotificationBridgeService.class), granted);
    }

    /** The secret the app shares with tsfunnel in this process. */
    static String linkSecret() {
        return ReflectionHelpers.getStaticField(BridgeService.class, "localSecret");
    }

    /** The threads MainActivity starts for a call that blocks; it names each of them. */
    private static final String[] ACTIVITY_THREADS = {
        "droidpod-revoke-one", "droidpod-revoke", "droidpod-pairing-unlock", "droidpod-webhook-test",
        "droidpod-script-stop", "droidpod-script-code", "droidpod-script-delete",
        "droidpod-activity", "droidpod-activity-clear", "droidpod-guard-apps", "droidpod-funnel-check",
        "droidpod-browser", "droidpod-license"
    };

    /**
     * Lets everything the app started run to its end, so what a test records
     * next does not depend on timing: clicks waiting on the main thread, the
     * activity's own threads, the service's control and webhook queues, and
     * what any of those posted back to the main thread.
     *
     * While the fake tsfunnel is holding a request back, the thread that sent
     * it cannot end; then this waits only until the request has arrived.
     */
    static void settle() {
        shadowOf(Looper.getMainLooper()).idle();
        FakeTsfunnel fake = FakeTsfunnel.current;
        if (fake != null && fake.holding()) {
            fake.awaitHeld();
        } else {
            try {
                for (Thread t : Thread.getAllStackTraces().keySet()) {
                    for (String name : ACTIVITY_THREADS) {
                        if (!t.getName().equals(name)) continue;
                        t.join(20_000);
                        if (t.isAlive()) throw new AssertionError(name + " did not finish");
                    }
                }
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        shadowOf(Looper.getMainLooper()).idle();
        for (String pool : new String[] {"controlPool", "webhookPool", "updatePool"}) {
            Class<?> owner = pool.equals("controlPool") ? ControlClient.class
                    : pool.equals("webhookPool") ? Webhooks.class : Updater.class;
            ExecutorService executor = ReflectionHelpers.getStaticField(owner, pool);
            try {
                executor.submit(() -> { }).get(20, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new RuntimeException("the app's " + pool + " did not finish", e);
            }
        }
        shadowOf(Looper.getMainLooper()).idle();
    }

    /** Drain any preview guard passes and their main-thread continuations without advancing timers. */
    static void settlePreview() {
        ExecutorService worker = ReflectionHelpers.getStaticField(BrowserPipOverlay.class, "guardWorker");
        for (int i = 0; i < 10; i++) {
            shadowOf(Looper.getMainLooper()).idle();
            PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
            if (ax == null || ax.browserPip == null || !ReflectionHelpers.<Boolean>getField(ax.browserPip, "checking")) return;
            try {
                worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("Preview scan did not finish", e);
            }
        }
        throw new AssertionError("Preview kept requesting checks");
    }

    /** A BridgeService that Android has not started: its methods can be called, nothing runs in the background. */
    static BridgeService service() {
        return Robolectric.buildService(BridgeService.class).get();
    }

    /** What BridgeService.instance is: the running service, as its static methods see it. */
    static void running(BridgeService service) {
        ReflectionHelpers.setStaticField(BridgeService.class, "instance", service);
    }
}
