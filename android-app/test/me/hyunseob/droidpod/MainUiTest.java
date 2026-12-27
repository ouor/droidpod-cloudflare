package me.hyunseob.droidpod;

import me.hyunseob.droidpod.browser.BrowserSessionManager;

/** What the main screen shows for a given state, worked out without a view. */
final class MainUiTest {
    private static final long NOW = 1_765_500_000L;

    static void run() {
        banner();
        tailscaleStep();
        setup();
        cards();
        updates();
        browser();
        connectionNames();
        localized();
        BridgeState.update(bs -> reset(bs));
    }

    private static void reset(BridgeState.Editor bs) {
        bs.funnelReady = false;
        bs.mcpUrl = "";
        bs.authUrl = "";
        bs.lastStatus = "Starting…";
        bs.setupError = "";
        bs.funnelHelpUrl = "";
        bs.tsStartError = "";
        bs.certProvisioning = false;
        bs.certProvisioningSince = 0L;
        bs.certError = "";
        bs.tsOnline = true;
        bs.tsKeyExpired = false;
        bs.tsKeyExpiryAt = 0L;
        bs.tsKeyExpiringSoon = false;
        bs.recentBackgroundKillNotice = "";
        bs.clientCount = -1;
        bs.ownerSessionCount = -1;
        bs.clientNames = "";
        bs.pairingLockedUntilElapsed = 0L;
        bs.webhookLast = "";
        bs.webhookLastOk = true;
        bs.updateLatest = "";
        bs.updateCheckedAt = 0L;
        bs.updateChecking = false;
        bs.updateCheckFailed = false;
        bs.updatePhase = UpdateRules.IDLE;
        bs.updatePercent = 0;
        bs.updateError = "";
    }

    /** A phone with every permission granted, in the state setup prepares. */
    private static MainUi.Inputs inputs(BridgeState.Edit setup) {
        MainUi.Inputs in = new MainUi.Inputs();
        in.st = BridgeState.update(bs -> {
            reset(bs);
            setup.apply(bs);
        });
        in.notifOk = true;
        in.accessOk = true;
        in.listenerOk = true;
        in.batteryOk = true;
        in.setupCompletedOnce = true;
        in.activeTab = MainUi.TAB_HOME;
        in.manualSetupStep = -1;
        in.sdk = 36;
        in.elapsedNow = 100_000L;
        in.nowSeconds = NOW;
        in.pairingCode = "123456";
        in.appVersion = "0.7.19";
        in.updateBlocker = "";
        in.updateCheckedTime = "noon";
        return in;
    }

    private static void connectionNames() {
        MainUi.Inputs in = inputs(bs -> {
            bs.funnelReady = true;
            bs.mcpUrl = "https://droidpod-1.green-fox.ts.net/mcp";
        });
        Check.eq("Device   droidpod-1\nTailnet  green-fox", MainUi.of(in).connectionNames,
                "show the issued name including any collision suffix");
        in.paused = true;
        Check.eq(null, MainUi.of(in).connectionNames, "hide setup names while paused");
        for (String url : new String[]{"", "https://p.ts.net/mcp", "https://p.t.ts.net:444/mcp",
                "https://p.t.ts.net/mcp?x", "https://p.t.ts.net.example.org/mcp"}) {
            MainUi ui = MainUi.of(inputs(bs -> { bs.funnelReady = true; bs.mcpUrl = url; }));
            Check.eq(null, ui.connectionNames, "do not shorten unsupported addresses");
            if (!url.isEmpty()) Check.eq(url, ui.urlText, "keep the full address");
        }
    }

    private static void browser() {
        MainUi.Inputs in = inputs(bs -> { });
        MainUi ui = MainUi.of(in);
        Check.eq("Not in use", ui.browserStatus, "a browser that was never used");
        Check.that(ui.browserSupported && ui.browserOn && !ui.browserCanStop && !ui.browserCanClear,
                "has nothing to stop or to clear");
        in.browserUsed = true;
        ui = MainUi.of(in);
        Check.that(ui.browserStatus.contains("sign-ins") && ui.browserCanClear && !ui.browserCanStop,
                "what an agent left can be cleared");
        in.browserLocked = true;
        ui = MainUi.of(in);
        Check.that(ui.browserStatus.contains("owner session") && ui.browserCanStop && ui.browserStatusTone == MainUi.Tone.AMBER, "a locked one says so");

        for (BrowserSessionManager.State state : BrowserSessionManager.State.values()) {
            if (state == BrowserSessionManager.State.IDLE) continue;
            in.browserState = state;
            ui = MainUi.of(in);
            Check.that(ui.browserCanStop && ui.browserCanClear, state + " can be stopped and cleared");
        }
        in.browserState = BrowserSessionManager.State.READY;
        Check.eq("An agent is using it", MainUi.of(in).browserStatus, "an agent at work");
        in.browserState = BrowserSessionManager.State.OWNER;
        Check.that(MainUi.of(in).browserStatus.startsWith("You have control"), "the owner's turn");

        in.browserState = BrowserSessionManager.State.IDLE;
        in.browserOn = false;
        in.browserReason = "disabled_by_owner";
        ui = MainUi.of(in);
        Check.that(!ui.browserOn && ui.browserStatus.startsWith("Off") && ui.browserCanClear, "off, and still to be cleared");
        in.browserOn = true;
        in.browserReason = "engine_failed";
        Check.that(MainUi.of(in).browserStatus.contains("Restart"), "an engine that does not start");
        in.sdk = 28;
        in.browserReason = "android_version";
        ui = MainUi.of(in);
        Check.that(!ui.browserSupported && !ui.browserOn && !ui.browserCanStop && !ui.browserCanClear,
                "Android 9 has none, whatever the switch was");
    }

    private static void banner() {
        MainUi.Inputs in = inputs(bs -> {
            bs.funnelReady = true;
            bs.clientCount = 2;
        });
        MainUi ui = MainUi.of(in);
        Check.eq("Live · Public Funnel", ui.statusTitle, "a live server says so");
        Check.eq("2 clients · TLS active", ui.statusDetail, "with the clients counted");
        Check.eq(MainUi.Tone.GREEN, ui.bannerTone, "in green");
        Check.eq("Pause", ui.statusAction, "and offers to pause");
        Check.that(!ui.statusPrimary && ui.statusRun.act == MainUi.Act.PAUSE, "as a quiet button");

        in.paused = true;
        ui = MainUi.of(in);
        Check.eq("Paused", ui.statusTitle, "a paused server says so even while live");
        Check.that(ui.statusPrimary && "Resume".equals(ui.statusAction), "and puts Resume forward");
        Check.eq(MainUi.Act.RESUME, ui.statusRun.act, "only the Resume button resumes");

        in = inputs(bs -> {
            bs.funnelReady = true;
            bs.tsOnline = false;
        });
        ui = MainUi.of(in);
        Check.eq("Reconnecting…", ui.statusTitle, "an outage while live reads as reconnecting");
        Check.that(ui.spinning && ui.bannerTone == MainUi.Tone.AMBER, "with a spinner on amber");

        in = inputs(bs -> {
            bs.authUrl = "https://login.tailscale.com/a/1";
            bs.tsKeyExpired = true;
        });
        in.paused = true;
        ui = MainUi.of(in);
        Check.eq("Tailscale key expired", ui.statusTitle, "a needed sign-in wins over the pause");
        Check.eq(MainUi.Act.OPEN_TAILSCALE, ui.statusRun.act, "and its button opens the sign-in link");
        Check.eq("https://login.tailscale.com/a/1", ui.statusRun.url, "as tsfunnel gave it");

        in = inputs(bs -> {
            bs.certProvisioning = true;
            bs.certProvisioningSince = 30_000L;
        });
        ui = MainUi.of(in);
        Check.eq("Tailscale connected · Let's Encrypt (still working · 70s)", ui.statusDetail,
                "a slow certificate shows how long it has taken");
        Check.eq("Let's Encrypt (usually 20–45s)…", MainUi.certWait("Let's Encrypt", 0L, 5000L),
                "one that has not started counting shows the usual time");
        Check.eq("Let's Encrypt (usually 20–45s · 12s)", MainUi.certWait("Let's Encrypt", 1000L, 13_500L),
                "one under a minute shows both");

        in = inputs(bs -> {
            bs.certProvisioning = true;
            bs.certProvisioningSince = 30_000L;
            bs.certError = "acme.GetReg: lookup acme-v02.api.letsencrypt.org: i/o timeout";
        });
        ui = MainUi.of(in);
        Check.eq("Retrying HTTPS certificate…", ui.statusTitle, "a cert failure says it is retrying");
        Check.eq(MainUi.Tone.AMBER, ui.bannerTone, "in amber so the user notices");
        Check.that(ui.statusDetail.startsWith("Could not reach Let's Encrypt."),
                "network/DNS cert failure gives cellular/DNS guidance");
        Check.that(ui.statusDetail.contains("lookup acme-v02.api.letsencrypt.org: i/o timeout"),
                "and surfaces the concise root error");
        Check.eq(ui.statusDetail, ui.tsSubProgress, "and shows it in the setup step too");

        in = inputs(bs -> {
            bs.certProvisioning = true;
            bs.certError = "429 urn:ietf:params:acme:error:rateLimited: too many requests";
        });
        ui = MainUi.of(in);
        Check.that(ui.statusDetail.startsWith("Let's Encrypt rate limit reached."),
                "rate limit error shows rate-limit guidance");
    }

    private static void tailscaleStep() {
        MainUi ui = MainUi.of(inputs(bs -> bs.setupError = "Funnel is off"));
        Check.eq(MainUi.TODO, ui.tsState, "a setup error leaves the Tailscale step to do");
        Check.eq("Open Funnel Settings", ui.tsAction, "pointing at the Funnel settings");
        Check.eq(MainUi.DNS_SETTINGS_URL, ui.tsRun.url, "at the DNS page when control gave no link");
        Check.eq("Funnel setup required", ui.statusTitle, "and the banner names Funnel");

        MainUi.Inputs in = inputs(bs -> {
            bs.setupError = "HTTPS is off";
            bs.funnelHelpUrl = "https://login.tailscale.com/f/1";
        });
        ui = MainUi.of(in);
        Check.eq("https://login.tailscale.com/f/1", ui.tsRun.url, "control's own link is used when there is one");
        Check.that(ui.tsDesc.startsWith("HTTPS certificates are off."), "an HTTPS error is explained as one");

        in.tailnetOnly = true;
        ui = MainUi.of(in);
        Check.eq("Tailscale (Tailnet only)", ui.tsTitle, "Tailnet Only mode names the step for it");
        Check.eq(MainUi.Act.OPEN_WEB, ui.tsRun.act, "and opens the DNS settings");
        Check.eq("HTTPS setup required", ui.statusTitle, "under a banner that names HTTPS");

        ui = MainUi.of(inputs(bs -> bs.mcpUrl = "https://p.ts.net/mcp"));
        Check.eq(MainUi.WAITING, ui.tsState, "with a link but no listener the step waits");
        Check.eq("Opening Tailscale Funnel…", ui.tsSubProgress, "on Funnel");
        Check.eq("Tailscale connected", ui.tsSubDone, "after the connection");

        ui = MainUi.of(inputs(bs -> bs.tsStartError = TsEvents.ERR_IPV6_UNAVAILABLE));
        Check.eq(MainUi.TODO, ui.tsState, "an IPv6 startup failure leaves the Tailscale step actionable");
        Check.that(ui.tsDesc.contains("IPv6"), "and explains the IPv6 recovery options");
        Check.eq(MainUi.Act.OPEN_SETTINGS, ui.tsRun.act, "pointing to Network Settings");
        Check.eq("Tailscale sign-in error", ui.statusTitle, "and the Home banner reports the sign-in error");

        ui = MainUi.of(inputs(bs -> bs.tsStartError = TsEvents.ERR_TIMEOUT));
        Check.eq(MainUi.TODO, ui.tsState, "a timeout startup failure is actionable");
        Check.that(ui.tsDesc.contains("timed out"), "and explains the timeout");

        ui = MainUi.of(inputs(bs -> bs.tsStartError = TsEvents.ERR_RESET_FAILED));
        Check.eq(MainUi.TODO, ui.tsState, "a failed node reset is actionable");
        Check.that(ui.tsDesc.contains("Could not clear"), "and explains the reset failure");

        ui = MainUi.of(inputs(bs -> bs.tsStartError = "raw-secret-should-not-echo"));
        Check.eq(MainUi.TODO, ui.tsState, "a generic startup failure is also actionable");
        Check.that(!ui.tsDesc.contains("raw-secret"), "never echoing raw backend error text");
    }

    private static void setup() {
        MainUi.Inputs in = inputs(bs -> { });
        in.setupCompletedOnce = false;
        in.accessOk = false;
        in.listenerOk = false;
        MainUi ui = MainUi.of(in);
        Check.that(ui.showFirstRunSetup && !ui.markSetupCompleted, "an unfinished first run shows the setup");
        Check.that(!ui.canSkipSetup, "cannot skip before Tailscale is live");
        Check.eq(1, ui.activeSetupIdx, "opened at the first step still to do");
        Check.that(ui.needRestricted, "with the restricted-settings help on Android 13 and later");
        Check.eq("Setup incomplete · 2/5 ready", ui.warningText, "the Home warning counts ready checks");
        Check.eq(2, ui.missingChecks.size(), "and lists every missing permission");
        Check.eq("Accessibility service", ui.missingChecks.get(0).label, "first missing item");
        Check.eq("Notification access", ui.missingChecks.get(1).label, "second missing item");
        Check.eq(MainUi.Act.SHOW_CHECKS, ui.warningRun.act, "with a way to the checks");

        in.manualSetupStep = 2;
        Check.eq(2, MainUi.of(in).activeSetupIdx, "a step unfolded by hand stays open while it is to do");
        in.manualSetupStep = 0;
        Check.eq(1, MainUi.of(in).activeSetupIdx, "but not once it is done");
        in.sdk = 32;
        Check.that(!MainUi.of(in).needRestricted, "before Android 13 there is no restricted-settings help");

        in = inputs(bs -> bs.funnelReady = true);
        in.accessOk = false;
        in.accessUnbound = true;
        ui = MainUi.of(in);
        Check.eq("Accessibility disconnected", ui.missingChecks.get(0).label, "distinguish a lost connection");
        Check.eq(MainUi.Act.OPEN_ACCESSIBILITY, ui.missingChecks.get(0).run.act, "owner can check the switch");
        Check.that(!ui.needRestricted, "no restricted-settings hint for an enabled service");

        in = inputs(bs -> bs.funnelReady = true);
        in.listenerOk = false;
        in.listenerGranted = true;
        ui = MainUi.of(in);
        Check.eq("Setup incomplete · 4/5 ready", ui.warningText, "a listener that is not connected is not ready");
        Check.eq("Notification access not connected", ui.missingChecks.get(0).label, "and is named as not connected");
        Check.that(!ui.needRestricted, "access is granted already, so there is no restricted-settings help");
        in.listenerGranted = false;
        ui = MainUi.of(in);
        Check.eq("Notification access", ui.missingChecks.get(0).label, "unlike access that is off");
        Check.that(ui.needRestricted, "which may need the restricted-settings help");

        in = inputs(bs -> bs.funnelReady = true);
        in.setupCompletedOnce = false;
        in.manualSetupStep = 3;
        ui = MainUi.of(in);
        Check.that(ui.markSetupCompleted && !ui.showFirstRunSetup, "five of five completes the setup");
        Check.eq(-1, ui.manualSetupStep, "and folds the step that was open");
        Check.eq("5/5 ready · Show", ui.checksSummary, "with the checks folded away");

        in.batteryOk = false;
        ui = MainUi.of(in);
        Check.that(!ui.markSetupCompleted && ui.showFirstRunSetup,
                "a live server does not skip first-run setup while permissions are still missing");
        Check.that(ui.canSkipSetup, "but offers an opt-in escape hatch once Tailscale is live");
        Check.eq(3, ui.manualSetupStep, "and leaves the open step alone");
        Check.eq("4/5 ready · Hide", ui.checksSummary, "with the checks shown");
    }

    private static void cards() {
        MainUi.Inputs in = inputs(bs -> {
            bs.pairingLockedUntilElapsed = 100_000L + 61_000L;
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 3 * 86400L;
            bs.clientCount = 1;
            bs.clientNames = "Claude";
            bs.webhookLast = "Delivered";
            bs.webhookLastOk = false;
        });
        in.webhookConfigured = true;
        MainUi ui = MainUi.of(in);
        Check.eq("123 456", ui.codeText, "the pairing code is shown in two halves");
        Check.eq("Pairing is locked for 2 minutes after wrong codes. If that was not you, someone else is guessing.",
                ui.pairingLockText, "a lock shows the minutes left, rounded up");
        Check.eq("Tailscale key expires in 3 days. Disable key expiry in the admin console.", ui.warningText,
                "a key about to expire warns with the days left");
        Check.eq(MainUi.MACHINES_SETTINGS_URL, ui.warningRun.url, "and links the machines page");
        Check.eq("1 connected · Claude", ui.clientsText, "clients are counted and named");
        Check.that(ui.canRevoke && !ui.hasUrl, "they can be revoked; there is no address to copy yet");
        Check.eq("On", ui.webhookBadge, "a configured webhook is on");
        Check.that("Delivered".equals(ui.webhookLine) && ui.webhookLineTone == MainUi.Tone.AMBER,
                "and a failed delivery shows in amber");

        in.paused = true;
        in.webhookTesting = true;
        ui = MainUi.of(in);
        Check.eq("Paused", ui.webhookBadge, "a pause shows on the webhook badge");
        Check.that("Sending test…".equals(ui.webhookLine) && !ui.webhookTestEnabled, "a running test holds the button");

        in = inputs(bs -> bs.pairingLockedUntilElapsed = 100_000L + 30_000L);
        ui = MainUi.of(in);
        Check.that(ui.pairingLockText.startsWith("Pairing is locked for less than a minute"), "a short lock says so");
        Check.eq("Off", ui.webhookBadge, "no webhook is off");
        in.elapsedNow = 200_000L;
        Check.eq(null, MainUi.of(in).pairingLockText, "a lock that has run out is not shown");

        // A browser signed in to the owner pages is access too: Revoke All signs it out.
        in = inputs(bs -> {
            bs.clientCount = 0;
            bs.ownerSessionCount = 1;
        });
        ui = MainUi.of(in);
        Check.that(ui.canRevoke, "an owner browser alone still offers Revoke All");
        Check.eq("None paired yet\nBrowsers signed in to Take Control: 1", ui.clientsText,
                "and the owner browsers are counted");
        Check.that(ui.st == in.st, "the pass keeps the one state it was computed from");
        in = inputs(bs -> {
            bs.clientCount = 0;
            bs.ownerSessionCount = 0;
        });
        Check.that(!MainUi.of(in).canRevoke, "nobody with access: nothing to revoke");
        in = inputs(bs -> bs.ownerSessionCount = -1);
        Check.that(!MainUi.of(in).canRevoke, "unknown counts offer nothing either");
    }

    private static void updates() {
        MainUi ui = MainUi.of(inputs(bs -> { }));
        Check.that(!ui.updateVisible, "no new version: no card on Home");
        Check.eq("This phone has 0.7.19. No check yet.", ui.updateStatus, "before the first check");
        Check.eq(MainUi.Act.CHECK_UPDATE, ui.updateStatusRun.act, "which the owner can start");
        ui = MainUi.of(inputs(bs -> bs.updateChecking = true));
        Check.eq(null, ui.updateStatusRun, "one check at a time");
        ui = MainUi.of(inputs(bs -> bs.updateCheckedAt = 1L));
        Check.eq("0.7.19 is the latest version. Checked noon.", ui.updateStatus, "nothing newer");
        ui = MainUi.of(inputs(bs -> { bs.updateCheckedAt = 1L; bs.updateCheckFailed = true; }));
        Check.eq(MainUi.Tone.AMBER, ui.updateStatusTone, "a failed check does not pass for an answer");

        ui = MainUi.of(inputs(bs -> bs.updateLatest = "0.8.0"));
        Check.that(ui.updateVisible, "a new version is shown on Home");
        Check.eq("DroidPod 0.8.0 is available", ui.updateTitle, "by its number");
        Check.eq(MainUi.Act.START_UPDATE, ui.updateRun.act, "with a button that installs it");
        Check.eq(MainUi.Act.START_UPDATE, ui.updateStatusRun.act, "in Settings too");

        ui = MainUi.of(inputs(bs -> {
            bs.updateLatest = "0.8.0";
            bs.updatePhase = UpdateRules.DOWNLOADING;
            bs.updatePercent = 42;
        }));
        Check.eq("Downloading… 42%", ui.updateDetail, "progress");
        Check.eq(null, ui.updateRun, "nothing to tap while it runs");
        Check.eq(null, ui.updateStatusRun, "in Settings neither");
        ui = MainUi.of(inputs(bs -> { bs.updateLatest = "0.8.0"; bs.updatePhase = UpdateRules.CONFIRM; }));
        Check.eq(MainUi.Act.CONTINUE_UPDATE, ui.updateRun.act, "Android's question can be brought back");

        for (String code : new String[] {UpdateRules.DOWNLOAD_FAILED, UpdateRules.NO_APK, UpdateRules.VERIFY_FAILED,
                UpdateRules.STORAGE_FULL, UpdateRules.DECLINED, UpdateRules.CANCELLED, UpdateRules.INSTALL_FAILED}) {
            ui = MainUi.of(inputs(bs -> { bs.updateLatest = "0.8.0"; bs.updateError = code; }));
            Check.eq(MainUi.Tone.AMBER, ui.updateDetailTone, code + " stands out");
            Check.eq("Try again", ui.updateAction, code + " can be tried again");
        }

        MainUi.Inputs in = inputs(bs -> bs.updateLatest = "0.8.0");
        in.updateBlocker = UpdateRules.PERMISSION_MISSING;
        ui = MainUi.of(in);
        Check.that(ui.updatePermissionMissing, "Settings offers the missing permission");
        Check.eq(MainUi.Act.START_UPDATE, ui.updateRun.act, "and Update asks for it");
        in.updateBlocker = UpdateRules.NOT_OFFICIAL;
        ui = MainUi.of(in);
        Check.that(!ui.updatePermissionMissing, "a copy that cannot update needs no permission");
        Check.eq(MainUi.Act.OPEN_WEB, ui.updateRun.act, "only the release page is offered");
        Check.eq("https://github.com/HyunSeob/droidpod/releases/latest", ui.updateRun.url, "which is a fixed address");
    }

    private static void localized() {
        java.io.File koFile = new java.io.File(UiStrings.XmlLoader.locateResDir(), "values-ko/strings.xml");
        UiStrings ko = UiStrings.XmlLoader.load(koFile, UiStrings.english());

        MainUi.Inputs in = inputs(bs -> {
            bs.funnelReady = true;
            bs.clientCount = 2;
            bs.mcpUrl = "https://droidpod.green-fox.ts.net/mcp";
        });
        in.strings = ko;
        MainUi ui = MainUi.of(in);
        Check.eq("실행 중 · Public Funnel", ui.statusTitle, "Korean banner title renders from strings.xml");
        Check.eq("클라이언트 2개 · TLS 활성", ui.statusDetail, "Korean plurals and formatting work");
        Check.eq("일시정지", ui.statusAction, "Korean action label");
        Check.eq("기기     droidpod\nTailnet  green-fox", ui.connectionNames, "quoted spacing is preserved in Korean");

        // Background kill notices stay English in BridgeState (for MCP phone_status)
        // and are localized only when rendered in the UI or notifications.
        MainUi.Inputs bgIn = inputs(bs -> {
            bs.funnelReady = true;
            bs.recentBackgroundKillNotice = BridgeState.BG_KILL_LOW_MEMORY;
        });
        bgIn.strings = ko;
        Check.eq("메모리 부족으로 Android가 DroidPod를 중지했습니다. 배터리 사용을 제한 없음으로 유지하세요.",
                MainUi.of(bgIn).warningText, "Korean UI localizes standard background-kill notice");
        Check.eq(BridgeState.BG_KILL_LOW_MEMORY,
                StatusIssues.collect(bgIn.st, true, true, true, true, true, true, NOW).get(0).userAction,
                "phone_status issue keeps English text regardless of UI locale");

        Alerts.Alert alert = Alerts.pick(BridgeState.update(bs -> {
            reset(bs);
            bs.tsKeyExpiringSoon = true;
            bs.tsKeyExpiryAt = NOW + 3 * 86400L;
        }), true, true, NOW, ko);
        Check.eq("Tailscale 키 곧 만료", alert.title, "Korean alert title");
        Check.eq("3일 후 만료됩니다. Tailscale 관리 콘솔에서 키 만료를 해제하세요.", alert.body, "Korean alert plural body");
    }
}
