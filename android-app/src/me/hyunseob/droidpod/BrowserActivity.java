package me.hyunseob.droidpod;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.res.Configuration;
import android.view.ActionMode;
import android.view.WindowInsetsController;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.autofill.AutofillManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.BrowserRpc.Navigation;
import me.hyunseob.droidpod.browser.BrowserException;
import me.hyunseob.droidpod.browser.BrowserSessionManager;
import me.hyunseob.droidpod.browser.BrowserSessionManager.LocalView;
import me.hyunseob.droidpod.browser.BrowserSessionManager.OwnerStatus;
import me.hyunseob.droidpod.browser.BrowserSessionManager.State;
import me.hyunseob.droidpod.browser.BrowserSessionManager.TabInfo;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Mode;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Presentation;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.SurfaceHost;

/** Private, on-device viewer. Its lifetime is deliberately independent of the owner's turn. */
public final class BrowserActivity extends Activity implements SurfaceHost {
    private static final int TEXT = 0xfff1f3f5, DIM = 0xff9aa4b0, BLUE = 0xff38bdf8, GREEN = 0xff34d399;
    private static final int BAR = 0xff11161d, PANEL = 0xff181c23;
    private static final int MAX_MOUNT_ATTEMPTS = 3;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "browser-phone"));
    private ListView tabRows;
    private BrowserPrompts prompts = new BrowserPrompts(this, null);
    private ActionMode selection;
    private boolean fullscreen, firstStart = true;
    private ProgressBar loading;
    private TextView stop, recover;
    private BrowserRpc rpc;
    private LocalView view;
    private BrowserCanvasView canvas;
    private FrameLayout root, content, sheet;
    private LinearLayout toolbar, tip, pill;
    private View dot, divider;
    private TextView count, warning, primary, separator, end, agent, empty, retry;
    private String watchOwner;
    private EditText address;
    private View surface;
    private ProgressBar progress;
    private AgentOverlay overlay;
    private PhoneAccessibilityService overlayService;
    private long nextOverlayCheck;
    private boolean keyboardVisible, busy, returning, notice;
    private int mountAttempts;
    private volatile boolean resumed;
    private int bottomInset;
    private String dismissed = "";
    private final Runnable poll = new Runnable() {
        @Override public void run() {
            if (!resumed || isFinishing()) return;
            refresh();
            main.postDelayed(this, 150);
        }
    };

    static void open(Context ctx) {
        ctx.startActivity(BrowserDisplay.intent(ctx));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        rpc = BrowserRpc.get(this);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::onBackPressed);
        }
        build();
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing()) return;
        resumed = true;
        BrowserDisplay.resumed(this);
        poll.run();
    }

    @Override protected void onPause() {
        resumed = false;
        main.removeCallbacks(poll);
        if (canvas != null) {
            prompts.dismiss();
            if (fullscreen && view != null) rpc.exitFullscreen(view);
            fullscreen(false);
            canvas.clearControl();
            rpc.detach(canvas);
            hideOverlay();
            dismissSheet();
            rpc.pauseSurface(this, prompts.pendingPicker());
            showSurface(null);
            canvas.clearFrame();
            view = null;
        }
        BrowserDisplay.paused(this);
        super.onPause();
    }

    @Override protected void onDestroy() {
        prompts.destroy();
        rpc.hideSurface(this, false);
        worker.shutdown();
        super.onDestroy();
    }

    boolean foreground() { return resumed && !isFinishing() && !isDestroyed(); }

    @Override public boolean active() {
        return foreground() && !Prefs.isPaused(this) && Prefs.browserEnabled(this) && unlocked();
    }

    @Override public void onBackPressed() {
        if (sheet != null) dismissSheet();
        else if (address != null && address.isFocused()) stopEditing();
        else if (fullscreen && view != null) {
            rpc.exitFullscreen(view);
            fullscreen(false);
        } else if (selection != null) selection.finish();
        else {
            LocalView seen = rpc.localView();
            if (seen.controlling() && seen.back()) {
                command(until -> {
                    try {
                        rpc.localNavigate(seen, Navigation.BACK, "", until);
                    } catch (BrowserException failure) {
                        if (!failure.code.equals("no_history")) throw failure;
                        if (popup(seen)) rpc.localNavigate(seen, Navigation.CLOSE, seen.page(), until);
                        else main.post(() -> rootBack(seen));
                    }
                });
            } else rootBack(seen);
        }
    }

    private static boolean popup(LocalView seen) {
        return seen.controlling() && seen.status().tabs().stream().anyMatch(t -> t.label().equals(seen.page())
                && t.opener() != null && !t.opener().isEmpty());
    }

    private void rootBack(LocalView seen) {
        if (!active() || !seen.page().equals(rpc.localView().page())) return;
        if (popup(seen)) {
            command(until -> rpc.localNavigate(seen, Navigation.CLOSE, seen.page(), until));
        } else moveTaskToBack(true);
    }

    @Override public void onActionModeStarted(ActionMode mode) {
        super.onActionModeStarted(mode);
        if (surface != null && !address.isFocused()) selection = mode;
    }

    @Override public void onActionModeFinished(ActionMode mode) {
        if (selection == mode) selection = null;
        super.onActionModeFinished(mode);
    }

    @Override public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        rpc.configureSurfaces();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (!prompts.result(request, result, data)) super.onActivityResult(request, result, data);
    }

    BrowserPrompts canvasPrompts() { return prompts(canvas); }

    private boolean unlocked() {
        return !getSystemService(android.app.KeyguardManager.class).isKeyguardLocked()
                && getSystemService(android.os.PowerManager.class).isInteractive();
    }

    // ACTION_OPEN_DOCUMENT can return before onResume. Only its original callback survives.
    boolean acceptsPrompt(Presentation token, boolean file) {
        return token != null && token.host() == this && !returning && !isFinishing() && !isDestroyed()
                && (file || resumed) && unlocked() && rpc.accepts(token, file);
    }

    public BrowserPrompts pagePrompts(Presentation token) {
        return prompts.token == token && acceptsPrompt(token, false) ? prompts : null;
    }

    BrowserPrompts prompts(View source) {
        return view != null && source != null && source == (view.surface() ? surface : canvas)
                ? pagePrompts(prompts.token) : null;
    }

    void fullscreen(boolean show) {
        if (fullscreen == show) return;
        fullscreen = show;
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                if (show) {
                    controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    controller.hide(WindowInsets.Type.systemBars());
                } else controller.show(WindowInsets.Type.systemBars());
            }
        } else {
            root.setSystemUiVisibility(show ? View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY : View.SYSTEM_UI_FLAG_VISIBLE);
        }
        root.requestApplyInsets();
        fitControls();
    }

    private void build() {
        root = new FrameLayout(this);
        root.setId(R.id.browser_private);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(BAR);
        LinearLayout column = column();
        root.addView(column, new FrameLayout.LayoutParams(-1, -1));
        toolbar = row();
        toolbar.setPadding(dp(10), 0, dp(2), 0);
        column.addView(toolbar, new LinearLayout.LayoutParams(-1, dp(52)));
        LinearLayout box = row();
        box.setBackground(round(0xff232932, 20, 0, 0));
        box.setPadding(dp(12), 0, dp(12), 0);
        toolbar.addView(box, new LinearLayout.LayoutParams(0, dp(40), 1));
        address = new EditText(this);
        address.setId(R.id.browser_private);
        address.setSaveEnabled(false);
        // Chromium supplies virtual fields under the local surface. Exclude only the omnibox.
        address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        address.setSingleLine();
        address.setSelectAllOnFocus(true);
        address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        address.setImeOptions(EditorInfo.IME_ACTION_GO | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        address.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8192)});
        address.setTextSize(15);
        address.setTextColor(TEXT);
        address.setHintTextColor(DIM);
        address.setHint(R.string.browser_address);
        address.setBackground(null);
        address.setPadding(0, 0, 0, 0);
        address.setOnFocusChangeListener((v, focus) -> {
            if (view == null) return;
            displayAddress();
            if (focus) {
                canvas.dismissKeyboard();
                address.selectAll();
            }
        });
        address.setOnEditorActionListener((v, action, key) -> {
            if (action != EditorInfo.IME_ACTION_GO && (key == null || key.getKeyCode() != KeyEvent.KEYCODE_ENTER)) return false;
            if (key == null || key.getAction() == KeyEvent.ACTION_DOWN) submit();
            return true;
        });
        box.addView(address, new LinearLayout.LayoutParams(0, -1, 1));
        stop = button(box, "×", R.string.browser_stop_loading, () -> {
            if (view != null) rpc.stop(view);
        });
        stop.setTextSize(23);
        stop.setVisibility(View.GONE);
        loading = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        loading.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(BLUE));
        loading.setProgressTintList(android.content.res.ColorStateList.valueOf(BLUE));
        loading.setVisibility(View.GONE);
        column.addView(loading, new LinearLayout.LayoutParams(-1, Math.round(2.5f * getResources().getDisplayMetrics().density)));
        box.setOnClickListener(v -> editAddress());
        FrameLayout tabs = new FrameLayout(this);
        count = label(13, TEXT);
        count.setGravity(Gravity.CENTER);
        count.setIncludeFontPadding(false);
        count.setHorizontallyScrolling(false); // Auto-size against the actual square even in single-line mode.
        count.setAutoSizeTextTypeUniformWithConfiguration(7, 13, 1, TypedValue.COMPLEX_UNIT_DIP);
        count.setTypeface(Typeface.DEFAULT_BOLD);
        count.setBackground(round(0, 6, TEXT, 2));
        tabs.addView(count, new FrameLayout.LayoutParams(dp(23), dp(23), Gravity.CENTER));
        tabs.setOnClickListener(v -> showSheet(true));
        toolbar.addView(tabs, new LinearLayout.LayoutParams(dp(48), dp(48)));
        TextView menu = button(toolbar, "⋮", R.string.browser_menu, () -> showSheet(false));
        menu.setTextSize(26);
        tip = row();
        tip.setBackgroundColor(PANEL);
        tip.setPadding(dp(10), 0, 0, 0);
        warning = label(12, 0xfffde68a);
        warning.setSingleLine(false);
        warning.setText(R.string.browser_notice);
        tip.addView(warning, flex());
        button(tip, "+ " + getString(R.string.browser_new), 0, this::newTab).setTextColor(BLUE);
        button(tip, "×", R.string.action_dismiss, () -> {
            dismissed = noticeKey();
            notice = false;
            fitControls();
        }).setTextSize(21);
        column.addView(tip, new LinearLayout.LayoutParams(-1, -2));
        content = new FrameLayout(this);
        content.setBackgroundColor(0xff10151c);
        column.addView(content, new LinearLayout.LayoutParams(-1, 0, 1));
        canvas = new BrowserCanvasView(this, rpc.inputs);
        content.addView(canvas, new FrameLayout.LayoutParams(-1, -1));
        empty = label(14, DIM);
        empty.setGravity(Gravity.CENTER);
        empty.setText(R.string.browser_empty);
        empty.setOnClickListener(v -> editAddress());
        content.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        recover = label(15, BLUE);
        recover.setText(R.string.browser_recover);
        recover.setPadding(dp(16), dp(16), dp(16), dp(16));
        recover.setOnClickListener(v -> {
            LocalView seen = view;
            command(until -> rpc.recover(seen, until));
        });
        FrameLayout.LayoutParams recovery = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        recovery.topMargin = dp(56);
        content.addView(recover, recovery);
        retry = label(15, BLUE);
        retry.setText(R.string.action_retry);
        retry.setPadding(dp(16), dp(16), dp(16), dp(16));
        retry.setOnClickListener(v -> {
            mountAttempts = 0;
            LocalView seen = view;
            if (seen != null && seen.status().state() == State.OWNER_TABS) command(until -> rpc.localTake(seen, until));
            else refresh();
        });
        content.addView(retry, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        progress = new ProgressBar(this);
        progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(BLUE));
        progress.setVisibility(View.GONE);
        content.addView(progress, new FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER));

        buildPill();
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                keyboardVisible = insets.isVisible(WindowInsets.Type.ime());
                bottomInset = bars.bottom;
                v.setPadding(bars.left, bars.top, bars.right, Math.max(bottomInset, insets.getInsets(WindowInsets.Type.ime()).bottom));
            } else {
                bottomInset = insets.getSystemWindowInsetBottom();
                keyboardVisible = bottomInset > dp(100);
                v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                        insets.getSystemWindowInsetRight(), bottomInset);
            }
            FrameLayout.LayoutParams p = (FrameLayout.LayoutParams) pill.getLayoutParams();
            p.setMargins(dp(10), 0, dp(10), dp(8) + dp(AgentOverlay.LABEL_BOTTOM_DP) - dp(5));
            pill.setLayoutParams(p);
            fitControls();
            return insets;
        });
        root.requestFocus();
        setContentView(root);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void buildPill() {
        pill = row();
        // A 38dp pill, with the same 48dp touch targets as the toolbar.
        pill.setBackground(new InsetDrawable(round(AgentOverlay.LABEL_FILL, 19, 0x1affffff, 1), 0, dp(5), 0, dp(5)));
        pill.setPadding(dp(12), 0, dp(5), 0);
        pill.setElevation(dp(2));
        dot = new View(this);
        int diameter = dp(AgentOverlay.LABEL_DOT_DP);
        pill.addView(dot, new LinearLayout.LayoutParams(diameter, diameter));
        agent = label(13, AgentOverlay.LABEL_TEXT);
        agent.setTypeface(AgentOverlay.LABEL_FONT);
        agent.setLetterSpacing(.01f);
        agent.setTextSize(TypedValue.COMPLEX_UNIT_PX, AgentOverlay.labelSizePx(getResources()));
        agent.setPadding(dp(8), 0, dp(12), 0);
        agent.setMaxWidth(dp(245));
        pill.addView(agent, new LinearLayout.LayoutParams(-2, -2, 1));
        divider = new View(this);
        divider.setBackgroundColor(0x28ffffff);
        pill.addView(divider, new LinearLayout.LayoutParams(dp(1), dp(16)));
        primary = pillAction("", this::primaryAction);
        separator = label(13, DIM);
        separator.setText("·");
        pill.addView(separator);
        end = pillAction(getString(R.string.browser_end_short), this::confirmClose);
        root.addView(pill, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
    }

    private TextView pillAction(String text, Runnable click) {
        TextView action = button(pill, text, 0, click);
        action.setTypeface(Typeface.DEFAULT_BOLD);
        action.setTextColor(AgentOverlay.LABEL_DOT);
        action.setTextSize(TypedValue.COMPLEX_UNIT_PX, AgentOverlay.labelSizePx(getResources()));
        action.setPadding(dp(10), 0, dp(10), 0);
        return action;
    }

    private String noticeKey() { return view.status().takeover() + "/" + view.page(); }

    private void fitControls() {
        if (view == null) return;
        visible(toolbar, !fullscreen);
        boolean pending = view.controlling() && view.progress() < 100 && !fullscreen;
        visible(stop, pending);
        visible(loading, pending);
        loading.setIndeterminate(pending && (view.progress() <= 1 || view.progress() == 99));
        loading.setProgress(Math.max(4, view.progress()));
        visible(tip, notice && !keyboardVisible && !fullscreen);
        visible(warning, notice && !keyboardVisible && !fullscreen);
        boolean held = view.status().state() == State.DISCONNECTED && view.status().locked();
        boolean showPill = (!view.status().task().isEmpty() || held) && !fullscreen && !keyboardVisible && sheet == null;
        visible(pill, showPill);
        // Keep fixed bottom controls reachable behind the floating owner actions.
        FrameLayout.LayoutParams layout = (FrameLayout.LayoutParams) canvas.getLayoutParams();
        int reserve = showPill && view.controlling() && !view.surface()
                ? dp(48 + 8 + AgentOverlay.LABEL_BOTTOM_DP - 5) : 0;
        if (layout.bottomMargin != reserve) {
            layout.bottomMargin = reserve;
            canvas.setLayoutParams(layout);
        }
    }

    private void refresh() {
        if (!foreground()) return;
        LocalView next = rpc.attach(canvas);
        OwnerStatus s = next.status();
        if (!s.available() || Prefs.isPaused(this)) {
            prompts.destroy();
            canvas.clearControl();
            rpc.hideSurface(this, false);
            hideOverlay();
            finish();
            return;
        }
        boolean owner = next.controlling();
        boolean tab = !next.page().isEmpty();
        boolean remote = !owner && s.state() == State.OWNER;
        // The phone block and browser record are persisted separately. A crash can leave just one.
        boolean stuck = s.state() == State.IDLE && (s.locked() || TakeControl.browserHeld(this));
        boolean changed = view == null || owner != view.controlling() || stuck != (recover.getVisibility() == View.VISIBLE)
                || s.locked() != view.status().locked() || !next.page().equals(view.page()) || s.takeover() != view.status().takeover()
                || s.state() != view.status().state() || !s.task().equals(view.status().task());
        boolean sameFrame = view != null && tab && next.live() && view.live()
                && !next.surface() && !view.surface() && next.page().equals(view.page())
                && next.loaded() == view.loaded() && (!changed || next.url().equals(view.url()));
        if (!sameFrame) canvas.clearFrame();
        if (!changed && next.document() != view.document()) prompts.destroy();
        boolean foreground = owner && active();
        if (!returning && (!foreground || !next.live() || next.surface())) canvas.clearControl();
        if (owner && !foreground) {
            prompts.dismiss();
            rpc.hideSurface(this, false);
            showSurface(null);
        }
        if (sheet != null && !changed) refreshSheet(view.status().tabs(), s.tabs());
        if (changed) {
            mountAttempts = 0;
            prompts.destroy();
            fullscreen(false);
            dismissSheet();
            stopEditing();
            if (surface != null) showSurface(null);
        }
        view = next;
        if (changed) {
            boolean manual = owner && s.task().isEmpty();
            watchOwner = AgentOverlay.sanitizeOwner(this, agentName(s.client()));
            agent.setText(switch (s.state()) {
                case READY -> getString(R.string.overlay_controlling, watchOwner);
                case WAITING -> getString(R.string.browser_wait);
                case OWNER -> getString(manual ? R.string.browser_agents_held
                        : next.localOwner() ? R.string.browser_owner : R.string.browser_remote);
                case DISCONNECTED -> getString(R.string.browser_disconnected);
                case OWNER_TABS -> getString(R.string.browser_status_owner_tabs);
                case IDLE -> "";
            });
            dot.setBackground(round(owner ? GREEN : AgentOverlay.LABEL_DOT, 4, 0, 0));
            primary.setText(owner ? R.string.browser_return : R.string.browser_take);
            visible(divider, !remote);
            visible(primary, !remote && !manual && (!owner || tab));
            visible(separator, owner && tab && !manual);
            visible(end, owner && !manual);
            address.setEnabled(owner || idle());
            visible(recover, stuck);
            empty.setText(stuck ? R.string.browser_status_locked : R.string.browser_empty);
            if (firstStart && idle()) {
                editAddress();
                address.post(() -> {
                    if (active() && address.isFocused()) editAddress();
                });
            }
            firstStart = false;
            if (s.state() == State.OWNER_TABS && !busy) command(until -> rpc.localTake(next, until));
        }
        syncOverlay(s);
        primary.setEnabled(!busy);
        end.setEnabled(!busy);
        int total = s.tabs().size();
        String n = total > 99 ? "99+" : Integer.toString(total);
        if (!n.contentEquals(count.getText())) count.setText(n);
        View badge = (View) count.getParent();
        String description = getString(R.string.browser_tabs, total);
        if (!TextUtils.equals(description, badge.getContentDescription())) badge.setContentDescription(description);
        notice = owner && !noticeKey().equals(dismissed) && next.agentUsed();
        fitControls();
        if (!address.isFocused()) displayAddress();
        visible(canvas, tab && !next.surface());
        boolean failed = owner && tab && !next.live() && !busy && mountAttempts >= MAX_MOUNT_ATTEMPTS;
        boolean retained = s.state() == State.OWNER_TABS && !busy;
        visible(retry, failed || retained);
        // A popup can already contain a document while its address is blank.
        boolean newTab = tab && next.url().isEmpty() && s.tabs().get(s.selectedIndex()).opener() == null;
        visible(empty, !tab || owner && newTab && !returning && !failed);
        visible(progress, next.returning() || busy && (returning || owner && !next.live() || !tab));
        if (foreground && tab && !returning) {
            if (next.live()) {
                if (!busy) mountAttempts = 0;
                showSurface(rpc.surface(this, next));
                Presentation token = rpc.presentation(this, next);
                if (prompts.token != token) {
                    prompts.destroy();
                    prompts = new BrowserPrompts(this, token);
                }
                if (!next.surface()) canvas.control(next, token);
            } else if (!busy) {
                showSurface(null);
                if (failed) return;
                mountAttempts++;
                command(until -> rpc.ensureLocal(next, this, until));
            }
        }
    }

    private void showSurface(View next) {
        if (surface == next) return;
        if (surface != null) content.removeView(surface);
        surface = next;
        if (next == null) return;
        next.setId(R.id.browser_private);
        next.setSaveFromParentEnabled(false);
        content.addView(next, 0, new FrameLayout.LayoutParams(-1, -1));
        next.setFocusableInTouchMode(true);
        if (!address.isFocused()) next.requestFocus();
    }

    private String agentName(String id) {
        for (BridgeState.ConnectedClient c : BridgeState.get().connectedClients) {
            if (id.equals(c.clientId) && c.clientName != null && !c.clientName.isBlank()) return c.clientName.trim();
        }
        return getString(R.string.overlay_default_agent);
    }

    private void syncOverlay(OwnerStatus state) {
        PhoneAccessibilityService service = PhoneAccessibilityService.instance;
        if (service == null || busy || state.state() != State.READY || state.task().isEmpty()
                || Prefs.isPaused(this) || !Prefs.showOverlayEnabled(this)
                || service.blackScreen != null || LegacyScreenCapture.consentPending()) {
            hideOverlay();
            return;
        }
        // browserOverlay walks accessibility windows. Check the cheap switches on every poll.
        long now = SystemClock.uptimeMillis();
        if (service == overlayService && now < nextOverlayCheck) return;
        AgentOverlay next = service.browserOverlay();
        if (next != overlay) hideOverlay();
        overlayService = service;
        nextOverlayCheck = now + 1000;
        overlay = next;
        if (overlay != null) overlay.showBrowser(watchOwner);
    }

    void actionStarted(String client, String task) {
        if (!active() || busy || view == null || view.status().state() != State.READY) return;
        OwnerStatus live = rpc.localView().status();
        if (live.state() != State.READY || !task.equals(live.task()) || !client.equals(live.client())
                || !task.equals(view.status().task())) return;
        syncOverlay(live);
        if (overlay != null) overlay.browserActionStarted();
    }

    void actionEnded() {
        if (overlay == null) return;
        overlay.browserActionEnded();
        if (rpc.localView().status().state() != State.READY) hideOverlay();
    }

    void pointer(String page, long document, int x, int y, int scroll) {
        if (!active() || overlay == null || view == null || busy || sheet != null || !Prefs.showOverlayEnabled(this)
                || !view.page().equals(page) || view.document() != document || rpc.localView().status().state() != State.READY) return;
        int[] point = canvas.screen(x, y);
        if (point != null) overlay.browserPoint(point[0], point[1], scroll);
    }

    private void hideOverlay() {
        if (overlay != null) overlay.hideBrowser();
        overlay = null;
        overlayService = null;
    }

    private void primaryAction() {
        if (view.controlling()) finishTurn(true);
        else {
            hideOverlay();
            LocalView seen = view;
            command(until -> rpc.localTake(seen, until));
        }
    }

    private void confirmClose() {
        LocalView seen = view;
        prompts.show(new AlertDialog.Builder(this)
                .setTitle(R.string.browser_close_all)
                .setMessage(seen.status().task().isEmpty() ? R.string.browser_confirm_close : R.string.dialog_browser_stop_message)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.browser_close_all, (dialog, which) -> {
                    if (!active() || !seen.status().prepare().equals(rpc.localView().status().prepare())) return;
                    if (seen.controlling()) finishTurn(false);
                    else command(until -> rpc.endWatching(seen, until));
                }));
    }

    private void finishTurn(boolean giveBack) {
        if (busy) return;
        LocalView seen = view;
        canvas.finishInput();
        returning = true;
        prompts.destroy();
        AutofillManager autofill = getSystemService(AutofillManager.class);
        if (autofill != null) autofill.cancel();
        stopEditing();
        // For OSR, prepareReturn unbinds the host after the last queued input.
        if (seen.surface()) rpc.hideSurface(this, false);
        showSurface(null);
        command(until -> rpc.localFinish(seen, giveBack, until));
    }

    private boolean idle() {
        return view.status().state() == State.IDLE && !view.status().locked() && !TakeControl.browserHeld(this);
    }

    private void newTab() { openTab(null); }

    void openTab(String target) {
        dismissSheet();
        if (view.status().tabs().size() >= BrowserSessionManager.MAX_TABS) {
            hint(R.string.browser_limit);
            return;
        }
        LocalView seen = view;
        command(until -> {
            if (seen.status().state() == State.IDLE) rpc.localTake(seen, until);
            rpc.newTab(seen.controlling() ? seen : rpc.localView(), this, until);
            if (target != null) {
                rpc.localNavigate(rpc.localView(), Navigation.GO, target, until);
                return;
            }
            main.post(() -> {
                if (active()) {
                    refresh();
                    editAddress();
                }
            });
        });
    }

    static String address(String typed) { return BrowserAddress.normalize(typed); }

    private void displayAddress() {
        String text = view.url();
        if (!view.controlling() && !address.isFocused()) text = BrowserAddress.display(text);
        if (!text.contentEquals(address.getText())) address.setText(text);
    }

    boolean editingAddress() { return address.isFocused(); }

    private void editAddress() {
        if (view == null || !active() || !view.controlling() && !idle()) return;
        address.requestFocus();
        getSystemService(InputMethodManager.class).showSoftInput(address, 0);
    }

    private void stopEditing() {
        if (address.isFocused()) {
            if (surface != null) surface.requestFocus();
            else root.requestFocus();
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(address.getWindowToken(), 0);
        }
    }

    private void submit() {
        if (!address.isEnabled() || address.length() == 0 || busy) return;
        String url = address(address.getText().toString());
        if (!allowed(url)) {
            hint(R.string.browser_invalid);
            return;
        }
        stopEditing();
        if (!view.page().isEmpty()) {
            navigate(Navigation.GO, url);
            return;
        }
        LocalView seen = view;
        command(until -> {
            if (!seen.controlling()) rpc.localTake(seen, until);
            rpc.newTab(seen.controlling() ? seen : rpc.localView(), this, until);
            rpc.localNavigate(rpc.localView(), Navigation.GO, url, until);
        });
    }

    boolean allowed(String url) {
        try {
            rpc.checkAddress(url);
            return true;
        } catch (BrowserException invalid) {
            return false;
        }
    }

    void follow(String url) {
        if (allowed(url)) navigate(Navigation.GO, url);
        else hint(R.string.browser_invalid);
    }

    private void navigate(Navigation action, String value) {
        dismissSheet();
        stopEditing();
        LocalView seen = view;
        command(until -> rpc.localNavigate(seen, action, value, until));
    }

    // A sheet in the same secure window. No second activity, dialog or accessibility tree.
    private void showSheet(boolean tabs) {
        if (view == null || sheet != null || returning) return;
        stopEditing();
        sheet = new FrameLayout(this);
        sheet.setId(R.id.browser_private);
        sheet.setBackgroundColor(0x88000000);
        sheet.setOnClickListener(v -> dismissSheet());
        LinearLayout panel = column();
        panel.setClickable(true);
        panel.setPadding(dp(14), dp(10), dp(14), dp(14));
        panel.setBackground(round(PANEL, 24, 0x22ffffff, 1));
        View handle = new View(this);
        handle.setBackground(round(0xff677181, 3, 0, 0));
        LinearLayout.LayoutParams grab = new LinearLayout.LayoutParams(dp(38), dp(4));
        grab.gravity = Gravity.CENTER_HORIZONTAL;
        grab.bottomMargin = dp(8);
        panel.addView(handle, grab);
        View content = panel;
        if (tabs) tabList(panel);
        else {
            menu(panel);
            ScrollView scroll = new ScrollView(this);
            scroll.addView(panel);
            content = scroll;
        }
        sheet.addView(content, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        root.addView(sheet, new FrameLayout.LayoutParams(-1, -1));
        panel.setTranslationY(dp(48));
        panel.animate().translationY(0).setDuration(170).start();
        fitControls();
    }

    private void refreshSheet(List<TabInfo> before, List<TabInfo> after) {
        if (before.size() != after.size()) {
            dismissSheet();
            return;
        }
        if (tabRows == null) return;
        TabAdapter adapter = (TabAdapter) tabRows.getAdapter();
        adapter.tabs = after;
        // The title or origin of a visible page may have changed in place.
        for (int i = 0; i < tabRows.getChildCount(); i++) {
            int position = tabRows.getFirstVisiblePosition() + i;
            TabInfo tab = after.get(position);
            if (!before.get(position).label().equals(tab.label())) {
                dismissSheet();
                return;
            }
            adapter.bind((LinearLayout) tabRows.getChildAt(i), tab);
        }
    }

    private final class TabAdapter extends BaseAdapter {
        private List<TabInfo> tabs;
        private final boolean edit;

        TabAdapter(List<TabInfo> tabs, boolean edit) {
            this.tabs = tabs;
            this.edit = edit;
        }

        @Override public int getCount() { return tabs.size(); }
        @Override public TabInfo getItem(int position) { return tabs.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            LinearLayout row = (LinearLayout) recycled;
            if (row == null) {
                row = row();
                LinearLayout lines = column();
                lines.setPadding(dp(14), dp(10), dp(6), dp(10));
                lines.addView(label(15, TEXT));
                lines.addView(label(12, GREEN));
                row.addView(lines, flex());
                if (edit) {
                    LinearLayout target = row;
                    row.setOnClickListener(v -> navigate(Navigation.SELECT, (String) v.getTag()));
                    button(row, "×", R.string.browser_close_tab,
                            () -> navigate(Navigation.CLOSE, (String) target.getTag())).setTextSize(22);
                }
            }
            bind(row, getItem(position));
            return row;
        }

        private void bind(LinearLayout row, TabInfo tab) {
            if (!tab.label().equals(row.getTag())) {
                row.setTag(tab.label());
                boolean selected = tab.label().equals(view.page());
                row.setBackground(round(selected ? 0xff20344c : 0xff232932, 15, selected ? 0x885ab4ff : 0, 1));
            }
            LinearLayout lines = (LinearLayout) row.getChildAt(0);
            TextView name = (TextView) lines.getChildAt(0), detail = (TextView) lines.getChildAt(1);
            String host = BrowserAddress.display(rpc.tabOrigin(tab.label()));
            String title = tabTitle(tab, host), description = tabDetail(tab, host);
            if (!title.contentEquals(name.getText())) name.setText(title);
            if (!description.contentEquals(detail.getText())) detail.setText(description);
            detail.setTextColor(tab.agentUsed() ? 0xfffde68a : GREEN);
        }
    }

    private String tabDetail(TabInfo tab, String host) {
        return (tab.sleeping() ? getString(R.string.browser_sleeping) + "  ·  " : "")
                + getString(tab.agentUsed() ? R.string.browser_used : R.string.browser_clean)
                + (host.isEmpty() ? "" : "  ·  " + host);
    }

    private String tabTitle(TabInfo tab, String host) {
        if (!tab.title().isEmpty()) return tab.title();
        return host.isEmpty() ? getString(R.string.browser_new) : host;
    }

    private void tabList(LinearLayout panel) {
        boolean edit = (view.controlling() || idle()) && !busy;
        List<TabInfo> tabs = view.status().tabs();
        boolean full = tabs.size() >= BrowserSessionManager.MAX_TABS;
        LinearLayout header = row();
        TextView title = label(18, TEXT);
        title.setText(getString(R.string.browser_tabs, tabs.size()));
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, flex());
        TextView add = button(header, "+ " + getString(R.string.browser_new), 0, this::newTab);
        add.setTextColor(BLUE);
        enabled(add, edit && !full);
        panel.addView(header);
        if (full || !view.controlling() && !idle()) {
            TextView help = label(12, DIM);
            help.setSingleLine(false);
            help.setText(full ? R.string.browser_limit : R.string.browser_watch_hint);
            help.setPadding(0, 0, 0, dp(10));
            panel.addView(help);
        }
        tabRows = new ListView(this);
        tabRows.setDivider(null);
        tabRows.setDividerHeight(dp(8));
        tabRows.setAdapter(new TabAdapter(tabs, edit));
        tabRows.setSelection(view.status().selectedIndex());
        // Give space back to the fixed header and navigation row on short screens.
        panel.addView(tabRows, new LinearLayout.LayoutParams(-1, -2, 1));
        if (view.controlling()) {
            LinearLayout quick = row();
            action(quick, Navigation.BACK, "←", R.string.browser_back, edit && view.back());
            action(quick, Navigation.FORWARD, "→", R.string.browser_forward, edit && view.forward());
            action(quick, Navigation.RELOAD, "↻", R.string.browser_reload, edit && !tabs.isEmpty());
            action(quick, Navigation.MODE, getString(view.mode() == Mode.MOBILE ? R.string.browser_pc : R.string.browser_mobile),
                    modeLabel(), edit && !tabs.isEmpty());
            panel.addView(quick);
        }
    }

    private int modeLabel() {
        return view.mode() == Mode.MOBILE ? R.string.browser_desktop_view : R.string.browser_mobile_view;
    }

    private void action(LinearLayout quick, Navigation nav, String icon, int description, boolean allowed) {
        TextView v = button(quick, icon, description, () -> navigate(nav, ""));
        v.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1));
        v.setTextSize(nav == Navigation.MODE ? 13 : 22);
        enabled(v, allowed);
    }

    private void menu(LinearLayout panel) {
        if (view.controlling()) {
            boolean page = !view.page().isEmpty() && !busy;
            item(panel, R.string.browser_reload, page, () -> navigate(Navigation.RELOAD, ""));
            item(panel, R.string.browser_back, page && view.back(), () -> navigate(Navigation.BACK, ""));
            item(panel, R.string.browser_forward, page && view.forward(), () -> navigate(Navigation.FORWARD, ""));
            item(panel, modeLabel(), page, () -> navigate(Navigation.MODE, ""));
            if (!view.surface()) {
                item(panel, R.string.browser_reset_zoom, true, canvas::resetZoom);
                if (canvas.onCheckIsTextEditor()) {
                    item(panel, keyboardVisible ? R.string.browser_hide_keyboard : R.string.browser_show_keyboard,
                            true, () -> canvas.toggleKeyboard(keyboardVisible));
                }
            }
            item(panel, R.string.browser_close_all, !busy, this::confirmClose).setTextColor(0xffff9c99);
        } else {
            item(panel, R.string.browser_reset_zoom, true, canvas::resetZoom);
            if (view.status().state() == State.READY || view.status().state() == State.WAITING) {
                item(panel, R.string.browser_close_all, !busy, this::confirmClose).setTextColor(0xffff9c99);
            }
        }
        item(panel, R.string.browser_close_view, true, () -> moveTaskToBack(true));
    }

    private TextView item(LinearLayout panel, int text, boolean allowed, Runnable run) {
        TextView item = button(panel, getString(text), 0, () -> {
            dismissSheet();
            run.run();
        });
        item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        item.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(48)));
        item.setTextSize(16);
        enabled(item, allowed);
        return item;
    }

    private void dismissSheet() {
        if (sheet == null) return;
        root.removeView(sheet);
        sheet = null;
        tabRows = null;
        fitControls();
    }

    private interface Command {
        void run(long deadline) throws BridgeException, BrowserException;
    }

    private void command(Command work) {
        if (busy || !active()) return;
        busy = true;
        primary.setEnabled(false);
        end.setEnabled(false);
        java.util.concurrent.Executor executor = returning && !view.surface() ? OsrInputQueue.WORKER : worker;
        executor.execute(() -> {
            try {
                work.run(SystemClock.uptimeMillis() + 30000);
            } catch (BrowserException error) {
                int message = switch (error.code) {
                    case "tab_limit" -> R.string.browser_limit;
                    case "blocked_scheme", "invalid_url", "protected_ui", "blocked_host", "blocked_address" ->
                            R.string.browser_invalid;
                    default -> R.string.toast_browser_failed;
                };
                main.post(() -> {
                    if (error.code.equals("navigation_timeout")) mountAttempts = MAX_MOUNT_ATTEMPTS;
                    hint(message);
                });
            } catch (BridgeException | RuntimeException ignored) {
                main.post(() -> hint(R.string.toast_browser_failed));
            } finally {
                main.post(() -> {
                    busy = false;
                    if (returning) mountAttempts = 0;
                    returning = false;
                    refresh();
                });
            }
        });
    }

    void hint(int message) {
        if (resumed) Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private TextView label(int size, int color) {
        TextView v = new TextView(this);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setSingleLine();
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }

    private TextView button(LinearLayout row, String text, int description, Runnable click) {
        TextView b = label(14, TEXT);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        if (description != 0) b.setContentDescription(getString(description));
        b.setMinimumWidth(dp(48));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setFocusable(true);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x30ffffff), null, round(TEXT, 18, 0, 0)));
        b.setOnClickListener(v -> click.run());
        row.addView(b, new LinearLayout.LayoutParams(-2, dp(row == tip ? 40 : 48)));
        return b;
    }

    private GradientDrawable round(int color, int radius, int border, int width) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(radius));
        bg.setColor(color);
        if (border != 0) bg.setStroke(dp(width), border);
        return bg;
    }

    private static void enabled(View v, boolean allow) {
        v.setEnabled(allow);
        v.setAlpha(allow ? 1 : .4f);
    }

    private static void visible(View v, boolean show) { v.setVisibility(show ? View.VISIBLE : View.GONE); }
    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private static LinearLayout.LayoutParams flex() { return new LinearLayout.LayoutParams(0, -2, 1); }
}
