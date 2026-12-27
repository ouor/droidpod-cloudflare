package me.hyunseob.droidpod;

import java.util.Collections;
import java.util.List;

/**
 * What the app knows about its own server right now: the link, Tailscale's
 * health, the paired clients, the host's restrictions.
 *
 * <p>The service writes it from several threads (tsfunnel's event reader, the
 * control poller, the main thread) and the activity and the accessibility
 * service read it. It is therefore one immutable value that is replaced as a
 * whole: a reader takes {@link #get} once and sees fields that belong
 * together, and a writer changes several fields in one {@link #update}, which
 * no other writer can interleave with. Do not add a mutable static field to
 * {@code BridgeService} for state that another class reads; add it here.
 * Plain Java, so it runs in the JVM tests.
 */
final class BridgeState {
    /** One paired OAuth client reported by tsfunnel's control status. */
    static final class ConnectedClient {
        final String clientId;
        final String clientName;
        final long createdAt;

        ConnectedClient(String clientId, String clientName, long createdAt) {
            this.clientId = clientId;
            this.clientName = clientName;
            this.createdAt = createdAt;
        }
    }

    /** One saved script as tsfunnel's control status lists it (never its code). */
    static final class SavedScript {
        final String name;
        final String description;
        final String createdBy;
        final long runCount;
        /** Unix milliseconds of the last run, or 0. */
        final long lastRunAt;
        /**
         * The hash of the script version shown. A change from the
         * phone carries it, so tsfunnel refuses it (script_changed) when an
         * agent replaced the code in the meantime.
         */
        final String codeHash;

        SavedScript(String name, String description, String createdBy,
                long runCount, long lastRunAt, String codeHash) {
            this.codeHash = codeHash == null ? "" : codeHash;
            this.name = name;
            this.description = description;
            this.createdBy = createdBy;
            this.runCount = runCount;
            this.lastRunAt = lastRunAt;
        }
    }

    static final String BG_KILL_LOW_MEMORY =
            "Android stopped DroidPod due to low memory. Keep battery usage Unrestricted.";
    static final String BG_KILL_GENERIC =
            "Android stopped DroidPod in the background earlier. Check battery and autostart settings.";

    final boolean funnelReady;
    final String mcpUrl;
    final String authUrl;
    final String lastStatus;
    /** Non-empty while tsnet reports that Funnel, MagicDNS or HTTPS is not enabled for this tailnet. */
    final String setupError;
    /** Tailscale admin link that enables Funnel for this node, when control offers one. */
    final String funnelHelpUrl;
    /** Non-empty when tsnet.Up fails before joining the tailnet (e.g. IPv6 allocation error). */
    final String tsStartError;
    final boolean certProvisioning;
    /** SystemClock.elapsedRealtime() when the current ACME certificate request started, or 0. */
    final long certProvisioningSince;
    /** Last ACME certificate error while provisioning is retrying, or empty. */
    final String certError;
    /** True while a BridgeService instance is alive in this process. */
    final boolean serviceRunning;
    /** Local observations only. Times are Unix milliseconds, zero if not observed. */
    final long childStartedAt;
    final boolean childFunnel;
    final boolean rpcListening;
    final long rpcLastAt;
    final long controlCheckedAt;
    final long controlOkAt;
    final String controlResult;
    /** True only when the latest sync included valid listener counters for this run. */
    final boolean hasListenerSample;
    /** Live Tailscale health reported by tsfunnel's watchdog. */
    final boolean tsOnline;
    final String tsBackendState;
    final boolean tsKeyExpired;
    /** Unix seconds when the Tailscale node key expires, or 0 if expiry is disabled. */
    final long tsKeyExpiryAt;
    final boolean tsKeyExpiringSoon;
    /** Host power / background data restrictions that can break always-on connectivity. */
    final boolean powerSaveMode;
    final boolean backgroundDataRestricted;
    /** Non-empty when Android's exit history shows an unexpected background kill since last check. */
    final String recentBackgroundKillNotice;
    /** Clients holding a token, as last reported by tsfunnel; -1 while it cannot be asked. */
    final int clientCount;
    /** Display names of those clients, comma separated. */
    final String clientNames;
    /** Browsers signed in to the Take Control, as last reported by tsfunnel; -1 while it cannot be asked. */
    final int ownerSessionCount;
    final int passkeyCount;
    final boolean takeBlocked;
    /** Paired clients as last reported by tsfunnel. Never modified once it is here. */
    final List<ConnectedClient> connectedClients;
    /** When the pairing lockout ends, in SystemClock.elapsedRealtime() time, or 0 while pairing is open. Wrong codes on the consent page lock pairing for everyone, so the app shows it and offers to lift it. */
    final long pairingLockedUntilElapsed;
    /** Wrong pairing codes tsfunnel is counting at the moment. */
    final int pairingFailures;
    /** The last webhook delivery in words, for the app's status line; empty before the first one. */
    final String webhookLast;
    final boolean webhookLastOk;
    /** Legacy (SDK<30) MediaProjection screenshot consent is granted and usable. */
    final boolean legacyScreenshotReady;
    /** Legacy consent dialog is showing; remote tree/input is refused meanwhile. */
    final boolean legacyConsentPending;
    /** Saved scripts as last reported by tsfunnel. Never modified once it is here. */
    final List<SavedScript> savedScripts;
    /** Unix milliseconds of the latest tool call in the activity log, or 0 when there is none. */
    final long activityLastAt;
    /** The name of the client that made it. */
    final String activityLastClient;
    /** The version of the latest release while it is newer than this one, or empty. */
    final String updateLatest;
    /** When GitHub last answered, in Unix milliseconds, or 0. */
    final long updateCheckedAt;
    final boolean updateChecking;
    /** Whether the last check got no answer. */
    final boolean updateCheckFailed;
    /** What an update is doing: one of the states in {@link UpdateRules}. */
    final String updatePhase;
    /** How much of it has been downloaded, 0 to 100. */
    final int updatePercent;
    /** Why the last update ended without replacing the app: one of the codes in {@link UpdateRules}, or empty. */
    final String updateError;

    private BridgeState(Editor e) {
        funnelReady = e.funnelReady;
        mcpUrl = e.mcpUrl;
        authUrl = e.authUrl;
        lastStatus = e.lastStatus;
        setupError = e.setupError;
        funnelHelpUrl = e.funnelHelpUrl;
        tsStartError = e.tsStartError;
        certProvisioning = e.certProvisioning;
        certProvisioningSince = e.certProvisioningSince;
        certError = e.certError;
        serviceRunning = e.serviceRunning;
        childStartedAt = e.childStartedAt;
        childFunnel = e.childFunnel;
        rpcListening = e.rpcListening;
        rpcLastAt = e.rpcLastAt;
        controlCheckedAt = e.controlCheckedAt;
        controlOkAt = e.controlOkAt;
        controlResult = e.controlResult;
        hasListenerSample = e.hasListenerSample;
        tsOnline = e.tsOnline;
        tsBackendState = e.tsBackendState;
        tsKeyExpired = e.tsKeyExpired;
        tsKeyExpiryAt = e.tsKeyExpiryAt;
        tsKeyExpiringSoon = e.tsKeyExpiringSoon;
        powerSaveMode = e.powerSaveMode;
        backgroundDataRestricted = e.backgroundDataRestricted;
        recentBackgroundKillNotice = e.recentBackgroundKillNotice;
        clientCount = e.clientCount;
        clientNames = e.clientNames;
        ownerSessionCount = e.ownerSessionCount;
        passkeyCount = e.passkeyCount;
        takeBlocked = e.takeBlocked;
        connectedClients = e.connectedClients;
        pairingLockedUntilElapsed = e.pairingLockedUntilElapsed;
        pairingFailures = e.pairingFailures;
        webhookLast = e.webhookLast;
        webhookLastOk = e.webhookLastOk;
        legacyScreenshotReady = e.legacyScreenshotReady;
        legacyConsentPending = e.legacyConsentPending;
        savedScripts = e.savedScripts;
        activityLastAt = e.activityLastAt;
        activityLastClient = e.activityLastClient;
        updateLatest = e.updateLatest;
        updateCheckedAt = e.updateCheckedAt;
        updateChecking = e.updateChecking;
        updateCheckFailed = e.updateCheckFailed;
        updatePhase = e.updatePhase;
        updatePercent = e.updatePercent;
        updateError = e.updateError;
    }

    /** A working copy that an {@link #update} changes before it becomes the next state. */
    static final class Editor {
        boolean funnelReady = false;
        String mcpUrl = "";
        String authUrl = "";
        String lastStatus = "Starting…";
        String setupError = "";
        String funnelHelpUrl = "";
        String tsStartError = "";
        boolean certProvisioning = false;
        long certProvisioningSince = 0L;
        String certError = "";
        boolean serviceRunning = false;
        long childStartedAt;
        boolean childFunnel;
        boolean rpcListening;
        long rpcLastAt;
        long controlCheckedAt;
        long controlOkAt;
        String controlResult;
        boolean hasListenerSample;
        boolean tsOnline = true;
        String tsBackendState = "";
        boolean tsKeyExpired = false;
        long tsKeyExpiryAt = 0L;
        boolean tsKeyExpiringSoon = false;
        boolean powerSaveMode = false;
        boolean backgroundDataRestricted = false;
        String recentBackgroundKillNotice = "";
        int clientCount = -1;
        String clientNames = "";
        int ownerSessionCount = -1;
        int passkeyCount;
        boolean takeBlocked;
        List<ConnectedClient> connectedClients = Collections.<ConnectedClient>emptyList();
        long pairingLockedUntilElapsed = 0L;
        int pairingFailures = 0;
        String webhookLast = "";
        boolean webhookLastOk = true;
        boolean legacyScreenshotReady = false;
        boolean legacyConsentPending = false;
        List<SavedScript> savedScripts = Collections.<SavedScript>emptyList();
        long activityLastAt = 0L;
        String activityLastClient = "";
        String updateLatest = "";
        long updateCheckedAt = 0L;
        boolean updateChecking = false;
        boolean updateCheckFailed = false;
        String updatePhase = UpdateRules.IDLE;
        int updatePercent = 0;
        String updateError = "";

        private Editor() {
        }

        private Editor(BridgeState s) {
            funnelReady = s.funnelReady;
            mcpUrl = s.mcpUrl;
            authUrl = s.authUrl;
            lastStatus = s.lastStatus;
            setupError = s.setupError;
            funnelHelpUrl = s.funnelHelpUrl;
            tsStartError = s.tsStartError;
            certProvisioning = s.certProvisioning;
            certProvisioningSince = s.certProvisioningSince;
            certError = s.certError;
            serviceRunning = s.serviceRunning;
            childStartedAt = s.childStartedAt;
            childFunnel = s.childFunnel;
            rpcListening = s.rpcListening;
            rpcLastAt = s.rpcLastAt;
            controlCheckedAt = s.controlCheckedAt;
            controlOkAt = s.controlOkAt;
            controlResult = s.controlResult;
            hasListenerSample = s.hasListenerSample;
            tsOnline = s.tsOnline;
            tsBackendState = s.tsBackendState;
            tsKeyExpired = s.tsKeyExpired;
            tsKeyExpiryAt = s.tsKeyExpiryAt;
            tsKeyExpiringSoon = s.tsKeyExpiringSoon;
            powerSaveMode = s.powerSaveMode;
            backgroundDataRestricted = s.backgroundDataRestricted;
            recentBackgroundKillNotice = s.recentBackgroundKillNotice;
            clientCount = s.clientCount;
            clientNames = s.clientNames;
            ownerSessionCount = s.ownerSessionCount;
            passkeyCount = s.passkeyCount;
            takeBlocked = s.takeBlocked;
            connectedClients = s.connectedClients;
            pairingLockedUntilElapsed = s.pairingLockedUntilElapsed;
            pairingFailures = s.pairingFailures;
            webhookLast = s.webhookLast;
            webhookLastOk = s.webhookLastOk;
            legacyScreenshotReady = s.legacyScreenshotReady;
            legacyConsentPending = s.legacyConsentPending;
            savedScripts = s.savedScripts;
            activityLastAt = s.activityLastAt;
            activityLastClient = s.activityLastClient;
            updateLatest = s.updateLatest;
            updateCheckedAt = s.updateCheckedAt;
            updateChecking = s.updateChecking;
            updateCheckFailed = s.updateCheckFailed;
            updatePhase = s.updatePhase;
            updatePercent = s.updatePercent;
            updateError = s.updateError;
        }
    }

    /** A change to the state. It runs once, while no other change does. */
    interface Edit {
        void apply(Editor e);
    }

    private static final Object LOCK = new Object();
    private static volatile BridgeState current = new BridgeState(new Editor());

    /** The state as of now. Take it once per use and read every field from that one value. */
    static BridgeState get() {
        return current;
    }

    /**
     * Replaces the state with a copy that edit has changed, and returns it.
     * Keep an edit to assignments: it runs under a lock.
     */
    static BridgeState update(Edit edit) {
        synchronized (LOCK) {
            Editor e = new Editor(current);
            edit.apply(e);
            if (e.connectedClients == null) e.connectedClients = Collections.<ConnectedClient>emptyList();
            if (e.savedScripts == null) e.savedScripts = Collections.<SavedScript>emptyList();
            BridgeState next = new BridgeState(e);
            current = next;
            return next;
        }
    }
}
