package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;

/**
 * What the main screen shows for one state of the app, worked out without
 * touching a view. MainActivity reads the inputs, asks {@link #of}, and
 * draws the answer; nothing here reads a preference, the clock or a view.
 */
final class MainUi {
    static final int DONE = 0;
    static final int TODO = 1;
    static final int WAITING = 2;

    static final int TAB_HOME = 0;
    static final int TAB_SETTINGS = 1;

    /** Where MagicDNS and HTTPS certificates are switched on; also the fallback when control gave no Funnel link. */
    static final String DNS_SETTINGS_URL = "https://login.tailscale.com/admin/dns";
    /** Where node key expiry can be disabled in the Tailscale admin console. */
    static final String MACHINES_SETTINGS_URL = "https://login.tailscale.com/admin/machines";

    /** A colour by its role. MainActivity owns the palette. */
    enum Tone { GREEN, AMBER, PLAIN, DIM }

    /** What a tap does. */
    enum Act {
        /** A stale Pause button must never resume after a hardware pause. */
        PAUSE,
        RESUME,
        /** Open {@link Action#url}, a link that came from tsfunnel, after the check every such link gets. */
        OPEN_TAILSCALE,
        /** Open {@link Action#url}, a link written into the app. */
        OPEN_WEB,
        /** Switch to the Settings tab (for Tailscale node reset / network config). */
        OPEN_SETTINGS,
        /** Go to Settings with the system checks unfolded. */
        SHOW_CHECKS,
        /** Ask Android for the POST_NOTIFICATIONS permission or open notification settings. */
        REQUEST_NOTIFICATIONS,
        /** Open Android Accessibility settings. */
        OPEN_ACCESSIBILITY,
        /** Open Android Notification listener settings. */
        OPEN_NOTIFICATION_ACCESS,
        /** Ask Android for the battery optimization exemption. */
        REQUEST_BATTERY,
        /** Clear the notice that Android stopped the app in the background. */
        DISMISS_KILL_NOTICE,
        /** Ask GitHub now whether there is a newer release. */
        CHECK_UPDATE,
        /** Download and install the newer release. */
        START_UPDATE,
        /** Go back to Android's question about the installation. */
        CONTINUE_UPDATE
    }

    /** A local Android permission or exemption that is currently missing. */
    static final class MissingCheck {
        final String id;
        final String label;
        final String actionLabel;
        final Action run;

        MissingCheck(String id, String label, String actionLabel, Action run) {
            this.id = id;
            this.label = label;
            this.actionLabel = actionLabel;
            this.run = run;
        }
    }

    static final class Action {
        final Act act;
        final String url;

        Action(Act act, String url) {
            this.act = act;
            this.url = url;
        }

        Action(Act act) {
            this(act, null);
        }
    }

    /** Everything one pass over the screen depends on, read once by MainActivity. */
    static final class Inputs {
        /** One snapshot for the whole pass, so the screen never mixes two states. */
        BridgeState st;
        boolean tailnetOnly;
        boolean paused;
        boolean notifOk;
        boolean accessOk;
        boolean accessUnbound;
        boolean listenerOk;
        /** Access is granted in system settings, whether or not Android has connected the listener. */
        boolean listenerGranted;
        boolean batteryOk;
        boolean setupCompletedOnce;
        int activeTab;
        int manualSetupStep;
        boolean checksExpanded;
        int sdk;
        /** SystemClock.elapsedRealtime() at the start of the pass. */
        long elapsedNow;
        /** System.currentTimeMillis() / 1000 at the start of the pass. */
        long nowSeconds;
        String pairingCode;
        boolean guardOn;
        boolean overlayOn;
        boolean webhookConfigured;
        boolean webhookTesting;
        String appVersion;
        /** Why the owner cannot install an update now: a code of {@link UpdateRules}, or empty. */
        String updateBlocker;
        /** BridgeState.updateCheckedAt in words. */
        String updateCheckedTime;
        /** The owner's switch for the managed browser. */
        boolean browserOn = true;
        boolean browserShowOnPhone = true;
        /** Why the browser cannot be used, or empty: a code of {@link ManagedBrowserEngine.Availability}. */
        String browserReason = "";
        BrowserSessionManager.State browserState = BrowserSessionManager.State.IDLE;
        boolean browserLocked;
        /** It may hold site data. */
        boolean browserUsed;
        /** Localized strings; null falls back to English strings.xml (plain-JVM tests). */
        UiStrings strings;
    }

    // ---- What the pass changes, besides the views

    /** The first-run setup has now been finished once: remember it. */
    boolean markSetupCompleted;
    /** The step the user unfolded by hand, after this pass: -1 once setup is complete. */
    int manualSetupStep;

    // ---- Tabs and the first-run setup

    int activeTab;
    boolean showFirstRunSetup;
    /** True when Tailscale is already live during first-run setup, offering an opt-in escape hatch to Home. */
    boolean canSkipSetup;
    boolean tailnetOnly;
    boolean live;
    boolean paused;
    boolean notifOk;
    boolean accessOk;
    boolean accessUnbound;
    boolean listenerOk;
    boolean listenerGranted;
    boolean batteryOk;
    int done;
    int activeSetupIdx;
    boolean needRestricted;

    // ---- The Tailscale step, shown by the first-run setup and by the system checks

    String tsTitle;
    int tsState;
    String tsDesc;
    String tsAction;
    boolean tsPrimary;
    Action tsRun;
    String tsSubDone;
    String tsSubProgress;

    // ---- Home: the status banner

    Tone bannerTone;
    boolean spinning;
    Tone indicatorTone;
    Tone titleTone;
    String statusTitle;
    String statusDetail;
    String statusAction;
    boolean statusPrimary;
    Action statusRun;

    // ---- Home: the warning under the banner

    boolean warningVisible;
    String warningText;
    String warningAction;
    Action warningRun;
    /** Missing local permissions listed inside the persistent Home checklist card. */
    List<MissingCheck> missingChecks = Collections.emptyList();

    // ---- Home: pairing, address and clients

    String codeText;
    /** Null while pairing is not locked. */
    String pairingLockText;
    String urlText;
    // Match only addresses the desktop helper can reproduce exactly.
    private static final String LABEL = "([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)";
    private static final Pattern MCP_ADDRESS = Pattern.compile(
            "https://" + LABEL + "\\." + LABEL + "\\.ts\\.net/mcp");
    String connectionNames;
    boolean hasUrl;
    String agentHint;
    String setupPrompt;
    String firstPrompt;
    String clientsText;
    /** Revoke All is offered while anyone has access: a client, or a browser signed in to the owner pages. */
    boolean canRevoke;
    /** The one state this pass was computed from; whatever else the pass draws reads it too. */
    BridgeState st;
    List<BridgeState.ConnectedClient> clientList;
    boolean guardOn;
    boolean overlayOn;

    // ---- Settings

    String webhookBadge;
    Tone webhookBadgeTone;
    String webhookLine;
    Tone webhookLineTone;
    boolean webhookTestEnabled;
    boolean showChecks;
    String checksSummary;
    Tone checksTone;

    // ---- Settings: the managed browser

    /** False on an Android version that has none; then only the switch is there, and off. */
    boolean browserSupported;
    boolean browserOn;
    boolean browserShowOnPhone;
    boolean browserCanOpen;
    String browserStatus;
    Tone browserStatusTone;
    boolean browserCanStop;
    boolean browserCanClear;

    // ---- Updates: the card on Home, and the line in Settings

    boolean updateVisible;
    String updateTitle;
    String updateDetail;
    Tone updateDetailTone;
    /** Null while there is nothing to tap. */
    String updateAction;
    Action updateRun;
    String updateStatus;
    Tone updateStatusTone;
    String updateStatusAction;
    Action updateStatusRun;
    /** Whether Android still has to be asked to let the app install its updates. */
    boolean updatePermissionMissing;

    private MainUi() {
    }

    static MainUi of(Inputs in) {
        MainUi ui = new MainUi();
        UiStrings s = in.strings != null ? in.strings : UiStrings.english();
        BridgeState st = in.st;
        String authUrl = st.authUrl;
        String setupError = st.setupError;
        String tsStartError = st.tsStartError;
        boolean tailnetOnly = in.tailnetOnly;
        boolean live = st.funnelReady;
        boolean needsLogin = !live && !authUrl.isEmpty();
        boolean needsFunnel = !live && !needsLogin && !setupError.isEmpty();
        boolean hasStartError = !live && !needsLogin && !needsFunnel && !tsStartError.isEmpty();
        boolean paused = in.paused;

        boolean notifOk = in.notifOk;
        boolean accessOk = in.accessOk;
        boolean listenerOk = in.listenerOk;
        boolean listenerGranted = in.listenerGranted;
        boolean batteryOk = in.batteryOk;

        boolean[] flags = {notifOk, accessOk, listenerOk, batteryOk, live};
        int done = 0;
        int firstTodo = -1;
        for (int i = 0; i < flags.length; i++) {
            if (flags[i]) done++;
            else if (firstTodo < 0) firstTodo = i;
        }

        boolean setupCompletedOnce = in.setupCompletedOnce;
        int manualSetupStep = in.manualSetupStep;
        if (done == 5 && !setupCompletedOnce) {
            ui.markSetupCompleted = true;
            setupCompletedOnce = true;
            manualSetupStep = -1;
        }
        ui.manualSetupStep = manualSetupStep;

        ui.activeTab = in.activeTab;
        ui.showFirstRunSetup = in.activeTab == TAB_HOME && !setupCompletedOnce && done < 5;
        ui.canSkipSetup = ui.showFirstRunSetup && live;
        ui.tailnetOnly = tailnetOnly;
        ui.live = live;
        ui.paused = paused;
        ui.notifOk = notifOk;
        ui.accessOk = accessOk;
        ui.accessUnbound = !accessOk && in.accessUnbound;
        ui.listenerOk = listenerOk;
        ui.listenerGranted = listenerGranted;
        ui.batteryOk = batteryOk;
        ui.done = done;

        // ---- The Tailscale step (used by both First-Run Setup and Settings System Checks)
        ui.tsTitle = s.get(tailnetOnly ? UiStrings.Key.TS_STEP_TITLE_TAILNET : UiStrings.Key.TS_STEP_TITLE_FUNNEL);
        if (live) {
            ui.tsState = DONE;
        } else if (needsLogin) {
            ui.tsState = TODO;
            ui.tsDesc = s.get(UiStrings.Key.TS_STEP_LOGIN_DESC);
            ui.tsAction = s.get(UiStrings.Key.TS_STEP_LOGIN_ACTION);
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_TAILSCALE, authUrl);
        } else if (needsFunnel && tailnetOnly) {
            ui.tsState = TODO;
            ui.tsDesc = s.get(UiStrings.Key.TS_STEP_TAILNET_DNS_DESC);
            ui.tsAction = s.get(UiStrings.Key.TS_STEP_TAILNET_DNS_ACTION);
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_WEB, DNS_SETTINGS_URL);
        } else if (needsFunnel) {
            String helpUrl = st.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            ui.tsState = TODO;
            ui.tsDesc = s.get(setupError.contains("HTTPS")
                    ? UiStrings.Key.TS_STEP_HTTPS_DESC
                    : UiStrings.Key.TS_STEP_FUNNEL_DESC);
            ui.tsAction = s.get(UiStrings.Key.TS_STEP_FUNNEL_ACTION);
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_TAILSCALE, target);
        } else if (hasStartError) {
            ui.tsState = TODO;
            ui.tsDesc = startErrorDesc(tsStartError, s);
            ui.tsAction = s.get(UiStrings.Key.TS_STEP_START_ERROR_ACTION);
            ui.tsPrimary = true;
            ui.tsRun = new Action(Act.OPEN_SETTINGS);
        } else {
            ui.tsState = WAITING;
            if (st.certProvisioning) {
                ui.tsSubDone = s.get(UiStrings.Key.TS_STEP_SUB_CONNECTED);
                if (!st.certError.isEmpty()) {
                    ui.tsSubProgress = certErrorDetail(st.certError, s);
                } else {
                    ui.tsSubProgress = certWait(s.get(UiStrings.Key.TS_STEP_SUB_CERT_PREFIX),
                            st.certProvisioningSince, in.elapsedNow, s);
                }
            } else if (!st.mcpUrl.isEmpty()) {
                ui.tsSubDone = s.get(UiStrings.Key.TS_STEP_SUB_CONNECTED);
                ui.tsSubProgress = s.get(tailnetOnly
                        ? UiStrings.Key.TS_STEP_SUB_STARTING_TAILNET
                        : UiStrings.Key.TS_STEP_SUB_OPENING_FUNNEL);
            } else {
                ui.tsSubProgress = s.get(UiStrings.Key.TS_STEP_SUB_CONNECTING);
            }
        }

        // First-Run Setup focus step
        ui.activeSetupIdx = (manualSetupStep >= 0 && manualSetupStep < 5 && !flags[manualSetupStep])
                ? manualSetupStep : firstTodo;
        ui.needRestricted = in.sdk >= 33 && ((!accessOk && !ui.accessUnbound) || (!listenerOk && !listenerGranted));

        // ---- Home Hero Banner
        int clients = st.clientCount;
        String names = st.clientNames;
        String modeLabel = s.get(tailnetOnly ? UiStrings.Key.MODE_TAILNET_ONLY : UiStrings.Key.MODE_PUBLIC_FUNNEL);
        String lastStatus = "Starting…".equals(st.lastStatus) ? s.get(UiStrings.Key.STATUS_STARTING) : st.lastStatus;
        if (paused && !needsLogin && !needsFunnel && !hasStartError) {
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_PAUSED_TITLE);
            ui.statusDetail = s.get(UiStrings.Key.BANNER_PAUSED_DETAIL);
            ui.statusButton(s.get(UiStrings.Key.ACTION_RESUME), true, new Action(Act.RESUME));
        } else if (live && !st.tsOnline) {
            ui.banner(Tone.AMBER, true, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_RECONNECTING_TITLE);
            ui.statusDetail = s.get(UiStrings.Key.BANNER_RECONNECTING_DETAIL);
            ui.statusButton(s.get(UiStrings.Key.ACTION_PAUSE), false, new Action(Act.PAUSE));
        } else if (live) {
            ui.banner(Tone.GREEN, false, Tone.GREEN, Tone.GREEN);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_LIVE_TITLE, modeLabel);
            String clientSummary = clients < 0 ? s.get(UiStrings.Key.BANNER_CLIENTS_CHECKING)
                    : (clients == 0 ? s.get(UiStrings.Key.BANNER_CLIENTS_NONE)
                            : s.plural(UiStrings.PluralKey.BANNER_CLIENTS_COUNT, clients, clients));
            ui.statusDetail = s.get(UiStrings.Key.BANNER_LIVE_DETAIL, clientSummary);
            ui.statusButton(s.get(UiStrings.Key.ACTION_PAUSE), false, new Action(Act.PAUSE));
        } else if (needsLogin) {
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(st.tsKeyExpired
                    ? UiStrings.Key.BANNER_KEY_EXPIRED_TITLE
                    : UiStrings.Key.BANNER_LOGIN_TITLE);
            ui.statusDetail = s.get(st.tsKeyExpired
                    ? UiStrings.Key.BANNER_KEY_EXPIRED_DETAIL
                    : UiStrings.Key.BANNER_LOGIN_DETAIL);
            ui.statusButton(s.get(UiStrings.Key.ACTION_SIGN_IN), true, new Action(Act.OPEN_TAILSCALE, authUrl));
        } else if (needsFunnel) {
            String helpUrl = st.funnelHelpUrl;
            String target = helpUrl.isEmpty() ? DNS_SETTINGS_URL : helpUrl;
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(tailnetOnly
                    ? UiStrings.Key.BANNER_HTTPS_SETUP_TITLE
                    : UiStrings.Key.BANNER_FUNNEL_SETUP_TITLE);
            ui.statusDetail = lastStatus;
            ui.statusButton(s.get(UiStrings.Key.ACTION_CONFIGURE), true, new Action(Act.OPEN_TAILSCALE, target));
        } else if (hasStartError) {
            ui.banner(Tone.AMBER, false, Tone.AMBER, Tone.AMBER);
            ui.statusTitle = s.get(UiStrings.Key.BANNER_START_ERROR_TITLE);
            ui.statusDetail = startErrorDesc(tsStartError, s);
            ui.statusButton(s.get(UiStrings.Key.TAB_SETTINGS), true, new Action(Act.OPEN_SETTINGS));
        } else if (st.certProvisioning) {
            if (!st.certError.isEmpty()) {
                ui.banner(Tone.AMBER, true, Tone.AMBER, Tone.AMBER);
                ui.statusTitle = s.get(UiStrings.Key.BANNER_CERT_RETRYING_TITLE);
                ui.statusDetail = certErrorDetail(st.certError, s);
            } else {
                ui.banner(Tone.PLAIN, true, Tone.GREEN, Tone.PLAIN);
                ui.statusTitle = s.get(UiStrings.Key.BANNER_CERT_TITLE);
                ui.statusDetail = s.get(UiStrings.Key.BANNER_CERT_DETAIL,
                        certWait("Let's Encrypt", st.certProvisioningSince, in.elapsedNow, s));
            }
            ui.statusButton(s.get(paused ? UiStrings.Key.ACTION_RESUME : UiStrings.Key.ACTION_PAUSE),
                    paused, new Action(paused ? Act.RESUME : Act.PAUSE));
        } else {
            ui.banner(Tone.PLAIN, true, Tone.DIM, Tone.PLAIN);
            ui.statusTitle = s.get(!st.mcpUrl.isEmpty()
                    ? UiStrings.Key.BANNER_STARTING_LISTENER_TITLE
                    : UiStrings.Key.BANNER_CONNECTING_TITLE);
            ui.statusDetail = lastStatus;
            ui.statusButton(s.get(paused ? UiStrings.Key.ACTION_RESUME : UiStrings.Key.ACTION_PAUSE),
                    paused, new Action(paused ? Act.RESUME : Act.PAUSE));
        }

        // Home warning banner when one or more permissions drop, Tailscale key
        // expiry is close, or Android killed the app.
        List<MissingCheck> missing = new ArrayList<>();
        if (!accessOk) {
            missing.add(new MissingCheck("accessibility",
                    s.get(ui.accessUnbound ? UiStrings.Key.ACCESSIBILITY_UNBOUND_TITLE
                            : UiStrings.Key.SETUP_STEP_ACCESSIBILITY_TITLE),
                    s.get(UiStrings.Key.ACTION_OPEN),
                    new Action(Act.OPEN_ACCESSIBILITY)));
        }
        if (!listenerOk) {
            missing.add(new MissingCheck("notification_access",
                    s.get(listenerGranted
                            ? UiStrings.Key.SETUP_STEP_NOTIFICATION_ACCESS_UNBOUND_TITLE
                            : UiStrings.Key.SETUP_STEP_NOTIFICATION_ACCESS_TITLE),
                    s.get(UiStrings.Key.ACTION_OPEN),
                    new Action(Act.OPEN_NOTIFICATION_ACCESS)));
        }
        if (!notifOk) {
            missing.add(new MissingCheck("notifications",
                    s.get(UiStrings.Key.SETUP_STEP_NOTIFICATIONS_TITLE),
                    s.get(UiStrings.Key.ACTION_ALLOW),
                    new Action(Act.REQUEST_NOTIFICATIONS)));
        }
        if (!batteryOk) {
            missing.add(new MissingCheck("battery",
                    s.get(UiStrings.Key.SETUP_STEP_BATTERY_TITLE),
                    s.get(UiStrings.Key.ACTION_ALLOW),
                    new Action(Act.REQUEST_BATTERY)));
        }
        if (!missing.isEmpty()) {
            ui.warningVisible = true;
            ui.warningText = s.get(UiStrings.Key.WARNING_SETUP_INCOMPLETE, done);
            ui.warningAction = s.get(UiStrings.Key.ACTION_CHECKS);
            ui.warningRun = new Action(Act.SHOW_CHECKS);
            ui.missingChecks = Collections.unmodifiableList(missing);
        } else if (!st.tsKeyExpired && st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = Alerts.daysUntilKeyExpiry(st.tsKeyExpiryAt, in.nowSeconds);
            ui.warningVisible = true;
            ui.warningText = days <= 1
                    ? s.get(UiStrings.Key.WARNING_KEY_EXPIRES_24H)
                    : s.plural(UiStrings.PluralKey.WARNING_KEY_EXPIRES_DAYS, days, days);
            ui.warningAction = s.get(UiStrings.Key.ACTION_CONSOLE);
            ui.warningRun = new Action(Act.OPEN_WEB, MACHINES_SETTINGS_URL);
        } else if (!st.recentBackgroundKillNotice.isEmpty()) {
            ui.warningVisible = true;
            ui.warningText = UiStrings.bgKillNotice(st.recentBackgroundKillNotice, s);
            ui.warningAction = s.get(UiStrings.Key.ACTION_DISMISS);
            ui.warningRun = new Action(Act.DISMISS_KILL_NOTICE);
        }

        // Home Connect & Access cards
        String code = in.pairingCode;
        ui.codeText = code.substring(0, 3) + " " + code.substring(3);
        long lockMs = st.pairingLockedUntilElapsed <= 0L ? 0L
                : Math.max(0L, st.pairingLockedUntilElapsed - in.elapsedNow);
        if (lockMs > 0) {
            if (lockMs < 60_000L) {
                ui.pairingLockText = s.get(UiStrings.Key.PAIRING_LOCK_LESS_THAN_MINUTE);
            } else {
                int minutes = (int) ((lockMs + 59_999L) / 60_000L);
                ui.pairingLockText = s.plural(UiStrings.PluralKey.PAIRING_LOCK_MINUTES, minutes, minutes);
            }
        }

        String url = st.mcpUrl;
        ui.hasUrl = !url.isEmpty();
        ui.urlText = ui.hasUrl ? url : s.get(UiStrings.Key.MCP_URL_PLACEHOLDER);

        if (live && st.tsOnline && !paused && ui.hasUrl) {
            Matcher address = MCP_ADDRESS.matcher(url);
            if (address.matches()) {
                ui.connectionNames = s.get(UiStrings.Key.CONNECTION_NAMES_FORMAT, address.group(1), address.group(2));
            }
            if (lockMs == 0) {
                ui.setupPrompt = s.get(tailnetOnly
                        ? UiStrings.Key.PROMPT_SETUP_TAILNET
                        : UiStrings.Key.PROMPT_SETUP_FUNNEL, url);
            }
            if (clients > 0) {
                ui.firstPrompt = s.get(UiStrings.Key.PROMPT_FIRST);
            }
            ui.agentHint = s.get(clients > 0 ? UiStrings.Key.AGENT_HINT_PAIRED
                    : tailnetOnly ? UiStrings.Key.AGENT_HINT_TAILNET
                    : UiStrings.Key.AGENT_HINT_FUNNEL);
        }

        List<BridgeState.ConnectedClient> clientList = st.connectedClients;
        if (clients < 0) {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_CHECKING);
        } else if (clients == 0) {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_NONE);
        } else if (!clientList.isEmpty() || names.isEmpty()) {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_CONNECTED_COUNT, clients);
        } else {
            ui.clientsText = s.get(UiStrings.Key.CLIENTS_CONNECTED_WITH_NAMES, clients, names);
        }
        if (st.ownerSessionCount > 0) {
            ui.clientsText = ui.clientsText + "\n"
                    + s.get(UiStrings.Key.CLIENTS_OWNER_SESSIONS, st.ownerSessionCount);
        }
        if (st.passkeyCount > 0) {
            ui.clientsText += "\n" + s.get(UiStrings.Key.CLIENTS_PASSKEYS, st.passkeyCount);
        }
        ui.canRevoke = clients > 0 || st.ownerSessionCount > 0 || st.passkeyCount > 0;
        ui.st = st;
        ui.clientList = clientList;
        ui.guardOn = in.guardOn;
        ui.overlayOn = in.overlayOn;

        // ---- Settings views
        ui.webhook(in.webhookConfigured, paused, in.webhookTesting, st.webhookLast, st.webhookLastOk, s);

        ui.showChecks = in.checksExpanded || done < 5;
        ui.checksSummary = s.get(ui.showChecks ? UiStrings.Key.CHECKS_SUMMARY_HIDE : UiStrings.Key.CHECKS_SUMMARY_SHOW,
                done);
        ui.checksTone = done == 5 ? Tone.GREEN : Tone.AMBER;

        ui.browser(in, s);
        ui.updates(in, s);
        return ui;
    }

    private void browser(Inputs in, UiStrings s) {
        browserSupported = in.sdk >= ManagedBrowserEngine.MIN_ANDROID_API;
        browserOn = browserSupported && in.browserOn;
        browserShowOnPhone = in.browserShowOnPhone;
        browserCanOpen = browserOn && !in.paused && in.browserReason.isEmpty();
        boolean active = in.browserState != BrowserSessionManager.State.IDLE;
        browserCanStop = browserSupported && (active || in.browserLocked);
        browserCanClear = browserSupported && (active || in.browserLocked || in.browserUsed);
        browserStatusTone = active ? Tone.AMBER : Tone.DIM;
        UiStrings.Key status;
        switch (in.browserState) {
            case READY:
                status = UiStrings.Key.BROWSER_STATUS_AGENT;
                browserStatusTone = Tone.GREEN;
                break;
            case WAITING:
                status = UiStrings.Key.BROWSER_STATUS_WAITING;
                break;
            case OWNER:
                status = UiStrings.Key.BROWSER_STATUS_OWNER;
                break;
            case DISCONNECTED:
                status = UiStrings.Key.BROWSER_STATUS_DISCONNECTED;
                break;
            case OWNER_TABS:
                status = UiStrings.Key.BROWSER_STATUS_OWNER_TABS;
                break;
            default:
                if (!browserOn) {
                    status = UiStrings.Key.BROWSER_STATUS_OFF;
                } else if (!in.browserReason.isEmpty()) {
                    status = UiStrings.Key.BROWSER_STATUS_FAILED;
                    browserStatusTone = Tone.AMBER;
                } else if (in.browserLocked) {
                    status = UiStrings.Key.BROWSER_STATUS_LOCKED;
                    browserStatusTone = Tone.AMBER;
                } else {
                    status = in.browserUsed ? UiStrings.Key.BROWSER_STATUS_KEPT : UiStrings.Key.BROWSER_STATUS_IDLE;
                }
        }
        browserStatus = s.get(status);
    }

    private void updates(Inputs in, UiStrings s) {
        boolean official = !UpdateRules.NOT_OFFICIAL.equals(in.updateBlocker);
        updatePermissionMissing = UpdateRules.PERMISSION_MISSING.equals(in.updateBlocker);
        updateVisible = !st.updateLatest.isEmpty();
        if (updateVisible) {
            updateTitle = s.get(UiStrings.Key.UPDATE_AVAILABLE_TITLE, st.updateLatest);
            updateDetailTone = Tone.DIM;
            switch (st.updatePhase) {
                case UpdateRules.DOWNLOADING:
                    updateDetail = s.get(UiStrings.Key.UPDATE_DOWNLOADING, st.updatePercent);
                    break;
                case UpdateRules.INSTALLING:
                    updateDetail = s.get(UiStrings.Key.UPDATE_INSTALLING);
                    break;
                case UpdateRules.CONFIRM:
                    updateDetail = s.get(UiStrings.Key.UPDATE_WAITING);
                    updateAction = s.get(UiStrings.Key.ACTION_CONTINUE);
                    updateRun = new Action(Act.CONTINUE_UPDATE);
                    break;
                default:
                    if (!official) {
                        updateDetail = s.get(UiStrings.Key.UPDATE_NOT_OFFICIAL);
                        updateAction = s.get(UiStrings.Key.ACTION_RELEASE_PAGE);
                        updateRun = new Action(Act.OPEN_WEB, UpdateRules.LATEST);
                    } else if (!st.updateError.isEmpty()) {
                        updateDetail = updateErrorText(st.updateError, s);
                        updateDetailTone = Tone.AMBER;
                        updateAction = s.get(UiStrings.Key.ACTION_RETRY);
                        updateRun = new Action(Act.START_UPDATE);
                    } else {
                        updateDetail = s.get(UiStrings.Key.UPDATE_AVAILABLE_DETAIL, in.appVersion);
                        updateAction = s.get(UiStrings.Key.ACTION_UPDATE);
                        updateRun = new Action(Act.START_UPDATE);
                    }
            }
        }

        updateStatusTone = Tone.DIM;
        updateStatusAction = s.get(UiStrings.Key.ACTION_CHECK_NOW);
        updateStatusRun = st.updateChecking ? null : new Action(Act.CHECK_UPDATE);
        if (updateVisible) {
            updateStatus = updateTitle + "\n" + updateDetail;
            updateStatusTone = updateDetailTone;
            if (updateAction != null) updateStatusAction = updateAction;
            updateStatusRun = updateRun;
        } else if (st.updateChecking) {
            updateStatus = s.get(UiStrings.Key.UPDATE_STATUS_CHECKING);
        } else if (st.updateCheckFailed) {
            updateStatus = s.get(UiStrings.Key.UPDATE_STATUS_FAILED);
            updateStatusTone = Tone.AMBER;
        } else if (st.updateCheckedAt > 0L) {
            updateStatus = s.get(UiStrings.Key.UPDATE_STATUS_CURRENT, in.appVersion, in.updateCheckedTime);
        } else {
            updateStatus = s.get(UiStrings.Key.UPDATE_STATUS_NEVER, in.appVersion);
        }
    }

    private static String updateErrorText(String code, UiStrings s) {
        switch (code) {
            case UpdateRules.DOWNLOAD_FAILED:
                return s.get(UiStrings.Key.UPDATE_ERROR_DOWNLOAD);
            case UpdateRules.NO_APK:
                return s.get(UiStrings.Key.UPDATE_ERROR_NO_APK);
            case UpdateRules.VERIFY_FAILED:
                return s.get(UiStrings.Key.UPDATE_ERROR_VERIFY);
            case UpdateRules.STORAGE_FULL:
                return s.get(UiStrings.Key.UPDATE_ERROR_STORAGE);
            case UpdateRules.DECLINED:
                return s.get(UiStrings.Key.UPDATE_ERROR_DECLINED);
            case UpdateRules.CANCELLED:
                return s.get(UiStrings.Key.UPDATE_ERROR_CANCELLED);
            default:
                return s.get(UiStrings.Key.UPDATE_ERROR_INSTALL);
        }
    }

    private void banner(Tone banner, boolean spinning, Tone indicator, Tone title) {
        this.bannerTone = banner;
        this.spinning = spinning;
        this.indicatorTone = indicator;
        this.titleTone = title;
    }

    private void statusButton(String label, boolean primary, Action run) {
        this.statusAction = label;
        this.statusPrimary = primary;
        this.statusRun = run;
    }

    private void webhook(boolean configured, boolean paused, boolean testing, String last, boolean lastOk, UiStrings s) {
        webhookBadge = s.get(!configured ? UiStrings.Key.WEBHOOK_BADGE_OFF
                : (paused ? UiStrings.Key.WEBHOOK_BADGE_PAUSED : UiStrings.Key.WEBHOOK_BADGE_ON));
        webhookBadgeTone = !configured ? Tone.DIM : (paused ? Tone.AMBER : Tone.GREEN);

        webhookLineTone = Tone.DIM;
        if (testing) {
            webhookLine = s.get(UiStrings.Key.WEBHOOK_STATUS_TESTING);
        } else if (!configured) {
            webhookLine = s.get(UiStrings.Key.WEBHOOK_STATUS_OFF);
        } else if (last.isEmpty()) {
            webhookLine = s.get(paused ? UiStrings.Key.WEBHOOK_STATUS_PAUSED_IDLE : UiStrings.Key.WEBHOOK_STATUS_ACTIVE_IDLE);
        } else {
            webhookLine = paused ? s.get(UiStrings.Key.WEBHOOK_STATUS_PAUSED_LAST, last) : last;
            webhookLineTone = lastOk ? Tone.GREEN : Tone.AMBER;
        }
        webhookTestEnabled = !testing;
    }

    private static String startErrorDesc(String err, UiStrings s) {
        String code = TsEvents.normalizeStartError(err);
        if (TsEvents.ERR_IPV6_UNAVAILABLE.equals(code)) {
            return s.get(UiStrings.Key.TS_STEP_START_ERROR_IPV6_DESC);
        }
        if (TsEvents.ERR_TIMEOUT.equals(code)) {
            return s.get(UiStrings.Key.TS_STEP_START_ERROR_TIMEOUT_DESC);
        }
        if (TsEvents.ERR_RESET_FAILED.equals(code)) {
            return s.get(UiStrings.Key.TS_STEP_START_ERROR_RESET_DESC);
        }
        return s.get(UiStrings.Key.TS_STEP_START_ERROR_DESC);
    }

    /** How long the certificate has been on its way, for a line that starts with prefix. */
    static String certWait(String prefix, long since, long elapsedNow) {
        return certWait(prefix, since, elapsedNow, UiStrings.english());
    }

    static String certWait(String prefix, long since, long elapsedNow, UiStrings s) {
        long sec = since > 0L ? Math.max(0L, (elapsedNow - since) / 1000L) : 0L;
        if (sec >= 60L) {
            return s.get(UiStrings.Key.CERT_WAIT_SLOW, prefix, sec);
        }
        return sec > 0L
                ? s.get(UiStrings.Key.CERT_WAIT_ELAPSED, prefix, sec)
                : s.get(UiStrings.Key.CERT_WAIT_INITIAL, prefix);
    }

    private static final int MAX_CERT_ERROR_CHARS = 140;

    static String certErrorDetail(String rawError, UiStrings s) {
        String clean = rawError == null ? "" : rawError.trim();
        if (clean.isEmpty()) return s.get(UiStrings.Key.CERT_ERROR_GENERIC);
        String lower = clean.toLowerCase(java.util.Locale.US);
        String hint;
        if (lower.contains("429") || lower.contains("too many requests")
                || lower.contains("ratelimited") || lower.contains("rate limit")) {
            hint = s.get(UiStrings.Key.CERT_ERROR_RATE_LIMIT);
        } else if (lower.contains("timeout") || lower.contains("deadline")
                || lower.contains("lookup") || lower.contains("no such host")
                || lower.contains("unreachable") || lower.contains("refused")
                || lower.contains("reset") || lower.contains("no route")
                || lower.contains("dial") || lower.contains("eof")) {
            hint = s.get(UiStrings.Key.CERT_ERROR_NETWORK);
        } else {
            hint = s.get(UiStrings.Key.CERT_ERROR_GENERIC);
        }
        String clipped = clean.length() > MAX_CERT_ERROR_CHARS
                ? clean.substring(0, MAX_CERT_ERROR_CHARS) + "…"
                : clean;
        return hint + "\n" + clipped;
    }
}
