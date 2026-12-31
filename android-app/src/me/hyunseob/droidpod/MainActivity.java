package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.MainUi.DONE;
import static me.hyunseob.droidpod.MainUi.TAB_HOME;
import static me.hyunseob.droidpod.MainUi.TAB_SETTINGS;
import static me.hyunseob.droidpod.MainUi.TODO;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine;

public class MainActivity extends Activity {
    private static final String TAG = "DroidPod";
    // Palette tokens shared with tsfunnel/authorize.go (Canon utility standard).
    private static final int BG = 0xFF141619;
    private static final int SURFACE = 0xFF1C2026;
    private static final int SURFACE_ALT = 0xFF1E2227;
    private static final int STROKE = 0xFF2A3038;
    private static final int BUTTON = 0xFF262C34;
    private static final int BUTTON_STROKE = 0xFF353D47;
    private static final int TEXT = 0xFFF1F3F5;
    private static final int TEXT_DIM = 0xFF9AA4B0;
    private static final int HINT = 0xFF8B96A3;

    private static final int GREEN = 0xFF3FB950;
    private static final int GREEN_TEXT = 0xFF56D364;
    private static final int GREEN_PRIMARY = 0xFF1F7A31;
    private static final int GREEN_SURFACE = 0xFF16281E;
    private static final int GREEN_STROKE = 0xFF274835;

    private static final int AMBER = 0xFFD29922;
    private static final int AMBER_TEXT = 0xFFF0B072;
    private static final int AMBER_SURFACE = 0xFF292014;
    private static final int AMBER_STROKE = 0xFF543D1D;

    private static final int BLUE = 0xFF6CB6FF;
    private static final int RED = 0xFFF87171;
    private static final int GRAY = 0xFF8B949E;

    /** Caps content width on tablets and landscape screens so cards and labels stay balanced. */
    private static final int MAX_CONTENT_DP = 600;

    private static final int REQ_NOTIFICATIONS = 1001;
    private static final int REQ_LEGACY_SCREENSHOT = 1002;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int refreshTick;
    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            // The client count lives in tsfunnel; ask for it every few seconds.
            if (refreshTick++ % 3 == 0) ControlClient.pollControl(MainActivity.this);
            updateUi();
            handler.postDelayed(this, 1000);
        }
    };

    private int activeTab = TAB_HOME;
    private boolean checksExpanded = false;
    private int manualSetupStep = -1;
    private OnBackInvokedCallback backCallback;
    private boolean backCallbackRegistered = false;

    // Navigation & top-level containers
    private ScrollView scroll;
    private LinearLayout contentColumn;
    private int keyboardHeight;
    private TextView tabHomeBtn;
    private TextView tabSettingsBtn;
    private LinearLayout setupContainer;
    private LinearLayout homeContainer;
    private LinearLayout settingsContainer;

    // First-run Setup views
    private TextView setupProgressText;
    private View setupRestrictedBox;
    private SetupStep[] setupSteps;
    private TextView tailnetSwitchHint;
    private TextView setupSkipLink;

    // Home views
    private LinearLayout statusBanner;
    private View statusDot;
    private ProgressBar statusSpinner;
    private TextView statusTitle;
    private TextView statusDetail;
    private Button statusActionBtn;
    private MainUi.Action statusButtonAction;
    private Button endTakeControl;
    private LinearLayout warningBanner;
    private TextView warningText;
    private Button warningActionBtn;
    private LinearLayout warningChecksList;
    private String lastMissingChecksSignature = "";
    private LinearLayout updateCard;
    private TextView updateTitle;
    private TextView updateDetail;
    private Button updateButton;
    private TextView codeText;
    private TextView copyCodeLink;
    private TextView regenCodeLink;
    private LinearLayout pairingLockBox;
    private TextView pairingLockText;
    private TextView pairingUnlockLink;
    private TextView urlText;
    private TextView connectionNames;
    private TextView copyUrlLink;
    private TextView shareUrlLink;
    private LinearLayout agentGuide;
    private TextView agentHint;
    private Button setupPromptButton;
    private Button firstPromptButton;
    private TextView clientsText;
    private TextView activityText;
    private Button revokeButton;
    private LinearLayout clientsListBox;
    private String lastClientsSignature = "";
    private final Set<String> revokingClientIds = new HashSet<>();
    private Switch guardSwitch;
    private TextView guardAppsText;
    private Switch overlaySwitch;
    private Button legacyScreenshotButton;
    private long legacyConsentGen;

    // Settings views
    private TextView modeFunnelSeg;
    private TextView modeTailnetSeg;
    private EditText hostInput;
    /** The confirmation for settings that arrived by intent, while it is showing. */
    private AlertDialog pendingSetupDialog;
    /** The activity log, or the question before it is cleared. */
    private AlertDialog activityDialog;
    private AlertDialog diagnosticsDialog;
    private TextView diagnosticsReport;
    private String diagnosticsText;
    private Button checkFunnel;
    private boolean checkingFunnel;
    /** The list of protected apps, while it is showing. */
    private AlertDialog guardAppsDialog;
    private TextView webhookBadge;
    private EditText webhookUrlInput;
    private EditText webhookSecretInput;
    private EditText webhookPackagesInput;
    private Button webhookTestButton;
    private TextView webhookStatus;
    private boolean webhookTesting;
    private TextView checksSummaryText;
    private LinearLayout checksListBox;
    private View settingsRestrictedBox;
    private SetupStep[] settingsSteps;
    private TextView stopScripts;
    private LinearLayout scriptsListBox;
    private TextView scriptsEmpty;
    private String lastScriptsSignature = "";
    private View browserStatusRow;
    private TextView browserStatus;
    private Button browserStop;
    private Button browserOpen, homeBrowserOpen;
    private Switch browserShow;
    private View browserDataRow;
    private Button browserClear;
    private TextView updateStatus;
    private Button updateStatusButton;
    private View updatePermissionRow;
    /** Says why Android's "install unknown apps" screen comes next. */
    private AlertDialog updatePermissionDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(new ColorDrawable(BG));
        // The recents thumbnail would show the pairing code to anything that
        // can capture the screen while the app switcher is open.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false);
        else if (Build.VERSION.SDK_INT >= 30) secure(getWindow());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        root.addView(contentColumn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // targetSdk 35+ draws edge to edge. Pad the ScrollView for top/side bars
        // and extend bottom padding for gesture bar & IME keyboard.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = i.left;
                t = i.top;
                r = i.right;
                b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, 0);
            root.setPadding(dp(20), dp(16), dp(20), dp(32) + b);
            keyboardHeight = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.ime()).bottom : (b > dp(160) ? b : 0);
            applyContentMaxWidth(root);
            revealFocusedField();
            return insets;
        });
        root.setPadding(dp(20), dp(16), dp(20), dp(32));
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol)) applyContentMaxWidth(root);
        });

        contentColumn.addView(buildTopBar());
        endTakeControl = button(getString(R.string.take_control_end), false);
        endTakeControl.setOnClickListener(v -> askDanger(new AlertDialog.Builder(this)
                .setTitle(R.string.take_control_end)
                .setMessage(R.string.take_control_confirm)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.take_control_release, (dialog, which) -> releaseTakeControl())));
        contentColumn.addView(endTakeControl, topMargin(12));

        setupContainer = buildSetupView();
        homeContainer = buildHomeView();
        settingsContainer = buildSettingsView();

        contentColumn.addView(setupContainer, topMargin(18));
        contentColumn.addView(homeContainer, topMargin(18));
        contentColumn.addView(settingsContainer, topMargin(18));

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> selectTab(TAB_HOME);
        }

        setContentView(scroll);
        handleIncomingIntent(getIntent());
        BridgeService.ensureStarted(this);
        updateUi();
    }

    /**
     * Keeps a window out of the recents thumbnail on Android 11 and 12, which
     * have no setRecentsScreenshotEnabled but do let a remote client take a
     * screenshot. It also stops the owner's own screenshots of it.
     */
    private static void secure(Window w) {
        w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    @Override
    protected void onDestroy() {
        // A consent dialog that dies with this activity must not leave the
        // pending flag stuck (a configuration change keeps the dialog, and
        // its result, alive — only a real finish cancels).
        if (isFinishing()) LegacyScreenCapture.cancelConsent(legacyConsentGen);
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();
        if (activityDialog != null) activityDialog.dismiss();
        if (diagnosticsDialog != null) diagnosticsDialog.dismiss();
        if (guardAppsDialog != null) guardAppsDialog.dismiss();
        if (updatePermissionDialog != null) updatePermissionDialog.dismiss();
        super.onDestroy();
        syncBackCallback(false);
    }

    private void syncBackCallback(boolean intercept) {
        if (Build.VERSION.SDK_INT < 33 || backCallback == null) return;
        if (intercept && !backCallbackRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            backCallbackRegistered = true;
        } else if (!intercept && backCallbackRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallbackRegistered = false;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (activeTab == TAB_SETTINGS) {
            selectTab(TAB_HOME);
            return;
        }
        super.onBackPressed();
    }

    // ---- Top bar ----------------------------------------------------------

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(48));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(30), dp(30));
        ilp.rightMargin = dp(10);
        bar.addView(icon, ilp);

        TextView title = text(getString(R.string.app_name), 20, TEXT, true);
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setCornerRadius(dp(10));
        segBg.setColor(SURFACE_ALT);
        segBg.setStroke(dp(1), STROKE);
        seg.setBackground(segBg);

        tabHomeBtn = segTab(getString(R.string.tab_home));
        tabHomeBtn.setOnClickListener(v -> selectTab(TAB_HOME));
        tabSettingsBtn = segTab(getString(R.string.tab_settings));
        tabSettingsBtn.setOnClickListener(v -> selectTab(TAB_SETTINGS));

        seg.addView(tabHomeBtn);
        LinearLayout.LayoutParams slp = wrap();
        slp.leftMargin = dp(2);
        seg.addView(tabSettingsBtn, slp);
        bar.addView(seg, wrap());
        return bar;
    }

    private TextView segTab(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(38));
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        return t;
    }

    private void selectTab(int tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        syncBackCallback(activeTab == TAB_SETTINGS);
        scroll.scrollTo(0, 0);
        updateUi();
    }

    // ---- First-Run Setup View --------------------------------------------

    private LinearLayout buildSetupView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text(getString(R.string.setup_title), 18, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        setupProgressText = text("", 13, TEXT_DIM, true);
        header.addView(setupProgressText, wrap());
        container.addView(header);

        TextView intro = text(getString(R.string.setup_intro),
                13, TEXT_DIM, false);
        intro.setLineSpacing(dp(2), 1f);
        container.addView(intro, topMargin(4));

        setupRestrictedBox = buildRestrictedHint();
        container.addView(setupRestrictedBox, topMargin(14));

        String[] titles = {
            getString(R.string.setup_step_notifications_initial),
            getString(R.string.setup_step_accessibility_initial),
            getString(R.string.setup_step_notification_access_initial),
            getString(R.string.setup_step_battery_initial),
            getString(R.string.setup_step_tailscale_initial)
        };
        setupSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            final int idx = i;
            setupSteps[i] = new SetupStep(i + 1, titles[i], () -> {
                manualSetupStep = (manualSetupStep == idx) ? -1 : idx;
                updateUi();
            });
            container.addView(setupSteps[i].view, topMargin(10));
        }

        tailnetSwitchHint = text(getString(R.string.setup_tailnet_switch_hint),
                12, BLUE, true);
        tailnetSwitchHint.setPadding(dp(16), dp(12), dp(16), dp(12));
        tailnetSwitchHint.setMinHeight(dp(48));
        tailnetSwitchHint.setGravity(Gravity.CENTER_VERTICAL);
        tailnetSwitchHint.setOnClickListener(v -> selectTab(TAB_SETTINGS));
        container.addView(tailnetSwitchHint, topMargin(6));

        setupSkipLink = text(getString(R.string.setup_continue_without_all), 12, BLUE, true);
        setupSkipLink.setPadding(dp(16), dp(12), dp(16), dp(12));
        setupSkipLink.setMinHeight(dp(48));
        setupSkipLink.setGravity(Gravity.CENTER_VERTICAL);
        setupSkipLink.setOnClickListener(v -> {
            getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(Prefs.KEY_SETUP_COMPLETED, true).apply();
            manualSetupStep = -1;
            updateUi();
        });
        setupSkipLink.setVisibility(View.GONE);
        container.addView(setupSkipLink, topMargin(2));

        return container;
    }

    private void applyContentMaxWidth(View parent) {
        int available = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
        if (available <= 0) {
            available = getResources().getDisplayMetrics().widthPixels - dp(40);
        }
        int target = Math.min(available, dp(MAX_CONTENT_DP));
        ViewGroup.LayoutParams lp = contentColumn.getLayoutParams();
        if (lp != null && lp.width != target) {
            lp.width = target;
            contentColumn.setLayoutParams(lp);
        }
    }

    // ---- Home View (Live / Paused Dashboard) -----------------------------

    private LinearLayout buildHomeView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Status Hero Banner
        statusBanner = new LinearLayout(this);
        statusBanner.setOrientation(LinearLayout.HORIZONTAL);
        statusBanner.setGravity(Gravity.CENTER_VERTICAL);
        statusBanner.setPadding(dp(18), dp(16), dp(18), dp(16));

        LinearLayout statusCol = new LinearLayout(this);
        statusCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(GREEN_TEXT);
        statusDot.setBackground(dotBg);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dlp.rightMargin = dp(8);
        titleRow.addView(statusDot, dlp);

        statusSpinner = makeSpinner(GREEN_TEXT);
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(dp(15), dp(15));
        splp.rightMargin = dp(8);
        statusSpinner.setVisibility(View.GONE);
        titleRow.addView(statusSpinner, splp);

        statusTitle = text("", 16, GREEN_TEXT, true);
        titleRow.addView(statusTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusDetail = text("", 13, TEXT_DIM, false);
        statusDetail.setLineSpacing(dp(2), 1f);
        statusCol.addView(titleRow);
        statusCol.addView(statusDetail, topMargin(3));

        statusBanner.addView(statusCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        container.addView(statusBanner);
        homeBrowserOpen = browserButton(true);
        container.addView(homeBrowserOpen, topMargin(12));

        // 2) Inline Warning / Persistent Setup Checklist Banner (shown when permissions drop, key nears expiry, or OS killed app)
        warningBanner = new LinearLayout(this);
        warningBanner.setOrientation(LinearLayout.VERTICAL);
        warningBanner.setPadding(dp(16), dp(12), dp(14), dp(12));
        GradientDrawable wbg = new GradientDrawable();
        wbg.setCornerRadius(dp(12));
        wbg.setColor(AMBER_SURFACE);
        wbg.setStroke(dp(1), AMBER_STROKE);
        warningBanner.setBackground(wbg);

        LinearLayout warningHeader = new LinearLayout(this);
        warningHeader.setOrientation(LinearLayout.HORIZONTAL);
        warningHeader.setGravity(Gravity.CENTER_VERTICAL);

        warningText = text("", 13, AMBER_TEXT, true);
        warningText.setLineSpacing(dp(2), 1f);
        warningActionBtn = button(getString(R.string.action_checks), false);
        warningActionBtn.setOnClickListener(v -> {
            checksExpanded = true;
            selectTab(TAB_SETTINGS);
        });
        warningHeader.addView(warningText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams flp = wrap();
        flp.leftMargin = dp(10);
        warningHeader.addView(warningActionBtn, flp);
        warningBanner.addView(warningHeader);

        warningChecksList = new LinearLayout(this);
        warningChecksList.setOrientation(LinearLayout.VERTICAL);
        warningChecksList.setVisibility(View.GONE);
        warningBanner.addView(warningChecksList, topMargin(8));
        container.addView(warningBanner, topMargin(12));

        // Shown only while there is a newer release.
        updateCard = card();
        updateTitle = text("", 14, TEXT, true);
        updateDetail = text("", 12, TEXT_DIM, false);
        updateDetail.setLineSpacing(dp(2), 1f);
        updateButton = button(getString(R.string.action_update), true);
        LinearLayout updateCol = new LinearLayout(this);
        updateCol.setOrientation(LinearLayout.VERTICAL);
        updateCol.addView(updateTitle);
        updateCol.addView(updateDetail, topMargin(2));
        LinearLayout updateRow = new LinearLayout(this);
        updateRow.setGravity(Gravity.CENTER_VERTICAL);
        updateRow.addView(updateCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams ulp = wrap();
        ulp.leftMargin = dp(12);
        updateRow.addView(updateButton, ulp);
        updateCard.addView(updateRow);
        updateCard.setVisibility(View.GONE);
        container.addView(updateCard, topMargin(12));

        // 3) Connect Card (Pairing Code + MCP URL)
        LinearLayout connectCard = card();

        LinearLayout codeHeader = new LinearLayout(this);
        codeHeader.setGravity(Gravity.CENTER_VERTICAL);
        codeHeader.addView(text(getString(R.string.pairing_code_label), 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyCodeLink = inlineAction(getString(R.string.action_copy), BLUE, false);
        copyCodeLink.setOnClickListener(v -> copy(getString(R.string.pairing_code_label), Prefs.getPairingCode(this), true));
        regenCodeLink = inlineAction(getString(R.string.action_new), BLUE, true);
        regenCodeLink.setOnClickListener(v -> {
            Prefs.rotatePairingCode(this);
            updateUi();
            Toast.makeText(this, R.string.toast_code_rotated, Toast.LENGTH_SHORT).show();
        });
        codeHeader.addView(copyCodeLink, wrap());
        codeHeader.addView(regenCodeLink, wrap());
        connectCard.addView(codeHeader);

        codeText = text("", 32, TEXT, false);
        codeText.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        codeText.setLetterSpacing(0.06f);
        // Keeps the code out of accessibility trees that skip unimportant views;
        // PhoneAccessibilityService.ownSafe also redacts it as a second layer.
        codeText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        connectCard.addView(codeText, topMargin(2));

        TextView codeHint = text(getString(R.string.pairing_code_hint),
                12, TEXT_DIM, false);
        codeHint.setLineSpacing(dp(2), 1f);
        connectCard.addView(codeHint, topMargin(6));

        // Shown only while wrong codes have locked pairing. Anyone who can
        // reach the consent page can cause the lock; only this button lifts it.
        pairingLockBox = new LinearLayout(this);
        pairingLockBox.setGravity(Gravity.CENTER_VERTICAL);
        pairingLockText = text("", 12, AMBER_TEXT, true);
        pairingLockText.setLineSpacing(dp(2), 1f);
        pairingLockBox.addView(pairingLockText,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pairingUnlockLink = inlineAction(getString(R.string.action_unlock), BLUE, true);
        pairingUnlockLink.setOnClickListener(v -> unlockPairing());
        pairingLockBox.addView(pairingUnlockLink, wrap());
        pairingLockBox.setVisibility(View.GONE);
        connectCard.addView(pairingLockBox, topMargin(6));

        addDivider(connectCard, 16);

        LinearLayout urlHeader = new LinearLayout(this);
        urlHeader.setGravity(Gravity.CENTER_VERTICAL);
        urlHeader.addView(text(getString(R.string.mcp_url_label), 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyUrlLink = inlineAction(getString(R.string.action_copy), BLUE, false);
        copyUrlLink.setOnClickListener(v -> copy(getString(R.string.mcp_url_label), BridgeState.get().mcpUrl, false));
        shareUrlLink = inlineAction(getString(R.string.action_share), BLUE, true);
        shareUrlLink.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, BridgeState.get().mcpUrl);
            startActivity(Intent.createChooser(send, getString(R.string.mcp_url_share_title)));
        });
        urlHeader.addView(copyUrlLink, wrap());
        urlHeader.addView(shareUrlLink, wrap());
        connectCard.addView(urlHeader, topMargin(10));

        connectionNames = text("", 15, TEXT, false);
        connectionNames.setTypeface(Typeface.MONOSPACE);
        connectionNames.setLineSpacing(dp(4), 1f);
        connectCard.addView(connectionNames, topMargin(6));

        urlText = text("", 13, TEXT, false);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextIsSelectable(true);
        urlText.setLineSpacing(dp(2), 1f);
        connectCard.addView(urlText, topMargin(2));

        agentGuide = new LinearLayout(this);
        agentGuide.setOrientation(LinearLayout.VERTICAL);
        addDivider(agentGuide, 16);
        agentHint = text("", 13, TEXT_DIM, false);
        agentHint.setLineSpacing(dp(2), 1f);
        agentGuide.addView(agentHint, topMargin(12));
        firstPromptButton = button(getString(R.string.action_copy_first_prompt), true);
        setupPromptButton = button(getString(R.string.action_copy_setup_prompt), false);
        agentGuide.addView(firstPromptButton, topMargin(10));
        agentGuide.addView(setupPromptButton, topMargin(10));
        connectCard.addView(agentGuide);
        container.addView(connectCard, topMargin(14));

        // 4) Access & Protection Card
        LinearLayout accessCard = card();
        accessCard.addView(text(getString(R.string.access_card_title), 16, TEXT, true));

        clientsText = text("", 13, TEXT_DIM, false);
        clientsText.setLineSpacing(dp(2), 1f);
        revokeButton = dangerButton(getString(R.string.action_revoke_all));
        revokeButton.setOnClickListener(v -> confirmRevokeAll());
        accessCard.addView(settingRow(getString(R.string.clients_label), clientsText, revokeButton), topMargin(14));

        clientsListBox = new LinearLayout(this);
        clientsListBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable clBg = new GradientDrawable();
        clBg.setCornerRadius(dp(10));
        clBg.setColor(BG);
        clBg.setStroke(dp(1), STROKE);
        clientsListBox.setBackground(clBg);
        clientsListBox.setVisibility(View.GONE);
        accessCard.addView(clientsListBox, topMargin(12));

        addDivider(accessCard, 14);

        TextView guardDesc = text(getString(R.string.guard_desc),
                12, TEXT_DIM, false);
        guardDesc.setLineSpacing(dp(2), 1f);
        guardSwitch = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        guardSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        guardSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        guardSwitch.setMinHeight(dp(48));
        guardSwitch.setChecked(Prefs.sensitiveGuardEnabled(this));
        guardSwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setSensitiveGuard(this, on);
            Toast.makeText(this, on ? R.string.toast_guard_on : R.string.toast_guard_off, Toast.LENGTH_SHORT).show();
        });
        guardSwitch.setContentDescription(getString(R.string.guard_title));
        accessCard.addView(settingRow(getString(R.string.guard_title), guardDesc, guardSwitch), topMargin(14));
        guardAppsText = text("", 12, TEXT_DIM, false);
        TextView changeGuardApps = inlineAction(getString(R.string.action_change), BLUE, true);
        changeGuardApps.setOnClickListener(v -> showGuardApps());
        accessCard.addView(settingRow(getString(R.string.guard_apps_title), guardAppsText, changeGuardApps),
                topMargin(10));

        if (LegacyScreenCapture.isLegacy()) {
            // Android 10 and older: screenshots need MediaProjection consent,
            // granted here by the user — never triggered remotely.
            addDivider(accessCard, 14);
            TextView legacyDesc = text(getString(R.string.legacy_screenshot_desc),
                    12, TEXT_DIM, false);
            legacyDesc.setLineSpacing(dp(2), 1f);
            legacyScreenshotButton = button(getString(R.string.legacy_screenshot_enable), true);
            legacyScreenshotButton.setOnClickListener(v -> requestLegacyScreenshotConsent());
            accessCard.addView(settingRow(getString(R.string.legacy_screenshot_title),
                    legacyDesc, legacyScreenshotButton), topMargin(14));
        }

        addDivider(accessCard, 14);

        TextView overlayDesc = text(getString(R.string.overlay_desc),
                12, TEXT_DIM, false);
        overlayDesc.setLineSpacing(dp(2), 1f);
        overlaySwitch = new Switch(this);
        overlaySwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        overlaySwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        overlaySwitch.setMinHeight(dp(48));
        overlaySwitch.setChecked(Prefs.showOverlayEnabled(this));
        overlaySwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setShowOverlay(this, on);
            Toast.makeText(this, on ? R.string.toast_overlay_on : R.string.toast_overlay_off, Toast.LENGTH_SHORT).show();
        });
        overlaySwitch.setContentDescription(getString(R.string.overlay_title));
        accessCard.addView(settingRow(getString(R.string.overlay_title), overlayDesc, overlaySwitch), topMargin(14));

        addDivider(accessCard, 14);

        activityText = text("", 12, TEXT_DIM, false);
        activityText.setLineSpacing(dp(2), 1f);
        activityText.setId(R.id.activity_log);
        TextView viewActivity = inlineAction(getString(R.string.action_view), BLUE, true);
        viewActivity.setOnClickListener(v -> showActivity());
        accessCard.addView(settingRow(getString(R.string.activity_title), activityText, viewActivity), topMargin(14));
        TextView pauseDesc = text(getString(R.string.hardware_pause_desc), 12, TEXT_DIM, false);
        pauseDesc.setLineSpacing(dp(2), 1f);
        Switch hardwarePause = new Switch(this);
        hardwarePause.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        hardwarePause.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        hardwarePause.setMinHeight(dp(48));
        hardwarePause.setChecked(Prefs.hardwarePauseEnabled(this));
        hardwarePause.setContentDescription(getString(R.string.hardware_pause_title));
        hardwarePause.setOnCheckedChangeListener((v, on) -> Prefs.setHardwarePause(this, on));
        accessCard.addView(settingRow(getString(R.string.hardware_pause_title), pauseDesc, hardwarePause), topMargin(14));

        container.addView(accessCard, topMargin(14));
        return container;
    }

    // ---- Settings View ---------------------------------------------------

    private LinearLayout buildSettingsView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Network & Hostname Card
        LinearLayout netCard = card();
        netCard.addView(text(getString(R.string.settings_network_title), 16, TEXT, true));

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable mbg = new GradientDrawable();
        mbg.setCornerRadius(dp(10));
        mbg.setColor(BG);
        mbg.setStroke(dp(1), STROKE);
        modeRow.setBackground(mbg);

        modeFunnelSeg = modeSegment(getString(R.string.mode_public_funnel));
        modeFunnelSeg.setOnClickListener(v -> switchMode(Prefs.MODE_FUNNEL));
        modeTailnetSeg = modeSegment(getString(R.string.mode_tailnet_only));
        modeTailnetSeg.setOnClickListener(v -> switchMode(Prefs.MODE_TAILNET));
        modeRow.addView(modeFunnelSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.leftMargin = dp(4);
        modeRow.addView(modeTailnetSeg, mlp);
        netCard.addView(modeRow, topMargin(12));

        TextView modeHint = text(getString(R.string.settings_network_mode_hint), 12, TEXT_DIM, false);
        modeHint.setLineSpacing(dp(2), 1f);
        netCard.addView(modeHint, topMargin(8));
        Button diagnostics = button(getString(R.string.diag_title), false);
        diagnostics.setOnClickListener(v -> showDiagnostics());
        netCard.addView(diagnostics, topMargin(12));

        addDivider(netCard, 16);
        netCard.addView(text(getString(R.string.settings_hostname_label), 13, TEXT_DIM, true), topMargin(14));

        SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
        hostInput = field(sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME), "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        Button saveHost = button(getString(R.string.action_save_and_restart), false);
        saveHost.setOnClickListener(v -> saveHostname());

        LinearLayout hostRow = new LinearLayout(this);
        hostRow.setGravity(Gravity.CENTER_VERTICAL);
        hostRow.addView(hostInput, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams hlp = wrap();
        hlp.leftMargin = dp(8);
        hostRow.addView(saveHost, hlp);
        netCard.addView(hostRow, topMargin(8));

        addDivider(netCard, 16);
        TextView resetDesc = text(getString(R.string.settings_reset_tailscale_desc), 12, TEXT_DIM, false);
        resetDesc.setLineSpacing(dp(2), 1f);
        Button resetTailscale = dangerButton(getString(R.string.action_reset));
        resetTailscale.setOnClickListener(v -> confirmResetTailscale());
        netCard.addView(settingRow(getString(R.string.settings_reset_tailscale_title), resetDesc, resetTailscale),
                topMargin(14));
        CloudflareUi.install(this, netCard);
        container.addView(netCard);

        LinearLayout displayCard = card();
        String keepTitle = getString(R.string.keep_screen_on_title);
        TextView keepDesc = text(getString(R.string.keep_screen_on_detail), 12, TEXT_DIM, false);
        keepDesc.setLineSpacing(dp(2), 1f);
        Switch keepScreen = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        keepScreen.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        keepScreen.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        keepScreen.setMinHeight(dp(48));
        keepScreen.setContentDescription(keepTitle);
        keepScreen.setChecked(Prefs.keepScreenOn(this));
        keepScreen.setOnCheckedChangeListener((v, on) -> Prefs.setKeepScreenOn(this, on));
        displayCard.addView(text(getString(R.string.settings_display_title), 16, TEXT, true));
        displayCard.addView(settingRow(keepTitle, keepDesc, keepScreen), topMargin(14));
        if (Build.VERSION.SDK_INT >= 33) {
            addDivider(displayCard, 16);
            TextView detail = text(getString(R.string.black_screen_detail), 12, TEXT_DIM, false);
            detail.setLineSpacing(dp(2), 1f);
            Button start = button(getString(R.string.black_screen_start), false);
            start.setOnClickListener(v -> startBlackScreen());
            displayCard.addView(settingRow(getString(R.string.black_screen_title), detail, start), topMargin(14));
        }
        container.addView(displayCard, topMargin(14));

        // 2) Notification Webhook Card
        LinearLayout hookCard = card();
        LinearLayout hookHeader = new LinearLayout(this);
        hookHeader.setGravity(Gravity.CENTER_VERTICAL);
        hookHeader.addView(text(getString(R.string.settings_webhook_title), 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        webhookBadge = text("", 12, TEXT_DIM, true);
        hookHeader.addView(webhookBadge, wrap());
        hookCard.addView(hookHeader);

        TextView hookDesc = text(getString(R.string.settings_webhook_desc),
                12, TEXT_DIM, false);
        hookDesc.setLineSpacing(dp(2), 1f);
        hookCard.addView(hookDesc, topMargin(4));

        hookCard.addView(text(getString(R.string.settings_webhook_url_label), 13, TEXT_DIM, true), topMargin(14));
        // Visible-password keeps the URL readable here while PhoneAccessibilityService
        // treats it as a password field and never reads it back to remote clients.
        webhookUrlInput = field(Prefs.webhookUrl(this), getString(R.string.settings_webhook_url_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookUrlInput, fieldParams());

        hookCard.addView(text(getString(R.string.settings_webhook_secret_label), 13, TEXT_DIM, true), topMargin(12));
        webhookSecretInput = field(Prefs.webhookSecret(this), getString(R.string.settings_webhook_secret_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        hookCard.addView(webhookSecretInput, fieldParams());

        hookCard.addView(text(getString(R.string.settings_webhook_packages_label), 13, TEXT_DIM, true), topMargin(12));
        webhookPackagesInput = field(Prefs.webhookPackages(this), getString(R.string.settings_webhook_packages_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookPackagesInput, fieldParams());
        hookCard.addView(text(getString(R.string.settings_webhook_packages_desc), 12, TEXT_DIM, false),
                topMargin(6));

        Button saveHook = button(getString(R.string.action_save), false);
        saveHook.setOnClickListener(v -> saveWebhook(true));
        webhookTestButton = button(getString(R.string.action_send_test), false);
        webhookTestButton.setOnClickListener(v -> sendTestWebhook());
        hookCard.addView(buttonRow(saveHook, webhookTestButton), topMargin(14));

        webhookStatus = text("", 12, TEXT_DIM, false);
        webhookStatus.setLineSpacing(dp(2), 1f);
        hookCard.addView(webhookStatus, topMargin(10));
        container.addView(hookCard, topMargin(14));

        container.addView(buildBrowserCard(), topMargin(14));
        container.addView(buildScriptsCard(), topMargin(14));
        container.addView(buildUpdatesCard(), topMargin(14));

        // 3) System Checks Card (collapsible)
        LinearLayout checksCard = card();
        LinearLayout checksHeader = new LinearLayout(this);
        checksHeader.setGravity(Gravity.CENTER_VERTICAL);
        checksHeader.setMinimumHeight(dp(44));
        checksHeader.addView(text(getString(R.string.settings_checks_title), 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        checksSummaryText = text("", 13, GREEN_TEXT, true);
        checksHeader.addView(checksSummaryText, wrap());
        checksHeader.setOnClickListener(v -> {
            checksExpanded = !checksExpanded;
            updateUi();
        });
        checksCard.addView(checksHeader);

        checksListBox = new LinearLayout(this);
        checksListBox.setOrientation(LinearLayout.VERTICAL);

        settingsRestrictedBox = buildRestrictedHint();
        checksListBox.addView(settingsRestrictedBox, topMargin(12));

        String[] titles = {
            getString(R.string.setup_step_notifications_title),
            getString(R.string.setup_step_accessibility_title),
            getString(R.string.setup_step_notification_access_title),
            getString(R.string.setup_step_battery_title),
            getString(R.string.ts_step_title_funnel)
        };
        settingsSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            settingsSteps[i] = new SetupStep(i + 1, titles[i], null);
            checksListBox.addView(settingsSteps[i].view, topMargin(10));
        }
        checksCard.addView(checksListBox);
        container.addView(checksCard, topMargin(14));

        // 4) Version & security footer
        TextView footer = text(getString(R.string.settings_footer, appVersionName()),
                12, HINT, false);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(footer, topMargin(20));

        return container;
    }

    private LinearLayout buildUpdatesCard() {
        LinearLayout card = card();
        card.addView(text(getString(R.string.settings_updates_title), 16, TEXT, true));

        updateStatus = text("", 12, TEXT_DIM, false);
        updateStatus.setLineSpacing(dp(2), 1f);
        updateStatusButton = button(getString(R.string.action_check_now), false);
        card.addView(settingRow(getString(R.string.update_version_label), updateStatus, updateStatusButton),
                topMargin(14));

        // Shown only while the permission is missing. An agent's update needs it
        // in advance: nobody may be there to give it then.
        TextView permissionDesc = text(getString(R.string.update_permission_desc), 12, TEXT_DIM, false);
        permissionDesc.setLineSpacing(dp(2), 1f);
        Button allow = button(getString(R.string.action_allow), false);
        allow.setOnClickListener(v -> openInstallPermission());
        updatePermissionRow = settingRow(getString(R.string.update_permission_title), permissionDesc, allow);
        card.addView(updatePermissionRow, topMargin(14));

        addDivider(card, 14);
        card.addView(switchRow(R.string.update_checks_title, R.string.update_checks_desc,
                Prefs.updateChecksEnabled(this), on -> Prefs.setUpdateChecks(this, on)), topMargin(14));
        addDivider(card, 14);
        card.addView(switchRow(R.string.update_agents_title, R.string.update_agents_desc,
                Prefs.agentUpdatesEnabled(this), on -> Prefs.setAgentUpdates(this, on)), topMargin(14));
        return card;
    }

    private View switchRow(int title, int desc, boolean checked, Consumer<Boolean> changed) {
        TextView detail = text(getString(desc), 12, TEXT_DIM, false);
        detail.setLineSpacing(dp(2), 1f);
        Switch toggle = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        toggle.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        toggle.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        toggle.setMinHeight(dp(48));
        toggle.setContentDescription(getString(title));
        toggle.setChecked(checked);
        toggle.setOnCheckedChangeListener((v, on) -> changed.accept(on));
        return settingRow(getString(title), detail, toggle);
    }

    private View buildRestrictedHint() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(AMBER_SURFACE);
        bg.setStroke(dp(1), AMBER_STROKE);
        box.setBackground(bg);

        box.addView(text(getString(R.string.setup_restricted_title), 14, AMBER_TEXT, true));
        TextView body = text(getString(R.string.setup_restricted_body),
                12, TEXT, false);
        body.setLineSpacing(dp(2), 1f);
        box.addView(body, topMargin(4));
        Button open = button(getString(R.string.setup_restricted_action), false);
        open.setOnClickListener(v -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()), null));
        box.addView(open, topMargin(10, true));
        return box;
    }

    // ---- State Sync -------------------------------------------------------

    private void updateUi() {
        MainUi ui = CloudflareUi.adjust(this, MainUi.of(readUiInputs()));
        if (ui.markSetupCompleted) {
            getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(Prefs.KEY_SETUP_COMPLETED, true).apply();
        }
        manualSetupStep = ui.manualSetupStep;
        render(ui);
    }

    /** Reads everything one pass over the screen depends on. */
    private MainUi.Inputs readUiInputs() {
        MainUi.Inputs in = new MainUi.Inputs();
        // One snapshot for the whole pass, so the screen never mixes two states.
        in.st = BridgeState.get();
        in.tailnetOnly = Prefs.MODE_TAILNET.equals(Prefs.networkMode(this));
        in.paused = Prefs.isPaused(this);

        in.notifOk = notificationsAllowed();
        in.accessOk = PhoneAccessibilityService.instance != null;
        in.accessUnbound = !in.accessOk && Boolean.TRUE.equals(AccessibilityMonitor.configured(this));
        in.listenerOk = NotificationBridgeService.instance != null;
        in.listenerGranted = NotificationBridgeService.isGranted(this);
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        in.batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        BridgeService.refreshPowerAndDataState(this);

        in.setupCompletedOnce = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE)
                .getBoolean(Prefs.KEY_SETUP_COMPLETED, false);
        in.activeTab = activeTab;
        in.manualSetupStep = manualSetupStep;
        in.checksExpanded = checksExpanded;
        in.sdk = Build.VERSION.SDK_INT;
        in.elapsedNow = SystemClock.elapsedRealtime();
        in.nowSeconds = System.currentTimeMillis() / 1000L;
        in.pairingCode = Prefs.getPairingCode(this);
        in.guardOn = Prefs.sensitiveGuardEnabled(this);
        in.overlayOn = Prefs.showOverlayEnabled(this);
        in.webhookConfigured = !Prefs.webhookUrl(this).isEmpty();
        in.webhookTesting = webhookTesting;
        in.appVersion = Updater.currentVersion(this);
        in.updateBlocker = Updater.blocker(this, false);
        in.updateCheckedTime = in.st.updateCheckedAt > 0L ? formatDateTime(in.st.updateCheckedAt) : "";
        BrowserRpc.Glance browser = BrowserRpc.glance(this);
        in.browserOn = Prefs.browserEnabled(this);
        in.browserShowOnPhone = Prefs.browserShowOnPhone(this);
        in.browserReason = browser.reason();
        in.browserState = browser.state();
        in.browserLocked = browser.locked();
        in.browserUsed = browser.used();
        in.strings = AndroidStrings.of(this);
        return in;
    }

    /** Draws what {@link MainUi} worked out. */
    private void render(MainUi ui) {
        endTakeControl.setVisibility(ui.st.takeBlocked || TakeControl.blocked(this) ? View.VISIBLE : View.GONE);
        setupContainer.setVisibility(ui.showFirstRunSetup ? View.VISIBLE : View.GONE);
        homeContainer.setVisibility(ui.activeTab == TAB_HOME && !ui.showFirstRunSetup ? View.VISIBLE : View.GONE);
        settingsContainer.setVisibility(ui.activeTab == TAB_SETTINGS ? View.VISIBLE : View.GONE);

        styleSegTab(tabHomeBtn, ui.activeTab == TAB_HOME);
        styleSegTab(tabSettingsBtn, ui.activeTab == TAB_SETTINGS);

        // ---- First-Run Setup
        Runnable tsRun = runner(ui.tsRun);
        setText(setupProgressText, getString(R.string.setup_progress, ui.done));
        setupRestrictedBox.setVisibility(
                ui.needRestricted && (ui.activeSetupIdx == 1 || ui.activeSetupIdx == 2) ? View.VISIBLE : View.GONE);

        bindStep(setupSteps[0], ui.notifOk ? DONE : TODO, ui.activeSetupIdx == 0,
                getString(R.string.setup_step_notifications_title),
                getString(R.string.setup_step_notifications_desc),
                getString(R.string.setup_step_notifications_action), true, this::requestNotifications, null, null);
        bindStep(setupSteps[1], ui.accessOk ? DONE : TODO, ui.activeSetupIdx == 1,
                getString(R.string.setup_step_accessibility_title),
                getString(ui.accessUnbound ? R.string.accessibility_unbound_desc : R.string.setup_step_accessibility_desc),
                getString(R.string.setup_step_accessibility_action), true,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(setupSteps[2], ui.listenerOk ? DONE : TODO, ui.activeSetupIdx == 2,
                getString(R.string.setup_step_notification_access_title),
                getString(ui.listenerGranted && !ui.listenerOk
                        ? R.string.setup_step_notification_access_unbound_desc
                        : R.string.setup_step_notification_access_desc),
                getString(R.string.setup_step_notification_access_action), true,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(setupSteps[3], ui.batteryOk ? DONE : TODO, ui.activeSetupIdx == 3,
                getString(R.string.setup_step_battery_title),
                getString(R.string.setup_step_battery_desc),
                getString(R.string.setup_step_battery_action), true, this::requestBatteryExemption, null, null);
        bindStep(setupSteps[4], ui.tsState, ui.activeSetupIdx == 4,
                ui.tsTitle, ui.tsDesc, ui.tsAction, ui.tsPrimary, tsRun, ui.tsSubDone, ui.tsSubProgress);
        tailnetSwitchHint.setVisibility(!ui.live && !ui.tailnetOnly ? View.VISIBLE : View.GONE);
        setupSkipLink.setVisibility(ui.canSkipSetup ? View.VISIBLE : View.GONE);

        // ---- Home Hero Banner
        styleBanner(surfaceOf(ui.bannerTone), strokeOf(ui.bannerTone));
        showStatusIndicator(ui.spinning, textOf(ui.indicatorTone));
        statusTitle.setTextColor(textOf(ui.titleTone));
        setText(statusTitle, ui.statusTitle);
        setText(statusDetail, ui.statusDetail);
        bindStatusAction(ui);

        // Home warning banner when a permission drops, Tailscale key expiry is
        // close, or Android killed the app.
        if (ui.warningVisible) {
            warningBanner.setVisibility(View.VISIBLE);
            setText(warningText, ui.warningText);
            setText(warningActionBtn, ui.warningAction);
            Runnable warningRun = runner(ui.warningRun);
            warningActionBtn.setOnClickListener(v -> warningRun.run());
            renderMissingChecks(ui.missingChecks);
        } else {
            warningBanner.setVisibility(View.GONE);
            renderMissingChecks(null);
        }

        updateCard.setVisibility(ui.updateVisible ? View.VISIBLE : View.GONE);
        if (ui.updateVisible) {
            setText(updateTitle, ui.updateTitle);
            setText(updateDetail, ui.updateDetail);
            updateDetail.setTextColor(textOf(ui.updateDetailTone));
            updateButton.setVisibility(ui.updateAction != null ? View.VISIBLE : View.GONE);
            if (ui.updateAction != null) bindButton(updateButton, ui.updateAction, ui.updateRun);
        }

        // Home Connect & Access cards
        setText(codeText, ui.codeText);
        if (ui.pairingLockText != null) {
            setText(pairingLockText, ui.pairingLockText);
            pairingLockBox.setVisibility(View.VISIBLE);
        } else {
            pairingLockBox.setVisibility(View.GONE);
        }

        connectionNames.setVisibility(ui.connectionNames == null ? View.GONE : View.VISIBLE);
        if (ui.connectionNames != null) setText(connectionNames, ui.connectionNames);
        setText(urlText, ui.urlText);
        urlText.setTextColor(ui.hasUrl ? TEXT : TEXT_DIM);
        setEnabled(copyUrlLink, ui.hasUrl);
        setEnabled(shareUrlLink, ui.hasUrl);

        agentGuide.setVisibility(ui.setupPrompt != null || ui.firstPrompt != null ? View.VISIBLE : View.GONE);
        if (ui.agentHint != null) setText(agentHint, ui.agentHint);
        bindPrompt(setupPromptButton, ui.setupPrompt);
        bindPrompt(firstPromptButton, ui.firstPrompt);

        setText(clientsText, ui.clientsText);
        setEnabled(revokeButton, ui.canRevoke);
        renderClientsList(ui.clientList);
        setText(activityText, ui.st.activityLastAt <= 0L ? getString(R.string.activity_desc)
                : getString(R.string.activity_last, formatDateTime(ui.st.activityLastAt), ui.st.activityLastClient));
        if (guardSwitch.isChecked() != ui.guardOn) {
            guardSwitch.setChecked(ui.guardOn);
        }
        setText(guardAppsText, guardAppsSummary());
        if (overlaySwitch.isChecked() != ui.overlayOn) {
            overlaySwitch.setChecked(ui.overlayOn);
        }
        if (legacyScreenshotButton != null) {
            BridgeState bs = ui.st;
            if (bs.legacyScreenshotReady) {
                setText(legacyScreenshotButton, getString(R.string.legacy_screenshot_enabled));
                setEnabled(legacyScreenshotButton, false);
            } else if (bs.legacyConsentPending) {
                setText(legacyScreenshotButton, getString(R.string.legacy_screenshot_waiting));
                setEnabled(legacyScreenshotButton, false);
            } else {
                setText(legacyScreenshotButton, getString(R.string.legacy_screenshot_enable));
                // Paused: consent would only be refused after the dialog.
                setEnabled(legacyScreenshotButton, !ui.paused);
            }
        }

        // ---- Settings views
        styleModeSegment(modeFunnelSeg, !ui.tailnetOnly);
        styleModeSegment(modeTailnetSeg, ui.tailnetOnly);

        setText(webhookBadge, ui.webhookBadge);
        webhookBadge.setTextColor(textOf(ui.webhookBadgeTone));
        setText(webhookStatus, ui.webhookLine);
        webhookStatus.setTextColor(textOf(ui.webhookLineTone));
        setEnabled(webhookTestButton, ui.webhookTestEnabled);

        setEnabled(browserShow, ui.browserOn);
        browserShow.setChecked(ui.browserShowOnPhone);
        setEnabled(browserOpen, ui.browserCanOpen);
        setEnabled(homeBrowserOpen, ui.browserCanOpen);
        browserStatusRow.setVisibility(ui.browserSupported ? View.VISIBLE : View.GONE);
        setText(browserStatus, BrowserRpc.get(this).localOwner()
                ? getString(R.string.browser_resume) : ui.browserStatus);
        browserStatus.setTextColor(textOf(ui.browserStatusTone));
        browserStop.setVisibility(ui.browserCanStop ? View.VISIBLE : View.GONE);
        browserDataRow.setVisibility(ui.browserCanClear ? View.VISIBLE : View.GONE);

        setText(updateStatus, ui.updateStatus);
        updateStatus.setTextColor(textOf(ui.updateStatusTone));
        bindButton(updateStatusButton, ui.updateStatusAction, ui.updateStatusRun);
        updatePermissionRow.setVisibility(ui.updatePermissionMissing ? View.VISIBLE : View.GONE);

        checksListBox.setVisibility(ui.showChecks ? View.VISIBLE : View.GONE);
        setText(checksSummaryText, ui.checksSummary);
        checksSummaryText.setTextColor(textOf(ui.checksTone));
        settingsRestrictedBox.setVisibility(ui.needRestricted ? View.VISIBLE : View.GONE);

        bindStep(settingsSteps[0], ui.notifOk ? DONE : TODO, !ui.notifOk,
                getString(R.string.setup_step_notifications_title),
                getString(R.string.checks_notifications_desc),
                getString(R.string.action_allow), false, this::requestNotifications, null, null);
        bindStep(settingsSteps[1], ui.accessOk ? DONE : TODO, !ui.accessOk,
                getString(R.string.setup_step_accessibility_title),
                getString(ui.accessUnbound ? R.string.accessibility_unbound_desc : R.string.checks_accessibility_desc),
                getString(R.string.action_open_settings), false,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(settingsSteps[2], ui.listenerOk ? DONE : TODO, !ui.listenerOk,
                getString(R.string.setup_step_notification_access_title),
                getString(ui.listenerGranted && !ui.listenerOk
                        ? R.string.setup_step_notification_access_unbound_desc
                        : R.string.checks_notification_access_desc),
                getString(R.string.action_open_settings), false,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(settingsSteps[3], ui.batteryOk ? DONE : TODO, !ui.batteryOk,
                getString(R.string.setup_step_battery_title),
                getString(R.string.checks_battery_desc),
                getString(R.string.action_allow), false, this::requestBatteryExemption, null, null);
        bindStep(settingsSteps[4], ui.tsState, !ui.live,
                ui.tsTitle, ui.tsDesc, ui.tsAction, ui.tsPrimary, tsRun, ui.tsSubDone, ui.tsSubProgress);
        renderScripts(ui.st);
        renderDiagnostics(ui.st);
    }

    /** Gives a button its label and what a tap does; without an action it stays visible but off. */
    private void bindButton(Button button, String label, MainUi.Action action) {
        Runnable run = runner(action);
        setText(button, label);
        setEnabled(button, run != null);
        button.setOnClickListener(run == null ? null : v -> run.run());
    }

    private void bindStatusAction(MainUi ui) {
        MainUi.Action next = ui.statusRun;
        if (statusButtonAction != null && statusButtonAction.act == next.act
                && TextUtils.equals(statusButtonAction.url, next.url)) {
            setText(statusActionBtn, ui.statusAction);
            styleButton(statusActionBtn, ui.statusPrimary);
            return;
        }

        // A refresh can land between touch-down and the click. Never give an
        // existing touch target a different action, especially Pause → Resume.
        if (statusActionBtn != null) {
            statusActionBtn.setOnClickListener(null);
            statusActionBtn.cancelPendingInputEvents();
            statusBanner.removeView(statusActionBtn);
        }
        statusButtonAction = next;
        statusActionBtn = button(ui.statusAction, ui.statusPrimary);
        Runnable run = runner(next);
        statusActionBtn.setOnClickListener(v -> run.run());
        // A touch that began before this button existed was aimed at the old one. It can still
        // be delivered after the swap, onto the same spot, so it never reaches the new action.
        final long placedAt = android.os.SystemClock.uptimeMillis();
        statusActionBtn.setOnTouchListener((v, e) -> e.getDownTime() < placedAt);
        LinearLayout.LayoutParams lp = wrap();
        lp.leftMargin = dp(12);
        statusBanner.addView(statusActionBtn, lp);
    }

    /** What a tap on a button {@link MainUi} described does. Null when there is nothing to tap. */
    private Runnable runner(MainUi.Action action) {
        if (action == null) return null;
        String url = action.url;
        switch (action.act) {
            case PAUSE:
                return () -> setPaused(true);
            case RESUME:
                return () -> setPaused(false);
            case OPEN_TAILSCALE:
                return () -> openTailscale(url);
            case OPEN_WEB:
                return () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
            case OPEN_SETTINGS:
                return () -> {
                    if (activeTab == TAB_SETTINGS) {
                        scroll.scrollTo(0, 0);
                    } else {
                        selectTab(TAB_SETTINGS);
                    }
                };
            case SHOW_CHECKS:
                return () -> {
                    checksExpanded = true;
                    selectTab(TAB_SETTINGS);
                };
            case REQUEST_NOTIFICATIONS:
                return this::requestNotifications;
            case OPEN_ACCESSIBILITY:
                return () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null);
            case OPEN_NOTIFICATION_ACCESS:
                return () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null);
            case REQUEST_BATTERY:
                return this::requestBatteryExemption;
            case DISMISS_KILL_NOTICE:
                return () -> {
                    BridgeService.dismissBackgroundKillNotice(this);
                    updateUi();
                };
            case CHECK_UPDATE:
                return () -> {
                    Updater.checkNow(this);
                    updateUi();
                };
            case START_UPDATE:
                return this::startUpdate;
            case CONTINUE_UPDATE:
                return Updater::showConfirmation;
            default:
                throw new IllegalStateException("No handler for " + action.act);
        }
    }

    private static int textOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_TEXT;
            case AMBER:
                return AMBER_TEXT;
            case DIM:
                return TEXT_DIM;
            default:
                return TEXT;
        }
    }

    private static int surfaceOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_SURFACE;
            case AMBER:
                return AMBER_SURFACE;
            default:
                return SURFACE;
        }
    }

    private static int strokeOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_STROKE;
            case AMBER:
                return AMBER_STROKE;
            default:
                return STROKE;
        }
    }

    private void bindStep(SetupStep step, int state, boolean expanded, String title,
                          String desc, String actionLabel, boolean primary, Runnable run,
                          String subDone, String subProgress) {
        step.setTitle(title);
        step.set(state, expanded, desc, actionLabel, primary, run, subDone, subProgress);
    }

    private boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private String appVersionName() {
        String v = Updater.currentVersion(this);
        return v.isEmpty() ? "1.3.0" : v;
    }

    // ---- Actions ----------------------------------------------------------

    private void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        } else {
            openNotificationSettings();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_NOTIFICATIONS || Build.VERSION.SDK_INT < 33) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            openNotificationSettings();
        }
        updateUi();
    }

    private void openNotificationSettings() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        open(i, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()));
    }

    private void requestBatteryExemption() {
        open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()),
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }

    private void startUpdate() {
        if (UpdateRules.PERMISSION_MISSING.equals(Updater.blocker(this, false))) {
            updatePermissionDialog = new AlertDialog.Builder(this)
                    .setTitle(R.string.update_permission_title)
                    .setMessage(R.string.dialog_update_permission_message)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_open_settings, (d, which) -> openInstallPermission())
                    .show();
            return;
        }
        try {
            Updater.start(this);
        } catch (BridgeException e) {
            // One is running already, or the release is gone; the card says which.
        }
        updateUi();
    }

    private void openInstallPermission() {
        open(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri()),
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()));
    }

    private void startBlackScreen() {
        PhoneAccessibilityService ax = PhoneAccessibilityService.instance;
        if (ax == null || !ax.startBlackScreen()) {
            Toast.makeText(this, R.string.black_screen_unavailable, Toast.LENGTH_LONG).show();
            return;
        }
        // Return to the previous app. DroidPod's own UI must remain protected.
        if (!moveTaskToBack(true)) {
            ax.dismissBlackScreen(ax.blackScreen);
            Toast.makeText(this, R.string.black_screen_unavailable, Toast.LENGTH_LONG).show();
        }
    }

    private void setPaused(boolean pause) {
        BridgeService.setPaused(this, pause);
        updateUi();
        Toast.makeText(this, pause ? R.string.toast_paused : R.string.toast_resumed, Toast.LENGTH_SHORT).show();
    }

    private void renderMissingChecks(List<MainUi.MissingCheck> checks) {
        if (checks == null || checks.isEmpty()) {
            warningChecksList.setVisibility(View.GONE);
            if (!lastMissingChecksSignature.isEmpty()) {
                warningChecksList.removeAllViews();
                lastMissingChecksSignature = "";
            }
            return;
        }
        warningChecksList.setVisibility(View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (MainUi.MissingCheck item : checks) {
            sig.append(item.id).append('|').append(item.label).append('|').append(item.actionLabel).append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastMissingChecksSignature)) return;
        lastMissingChecksSignature = nextSig;

        warningChecksList.removeAllViews();
        for (int i = 0; i < checks.size(); i++) {
            View row = buildMissingCheckRow(checks.get(i));
            warningChecksList.addView(row, i == 0 ? new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) : topMargin(6));
        }
    }

    private View buildMissingCheckRow(MainUi.MissingCheck item) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(44));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(9));
        bg.setColor(BG);
        bg.setStroke(dp(1), AMBER_STROKE);
        row.setBackground(bg);

        TextView labelView = text(item.label, 13, TEXT, true);
        row.addView(labelView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView actionView = text(item.actionLabel, 13, BLUE, true);
        LinearLayout.LayoutParams alp = wrap();
        alp.leftMargin = dp(10);
        row.addView(actionView, alp);

        Runnable run = runner(item.run);
        row.setOnClickListener(v -> {
            if (run != null) run.run();
        });
        return row;
    }

    private void confirmResetTailscale() {
        askDanger(new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_reset_tailscale_title)
                .setMessage(R.string.dialog_reset_tailscale_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_reset, (dialog, which) -> {
                    boolean started = BridgeService.resetTailscaleNode(this);
                    updateUi();
                    Toast.makeText(this, started
                            ? R.string.toast_tailscale_resetting
                            : R.string.toast_tailscale_reset_failed, Toast.LENGTH_LONG).show();
                }));
    }

    private void renderClientsList(List<BridgeState.ConnectedClient> clients) {
        if (clients == null || clients.isEmpty()) {
            clientsListBox.setVisibility(View.GONE);
            if (!lastClientsSignature.isEmpty()) {
                clientsListBox.removeAllViews();
                lastClientsSignature = "";
            }
            return;
        }
        clientsListBox.setVisibility(View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (BridgeState.ConnectedClient c : clients) {
            sig.append(c.clientId).append('|').append(c.clientName).append('|').append(c.createdAt)
                    .append('|').append(revokingClientIds.contains(c.clientId) ? '1' : '0').append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastClientsSignature)) return;
        lastClientsSignature = nextSig;

        clientsListBox.removeAllViews();
        for (int i = 0; i < clients.size(); i++) {
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(STROKE);
                clientsListBox.addView(sep, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            BridgeState.ConnectedClient c = clients.get(i);
            clientsListBox.addView(buildClientRow(c));
        }
    }

    private View buildClientRow(BridgeState.ConnectedClient c) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(10), dp(8));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView nameView = text(c.clientName, 14, TEXT, true);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(nameView);

        String sub = formatClientMeta(c);
        TextView metaView = text(sub, 12, TEXT_DIM, false);
        metaView.setSingleLine(true);
        metaView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(metaView, topMargin(2));

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean revoking = revokingClientIds.contains(c.clientId);
        TextView revokeLink = inlineAction(getString(revoking ? R.string.action_revoking : R.string.action_revoke), RED, true);
        setEnabled(revokeLink, !revoking);
        revokeLink.setContentDescription(getString(R.string.action_revoke_client_desc, c.clientName));
        revokeLink.setOnClickListener(v -> confirmRevokeClient(c));
        LinearLayout.LayoutParams rlp = wrap();
        rlp.leftMargin = dp(8);
        row.addView(revokeLink, rlp);
        return row;
    }

    private String formatClientMeta(BridgeState.ConnectedClient c) {
        String id = shortClientId(c.clientId);
        if (c.createdAt <= 0L) return id;
        return getString(R.string.clients_paired_meta, formatDateTime(c.createdAt * 1000L), id);
    }

    private String formatDateTime(long unixMs) {
        Locale locale = getResources().getConfiguration().getLocales().get(0);
        String pattern = Locale.ENGLISH.getLanguage().equals(locale.getLanguage())
                ? "MMM d, HH:mm"
                : android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdHm");
        return new SimpleDateFormat(pattern, locale).format(new Date(unixMs));
    }

    private static String shortClientId(String id) {
        if (id == null) return "";
        return id.length() > 14 ? id.substring(0, 14) + "…" : id;
    }

    private void confirmRevokeClient(BridgeState.ConnectedClient c) {
        askDanger(new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dialog_revoke_client_title, c.clientName))
                .setMessage(R.string.dialog_revoke_client_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_revoke, (dialog, which) -> revokeClient(c)));
    }

    private void revokeClient(BridgeState.ConnectedClient c) {
        if (!revokingClientIds.add(c.clientId)) return;
        updateUi();
        new Thread(() -> {
            String message;
            try {
                boolean revoked = ControlClient.revokeClient(this, c.clientId);
                LegacyScreenCapture.release(this);
                message = getString(revoked ? R.string.toast_client_revoked : R.string.toast_client_already_revoked,
                        c.clientName);
            } catch (Exception e) {
                message = getString(R.string.toast_revoke_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                revokingClientIds.remove(c.clientId);
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke-one").start();
    }

    // ---- Protected apps -----------------------------------------------------

    private String guardAppsSummary() {
        SensitiveApps list = Prefs.sensitiveApps(this);
        int entries = list.added().size();
        if (entries == 0) return getString(R.string.guard_apps_empty);
        String summary = getString(R.string.guard_apps_count, entries);
        int exceptions = list.allowed().size();
        return exceptions == 0 ? summary : summary + " · " + getString(R.string.guard_apps_exceptions, exceptions);
    }

    /** Opens the list of apps to protect. A tap on a row counts at once; there is nothing to save. */
    private void showGuardApps() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, 0);
        // As tall as the screen allows from the start: neither the loading nor a short result makes it jump.
        box.setMinimumHeight(getResources().getDisplayMetrics().heightPixels);
        EditText search = field("", getString(R.string.guard_apps_search_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setTypeface(Typeface.DEFAULT);
        search.setEnabled(false);
        LinearLayout.LayoutParams slp = fieldParams();
        slp.leftMargin = dp(24);
        slp.rightMargin = dp(24);
        slp.bottomMargin = dp(6);
        box.addView(search, slp);
        TextView message = text(getString(R.string.activity_loading), 14, TEXT_DIM, false);
        message.setPadding(dp(24), dp(10), dp(24), dp(16));
        box.addView(message);
        ListView list = new ListView(this);
        list.setDivider(null);
        // A hairline where rows go on under the search field or the button.
        list.setScrollIndicators(View.SCROLL_INDICATOR_TOP | View.SCROLL_INDICATOR_BOTTOM);
        list.setVisibility(View.GONE);
        box.addView(list);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.guard_apps_title)
                .setView(box)
                .setPositiveButton(R.string.action_close, null)
                .create();
        // The keyboard comes up for a search, not before one is wanted.
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | (Build.VERSION.SDK_INT >= 30 ? WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                        : WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE));
        dialog.show();
        if (Build.VERSION.SDK_INT >= 30) endAboveKeyboard(dialog.getWindow());
        guardAppsDialog = dialog;
        // A closed dialog must not stay behind with all the icons it read.
        dialog.setOnDismissListener(d -> {
            if (list.getAdapter() != null) ((GuardAppAdapter) list.getAdapter()).close();
            if (guardAppsDialog == d) guardAppsDialog = null;
        });
        new Thread(() -> {
            GuardAppList apps = GuardAppList.load(this);
            runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                GuardAppAdapter rows = new GuardAppAdapter(apps, list);
                list.setAdapter(rows);
                list.setOnItemClickListener((parent, v, position, id) -> {
                    GuardAppList.Row row = rows.getItem(position);
                    apps.refresh(this);
                    rows.notifyDataSetChanged();
                    if (!rows.isEnabled(position)) return;
                    switchGuardApp(row, () -> {
                        apps.keep(row);
                        rows.notifyDataSetChanged();
                    });
                });
                message.setText(R.string.guard_apps_none_found);
                Runnable find = () -> {
                    rows.show(apps.find(search.getText().toString()));
                    message.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
                    list.setVisibility(rows.isEmpty() ? View.GONE : View.VISIBLE);
                };
                search.addTextChangedListener(new TextWatcher() {
                    @Override
                    public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                    @Override
                    public void onTextChanged(CharSequence s, int start, int before, int count) {}

                    @Override
                    public void afterTextChanged(Editable s) {
                        find.run();
                    }
                });
                search.setEnabled(true);
                find.run();
            });
        }, "droidpod-guard-apps").start();
    }

    /**
     * Lets a tall dialog end where the keyboard starts. Not left to SOFT_INPUT_ADJUST_RESIZE: that makes
     * the window shorter but leaves what is in it as tall as before, with the buttons under the keyboard
     * (seen on Android 17).
     */
    @TargetApi(30)
    private static void endAboveKeyboard(Window window) {
        View decor = window.getDecorView();
        Drawable card = decor.getBackground();
        int[] shown = {0};
        decor.setOnApplyWindowInsetsListener((v, insets) -> {
            int keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom;
            if (keyboard != shown[0]) {
                shown[0] = keyboard;
                window.setBackgroundDrawable(new InsetDrawable(card, 0, 0, 0, keyboard));
            }
            return v.onApplyWindowInsets(insets);
        });
    }

    private void switchGuardApp(GuardAppList.Row row, Runnable changed) {
        SensitiveApps list = Prefs.sensitiveApps(this);
        boolean on = list.has(row.entry);
        saveGuardApps(on ? list.unprotect(row.entry) : list.protect(row.entry), changed);
    }

    private void saveGuardApps(SensitiveApps list, Runnable changed) {
        Prefs.saveSensitiveApps(this, list);
        changed.run();
        updateUi();
    }

    private final class GuardAppAdapter extends ArrayAdapter<GuardAppList.Row> {
        private final GuardAppList apps;
        private final ListView list;
        /** Package -> icon, null while it is being read. Only the rows that come into view are asked for. */
        private final Map<String, Bitmap> icons = new HashMap<>();
        private final ExecutorService iconReader = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(), r -> new Thread(r, "droidpod-guard-icons"),
                new ThreadPoolExecutor.DiscardPolicy());

        GuardAppAdapter(GuardAppList apps, ListView list) {
            super(MainActivity.this, 0, new ArrayList<>());
            this.apps = apps;
            this.list = list;
        }

        /** The dialog is gone; icons that were not read yet are not needed. */
        void close() {
            iconReader.shutdownNow();
        }

        /** Puts the icon of entry into its place, or a plain tile: with a star for a prefix, empty until the icon is read. */
        private void showIcon(TextView place, String entry) {
            boolean prefix = SensitiveApps.isPrefix(entry);
            Bitmap icon = icons.get(entry);
            place.setTag(entry);
            place.setText(prefix ? "*" : "");
            if (icon != null) {
                place.setBackground(new BitmapDrawable(getResources(), icon));
                return;
            }
            GradientDrawable tile = new GradientDrawable();
            tile.setCornerRadius(dp(8));
            tile.setColor(BUTTON);
            place.setBackground(tile);
            if (prefix || icons.containsKey(entry)) return;
            icons.put(entry, null);
            iconReader.execute(() -> {
                Bitmap read = GuardAppList.icon(MainActivity.this, entry, dp(36));
                runOnUiThread(() -> {
                    icons.put(entry, read);
                    // Not notifyDataSetChanged: it would swallow a tap that is under way.
                    for (int i = 0; i < list.getChildCount(); i++) {
                        TextView shown = (TextView) ((ViewGroup) list.getChildAt(i)).getChildAt(0);
                        if (entry.equals(shown.getTag())) showIcon(shown, entry);
                    }
                });
            });
        }

        void show(List<GuardAppList.Row> rows) {
            setNotifyOnChange(false);
            clear();
            addAll(rows);
            notifyDataSetChanged();
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        /** What is on already can always be switched off, so nobody is stuck with an entry. */
        @Override
        public boolean isEnabled(int position) {
            String entry = getItem(position).entry;
            return Prefs.sensitiveApps(MainActivity.this).has(entry) || apps.refusedFor(entry) == null;
        }

        @Override
        public View getView(int position, View reuse, ViewGroup parent) {
            LinearLayout row = (LinearLayout) reuse;
            if (row == null) {
                row = new LinearLayout(MainActivity.this);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(24), dp(10), dp(20), dp(10));
                row.setMinimumHeight(dp(56));
                TextView icon = text("", 18, TEXT_DIM, true);
                icon.setGravity(Gravity.CENTER);
                icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(36), dp(36));
                ilp.rightMargin = dp(14);
                row.addView(icon, ilp);
                LinearLayout col = new LinearLayout(MainActivity.this);
                col.setOrientation(LinearLayout.VERTICAL);
                col.addView(text("", 14, TEXT, true));
                col.addView(text("", 12, TEXT_DIM, false), topMargin(2));
                row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                CheckBox box = new CheckBox(MainActivity.this);
                box.setButtonTintList(new ColorStateList(
                        new int[][] {{android.R.attr.state_checked}, {}}, new int[] {GREEN, GRAY}));
                // The row takes the tap.
                box.setClickable(false);
                box.setFocusable(false);
                LinearLayout.LayoutParams blp = wrap();
                blp.leftMargin = dp(12);
                row.addView(box, blp);
            }
            GuardAppList.Row item = getItem(position);
            boolean on = Prefs.sensitiveApps(MainActivity.this).has(item.entry);
            TextView icon = (TextView) row.getChildAt(0);
            showIcon(icon, item.entry);
            LinearLayout col = (LinearLayout) row.getChildAt(1);
            ((TextView) col.getChildAt(0)).setText(item.title());
            String refusedFor = on ? null : apps.refusedFor(item.entry);
            TextView detail = (TextView) col.getChildAt(1);
            detail.setText(refusedFor != null ? getString(R.string.guard_apps_refused, refusedFor) : detail(item));
            // A long package name loses its middle; the reason a row is off is never cut.
            detail.setMaxLines(refusedFor != null ? Integer.MAX_VALUE : 1);
            detail.setEllipsize(refusedFor != null ? null : TextUtils.TruncateAt.MIDDLE);
            CheckBox check = (CheckBox) row.getChildAt(2);
            check.setChecked(on);
            // A row taken over from another app must not play that app's change.
            if (!item.entry.equals(row.getTag())) check.jumpDrawablesToCurrentState();
            row.setTag(item.entry);
            // The line that says why a row is off has to stay readable.
            boolean enabled = isEnabled(position);
            row.setEnabled(enabled);
            icon.setAlpha(enabled ? 1f : 0.4f);
            col.getChildAt(0).setAlpha(enabled ? 1f : 0.4f);
            check.setAlpha(enabled ? 1f : 0.4f);
            return row;
        }

        private String detail(GuardAppList.Row item) {
            if (item.label != null) return item.entry;
            int n = apps.installedUnder(item.entry);
            return n == 0 ? getString(R.string.guard_apps_not_installed)
                    : getResources().getQuantityString(R.plurals.guard_apps_covers, n, n);
        }
    }

    // ---- Connection diagnostics ---------------------------------------------

    private void showDiagnostics() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this);
        content.setId(R.id.connection_diagnostics);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(22), dp(8), dp(22), dp(16));
        scroll.addView(content);
        boolean funnel = Prefs.MODE_FUNNEL.equals(Prefs.networkMode(this));
        content.addView(text(getString(funnel ? R.string.diag_note : R.string.diag_private), 13, TEXT_DIM, false));
        checkFunnel = button(getString(R.string.diag_check), false);
        checkFunnel.setVisibility(funnel ? View.VISIBLE : View.GONE);
        content.addView(checkFunnel, topMargin(12));
        Button copyReport = button(getString(R.string.diag_copy), true);
        content.addView(copyReport, topMargin(8));
        diagnosticsReport = text("", 13, TEXT, false);
        diagnosticsReport.setId(R.id.connection_diagnostics);
        diagnosticsReport.setLineSpacing(dp(3), 1f);
        content.addView(diagnosticsReport, topMargin(16));
        copyReport.setOnClickListener(v -> copy(getString(R.string.diag_title), diagnosticsText, true));
        checkFunnel.setOnClickListener(v -> {
            BridgeState s = BridgeState.get();
            if (checkingFunnel || !Diagnostics.canCheck(this, s)) return;
            checkingFunnel = true;
            renderDiagnostics(s);
            Context app = getApplicationContext();
            new Thread(() -> {
                try {
                    Diagnostics.check(app, s.childStartedAt);
                } finally {
                    ControlClient.pollControl(app);
                    handler.post(() -> {
                        checkingFunnel = false;
                        renderDiagnostics(BridgeState.get());
                    });
                }
            }, "droidpod-funnel-check").start();
        });
        diagnosticsDialog = new AlertDialog.Builder(this).setTitle(R.string.diag_title).setView(scroll)
                .setPositiveButton(R.string.action_close, null).create();
        secure(diagnosticsDialog.getWindow());
        diagnosticsDialog.show();
        renderDiagnostics(BridgeState.get());
        ControlClient.pollControl(this);
    }

    private void renderDiagnostics(BridgeState state) {
        if (diagnosticsDialog == null || !diagnosticsDialog.isShowing()) return;
        diagnosticsText = Diagnostics.report(this, state);
        setText(diagnosticsReport, diagnosticsText);
        setText(checkFunnel, getString(checkingFunnel ? R.string.diag_checking : R.string.diag_check));
        setEnabled(checkFunnel, !checkingFunnel && Diagnostics.canCheck(this, state));
    }

    // ---- Recent activity ----------------------------------------------------

    /** Opens the activity log. It is read from tsfunnel each time, never kept in the app. */
    private void showActivity() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        // Keeps the list out of what remote clients read; see isOwnerOnlyNode.
        box.setId(R.id.activity_log);
        TextView note = text(getString(R.string.activity_note), 12, TEXT_DIM, false);
        note.setLineSpacing(dp(2), 1f);
        note.setPadding(dp(24), dp(8), dp(24), dp(10));
        box.addView(note);
        TextView message = text(getString(R.string.activity_loading), 14, TEXT, false);
        message.setPadding(dp(24), dp(10), dp(24), dp(16));
        box.addView(message);
        ListView list = new ListView(this);
        list.setDivider(new ColorDrawable(STROKE));
        list.setDividerHeight(dp(1));
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setVisibility(View.GONE);
        box.addView(list);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.activity_title)
                .setView(box)
                .setPositiveButton(R.string.action_close, null)
                .setNegativeButton(R.string.action_clear, (d, w) -> confirmClearActivity())
                .create();
        if (Build.VERSION.SDK_INT >= 30 && Build.VERSION.SDK_INT < 33) secure(dialog.getWindow());
        dialog.show();
        activityDialog = dialog;
        Button clear = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        clear.setEnabled(false);
        new Thread(() -> {
            List<ActivityLog.Entry> entries = null;
            try {
                entries = ControlClient.activity();
            } catch (Exception e) {
                // Told apart from an empty log below.
            }
            final List<ActivityLog.Entry> loaded = entries;
            runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                if (loaded == null || loaded.isEmpty()) {
                    message.setText(loaded == null ? R.string.toast_script_unreachable : R.string.activity_empty);
                    return;
                }
                message.setVisibility(View.GONE);
                list.setAdapter(new ActivityAdapter(loaded));
                list.setVisibility(View.VISIBLE);
                clear.setEnabled(true);
            });
        }, "droidpod-activity").start();
    }

    private final class ActivityAdapter extends ArrayAdapter<ActivityLog.Entry> {
        ActivityAdapter(List<ActivityLog.Entry> entries) {
            super(MainActivity.this, 0, entries);
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int position) {
            return false;
        }

        @Override
        public View getView(int position, View reuse, ViewGroup parent) {
            LinearLayout row = (LinearLayout) reuse;
            if (row == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(24), dp(10), dp(24), dp(10));
                row.addView(text("", 14, TEXT, true));
                TextView meta = text("", 12, TEXT_DIM, false);
                meta.setLineSpacing(dp(2), 1f);
                row.addView(meta, topMargin(2));
            }
            ActivityLog.Entry e = getItem(position);
            ((TextView) row.getChildAt(0)).setText(ActivityLog.title(MainActivity.this, e));
            TextView meta = (TextView) row.getChildAt(1);
            meta.setText(ActivityLog.meta(MainActivity.this, e, formatDateTime(e.lastAt)));
            meta.setTextColor(e.isProblem() ? AMBER_TEXT : TEXT_DIM);
            return row;
        }
    }

    private void confirmClearActivity() {
        activityDialog = askDanger(new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_clear_activity_title)
                .setMessage(R.string.dialog_clear_activity_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_clear, (dialog, which) -> clearActivity()));
    }

    private void clearActivity() {
        new Thread(() -> {
            int message;
            try {
                ControlClient.clearActivity();
                message = R.string.toast_activity_cleared;
            } catch (Exception e) {
                message = R.string.toast_activity_clear_failed;
            }
            final int toast = message;
            runOnUiThread(() -> {
                Toast.makeText(getApplicationContext(), toast, Toast.LENGTH_LONG).show();
                if (!isDestroyed()) updateUi();
            });
        }, "droidpod-activity-clear").start();
    }

    // ---- The managed browser --------------------------------------------------

    private Button browserButton(boolean primary) {
        Button open = button(getString(R.string.browser_open), primary);
        open.setOnClickListener(v -> BrowserActivity.open(this));
        return open;
    }

    private LinearLayout buildBrowserCard() {
        LinearLayout card = card();
        card.addView(text(getString(R.string.settings_browser_title), 16, TEXT, true));
        TextView desc = text(getString(R.string.settings_browser_desc), 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));

        boolean supported = Build.VERSION.SDK_INT >= ManagedBrowserEngine.MIN_ANDROID_API;
        LinearLayout enabled = (LinearLayout) switchRow(R.string.browser_enabled_title,
                supported ? R.string.browser_enabled_desc : R.string.browser_requires_android_10,
                supported && Prefs.browserEnabled(this), this::setBrowserEnabled);
        if (!supported) setEnabled(enabled.getChildAt(enabled.getChildCount() - 1), false);
        card.addView(enabled, topMargin(14));

        LinearLayout show = (LinearLayout) switchRow(R.string.browser_show, R.string.browser_show_desc,
                Prefs.browserShowOnPhone(this), on -> Prefs.setBrowserShowOnPhone(this, on));
        browserShow = (Switch) show.getChildAt(show.getChildCount() - 1);
        card.addView(show, topMargin(10));
        browserOpen = browserButton(false);
        card.addView(browserOpen, topMargin(10));

        browserStatus = text("", 12, TEXT_DIM, false);
        browserStatus.setLineSpacing(dp(2), 1f);
        browserStop = dangerButton(getString(R.string.action_stop_browser));
        browserStop.setOnClickListener(v -> askDanger(new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_browser_stop_title)
                .setMessage(R.string.dialog_browser_stop_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_stop_browser, (dialog, which) ->
                        changeBrowser(until -> BrowserRpc.endAll(this, until), R.string.toast_browser_stopped, true))));
        browserStatusRow = settingRow(getString(R.string.browser_status_label), browserStatus, browserStop);
        card.addView(browserStatusRow, topMargin(14));

        TextView dataDesc = text(getString(R.string.browser_data_desc), 12, TEXT_DIM, false);
        dataDesc.setLineSpacing(dp(2), 1f);
        browserClear = dangerButton(getString(R.string.action_clear));
        browserClear.setOnClickListener(v -> askDanger(new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_browser_clear_title)
                .setMessage(R.string.dialog_browser_clear_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_clear, (dialog, which) ->
                        changeBrowser(until -> BrowserRpc.clearProfile(this, until), R.string.toast_browser_cleared, true))));
        browserDataRow = settingRow(getString(R.string.browser_data_title), dataDesc, browserClear);
        card.addView(browserDataRow, topMargin(14));

        addDivider(card, 14);
        TextView licensesDesc = text(getString(R.string.licenses_desc), 12, TEXT_DIM, false);
        licensesDesc.setLineSpacing(dp(2), 1f);
        TextView view = inlineAction(getString(R.string.action_view), GREEN_TEXT, true);
        view.setOnClickListener(v -> chooseLicense());
        card.addView(settingRow(getString(R.string.licenses_title), licensesDesc, view), topMargin(14));
        return card;
    }

    private interface BrowserChange {
        void run(long deadline) throws BridgeException;
    }

    private void setBrowserEnabled(boolean on) {
        changeBrowser(until -> BrowserRpc.setEnabled(this, on, until), 0, !on);
    }

    /** What ends the browser's work waits for a page to let go, so none of it runs here. */
    private void changeBrowser(BrowserChange change, int done, boolean endsTask) {
        setEnabled(browserStop, false);
        setEnabled(browserClear, false);
        new Thread(() -> {
            int message = done;
            try {
                String task = endsTask ? BrowserRpc.taskId(this) : "";
                change.run(SystemClock.uptimeMillis() + 10_000);
                if (endsTask) ControlClient.browserEnded(task);
            } catch (BridgeException e) {
                Log.w(TAG, "The browser could not be changed: " + e.code);
                message = R.string.toast_browser_failed;
            }
            final int toast = message;
            runOnUiThread(() -> {
                if (toast != 0) Toast.makeText(getApplicationContext(), toast, Toast.LENGTH_LONG).show();
                setEnabled(browserStop, true);
                setEnabled(browserClear, true);
                if (!isDestroyed()) updateUi();
            });
        }, "droidpod-browser").start();
    }

    /** Open-source licenses and notices in assets/. */
    private static final String[][] LICENSES = {
        {"Cefrium, CEF, Chromium, libtsgo", "THIRD_PARTY_NOTICES.md"},
        {"GNU LGPL 3.0", "LGPL-3.0.txt"},
        {"GNU GPL 3.0", "GPL-3.0.txt"},
        {"Cefrium NOTICE", "CEFRIUM_NOTICE.txt"},
        {"libtsgo (Apache 2.0)", "LIBTSGO_LICENSE.txt"},
        {"libtsgo NOTICE", "LIBTSGO_NOTICE.txt"},
    };

    private void chooseLicense() {
        String[] names = new String[LICENSES.length];
        for (int i = 0; i < names.length; i++) names[i] = LICENSES[i][0];
        new AlertDialog.Builder(this)
                .setTitle(R.string.licenses_title)
                .setItems(names, (dialog, which) -> showLicense(LICENSES[which][0], LICENSES[which][1]))
                .setNegativeButton(R.string.action_close, null)
                .show();
    }

    /** One of them has two megabytes, so it is a list whose rows are made when they are scrolled to. */
    private void showLicense(String name, String asset) {
        List<String> parts = new ArrayList<>();
        ArrayAdapter<String> rows = new ArrayAdapter<String>(this, 0, parts) {
            @Override
            public View getView(int position, View reuse, ViewGroup parent) {
                TextView row = (TextView) reuse;
                if (row == null) {
                    row = text("", 11, TEXT, false);
                    row.setTypeface(Typeface.MONOSPACE);
                    row.setPadding(dp(16), 0, dp(16), 0);
                }
                row.setText(getItem(position));
                return row;
            }
        };
        ListView list = new ListView(this);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setFastScrollEnabled(true);
        list.setAdapter(rows);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(name)
                .setView(list)
                .setPositiveButton(R.string.action_close, null)
                .show();
        new Thread(() -> {
            List<String> read = new ArrayList<>();
            try (BufferedReader in = new BufferedReader(
                    new InputStreamReader(getAssets().open(asset), StandardCharsets.UTF_8))) {
                StringBuilder part = new StringBuilder();
                int lines = 0;
                for (String line; (line = in.readLine()) != null; ) {
                    if (part.length() > 0) part.append('\n');
                    part.append(line);
                    if (++lines % 40 == 0) {
                        read.add(part.toString());
                        part.setLength(0);
                    }
                }
                read.add(part.toString());
            } catch (IOException e) {
                Log.w(TAG, "A license text could not be read: " + e.getClass().getSimpleName());
            }
            runOnUiThread(() -> {
                if (dialog.isShowing()) rows.addAll(read);
            });
        }, "droidpod-license").start();
    }

    // ---- Scripts ------------------------------------------------------------


    private LinearLayout buildScriptsCard() {
        LinearLayout card = card();
        card.addView(text(getString(R.string.settings_scripts_title), 16, TEXT, true));

        TextView desc = text(getString(R.string.settings_scripts_desc), 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));

        stopScripts = inlineAction(getString(R.string.action_stop_scripts), AMBER_TEXT, true);
        stopScripts.setOnClickListener(v -> stopRunningScripts());
        card.addView(stopScripts, topMargin(6));

        scriptsEmpty = text(getString(R.string.scripts_empty), 12, HINT, false);
        card.addView(scriptsEmpty, topMargin(12));

        scriptsListBox = new LinearLayout(this);
        scriptsListBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable lbg = new GradientDrawable();
        lbg.setCornerRadius(dp(10));
        lbg.setColor(BG);
        lbg.setStroke(dp(1), STROKE);
        scriptsListBox.setBackground(lbg);
        scriptsListBox.setVisibility(View.GONE);
        card.addView(scriptsListBox, topMargin(12));
        return card;
    }

    private void renderScripts(BridgeState st) {
        if (scriptsListBox == null) return;
        boolean known = "ok".equals(st.controlResult);
        setEnabled(stopScripts, known);
        List<BridgeState.SavedScript> scripts = st.savedScripts;
        scriptsEmpty.setVisibility(known && scripts.isEmpty() ? View.VISIBLE : View.GONE);
        scriptsListBox.setVisibility(scripts.isEmpty() ? View.GONE : View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (BridgeState.SavedScript sc : scripts) {
            sig.append(sc.name).append('|').append(sc.description).append('|').append(sc.codeHash).append('|').append(sc.runCount).append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastScriptsSignature)) return;
        lastScriptsSignature = nextSig;
        scriptsListBox.removeAllViews();
        for (int i = 0; i < scripts.size(); i++) {
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(STROKE);
                scriptsListBox.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            scriptsListBox.addView(buildScriptRow(scripts.get(i)));
        }
    }

    private String scriptMeta(BridgeState.SavedScript sc) {
        StringBuilder meta = new StringBuilder();
        meta.append(getString(R.string.script_meta_runs, (int) Math.min(Integer.MAX_VALUE, sc.runCount)));
        if (!sc.createdBy.isEmpty()) meta.append(" · ").append(getString(R.string.script_meta_by, sc.createdBy));
        return meta.toString();
    }

    private View buildScriptRow(BridgeState.SavedScript sc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView name = text(sc.name, 14, TEXT, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(name);
        if (!sc.description.isEmpty()) {
            TextView d = text(sc.description, 12, TEXT_DIM, false);
            d.setMaxLines(2);
            d.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(d, topMargin(2));
        }
        TextView meta = text(scriptMeta(sc), 12, TEXT_DIM, false);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(meta, topMargin(2));
        row.setClickable(true);
        row.setContentDescription(sc.name + ". " + scriptMeta(sc));
        row.setOnClickListener(v -> showScript(sc));
        return row;
    }

    private void stopRunningScripts() {
        new Thread(() -> {
            int message;
            try {
                message = ControlClient.stopRunningScripts() > 0
                        ? R.string.toast_scripts_stopping : R.string.toast_no_running_scripts;
            } catch (Exception e) {
                message = R.string.toast_script_unreachable;
            }
            final int toast = message;
            runOnUiThread(() -> Toast.makeText(this, toast, Toast.LENGTH_SHORT).show());
        }, "droidpod-script-stop").start();
    }

    /** Delete only the version the owner has reviewed. */
    private void showScript(BridgeState.SavedScript sc) {
        ScrollView box = new ScrollView(this);
        TextView code = text(getString(R.string.script_loading_code), 12, TEXT, false);
        code.setTypeface(Typeface.MONOSPACE);
        code.setPadding(dp(20), dp(8), dp(20), dp(8));
        box.addView(code);
        final String[] shownHash = {""};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(sc.name)
                .setView(box)
                .setPositiveButton(R.string.action_cancel, null)
                .setNegativeButton(R.string.action_delete, (d, w) -> confirmDeleteScript(sc, shownHash[0]))
                .show();
        Button delete = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        delete.setEnabled(false);
        new Thread(() -> {
            String text;
            String hash = "";
            try {
                ControlClient.ScriptCode c = ControlClient.scriptCode(sc.name);
                text = c.code;
                hash = c.hash;
            } catch (Exception e) {
                text = getString(R.string.toast_script_unreachable);
            }
            final String shown = text;
            final String loadedHash = hash;
            runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                code.setText(shown);
                if (!loadedHash.isEmpty()) {
                    shownHash[0] = loadedHash;
                    delete.setEnabled(true);
                }
            });
        }, "droidpod-script-code").start();
    }

    private void confirmDeleteScript(BridgeState.SavedScript sc, String codeHash) {
        askDanger(new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dialog_delete_script_title, sc.name))
                .setMessage(R.string.dialog_delete_script_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_delete, (d, w) -> deleteScript(sc, codeHash)));
    }

    private void deleteScript(BridgeState.SavedScript sc, String codeHash) {
        new Thread(() -> {
            String message;
            try {
                ControlClient.deleteScript(sc.name, codeHash);
                message = getString(R.string.toast_script_deleted, sc.name);
            } catch (ControlClient.ScriptChangedException e) {
                message = getString(R.string.toast_script_changed);
            } catch (Exception e) {
                message = getString(R.string.toast_script_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-script-delete").start();
    }

    private void unlockPairing() {
        setEnabled(pairingUnlockLink, false);
        new Thread(() -> {
            String message;
            try {
                ControlClient.unlockPairing();
                message = getString(R.string.toast_pairing_unlocked);
            } catch (Exception e) {
                message = getString(R.string.toast_pairing_unlock_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                setEnabled(pairingUnlockLink, true);
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-pairing-unlock").start();
    }

    private void releaseTakeControl() {
        setEnabled(endTakeControl, false);
        ControlClient.controlPool.execute(() -> {
            try {
                // The browser's turn ends here, with or without a server; tsfunnel
                // then ends a handoff of the phone and drops the viewer of either.
                try {
                    BrowserRpc.endHold(this, SystemClock.uptimeMillis() + 5000);
                } finally {
                    ControlClient.endTakeControl();
                }
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, R.string.take_control_error, Toast.LENGTH_LONG).show());
            }
            ControlClient.pollControl(this);
            runOnUiThread(() -> {
                setEnabled(endTakeControl, true);
                updateUi();
            });
        });
    }

    private void confirmRevokeAll() {
        askDanger(new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_revoke_all_title)
                .setMessage(R.string.dialog_revoke_all_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_revoke_all, (dialog, which) -> revokeAll()));
    }

    private void revokeAll() {
        setEnabled(revokeButton, false);
        new Thread(() -> {
            String message;
            try {
                int revoked = ControlClient.revokeAll(this);
                LegacyScreenCapture.release(this);
                message = getResources().getQuantityString(R.plurals.toast_revoked_all, revoked, revoked);
            } catch (Exception e) {
                message = getString(R.string.toast_revoke_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke").start();
    }

    private void saveHostname() {
        String host = SetupExtras.cleanHostname(hostInput.getText().toString());
        if (host.isEmpty()) {
            Toast.makeText(this, R.string.toast_hostname_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        hostInput.setText(host);
        hostInput.clearFocus();
        Intent svc = new Intent(this, BridgeService.class);
        svc.putExtra(Prefs.KEY_HOSTNAME, host);
        svc.putExtra(BridgeService.EXTRA_FORCE_RESTART, true);
        startForegroundService(svc);
        Toast.makeText(this, getString(R.string.toast_hostname_restarting, host), Toast.LENGTH_SHORT).show();
    }

    private void switchMode(String mode) {
        if (mode.equals(Prefs.networkMode(this))) return;
        BridgeService.setNetworkMode(this, mode);
        updateUi();
        Toast.makeText(this, Prefs.MODE_TAILNET.equals(mode)
                ? R.string.toast_mode_tailnet
                : R.string.toast_mode_funnel, Toast.LENGTH_SHORT).show();
    }

    /** Stores what the webhook fields hold. Returns false, with a toast, when the URL cannot be used. */
    private boolean saveWebhook(boolean announce) {
        String url = webhookUrlInput.getText().toString().trim();
        String secret = webhookSecretInput.getText().toString().trim();
        String packages = webhookPackagesInput.getText().toString().trim();
        if (!url.isEmpty() && !Prefs.looksLikeWebhookUrl(url)) {
            Toast.makeText(this, R.string.toast_webhook_url_invalid, Toast.LENGTH_SHORT).show();
            return false;
        }
        Prefs.saveWebhook(this, url, secret, packages);
        webhookUrlInput.setText(url);
        webhookSecretInput.setText(secret);
        webhookPackagesInput.setText(Prefs.webhookPackages(this));
        for (EditText e : new EditText[] {webhookUrlInput, webhookSecretInput, webhookPackagesInput}) {
            e.clearFocus();
        }
        if (announce) {
            Toast.makeText(this, url.isEmpty() ? R.string.toast_webhook_off : R.string.toast_webhook_saved,
                    Toast.LENGTH_SHORT).show();
        }
        updateUi();
        return true;
    }

    /** Saves the fields first, so the test always exercises what is on screen. */
    private void sendTestWebhook() {
        if (webhookTesting || !saveWebhook(false)) return;
        if (Prefs.webhookUrl(this).isEmpty()) {
            Toast.makeText(this, R.string.toast_webhook_add_url_first, Toast.LENGTH_SHORT).show();
            return;
        }
        webhookTesting = true;
        updateUi();
        new Thread(() -> {
            Webhooks.sendTestWebhook(this);
            runOnUiThread(() -> {
                webhookTesting = false;
                updateUi();
            });
        }, "droidpod-webhook-test").start();
    }

    private void bindPrompt(Button button, String prompt) {
        button.setVisibility(prompt == null ? View.GONE : View.VISIBLE);
        button.setOnClickListener(prompt == null ? null : v -> copy(getString(R.string.clipboard_agent_prompt), prompt, false));
    }

    private void copy(String what, String value, boolean sensitive) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || value == null || value.isEmpty()) return;
        ClipData clip = ClipData.newPlainText(what, value);
        if (sensitive) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, getString(R.string.toast_copied, what), Toast.LENGTH_SHORT).show();
        }
    }

    /** Opens a sign-in or help link, and only one that is on tailscale.com over https. */
    private void openTailscale(String url) {
        if (!SafeUrls.isTailscale(url)) {
            Toast.makeText(this, R.string.toast_not_tailscale_link, Toast.LENGTH_SHORT).show();
            return;
        }
        open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
    }

    private void open(Intent intent, Intent fallback) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            if (fallback != null) {
                open(fallback, null);
            } else {
                Toast.makeText(this, R.string.toast_cannot_open_screen, Toast.LENGTH_SHORT).show();
            }
        }
    }

    private Uri packageUri() {
        return Uri.parse("package:" + getPackageName());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncomingIntent(intent);
    }

    /**
     * Tailscale settings can arrive as extras on the intent that opens the
     * app, which is how adb provisions a device. This is the launcher
     * activity, so any other app on the phone can send the same intent: the
     * settings are only offered here, and applied when the user confirms.
     */
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String rawHost = intent.getStringExtra(Prefs.KEY_HOSTNAME);
        String rawKey = intent.getStringExtra(Prefs.KEY_AUTHKEY);
        if (rawHost == null && rawKey == null) return;
        // Offer them once: not again when the activity is rebuilt.
        intent.removeExtra(Prefs.KEY_HOSTNAME);
        intent.removeExtra(Prefs.KEY_AUTHKEY);

        String host = SetupExtras.cleanHostname(rawHost);
        String key = rawKey == null ? "" : rawKey.trim();
        if (!key.isEmpty() && !SetupExtras.isAuthKey(key)) {
            Toast.makeText(this, R.string.toast_ignored_bad_authkey, Toast.LENGTH_LONG).show();
            key = "";
        }
        SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
        boolean newHost = !host.isEmpty()
                && !host.equals(sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME));
        if (!newHost && key.isEmpty()) return;
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();

        StringBuilder message = new StringBuilder(getString(R.string.dialog_incoming_intro)).append("\n");
        if (newHost) message.append("\n").append(getString(R.string.dialog_incoming_hostname, host));
        if (!key.isEmpty()) {
            message.append("\n").append(getString(R.string.dialog_incoming_authkey));
        }
        message.append("\n\n").append(getString(R.string.dialog_incoming_footer));
        final String applyHost = newHost ? host : null;
        final String applyKey = key.isEmpty() ? null : key;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_incoming_title)
                .setMessage(message.toString())
                .setCancelable(false)
                .setNegativeButton(R.string.action_ignore, null)
                .setPositiveButton(R.string.action_apply, (d, which) -> {
                    if (applyHost != null && hostInput != null) hostInput.setText(applyHost);
                    BridgeService.start(this, applyHost, applyKey);
                })
                .create();
        dialog.setOnDismissListener(d -> {
            if (pendingSetupDialog == d) pendingSetupDialog = null;
        });
        dialog.show();
        // A window drawn over the dialog must not be able to pass a tap on to it.
        if (dialog.getWindow() != null) dialog.getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        for (int which : new int[] {AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button b = dialog.getButton(which);
            if (b != null) b.setFilterTouchesWhenObscured(true);
        }
        pendingSetupDialog = dialog;
    }

    private void requestLegacyScreenshotConsent() {
        if (!LegacyScreenCapture.isLegacy() || LegacyScreenCapture.ready()) return;
        MediaProjectionManager mgr =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mgr == null) return;
        long gen = LegacyScreenCapture.beginConsent();
        legacyConsentGen = gen;
        // The system dialog must not have the agent overlay drawn over it.
        PhoneAccessibilityService.hideOverlayNow();
        updateUi();
        try {
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_LEGACY_SCREENSHOT);
        } catch (Exception e) {
            // The dialog never showed; pending must not stick.
            LegacyScreenCapture.cancelConsent(gen);
            updateUi();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_LEGACY_SCREENSHOT) return;
        // Starting the capture service can take a moment; keep it off the UI thread.
        new Thread(() -> {
            boolean ok = LegacyScreenCapture.onConsentResult(this, resultCode, data);
            runOnUiThread(() -> {
                Toast.makeText(this, ok ? R.string.toast_legacy_screenshot_on
                        : R.string.toast_legacy_screenshot_off, Toast.LENGTH_LONG).show();
                updateUi();
            });
        }, "droidpod-legacy-consent").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        PhoneAccessibilityService.dismissBlackScreenNow();
        if (!BridgeState.get().serviceRunning) BridgeService.ensureStarted(this);
        BridgeService.refreshPowerAndDataState(this);
        BridgeService.refreshAlertNotification(this);
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(refresher);
    }

    // ---- View helpers -----------------------------------------------------

    /** Progressive setup row: aligned vertical rail across completed rows and active card. */
    private final class SetupStep {
        final LinearLayout view;
        final TextView icon;
        final TextView titleView;
        final TextView desc;
        final LinearLayout progressBox;
        final LinearLayout subDoneRow;
        final TextView subDoneText;
        final LinearLayout subWaitRow;
        final TextView subWaitText;
        final Button action;
        private Runnable onAction;
        private int shownState = -1;
        private boolean shownExpanded = false;

        SetupStep(int index, String title, Runnable onHeaderTap) {
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.VERTICAL);

            LinearLayout header = new LinearLayout(MainActivity.this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setMinimumHeight(dp(36));

            icon = new TextView(MainActivity.this);
            icon.setGravity(Gravity.CENTER);
            icon.setTextSize(11);
            icon.setTypeface(Typeface.DEFAULT_BOLD);
            icon.setIncludeFontPadding(false);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(22), dp(22));
            ilp.rightMargin = dp(12);
            header.addView(icon, ilp);

            titleView = text(index + ". " + title, 14, TEXT, true);
            header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            view.addView(header);

            desc = text("", 13, TEXT_DIM, false);
            desc.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams dlp = topMargin(8);
            dlp.leftMargin = dp(34);
            view.addView(desc, dlp);

            // Multi-stage progress block (used while connecting / issuing ACME TLS certificate).
            progressBox = new LinearLayout(MainActivity.this);
            progressBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams plp = topMargin(10);
            plp.leftMargin = dp(34);
            view.addView(progressBox, plp);

            subDoneRow = new LinearLayout(MainActivity.this);
            subDoneRow.setOrientation(LinearLayout.HORIZONTAL);
            subDoneRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView check = new TextView(MainActivity.this);
            check.setText("✓");
            check.setTextSize(12);
            check.setTextColor(GREEN_TEXT);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams clp = wrap();
            clp.rightMargin = dp(8);
            subDoneRow.addView(check, clp);
            subDoneText = text("", 13, TEXT, true);
            subDoneRow.addView(subDoneText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subDoneRow);

            subWaitRow = new LinearLayout(MainActivity.this);
            subWaitRow.setOrientation(LinearLayout.HORIZONTAL);
            subWaitRow.setGravity(Gravity.CENTER_VERTICAL);
            ProgressBar spin = makeSpinner(GREEN_TEXT);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(15), dp(15));
            slp.rightMargin = dp(8);
            subWaitRow.addView(spin, slp);
            subWaitText = text("", 13, TEXT_DIM, false);
            subWaitText.setLineSpacing(dp(2), 1f);
            subWaitRow.addView(subWaitText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subWaitRow, topMargin(6));

            action = button("", true);
            action.setMinWidth(dp(180));
            action.setMinimumWidth(dp(180));
            action.setPadding(dp(20), 0, dp(20), 0);
            action.setOnClickListener(v -> {
                if (onAction != null) onAction.run();
            });
            LinearLayout.LayoutParams alp = topMargin(12, true);
            alp.leftMargin = dp(34);
            view.addView(action, alp);

            if (onHeaderTap != null) {
                header.setOnClickListener(v -> onHeaderTap.run());
            }
        }

        void setTitle(String title) {
            setText(titleView, title);
        }

        void set(int state, boolean expanded, String description, String actionLabel, boolean primary,
                 Runnable run, String subDone, String subProgress) {
            boolean showDetail = expanded && state != DONE;
            if (state != shownState || showDetail != shownExpanded) {
                shownState = state;
                shownExpanded = showDetail;

                GradientDrawable cardBg = new GradientDrawable();
                cardBg.setCornerRadius(dp(12));
                if (showDetail) {
                    cardBg.setColor(SURFACE);
                    cardBg.setStroke(dp(1), state == TODO ? BUTTON_STROKE : STROKE);
                    view.setPadding(dp(16), dp(14), dp(16), dp(16));
                } else {
                    cardBg.setColor(Color.TRANSPARENT);
                    // Keep the exact same horizontal inset as active cards so all 5 icons share one vertical axis.
                    view.setPadding(dp(16), dp(6), dp(16), dp(6));
                }
                view.setBackground(cardBg);

                GradientDrawable ibg = new GradientDrawable();
                ibg.setShape(GradientDrawable.OVAL);
                if (state == DONE) {
                    ibg.setColor(GREEN_PRIMARY);
                    icon.setText("✓");
                    icon.setTextColor(Color.WHITE);
                    titleView.setTextColor(TEXT_DIM);
                } else if (showDetail) {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(2), state == TODO ? GREEN : GREEN_TEXT);
                    icon.setText("");
                    titleView.setTextColor(TEXT);
                } else {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(1.5f), 0xFF484F58);
                    icon.setText("");
                    titleView.setTextColor(TEXT_DIM);
                }
                icon.setBackground(ibg);
            }

            boolean showDesc = showDetail && description != null;
            desc.setVisibility(showDesc ? View.VISIBLE : View.GONE);
            if (showDesc) setText(desc, description);

            boolean showProgress = showDetail && (subDone != null || subProgress != null);
            progressBox.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            if (showProgress) {
                boolean hasDone = subDone != null;
                subDoneRow.setVisibility(hasDone ? View.VISIBLE : View.GONE);
                if (hasDone) setText(subDoneText, subDone);
                boolean hasWait = subProgress != null;
                subWaitRow.setVisibility(hasWait ? View.VISIBLE : View.GONE);
                if (hasWait) {
                    setText(subWaitText, subProgress);
                    ((LinearLayout.LayoutParams) subWaitRow.getLayoutParams()).topMargin = hasDone ? dp(6) : 0;
                }
            }

            boolean showAction = showDetail && state == TODO && actionLabel != null;
            action.setVisibility(showAction ? View.VISIBLE : View.GONE);
            if (showAction) {
                setText(action, actionLabel);
                styleButton(action, primary);
            }
            onAction = run;
        }
    }

    private ProgressBar makeSpinner(int tintColor) {
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        pb.setIndeterminate(true);
        pb.setIndeterminateTintList(ColorStateList.valueOf(tintColor));
        return pb;
    }

    private void styleBanner(int fill, int stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(fill);
        bg.setStroke(dp(1), stroke);
        statusBanner.setBackground(bg);
    }

    private void showStatusIndicator(boolean spinning, int color) {
        statusSpinner.setVisibility(spinning ? View.VISIBLE : View.GONE);
        statusDot.setVisibility(spinning ? View.GONE : View.VISIBLE);
        if (spinning) {
            statusSpinner.setIndeterminateTintList(ColorStateList.valueOf(color));
        } else {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(color);
            statusDot.setBackground(bg);
        }
    }

    private void styleSegTab(TextView tab, boolean active) {
        Object cur = tab.getTag();
        if (cur != null && (Boolean) cur == active) return;
        tab.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? 0xFF2D333B : Color.TRANSPARENT);
        tab.setBackground(bg);
        tab.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView modeSegment(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(44));
        t.setPadding(dp(10), dp(10), dp(10), dp(10));
        return t;
    }

    private void styleModeSegment(TextView seg, boolean active) {
        Object cur = seg.getTag();
        if (cur != null && (Boolean) cur == active) return;
        seg.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? GREEN_PRIMARY : Color.TRANSPARENT);
        seg.setBackground(bg);
        seg.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView inlineAction(String label, int color, boolean trailing) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setMinHeight(dp(44));
        t.setGravity(Gravity.CENTER);
        // Align the trailing inline link flush with the card's right edge (matching Pause / Revoke All / Switch).
        t.setPadding(dp(10), dp(8), trailing ? dp(2) : dp(10), dp(8));
        return t;
    }

    private View settingRow(String title, TextView detail, View control) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(title, 14, TEXT, true));
        col.addView(detail, topMargin(2));

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams clp = wrap();
        clp.leftMargin = dp(12);
        row.addView(control, clp);
        return row;
    }

    private void addDivider(LinearLayout card, int topDp) {
        View divider = new View(this);
        divider.setBackgroundColor(STROKE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(topDp);
        card.addView(divider, lp);
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(SURFACE);
        bg.setStroke(dp(1), STROKE);
        card.setBackground(bg);
        return card;
    }

    private EditText field(String value, String hint, int inputType) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setText(value);
        e.setHint(hint);
        e.setHintTextColor(HINT);
        e.setTextColor(TEXT);
        e.setTextSize(14);
        e.setTypeface(Typeface.MONOSPACE);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(12), 0, dp(12), 0);
        e.setMinHeight(dp(48));
        e.setMinimumHeight(dp(48));
        if (Build.VERSION.SDK_INT >= 26) e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        e.setOnFocusChangeListener((v, focused) -> {
            if (focused) revealFocusedField();
        });
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(BG);
        bg.setStroke(dp(1), BUTTON_STROKE);
        e.setBackground(bg);
        return e;
    }

    private void revealFocusedField() {
        if (keyboardHeight <= 0) return;
        scroll.post(() -> {
            View focused = getCurrentFocus();
            if (!(focused instanceof EditText) || keyboardHeight <= 0) return;
            Rect r = new Rect(0, 0, focused.getWidth(), focused.getHeight());
            scroll.offsetDescendantRectToMyCoords(focused, r);
            int top = scroll.getScrollY() + scroll.getPaddingTop() + dp(36);
            int bottom = scroll.getScrollY() + scroll.getHeight() - keyboardHeight - dp(16);
            if (r.bottom > bottom) {
                scroll.smoothScrollBy(0, r.bottom - bottom);
            } else if (r.top < top) {
                scroll.smoothScrollBy(0, r.top - top);
            }
        });
    }

    private LinearLayout.LayoutParams fieldParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(6);
        return lp;
    }

    private TextView text(String value, int sp, int color, boolean medium) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setStateListAnimator(null);
        styleButton(b, primary);
        return b;
    }

    /** Shows a question whose yes takes something away; that button is red. */
    private static AlertDialog askDanger(AlertDialog.Builder question) {
        AlertDialog dialog = question.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(RED);
        return dialog;
    }

    private Button dangerButton(String label) {
        Button b = button(label, false);
        b.setTextColor(RED);
        b.setTag(null);
        return b;
    }

    private void styleButton(Button b, boolean primary) {
        Object current = b.getTag();
        if (current != null && (Boolean) current == primary) return;
        b.setTag(primary);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(9));
        bg.setColor(primary ? GREEN_PRIMARY : BUTTON);
        if (!primary) bg.setStroke(dp(1), BUTTON_STROKE);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(9));
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, mask));
        b.setTextColor(primary ? Color.WHITE : TEXT);
    }

    private LinearLayout buttonRow(Button first, Button second) {
        LinearLayout row = new LinearLayout(this);
        row.addView(first, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(second, lp);
        return row;
    }

    private static void setText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    private static void setEnabled(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.4f);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams topMargin(int dps) {
        return topMargin(dps, false);
    }

    private LinearLayout.LayoutParams topMargin(int dps, boolean wrapWidth) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                wrapWidth ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dps);
        return lp;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
