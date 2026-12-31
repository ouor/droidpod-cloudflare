package me.hyunseob.droidpod.browser;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.LocaleList;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.ViewGroup;
import com.cefrium.Cefrium;
import com.cefrium.CefriumBrowser;
import com.cefrium.CefriumChromeClient;
import com.cefrium.CefriumContextMenu;
import com.cefrium.CefriumDownloadClient;
import com.cefrium.CefriumFileChooserCallback;
import com.cefrium.CefriumFileChooserParams;
import com.cefrium.CefriumJsDialogType;
import com.cefrium.CefriumLoadError;
import com.cefrium.CefriumNavigationClient;
import com.cefrium.CefriumNavigationRequest;
import com.cefrium.CefriumPermissionRequest;
import com.cefrium.CefriumPickerHandler;
import com.cefrium.CefriumProfile;
import com.cefrium.CefriumRenderHandler;
import com.cefrium.CefriumRendererTerminationStatus;
import com.cefrium.CefriumResourceInterceptor;
import com.cefrium.CefriumResourceType;
import com.cefrium.CefriumTextInputMode;
import com.cefrium.CefriumUserAgentMetadata;
import com.cefrium.CefriumWebRtcIpPolicy;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import me.hyunseob.droidpod.BrowserActivity;
import me.hyunseob.droidpod.BrowserPrompts;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The managed browser on Cefrium, which is Chromium in this app's own process
 * with its renderers in isolated ones. The only class that names it.
 *
 * <p>Agent and remote browsers stay off screen. A local owner can use the
 * same live page or open a native surface with the same profile and checks.
 * The engine runs on the main thread. Callers wait on their own threads.
 *
 * <p>Nothing here logs an address, a page's text or an input, nor an
 * exception's message, which may hold one.
 */
public final class CefriumBrowserEngine implements ManagedBrowserEngine {
    private static final String TAG = "DroidPod";
    private static final String DATA = "browser";
    /** How the engine names the folder of a profile inside its data folder. */
    private static final String PROFILE_FOLDER = "profile-";
    private static final String CHROME = major(Cefrium.CHROMIUM_VERSION);
    /** A page that is still loading after this long can be used as far as it is there. */
    private static final long LOAD_MS = 20_000;
    /** What is left of a call's time to say so. */
    private static final long ANSWER_MS = 1_000;
    /** A page often starts its next load right after the last one. */
    private static final long QUIET_MS = 150;
    /** How long a step in the history may take to show any effect. */
    private static final long NO_EFFECT_MS = 2_000;
    private static final long RESIZE_MS = 2_000;
    private static final long CAPTURE_MS = 5_000;
    /** How long the owner waits for a page to stop. */
    private static final long DRAIN_MS = 5_000;
    /** How long a script of the agent's may hold a page: the owner must not have to wait for it. */
    private static final long SCRIPT_MS = 4_000;
    /** Leave time for Chromium to return the synchronous timeout before Java gives up. */
    private static final long V8_MS = SCRIPT_MS - 500;
    private static final long SLICE_MS = 100;
    private static final int FRAME_QUALITY = 60;
    private static final int SHOT_QUALITY = 80;
    /** The engine's number for it, in the order of {@code cef_touch_event_type_t}. */
    private static final int TOUCH_CANCEL = 3;
    private static final int ERR_ABORTED = -3;
    /** What the engine answers for a browser that is no longer there. */
    private static final String BROWSER_GONE = "the browser is closed";

    /**
     * What would ask Android to show something: passkeys, payment, contacts,
     * sharing and device choosers. Pages then offer their other ways to sign in.
     */
    private static final String HARDEN = """
            (() => {
              const drop = (o, ...names) => {
                for (const name of names) try { delete o[name]; } catch (e) {}
              };
              drop(Navigator.prototype, 'credentials', 'contacts', 'share', 'canShare', 'bluetooth', 'usb',
                  'hid', 'serial', 'nfc', 'xr', 'presentation');
              drop(globalThis, 'PublicKeyCredential', 'PaymentRequest', 'IdentityCredential', 'DigitalCredential',
                  'NDEFReader', 'documentPictureInPicture', 'PresentationRequest', 'EyeDropper');
            })();
            """;

    private static volatile boolean prepared;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService encoder = Executors.newSingleThreadExecutor(work -> {
        Thread thread = new Thread(work, "browser-frames");
        thread.setDaemon(true);
        return thread;
    });
    private final Map<CefriumBrowser, PageTab> tabs = new ConcurrentHashMap<>();
    // Main thread.
    private boolean started;
    private CefriumProfile openProfile;
    private volatile boolean broken;
    private volatile UrlPolicy policy = (url, document) -> "blocked_scheme";

    public CefriumBrowserEngine(Context context) {
        app = context.getApplicationContext();
    }

    /**
     * Has to run in {@code Application.onCreate}, before any activity: the
     * engine follows the app's activities from there on. Loads nothing yet.
     */
    public static void prepare(Application application) {
        if (Build.VERSION.SDK_INT < MIN_ANDROID_API) return;
        try {
            BrowserDownloads.cleanCache(application.getCacheDir());
            Cefrium.setupProcess(application);
            prepared = true;
        } catch (RuntimeException | LinkageError e) {
            // Everything but the managed browser works without it.
            Log.w(TAG, "The browser engine cannot be used: " + e.getClass().getSimpleName());
        }
    }

    @Override
    public Availability availability() {
        if (Build.VERSION.SDK_INT < MIN_ANDROID_API) return new Availability(false, "android_version");
        return prepared && !broken ? Availability.YES : new Availability(false, "engine_failed");
    }

    @Override
    public void start(String profile, UrlPolicy policy, Op op) throws BrowserException {
        this.policy = policy;
        onMain(op, () -> {
            try {
                if (!started) {
                    File data = new File(app.getNoBackupFilesDir(), DATA);
                    deleteOldProfiles(data, profile);
                    Cefrium.setDataDirectory(data);
                    if (!Cefrium.initialize(app)) throw new IllegalStateException();
                    started = true;
                }
                if (openProfile == null || !openProfile.getName().equals(profile)) {
                    CefriumProfile files = CefriumProfile.get(profile);
                    files.setResourceInterceptor(new Requests());
                    files.setAcceptLanguages(languages(LocaleList.getDefault()));
                    // The phone's address on its own networks is not the pages' business.
                    files.setWebRtcIpHandlingPolicy(CefriumWebRtcIpPolicy.PUBLIC_INTERFACE_ONLY);
                    openProfile = files;
                }
                return null;
            } catch (RuntimeException | LinkageError e) {
                broken = !started;
                throw engineFailed(e);
            }
        });
    }

    @Override
    public Tab openTab(String profile, Mode mode, TabListener listener, Op op) throws BrowserException {
        return create(null, profile, mode, listener, op);
    }

    @Override
    public Tab openSurface(SurfaceHost host, String profile, Mode mode, TabListener listener, Op op)
            throws BrowserException {
        return create(host, profile, mode, listener, op);
    }

    private Tab create(SurfaceHost host, String profile, Mode mode, TabListener listener, Op op)
            throws BrowserException {
        return onMain(op, () -> {
            if (openProfile == null || !profile.equals(openProfile.getName())
                    || host != null && !host.active()) throw pageClosed();
            CefriumBrowser browser = null;
            try {
                browser = host == null ? new CefriumBrowser(mode.width, mode.height, 1f, openProfile)
                        : CefriumBrowser.createWithSurface((Activity) host, openProfile);
                PageTab tab = new PageTab(browser, mode, listener);
                tab.configure();
                return tab;
            } catch (RuntimeException | LinkageError e) {
                if (browser != null) {
                    tabs.remove(browser);
                    browser.close();
                }
                throw engineFailed(e);
            }
        });
    }

    private static BrowserException engineFailed(Throwable e) {
        Log.w(TAG, "The browser engine failed: " + e.getClass().getSimpleName());
        return BrowserException.failed("browser_failed", "The browser engine did not start. Restart DroidPod.");
    }

    @Override
    public void deleteProfile(String profile) {
        main.post(() -> {
            try {
                if (!started) {
                    deleteAll(new File(new File(app.getNoBackupFilesDir(), DATA), PROFILE_FOLDER + profile));
                    return;
                }
                if (openProfile != null && openProfile.getName().equals(profile)) openProfile = null;
                CefriumProfile files = CefriumProfile.get(profile);
                // The engine keeps the files open until the app ends and deletes
                // them when it starts again, so what is in them goes now.
                files.getCookieManager().removeAllCookies(count -> { });
                files.listSiteData(sites -> {
                    for (CefriumProfile.SiteData each : sites) files.clearSiteData(each.site, null);
                });
                CefriumProfile.delete(profile);
            } catch (RuntimeException e) {
                Log.w(TAG, "Browser data will be deleted at the next start: " + e.getClass().getSimpleName());
            }
        });
    }

    /** A profile that was cleared, or whose clearing did not finish. Nothing has it open yet. */
    private static void deleteOldProfiles(File data, String keep) {
        File[] all = data.listFiles();
        if (all == null) return;
        for (File each : all) {
            String name = each.getName();
            if (name.startsWith(PROFILE_FOLDER) && !name.equals(PROFILE_FOLDER + keep)) deleteAll(each);
        }
    }

    private static void deleteAll(File file) {
        // A link is deleted, never what it leads to.
        if (!java.nio.file.Files.isSymbolicLink(file.toPath())) {
            File[] inside = file.listFiles();
            if (inside != null) for (File each : inside) deleteAll(each);
        }
        file.delete();
    }

    private static String major(String version) {
        int dot = version.indexOf('.');
        return dot < 0 ? version : version.substring(0, dot);
    }

    // ---- Threads ------------------------------------------------------------------------------

    private interface Work<T> {
        T run() throws BrowserException;
    }

    /** Runs work on the engine's thread, unless the operation has ended before its turn. */
    private <T> T onMain(Op op, Work<T> work) throws BrowserException {
        // Window creation must be accepted synchronously on this thread. Making
        // room for a popup cannot post a cookie flush back to the same queue.
        if (Looper.myLooper() == main.getLooper()) {
            op.check();
            return work.run();
        }
        CompletableFuture<T> done = new CompletableFuture<>();
        AtomicBoolean given = new AtomicBoolean();
        main.post(() -> {
            if (!given.compareAndSet(false, true)) return;
            try {
                op.check();
                done.complete(work.run());
            } catch (BrowserException | RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        try {
            return await(done, op, Long.MAX_VALUE);
        } catch (BrowserException e) {
            // Once it has begun, its result decides: a tab it opened must not get lost.
            if (given.compareAndSet(false, true) || done.isCompletedExceptionally()) throw e;
            try {
                return done.get();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw e;
            } catch (ExecutionException failed) {
                throw e;
            }
        }
    }

    /** Waits as long as the operation is wanted; null after {@code limitMs}. */
    private static <T> T await(CompletableFuture<T> done, Op op, long limitMs) throws BrowserException {
        long began = SystemClock.uptimeMillis();
        while (true) {
            try {
                return done.get(SLICE_MS, TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                op.check();
                if (SystemClock.uptimeMillis() - began >= limitMs) return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw BrowserException.failed("request_cancelled", "The browser call was interrupted.");
            } catch (ExecutionException e) {
                if (e.getCause() instanceof BrowserException known) throw known;
                throw pageClosed();
            }
        }
    }

    /** An operation that also ends with {@code more}. */
    private static Op with(Op op, long deadline, Check more) {
        return new Op() {
            @Override
            public long deadline() {
                return deadline;
            }

            @Override
            public void check() throws BrowserException {
                op.check();
                more.run();
            }

            @Override
            public void commit() throws BrowserException {
                op.commit();
            }
        };
    }

    /** Both CDP and promise evaluation must finish even when V8 is idle. */
    static Op scriptDeadline(Op op) {
        long until = Math.min(op.deadline() - ANSWER_MS, SystemClock.uptimeMillis() + SCRIPT_MS);
        return with(op, until, () -> {
            if (SystemClock.uptimeMillis() >= until) {
                throw BrowserException.failed("deadline_exceeded", "The page did not answer in time.");
            }
        });
    }

    static PageDriver.Answer awaitScript(CompletableFuture<PageDriver.Answer> sent, Op bounded, Runnable retire)
            throws BrowserException {
        try {
            PageDriver.Answer answer = await(sent, bounded, Long.MAX_VALUE);
            bounded.check();
            return answer;
        } catch (BrowserException failure) {
            if (failure.code.equals("output_too_large")) return new PageDriver.Answer(true, null, true);
            // Pause and takeover interrupt the waiter. The renderer may still
            // answer normally, and drain will wait for it before handoff.
            if (failure.code.equals("deadline_exceeded")) retire.run();
            throw failure;
        }
    }

    private interface Check {
        void run() throws BrowserException;
    }

    private static BrowserException pageClosed() {
        return BrowserException.notSent("page_closed", "The page was closed.");
    }

    // ---- Requests -------------------------------------------------------------------------------

    static String languages(LocaleList locales) {
        Set<String> tags = new java.util.LinkedHashSet<>();
        for (int i = 0; i < locales.size() && tags.size() < 6; i++) {
            java.util.Locale locale = locales.get(i).stripExtensions();
            if (locale.getLanguage().isEmpty()) continue;
            tags.add(locale.toLanguageTag());
            tags.add(locale.getLanguage());
        }
        tags.add("en-US");
        tags.add("en");
        return String.join(",", tags);
    }

    static String userAgentParams(String agent, boolean desktop, LocaleList locales) {
        // The DevTools override needs the same client hints as the native override.
        return "{\"userAgent\":" + JSONObject.quote(agent) + ",\"acceptLanguage\":" + JSONObject.quote(languages(locales))
                + ",\"userAgentMetadata\":{\"brands\":[{\"brand\":\"Chromium\",\"version\":\"" + CHROME + "\"}],"
                + "\"platform\":\"" + (desktop ? "Linux" : "Android") + "\",\"mobile\":" + !desktop
                + ",\"platformVersion\":\"\",\"architecture\":\"\",\"model\":\"\"}}";
    }

    // Cefrium exposes no request method on a restored NavigationEntry.
    // Once a document POST was observed, even a history traversal can select
    // that entry again. Keep only the checked URL when this renderer sleeps.
    static final class HistoryPolicy {
        private volatile boolean hasPost;

        void resource(boolean mainFrame, boolean document, String method) {
            // A beacon or fetch from the top frame also sets isMainFrame.
            // Only a document navigation can put POST data in session history.
            if (mainFrame && document) navigation(method);
        }

        void navigation(String method) {
            if ("POST".equalsIgnoreCase(method)) hasPost = true;
        }

        boolean canSave() { return !hasPost; }
    }

    /** Asked on the network's threads for every request of a page or a service worker. */
    private final class Requests implements CefriumResourceInterceptor {
        final HistoryPolicy history = new HistoryPolicy();

        @Override
        public boolean shouldBlockRequest(CefriumBrowser.ResourceRequest request) {
            CefriumResourceType type = request.getType();
            boolean document = type == CefriumResourceType.MAIN_FRAME || type == CefriumResourceType.SUB_FRAME;
            history.resource(request.isMainFrame, document, request.method);
            return policy.refusal(request.url, document) != null;
        }
    }

    // ---- One tab ----------------------------------------------------------------------------------

    static TextInput fieldType(String type) {
        return switch (type == null ? "" : type.toLowerCase(java.util.Locale.ROOT)) {
            case "password" -> TextInput.PASSWORD;
            case "tel" -> TextInput.TEL;
            case "url" -> TextInput.URL;
            case "email" -> TextInput.EMAIL;
            case "number" -> TextInput.NUMBER;
            case "search" -> TextInput.SEARCH;
            case "date", "time", "datetime-local", "month", "week", "color", "select" -> TextInput.NONE;
            default -> TextInput.TEXT;
        };
    }

    static int visibleProgress(boolean loading, int percent) {
        return loading ? Math.min(99, percent) : percent;
    }

    static double desktopScale(int pixels, float density) {
        return pixels / (double) density / Mode.DESKTOP.width;
    }

    // Cefrium's Java dialog callback has no origin. Only Chromium's Page domain can
    // attribute it to a frame. Never infer the sender from the address bar or page JS.
    static final class DialogOrigin {
        private final Map<String, String> frames = new HashMap<>();
        private String sender = "";

        void event(String name, String json) {
            try {
                switch (name) {
                    case "Page.frameNavigated" -> {
                        JSONObject frame = new JSONObject(json).getJSONObject("frame");
                        sender = "";
                        if (!frame.has("parentId")) frames.clear();
                        frames.put(frame.getString("id"), frame.optString("securityOrigin"));
                    }
                    case "Page.frameDetached" -> {
                        sender = "";
                        frames.remove(new JSONObject(json).getString("frameId"));
                    }
                    case "Page.javascriptDialogOpening" -> {
                        JSONObject dialog = new JSONObject(json);
                        String origin = BrowserUrls.origin(dialog.optString("url"));
                        sender = origin.equals(frames.get(dialog.optString("frameId")))
                                && BrowserUrls.refusal(origin, true, ignored -> false) == null ? origin : "";
                    }
                    case "Page.javascriptDialogClosed" -> sender = "";
                }
            } catch (JSONException malformed) {
                sender = "";
                frames.clear();
            }
        }

        String consume() {
            String origin = sender;
            sender = "";
            return origin;
        }
    }

    // A site's history.back() bypasses our Back button. Recover only when it
    // actually reaches the bootstrap entry. Never truncate a newer navigation.
    static final class BootstrapHistory {
        private boolean installed;
        private boolean halted;
        private boolean attempted;

        void installed() { installed = true; }

        void stop() { halted = true; }

        // Only an explicit navigation grants another attempt. goForward itself
        // visits index 1, where a pageshow handler can immediately go back again.
        void navigated() {
            halted = false;
            attempted = false;
        }

        boolean restore(int index, String first, String next, UrlPolicy policy) {
            if (!installed || halted || attempted || index != 0 || !"about:blank".equals(first)
                    || next == null || next.startsWith("about:") || policy.refusal(next, true) != null) {
                return false;
            }
            attempted = true;
            return true;
        }
    }

    private final class PageTab implements Tab, CefriumNavigationClient, CefriumChromeClient {
        private CefriumBrowser browser;
        private final boolean surface;
        private volatile boolean shown;
        private final java.util.concurrent.atomic.AtomicReference<Presentation> binding =
                new java.util.concurrent.atomic.AtomicReference<>();
        private long focus;
        private TextInput focused = TextInput.NONE;
        private TextInput keyboard = TextInput.NONE;
        private boolean composing;
        private BrowserDownloads downloads;
        private volatile int progress = 100;
        private String bootstrap;
        private final BootstrapHistory history = new BootstrapHistory();
        private final Requests requests = new Requests();
        private boolean initializing;
        private final DialogOrigin origin = new DialogOrigin();
        private BrowserPrompts.Dialogs dialogs = new BrowserPrompts.Dialogs();
        private final Runnable checkHistory = new Runnable() {
            @Override public void run() {
                if (closed || !shown) return;
                syncHistory();
                main.postDelayed(this, 300);
            }
        };
        private volatile boolean back, forward;
        private final TabListener listener;
        private volatile Mode mode;
        private volatile String url = "";
        private volatile String title = "";
        private String requested = "";

        @Override
        public void onTitleChanged(CefriumBrowser from, String text) {
            title = text == null ? "" : text.substring(0, Math.min(512, text.length()));
        }

        @Override
        public String title() { return title; }

        private volatile boolean closed;
        /** Changes with every document, so that an input for one never lands in the next. */
        private volatile long document;
        /** Its value when a document was last loaded, not just shown differently. */
        private volatile long loaded;

        // What became of the last load, under `load`.
        private final Object load = new Object();
        private long navigation;
        private boolean began;
        private volatile boolean loading;
        private boolean moved;
        private long quietSince;
        private int error;
        private String refused = "";
        /** Calls to the page that it has not answered yet. */
        private final Set<Object> asked = new HashSet<>();
        /** The page's process is gone, and with it everything it was doing. */
        private boolean crashed;

        /** The owner's pictures. */
        private final FramePump<Bitmap> pump;
        // What the owner holds down, on the main thread.
        private boolean pressed;
        private final Set<Integer> touching = new HashSet<>();

        PageTab(CefriumBrowser browser, Mode mode, TabListener listener) {
            this.browser = browser;
            surface = browser.getSurfaceContainer() != null;
            this.mode = mode;
            this.listener = listener;
            pump = new FramePump<>(new Pictures(), mode.width, mode.height);
        }

        /** Before the tab loads anything. Main thread. */
        @SuppressWarnings("deprecation")
        void configure() {
            tabs.put(browser, this);
            browser.setNavigationClient(this);
            browser.setChromeClient(this);
            // A window that is not kept would load in this tab without it.
            browser.setPopupHandler((target, gesture) -> true);
            configureHuman();
            browser.setResourceInterceptor(requests);
            browser.setDarkMode((app.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
            if (surface) {
                browser.setPullToRefreshEnabled(true);
                browser.setPinchToZoomEnabled(true);
            } else {
                browser.setRenderHandler(new CefriumRenderHandler() {
                    @Override public void onPaint(int width, int height, ByteBuffer pixels) {
                        paint(width, height, pixels);
                    }

                    @Override public void onFocusedNodeChanged(boolean editable, String tag, String type, String ignored) {
                        if (closed) return;
                        finishComposition();
                        focus++;
                        focused = editable ? fieldType(type) : TextInput.NONE;
                        requestKeyboard(focused);
                    }

                    @Override public void onVirtualKeyboardRequested(CefriumTextInputMode mode) {
                        requestKeyboard(switch (mode) {
                            case NONE -> TextInput.NONE;
                            case TEL -> TextInput.TEL;
                            case URL -> TextInput.URL;
                            case EMAIL -> TextInput.EMAIL;
                            case NUMERIC -> TextInput.NUMBER;
                            case DECIMAL -> TextInput.DECIMAL;
                            case SEARCH -> TextInput.SEARCH;
                            default -> focused == TextInput.NONE ? TextInput.TEXT : focused;
                        });
                    }
                });
            }
            browser.setAudioMuted(!surface);
            browser.setMediaPlaybackRequiresUserGesture(true);
            browser.addDocumentStartJavaScript(HARDEN, Set.of("*"));
            introduce(mode);
            if (!surface) browser.setFocus(true);
        }

        private void requestKeyboard(TextInput mode) {
            keyboard = focused == TextInput.PASSWORD || mode == TextInput.NONE ? focused : mode;
            if (shown) pump.keyboard(keyboard, focus, mode != TextInput.NONE);
        }

        @Override public EditorFocus editorFocus() {
            return new EditorFocus(keyboard, focus);
        }

        private BrowserPrompts human() {
            Presentation current = binding.get();
            if (current == null || !shown || closed || browser.isClosed()) return null;
            return ((BrowserActivity) current.host()).pagePrompts(current);
        }

        private void configureHuman() {
            // Surface browsers retain an Activity even while hidden. Consume every
            // request that would otherwise open an unmanaged SDK or system dialog.
            browser.setPrintHandler(() -> true);
            browser.setIdentityHandler((site, accounts, request) -> {
                request.cancel();
                return true;
            });
            browser.setPickerHandler(new CefriumPickerHandler() {
                @Override public boolean onShowSelect(SelectItem[] items, int selected, boolean multiple,
                        SelectCallback answer) {
                    BrowserPrompts ui = human();
                    if (ui == null) {
                        answer.cancel();
                        return true;
                    }
                    int[] indices = java.util.stream.IntStream.range(0, items.length)
                            .filter(i -> items[i].enabled && (items[i].type == SelectItem.OPTION
                                    || items[i].type == SelectItem.CHECKABLE_OPTION)).toArray();
                    String[] labels = new String[indices.length];
                    boolean[] checked = multiple ? new boolean[indices.length] : null;
                    int row = -1;
                    for (int i = 0; i < indices.length; i++) {
                        SelectItem item = items[indices[i]];
                        labels[i] = item.label;
                        if (multiple) checked[i] = item.checked;
                        if (indices[i] == selected) row = i;
                    }
                    ui.select(labels, row, checked, rows -> {
                        if (rows == null || human() != ui) answer.cancel();
                        else answer.select(java.util.Arrays.stream(rows).map(i -> indices[i]).toArray());
                    });
                    return true;
                }

                @Override public boolean onShowDateTime(int type, double value, double min, double max,
                        double step, DateTimeCallback answer) {
                    answer.cancel();
                    return true;
                }

                @Override public boolean onShowColor(int color, int[] suggestions, ColorCallback answer) {
                    answer.cancel();
                    return true;
                }
            });
            downloads = new BrowserDownloads(app);
            browser.setDevToolsEventListener(origin::event);
            browser.executeDevToolsMethod("Page.enable", "{}", (ok, json) -> {});
            browser.setBackgroundMediaAllowed(false);
            if (surface) browser.getSurfaceContainer().addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                if (mode == Mode.DESKTOP && (r - l != or - ol || b - t != ob - ot)) desktopLayout();
            });
            if (surface) browser.setOnFullscreenChangedListener(active -> {
                BrowserPrompts ui = human();
                if (ui != null) ui.fullscreen(active);
                else if (active && !closed) browser.exitFullscreen();
            });
            browser.setDownloadClient(new CefriumDownloadClient() {
                @Override public void onBeforeDownload(CefriumBrowser from, CefriumBrowser.DownloadItem item,
                        CefriumBrowser.BeforeDownloadCallback answer) {
                    BrowserPrompts ui = human();
                    if (ui == null || policy.refusal(item.getUrl(), true) != null) {
                        if (ui != null) ui.invalidDownload(item.getUrl());
                        else if (!surface) refuse("download");
                        answer.cancel();
                        return;
                    }
                    answer.allow(downloads.start(item.getId(), item.getSuggestedName(), item.getMimeType()));
                }

                @Override public void onDownloadUpdated(CefriumBrowser from, CefriumBrowser.DownloadItem item) {
                    if (item.isComplete() || item.isCanceled() || item.isInterrupted()) {
                        downloads.finish(item.getId(), item.isComplete());
                    }
                }
            });
        }

        // Keep the Android surface at its measured size. Chromium maps the desktop
        // CSS viewport into that surface, including the inverse transform for input.
        private void desktopLayout() {
            if (closed || !surface || browser.isClosed()) return;
            if (mode == Mode.MOBILE) {
                browser.executeDevToolsMethod("Emulation.clearDeviceMetricsOverride", "{}", (ok, json) -> {});
                return;
            }
            var container = browser.getSurfaceContainer();
            int width = container.getWidth(), height = container.getHeight();
            if (width <= 0 || height <= 0) return;
            int cssWidth = Mode.DESKTOP.width;
            int cssHeight = Math.max(1, Math.round((float) height * cssWidth / width));
            float density = container.getResources().getDisplayMetrics().density;
            String metrics = "{\"mobile\":false,\"deviceScaleFactor\":1,\"width\":" + cssWidth
                    + ",\"height\":" + cssHeight + ",\"scale\":" + desktopScale(width, density)
                    + ",\"dontSetVisibleSize\":true}";
            browser.executeDevToolsMethod("Emulation.setDeviceMetricsOverride", metrics, (ok, json) -> {});
        }

        @Override public int progress() {
            synchronized (load) { return visibleProgress(loading, progress); }
        }
        @Override public void exitFullscreen() { if (!closed) browser.exitFullscreen(); }
        @Override public void tabLimit() {
            main.post(() -> {
                BrowserPrompts ui = human();
                if (ui != null) ui.tabLimit();
            });
        }

        @Override public void configurationChanged() {
            if (closed) return;
            openProfile.setAcceptLanguages(languages(LocaleList.getDefault()));
            introduce(mode);
            if (mode == Mode.DESKTOP) desktopLayout();
            browser.setDarkMode((app.getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
        }

        @Override public Mode mode() { return mode; }
        @Override public boolean surface() { return surface; }
        @Override public boolean closed() { return closed; }
        @Override public boolean parked() { return surface && closed; }
        @Override public boolean canGoBack() { return back; }
        @Override public boolean canGoForward() { return forward; }

        @Override public void flush(Op op) throws BrowserException {
            if (parked()) return;
            use(op, () -> {
                browser.flushCookies();
                return null;
            });
        }

        @Override public byte[] serializeNavigationState(Op op) throws BrowserException {
            return use(op, () -> {
                if (initializing || loading || crashed || !requests.history.canSave()) return null;
                try {
                    // Only pair a blob with the address checked again at wake.
                    for (var entry : browser.getNavigationEntries()) {
                        if (entry.current && url.equals(entry.url)) return browser.serializeNavigationState();
                    }
                } catch (RuntimeException ignored) {
                    // A page without serializable history can still reopen by URL.
                }
                return null;
            });
        }

        @Override public boolean restoreNavigationState(byte[] state, String target, Op op) throws BrowserException {
            boolean accepted = use(op, () -> {
                String reason = policy.refusal(target, true);
                if (reason != null) throw BrowserUrls.refused(reason);
                try {
                    // Cefrium creates the off-screen browser on its first loadUrl.
                    // An empty initial URL creates it without committing another
                    // about:blank or shifting the saved history index.
                    if (!surface) browser.loadUrl("");
                    browser.restoreNavigationState(state);
                    List<CefriumBrowser.NavigationEntry> entries = browser.getNavigationEntries();
                    for (var entry : entries) {
                        if (!entry.current || !target.equals(entry.url)) continue;
                        if ("about:blank".equals(entries.get(0).url)) history.installed();
                        if (surface) {
                            progress = 1;
                            long attempt = navigation;
                            main.postDelayed(() -> {
                                // A disconnected surface can accept the history without
                                // starting its first load. Stop or newer navigation wins.
                                if (!closed && shown && navigation == attempt && loaded == 0 && !loading) {
                                    navigateSurface(target);
                                }
                            }, NO_EFFECT_MS);
                        }
                        return true;
                    }
                } catch (RuntimeException ignored) {
                    // Native restoration is best effort. Never log a URL or the blob.
                }
                return false;
            });
            if (!accepted || surface) return accepted;
            // A surface loads the restored entry when WebContents connects.
            // OSR needs an explicit load. Wait for Chromium before allowing input.
            navigate(op, () -> {
                synchronized (load) { requested = target; }
                browser.reload();
            }, true);
            return loaded != 0 && !url.isEmpty() && !url.startsWith("about:");
        }

        @Override public Object present(Presentation token) {
            if (closed || browser.isClosed()) return null;
            BrowserActivity activity = (BrowserActivity) token.host();
            Presentation previous = binding.get();
            if (shown && (previous == null || previous.host() != activity)) hideOnMain();
            binding.set(token);
            if (!shown) {
                if (surface && browser.getSurfaceContainer().getContext() != activity) browser.moveToActivity(activity);
                if (surface) {
                    browser.onResume();
                    browser.setPageVisible(true);
                } else browser.setAudioMuted(false);
                shown = true;
                main.post(checkHistory);
            }
            return surface ? browser.getSurfaceContainer() : null;
        }

        @Override public void hide(SurfaceHost host, boolean destroy) {
            Presentation old = binding.get();
            boolean detached = old != null && old.host() == host && binding.compareAndSet(old, null);
            if (!detached && !destroy) return;
            Runnable hide = () -> {
                if (closed || browser.isClosed() || binding.get() != null) return;
                if (detached) hideOnMain();
                if (destroy && surface && browser.getSurfaceContainer().getContext() == host) close();
            };
            if (Looper.myLooper() == main.getLooper()) hide.run();
            else main.post(hide);
        }

        private void hideOnMain() {
            if (!shown || closed || browser.isClosed()) return;
            shown = false;
            main.removeCallbacks(checkHistory);
            if (surface) {
                browser.setPageVisible(false);
                browser.onPause();
            } else {
                browser.setAudioMuted(true);
                lift();
            }
        }

        /** Says what kind of browser this is: a phone that calls itself one gets the mobile page. */
        private void introduce(Mode mode) {
            boolean desktop = mode == Mode.DESKTOP;
            String agent = "Mozilla/5.0 (" + (desktop ? "X11; Linux x86_64" : "Linux; Android 10; K")
                    + ") AppleWebKit/537.36 (KHTML, like Gecko) Chrome/" + CHROME + ".0.0.0 "
                    + (desktop ? "" : "Mobile ") + "Safari/537.36";
            browser.setUserAgentOverride(agent,
                    new CefriumUserAgentMetadata.Builder().addBrand("Chromium", CHROME)
                            .setPlatform(desktop ? "Linux" : "Android").setMobile(!desktop).build());
            // The profile preference alone leaves Chromium's network default at en-US.
            // Set the browser default, never rewrite a header supplied by the page.
            browser.executeDevToolsMethod("Emulation.setUserAgentOverride",
                    userAgentParams(agent, desktop, LocaleList.getDefault()), (ok, json) -> {});
        }

        /** Runs work on this tab's browser, which must not be touched once it is closed. */
        private <T> T use(Op op, Work<T> work) throws BrowserException {
            return onMain(op, () -> {
                if (closed || browser.isClosed()) throw pageClosed();
                return work.run();
            });
        }

        @Override
        public String url() {
            return url;
        }

        // ---- Navigation ----

        @Override
        public void load(String target, Op op) throws BrowserException {
            // Cefrium 0.23 logs the address in both native browser creation and
            // loadUrl. Create the renderer with a constant, then send the real
            // address through Chromium's page protocol. The navigation client
            // and resource interceptor still check each request and redirect.
            if (surface) {
                navigate(op, () -> {
                    progress = 1;
                    if (initializing) {
                        bootstrap = target;
                    } else if (url.isEmpty()) {
                        initializing = true;
                        bootstrap = target;
                        loadBootstrap();
                        main.postDelayed(this::afterBlank, 1500);
                    } else navigateSurface(target);
                }, false);
                return;
            }
            ensureOffscreenFrame(op);
            String params = "{\"url\":" + JSONObject.quote(target) + "}";
            navigate(op, () -> {
                long current = navigation;
                synchronized (load) { requested = target; }
                browser.executeDevToolsMethod("Page.navigate", params, (ok, json) -> {
                    if (ok && navigationAccepted(json)) return;
                    synchronized (load) {
                        if (current != navigation) return;
                        if (error == 0) error = navigationError(json);
                        quietSince = SystemClock.uptimeMillis();
                        began = true;
                        loading = false;
                        load.notifyAll();
                    }
                });
            }, false);
        }

        // A sleeper opened for explicit navigation has no previous load. Give
        // both paths the same initial frame without requesting the old URL.
        private void ensureOffscreenFrame(Op op) throws BrowserException {
            if (!surface && url.isEmpty()) navigate(op, this::loadBootstrap, false);
        }

        private void loadBootstrap() {
            history.installed();
            browser.loadUrl("about:blank");
        }

        // Only a constant goes to loadUrl. Finish bootstrap asynchronously, retaining
        // only the newest navigation, and never start it after Stop or teardown.
        private void afterBlank() {
            if (closed || !initializing) return;
            initializing = false;
            String target = bootstrap;
            bootstrap = null;
            if (mode == Mode.DESKTOP) desktopLayout();
            if (target != null) navigateSurface(target);
        }

        private void navigateSurface(String target) {
            if (closed || policy.refusal(target, true) != null) {
                progress = 100;
                return;
            }
            long sent = navigation;
            progress = 1;
            browser.executeDevToolsMethod("Page.navigate", "{\"url\":" + JSONObject.quote(target) + "}", (ok, json) -> {
                if (closed || navigation != sent || ok && navigationAccepted(json)) return;
                progress = 100;
                BrowserPrompts ui = human();
                if (ui != null && navigationError(json) != ERR_ABORTED) ui.invalid();
            });
        }

        // Cefrium's URL cache can lag pushState. Chromium's current history entry
        // includes same-document moves and never comes from page-supplied JavaScript.
        private void syncHistory() {
            if (closed || initializing || browser.isClosed()) return;
            List<CefriumBrowser.NavigationEntry> entries = browser.getNavigationEntries();
            for (int i = 0; i < entries.size(); i++) {
                var entry = entries.get(i);
                if (!entry.current) continue;
                if (!loading && history.restore(i, entries.get(0).url,
                        entries.size() > 1 ? entries.get(1).url : null, policy)) {
                    browser.goForward();
                    return;
                }
                if (entry.url != null && !entry.url.equals(url) && policy.refusal(entry.url, true) == null) onUrlChanged(browser, entry.url);
                boolean blank = "about:blank".equals(entries.get(0).url);
                back = i > (blank ? 1 : 0);
                forward = i + 1 < entries.size();
                break;
            }
        }

        private boolean navigationAccepted(String json) {
            if (json == null) return false;
            try {
                JSONObject reply = new JSONObject(json);
                return !reply.has("errorText") && reply.has("frameId");
            } catch (JSONException invalid) {
                return false;
            }
        }

        @Override
        public void back(Op op) throws BrowserException {
            navigate(op, () -> {
                // Skip the bootstrap entry without resetting history asynchronously.
                // A reset could erase a link or pushState that arrived in the meantime.
                List<CefriumBrowser.NavigationEntry> entries = browser.getNavigationEntries();
                if (entries.isEmpty() || entries.get(0).current || !browser.canGoBack()
                        || entries.size() > 1 && "about:blank".equals(entries.get(0).url) && entries.get(1).current) {
                    throw BrowserException.notSent("no_history", "There is no page to go back to.");
                }
                browser.goBack();
            }, true);
        }

        @Override
        public void forward(Op op) throws BrowserException {
            navigate(op, () -> {
                if (!browser.canGoForward()) throw BrowserException.notSent("no_history", "No next page.");
                browser.goForward();
            }, true);
        }

        @Override
        public void reload(Op op) throws BrowserException {
            navigate(op, browser::reload, true);
        }

        /** {@code quiet} steps may end without a load, as within a page's own history. */
        private void navigate(Op op, Check step, boolean quiet) throws BrowserException {
            use(op, () -> {
                synchronized (load) {
                    navigation++;
                    began = false;
                    moved = false;
                    error = 0;
                    requested = "";
                    quietSince = SystemClock.uptimeMillis();
                    refused = "";
                }
                step.run();
                history.navigated();
                return null;
            });
            if (surface) return;
            long start = SystemClock.uptimeMillis();
            long limit = Math.min(start + LOAD_MS, op.deadline() - ANSWER_MS);
            while (true) {
                op.check();
                if (closed) throw pageClosed();
                long now = SystemClock.uptimeMillis();
                synchronized (load) {
                    boolean over = began ? !loading && now - quietSince >= QUIET_MS
                            : (moved || quiet) && now - start >= NO_EFFECT_MS;
                    if (!refused.isEmpty() && !loading) throw refusal(refused);
                    if (over && error != 0) {
                        // Chromium's number, never its text, which names the address.
                        throw BrowserException.failed("navigation_failed",
                                "The page did not load (Chromium error " + error + ").");
                    }
                    if (over) return;
                    if (now >= limit) {
                        if (moved) return;
                        throw BrowserException.failed("navigation_timeout", "The page did not answer in time.");
                    }
                    try {
                        load.wait(SLICE_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw BrowserException.failed("request_cancelled", "The browser call was interrupted.");
                    }
                }
            }
        }

        private BrowserException refusal(String code) {
            return code.equals("download")
                    ? BrowserException.failed("unsupported", "The managed browser does not download files.")
                    : BrowserUrls.refused(code);
        }

        private void refuse(String code) {
            synchronized (load) {
                refused = code;
                load.notifyAll();
            }
        }

        @Override
        public boolean onBeforeNavigate(CefriumBrowser from, CefriumNavigationRequest request) {
            String code = policy.refusal(request.getUrl(), true);
            if (request.isForMainFrame()) {
                requests.history.navigation(request.getMethod());
                synchronized (load) { requested = request.getUrl(); }
                if (code != null) {
                    refuse(code);
                    if (shown) blockedNavigation(request.getUrl(), code);
                }
            }
            if (code == null) return false;
            return true;
        }

        private void blockedNavigation(String target, String code) {
            Presentation source = binding.get();
            long seen = document;
            main.post(() -> {
                BrowserPrompts ui = human();
                if (ui == null || source != binding.get() || seen != document) return;
                if ("blocked_scheme".equals(code)) ui.external(target);
                else ui.invalid();
            });
        }

        @Override
        public void onUrlChanged(CefriumBrowser from, String now) {
            if (closed) return;
            String before = url;
            url = now == null ? "" : now;
            synchronized (load) {
                moved = true;
                load.notifyAll();
            }
            // A page may show something else entirely without loading a document.
            if (!withoutFragment(before).equals(withoutFragment(url))) newDocument(false);
        }

        @Override
        public void onLoadStart(CefriumBrowser from, String now) {
            if (closed) return;
            title = "";
            dialogs = new BrowserPrompts.Dialogs();
            synchronized (load) {
                moved = true;
                crashed = false;
            }
            newDocument(true);
        }

        private void newDocument(boolean isLoaded) {
            document++;
            if (isLoaded) {
                loaded = document;
                keyboard = focused = TextInput.NONE;
                composing = false;
            }
            if (!surface && !closed) liftPointers();
            if (closed) return;
            pump.changed(true);
            listener.onDocument(this, isLoaded);
            FramePump.Hold hold = pump.armHold();
            if (hold != null) awaitShown(hold);
        }

        private void awaitShown(FramePump.Hold hold) {
            browser.executeDevToolsMethod("Runtime.evaluate", PageDriver.SHOWN, (ok, json) -> {
                // Asked too early it ends with the old document; then the pump waits for its own time.
                // Bound to the attach generation so a late reply from an earlier attach cannot clear a new hold.
                if (ok) pump.shown(hold);
            });
        }

        @Override
        public void onLoadingStateChanged(CefriumBrowser from, boolean now, boolean canGoBack, boolean canGoForward) {
            back = canGoBack;
            forward = canGoForward;
            if (!closed) {
                if (!now && initializing) main.post(this::afterBlank);
                if (!now && !initializing) progress = 100;
                else if (progress == 100) progress = 1;
            }
            synchronized (load) {
                began |= now;
                loading = now;
                quietSince = SystemClock.uptimeMillis();
                load.notifyAll();
            }
            // Unattended tabs have no polling viewer. Check on commit as well,
            // on the UI thread and only for this navigation.
            if (!now && !closed && !initializing) {
                long seen = document;
                long sent = navigation;
                main.post(() -> {
                    if (seen == document && sent == navigation && !loading) syncHistory();
                });
            }
        }

        @Override public void onProgressChanged(CefriumBrowser from, int percent) {
            synchronized (load) {
                if (!initializing && loading) progress = Math.max(0, Math.min(100, percent));
            }
        }

        @Override
        public void onLoadError(CefriumBrowser from, CefriumLoadError failure) {
            synchronized (load) {
                if (failure.getErrorCode() != ERR_ABORTED && requested.equals(failure.getFailedUrl())
                        && failure.getErrorCode() != -2) error = failure.getErrorCode();
                load.notifyAll();
            }
        }

        @Override
        public void onRenderProcessTerminated(CefriumBrowser from, CefriumRendererTerminationStatus status, int code) {
            loaded = ++document;
            pump.changed(false);
            synchronized (load) {
                loading = false;
                crashed = true;
                asked.clear();
                load.notifyAll();
            }
            Log.w(TAG, "A browser page's process ended: " + status);
            if (!closed) listener.onCrashed(this);
        }

        // ---- What a page asks for ----

        @Override
        public boolean onCreateWindow(CefriumBrowser from, CefriumBrowser popup, String target, boolean gesture) {
            if (closed) return false;
            if (surface && human() == null) return false;
            if (target != null && !target.isEmpty()) {
                String code = policy.refusal(target, true);
                if (code != null) {
                    if (shown) blockedNavigation(target, code);
                    return false;
                }
            }
            PageTab tab = new PageTab(popup, mode, listener);
            tab.configure();
            if (listener.onPopup(this, tab, target, gesture)) return true;
            // The engine closes what is not kept.
            tab.closed = true;
            tabs.remove(popup);
            return false;
        }

        @Override
        public void onCloseWindow(CefriumBrowser from, CefriumBrowser popup) {
            PageTab tab = tabs.remove(popup);
            if (tab == null) return;
            tab.ended();
            listener.onClosed(tab);
        }

        /** A hidden or headless tab must never wait for a human response. */
        @Override
        public boolean onJsDialog(CefriumBrowser from, CefriumJsDialogType type, String message, String text,
                CefriumBrowser.JsDialogCallback answer) {
            BrowserPrompts ui = human();
            if (ui == null) answer.continueDialog(type == CefriumJsDialogType.ALERT, "");
            else {
                // The event and the native callback are dispatched in the same turn.
                BrowserPrompts.Dialogs page = dialogs;
                main.post(() -> {
                    if (human() != ui || page != dialogs) answer.continueDialog(false, "");
                    else page.script(ui, origin.consume(), message, type == CefriumJsDialogType.ALERT,
                            type == CefriumJsDialogType.PROMPT ? (text == null ? "" : text) : null, (accept, value) -> {
                                if (accept && human() == ui && page == dialogs) answer.continueDialog(true, value);
                                else answer.continueDialog(false, "");
                            });
                });
            }
            return true;
        }

        @Override
        public boolean onBeforeUnloadDialog(CefriumBrowser from, String message, boolean reload,
                CefriumBrowser.JsDialogCallback answer) {
            answer.continueDialog(true, "");
            return true;
        }

        @Override
        public void onPermissionRequest(CefriumBrowser from, CefriumPermissionRequest request) {
            request.deny();
        }

        @Override
        public boolean onShowFileChooser(CefriumBrowser from, CefriumFileChooserParams params,
                CefriumFileChooserCallback answer) {
            BrowserPrompts ui = human();
            boolean many = params.getMode() == CefriumFileChooserParams.Mode.OPEN_MULTIPLE;
            if (ui == null || !many && params.getMode() != CefriumFileChooserParams.Mode.OPEN) answer.cancel();
            else {
                long seen = document;
                ui.choose(params.getAcceptTypes(), many, uris -> {
                    if (closed) return;
                    if (uris == null || document != seen) answer.cancel();
                    else answer.select(uris);
                });
            }
            return true;
        }

        @Override
        public boolean onContextMenu(CefriumBrowser from, CefriumContextMenu menu) {
            BrowserPrompts ui = human();
            String link = menu.getLinkUrl();
            String image = menu.getMediaType() == CefriumContextMenu.MediaType.IMAGE ? menu.getSourceUrl() : null;
            if (ui != null && (image != null || link != null && !link.isEmpty())) {
                ui.context(link, image, target -> {
                    if (human() == ui && policy.refusal(target, true) == null) browser.startDownload(target);
                });
            }
            menu.cancel();
            return true;
        }

        // ---- Reading and acting ----

        /** One operation's way to the page. Its inputs go to the document it began with, or nowhere. */
        private final class Visit implements PageDriver.Cdp, PageDriver.Hand {
            private final long seen = document;
            final PageDriver page = new PageDriver(this, this);

            boolean outdated() {
                return document != seen;
            }

            private void commit(Op op) throws BrowserException {
                if (outdated()) {
                    throw BrowserException.notSent("stale_ref", "The page has changed. Take a new snapshot.");
                }
                op.commit();
            }

            @Override
            public String call(String method, String params, boolean commit, Op op) throws BrowserException {
                PageDriver.Answer answer = awaitPage(send(method, params, () -> {
                    if (commit) commit(op);
                }, op, false), op, Long.MAX_VALUE);
                return answer.ok() ? answer.json() : null;
            }

            /** Not about one document, unlike an input to something that was seen in it. */
            @Override
            public PageDriver.Answer ask(String method, String params, Op op) throws BrowserException {
                Op bounded = scriptDeadline(op);
                bounded.check();
                CompletableFuture<PageDriver.Answer> sent = send(method, params, () -> {
                    bounded.check();
                    op.commit();
                }, bounded, true);
                // Only the renderer callback removes a pending call from asked.
                return awaitScript(sent, with(bounded, bounded.deadline(), () -> {
                    if (closed) throw pageClosed();
                }), PageTab.this::retire);
            }

            private CompletableFuture<PageDriver.Answer> send(String method, String params, Check before, Op op, boolean agent)
                    throws BrowserException {
                CompletableFuture<PageDriver.Answer> answer = new CompletableFuture<>();
                use(op, () -> {
                    before.run();
                    synchronized (load) {
                        asked.add(answer);
                    }
                    browser.executeDevToolsMethod(method, params, (ok, json) -> {
                        answered(answer);
                        if (!ok && json != null && json.contains(BROWSER_GONE)) lost();
                        // Cefrium delivers a Java String. Reject oversized results here, before
                        // retaining it in the future, parsing or making another copy.
                        if (agent && json != null && json.length() > BrowserSessionManager.MAX_CDP_RESULT) {
                            answer.completeExceptionally(BrowserException.failed("output_too_large",
                                    "The DevTools result is too large. Ask for less."));
                        } else answer.complete(new PageDriver.Answer(ok, json));
                    });
                    return null;
                });
                return answer;
            }

            /** The page owes no answer to this call any more. */
            private void answered(Object call) {
                synchronized (load) {
                    asked.remove(call);
                    load.notifyAll();
                }
            }

            @Override
            public void click(int x, int y, Op op) throws BrowserException {
                use(op, () -> {
                    commit(op);
                    browser.setFocus(true);
                    listener.onPointer(PageTab.this, x, y, 0);
                    browser.sendMouseMove(x, y, 0);
                    browser.sendMouseClick(x, y, CefriumBrowser.MOUSE_BUTTON_LEFT, 1, 0);
                    return null;
                });
            }

            @Override
            public void point(int x, int y, int scroll) {
                if (!outdated()) listener.onPointer(PageTab.this, x, y, scroll);
            }

            @Override
            public void write(String text, Op op) throws BrowserException {
                use(op, () -> {
                    commit(op);
                    browser.setFocus(true);
                    if (text.isEmpty()) press(KeyEvent.KEYCODE_DEL);
                    else browser.imeCommitText(text, 1);
                    return null;
                });
            }
        }

        /** Like {@link #await}, but ends with the tab. */
        private <T> T awaitPage(CompletableFuture<T> answer, Op op, long limitMs) throws BrowserException {
            return await(answer, with(op, op.deadline(), () -> {
                if (closed) throw pageClosed();
            }), limitMs);
        }

        @Override
        public Snapshot snapshot(int maxNodes, Op op) throws BrowserException {
            return new Visit().page.snapshot(mode, maxNodes, op);
        }

        @Override
        public List<Node> find(Locator locator, int limit, Op op) throws BrowserException {
            return new Visit().page.find(locator, limit, op);
        }

        @Override
        public boolean present(Node node, Op op) throws BrowserException {
            return new Visit().page.present(node, op);
        }

        @Override
        public String readField(Node node, Op op) throws BrowserException {
            return new Visit().page.readField(node, op);
        }

        @Override
        public void click(Node node, Op op) throws BrowserException {
            new Visit().page.click(mode, node, op);
        }

        @Override
        public void paste(Node node, PasteSource source, boolean guarded, Op op) throws BrowserException {
            new Visit().page.paste(node, source, guarded, op);
        }

        @Override
        public void press(OwnerInput.Key key, Op op) throws BrowserException {
            Visit visit = new Visit();
            visit.page.checkKey(op);
            use(op, () -> {
                visit.commit(op);
                browser.setFocus(true);
                press(code(key));
                return null;
            });
        }

        @Override
        public void type(Node node, String text, boolean submit, Op op) throws BrowserException {
            new Visit().page.type(node, text, submit, op);
        }

        @Override
        public boolean scroll(boolean down, Node node, Op op) throws BrowserException {
            return new Visit().page.scroll(down, node, op);
        }

        @Override
        public void resize(Mode next, Op op) throws BrowserException {
            use(op, () -> {
                if (!surface) lift();
                mode = next;
                introduce(next);
                // Told before the size changes: from here on, neither a picture nor
                // a place on the page from before is good for anything.
                pump.resized(next.width, next.height);
                loaded = ++document;
                listener.onDocument(this, true);
                if (!surface) browser.setSize(next.width, next.height);
                else desktopLayout();
                return null;
            });
            if (surface) {
                // A Surface always follows the physical view. Request the selected site's layout.
                if (!url.isEmpty()) reload(op);
                return;
            }
            // The page lays itself out again on its own time.
            long until = SystemClock.uptimeMillis() + RESIZE_MS;
            while (!new Visit().page.fits(next, op) && SystemClock.uptimeMillis() < until) SystemClock.sleep(50);
        }

        @Override
        public Frame screenshot(boolean png, Op op) throws BrowserException {
            Visit visit = new Visit();
            // The picture could still be of the page before, which may have been a sign-in.
            visit.page.shown(op);
            if (visit.page.asksForSecret(op)) throw sensitive();
            CompletableFuture<Bitmap> next = new CompletableFuture<>();
            use(op, () -> {
                browser.captureBitmap(next::complete);
                return null;
            });
            Bitmap shot = awaitPage(next, op, CAPTURE_MS);
            if (shot == null) throw BrowserException.failed("screenshot_failed", "The page could not be captured.");
            try {
                // A form may have opened while the picture was taken.
                if (visit.page.asksForSecret(op)) throw sensitive();
                if (visit.outdated()) {
                    throw BrowserException.failed("page_changed", "The page changed in the meantime. Try again.");
                }
                return encode(shot, png, SHOT_QUALITY);
            } finally {
                shot.recycle();
            }
        }

        @Override
        public Reply evaluate(String script, String arg, int maxResult, Op op) throws BrowserException {
            long left = op.deadline() - SystemClock.uptimeMillis() - ANSWER_MS;
            return new Visit().page.evaluate(script, arg, maxResult, Math.min(left, V8_MS), op);
        }

        @Override
        public Reply cdp(String method, String params, int maxResult, Op op) throws BrowserException {
            if (method.equals("Page.navigate")) ensureOffscreenFrame(op);
            return new Visit().page.cdp(method, params, maxResult, op);
        }

        private BrowserException sensitive() {
            return BrowserException.notSent("sensitive_field", "The page asks for a password, a code or card details, "
                    + "so it is not pictured. Call request_control and let the owner do this part.");
        }

        // ---- Changing hands ----

        @Override
        public void stop() {
            if (Looper.myLooper() == main.getLooper()) halt();
            else main.post(this::halt);
        }

        /** Main thread. A pause must not fail over a page. */
        private void halt() {
            if (closed || browser.isClosed()) return;
            try {
                lift();
                navigation++;
                history.stop();
                bootstrap = null;
                initializing = false;
                progress = 100;
                browser.stopLoading();
            } catch (RuntimeException e) {
                Log.w(TAG, "A browser page could not be stopped: " + e.getClass().getSimpleName());
            }
        }

        /** Release any unfinished gesture or composition on the engine thread. */
        @Override public void resetInput() {
            if (Looper.myLooper() != main.getLooper()) {
                main.post(this::resetInput);
            } else if (!closed && !browser.isClosed() && !surface) lift();
        }

        private void lift() {
            liftPointers();
            finishComposition();
        }

        private void finishComposition() {
            if (!composing) return;
            composing = false;
            browser.imeFinishComposingText(false);
        }

        private void liftPointers() {
            if (pressed) browser.sendMouseLeave(0, 0);
            pressed = false;
            for (int pointer : touching) browser.sendTouchEvent(TOUCH_CANCEL, 0, 0, pointer);
            touching.clear();
        }

        @Override
        public void drain(Op op) throws BrowserException {
            long limit = Math.min(SystemClock.uptimeMillis() + DRAIN_MS, op.deadline() - ANSWER_MS);
            Op within = with(op, limit, () -> {
                if (over()) throw pageClosed();
                if (SystemClock.uptimeMillis() >= limit) {
                    throw BrowserException.notSent("busy", "The page is still busy. Try again.");
                }
            });
            try {
                while (true) {
                    awaitQuiet(within);
                    Visit visit = new Visit();
                    try {
                        // What was sent to the page comes before this question, so its
                        // answer means that the page is done with it.
                        visit.page.settle(within);
                    } catch (BrowserException e) {
                        if (!e.code.equals("page_changed")) throw e;
                    }
                    // It may have made the page go elsewhere.
                    if (onMain(within, () -> !visit.outdated() && quiet())) return;
                }
            } catch (BrowserException e) {
                op.check();
                if (!over() && SystemClock.uptimeMillis() >= limit) retire();
                else if (!over()) throw e;
            }
        }

        /** Remove a stalled tab even if the renderer cannot send a close event. */
        private void retire() {
            if (closed) return;
            close();
            listener.onClosed(this);
        }

        private boolean over() {
            synchronized (load) {
                return closed || crashed;
            }
        }

        private boolean quiet() {
            synchronized (load) {
                return !loading && asked.isEmpty();
            }
        }

        private void awaitQuiet(Op op) throws BrowserException {
            while (true) {
                op.check();
                boolean goes;
                synchronized (load) {
                    if (quiet()) return;
                    goes = loading;
                    try {
                        load.wait(SLICE_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw BrowserException.failed("request_cancelled", "The browser call was interrupted.");
                    }
                }
                // A click that was under way may have started another load since.
                if (goes) stop();
            }
        }

        // ---- The owner ----

        @Override
        public void setLocalListener(LocalFrameListener listener, boolean interactive) {
            pump.display(listener, interactive);
            if (listener != null) {
                main.post(() -> {
                    if (closed || browser.isClosed() || !pump.listening()) return;
                    FramePump.Hold hold = pump.armHold();
                    if (hold != null) awaitShown(hold);
                });
            }
        }

        @Override
        public void setFrameListener(FrameListener listener) {
            pump.listen(listener);
            main.post(() -> {
                if (closed || browser.isClosed()) return;
                lift();
                if (listener == null || !pump.listening()) return;
                FramePump.Hold hold = pump.armHold();
                if (hold != null) awaitShown(hold);
                else browser.invalidate();
            });
        }

        /** The engine's picture is only there during this call. Main thread. */
        private void paint(int width, int height, ByteBuffer pixels) {
            if (closed || width <= 0 || height <= 0) return;
            pump.displayDrawn(width, height, pixels);
            pump.drawn(width, height, () -> {
                Bitmap picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                pixels.rewind();
                picture.copyPixelsFromBuffer(pixels);
                return picture;
            });
        }

        private final class Pictures implements FramePump.Machine<Bitmap> {
            @Override
            public long now() {
                return SystemClock.uptimeMillis();
            }

            @Override
            public void later(long delayMs, Runnable work) {
                main.postDelayed(work, delayMs);
            }

            @Override
            public void inBackground(Runnable work) {
                encoder.execute(work);
            }

            @Override
            public void repaint() {
                if (!closed && !browser.isClosed()) browser.invalidate();
            }

            @Override
            public Frame encode(Bitmap picture) {
                try {
                    return CefriumBrowserEngine.encode(picture, false, FRAME_QUALITY);
                } catch (BrowserException | RuntimeException e) {
                    return null; // The next one is on its way.
                }
            }

            @Override
            public void recycle(Bitmap picture) {
                picture.recycle();
            }
        }

        @Override
        public void input(OwnerInput input, Op op) throws BrowserException {
            long seen = document;
            use(op, () -> {
                if (input.pointed() ? document != seen : loaded > seen) {
                    throw BrowserException.notSent("stale_input", "The page has changed; look at it again.");
                }
                op.commit();
                browser.setFocus(true);
                deliver(input);
                return null;
            });
        }

        private void deliver(OwnerInput input) throws BrowserException {
            int x = Math.max(0, Math.min(mode.width - 1, Math.round(input.x())));
            int y = Math.max(0, Math.min(mode.height - 1, Math.round(input.y())));
            switch (input.kind()) {
                case TOUCH -> {
                    if (input.phase() == OwnerInput.Phase.DOWN) touching.add(input.pointer());
                    else if (input.phase() != OwnerInput.Phase.MOVE) touching.remove(input.pointer());
                    browser.sendTouchEvent(switch (input.phase()) {
                        case DOWN -> 0;
                        case UP -> 1;
                        case MOVE -> 2;
                        case CANCEL -> TOUCH_CANCEL;
                    }, Math.max(0, Math.min(mode.width - 1, input.x())),
                            Math.max(0, Math.min(mode.height - 1, input.y())), input.pointer());
                }
                case MOUSE -> {
                    switch (input.phase()) {
                        case DOWN -> {
                            browser.sendMouseMove(x, y, 0);
                            browser.sendMouseDown(x, y, CefriumBrowser.MOUSE_BUTTON_LEFT, 0);
                            pressed = true;
                        }
                        case UP -> {
                            browser.sendMouseUp(x, y, CefriumBrowser.MOUSE_BUTTON_LEFT, 0);
                            pressed = false;
                        }
                        case MOVE -> browser.sendMouseMove(x, y, 0);
                        case CANCEL -> {
                            browser.sendMouseLeave(x, y);
                            pressed = false;
                        }
                    }
                }
                // Chromium's own wheel events count up the page, a web page's count down it.
                case WHEEL -> browser.sendMouseWheel(x, y, -Math.round(input.dx()), -Math.round(input.dy()));
                case KEY -> press(code(input.key()));
                case COMPOSE -> {
                    composing = true;
                    browser.imeSetComposition(input.text(), input.text().length(), input.text().length());
                }
                case COMMIT -> {
                    composing = false;
                    browser.imeCommitText(input.text(), 1);
                }
                case FINISH_COMPOSING, CANCEL_COMPOSING -> {
                    composing = false;
                    if (input.kind() == OwnerInput.Kind.FINISH_COMPOSING) browser.imeFinishComposingText(false);
                    else browser.imeCancelComposition();
                }
            }
        }

        private void press(int code) {
            long now = SystemClock.uptimeMillis();
            browser.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
            browser.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0));
        }

        // ---- The end ----

        /** A page can close its own tab, and only a call to it that fails tells. Main thread. */
        private void lost() {
            if (closed) return;
            tabs.remove(browser);
            ended();
            listener.onClosed(this);
        }

        private void ended() {
            closed = true;
            binding.set(null);
            main.removeCallbacks(checkHistory);
            if (downloads != null) main.post(downloads::cancel);
            pump.listen(null);
            pump.display(null);
            synchronized (load) {
                load.notifyAll();
            }
        }

        @Override
        public void close() {
            if (closed) return;
            ended();
            Runnable dispose = () -> {
                CefriumBrowser closing = browser;
                if (closing == null) return;
                tabs.remove(closing);
                if (surface) {
                    // A parked tab retains only metadata until its next renderer is created.
                    browser = null;
                    if (closing.getSurfaceContainer().getParent() instanceof ViewGroup parent) {
                        parent.removeView(closing.getSurfaceContainer());
                    }
                }
                if (!closing.isClosed()) {
                    try {
                        closing.flushCookies();
                    } finally {
                        closing.close();
                    }
                }
            };
            main.post(dispose);
        }
    }

    /** Prefer the per-navigation DevTools failure over a generic ERR_FAILED. */
    static int navigationError(String json) {
        if (json == null) return -2;
        try {
            return switch (new JSONObject(json).optString("errorText")) {
                case "net::ERR_NAME_NOT_RESOLVED" -> -105;
                case "net::ERR_CONNECTION_REFUSED" -> -102;
                case "net::ERR_CONNECTION_TIMED_OUT" -> -118;
                case "net::ERR_INTERNET_DISCONNECTED" -> -106;
                case "net::ERR_ADDRESS_UNREACHABLE" -> -109;
                case "net::ERR_CONNECTION_RESET" -> -101;
                case "net::ERR_TIMED_OUT" -> -7;
                case "net::ERR_SSL_PROTOCOL_ERROR" -> -107;
                case "net::ERR_CERT_COMMON_NAME_INVALID" -> -200;
                case "net::ERR_CERT_DATE_INVALID" -> -201;
                case "net::ERR_CERT_AUTHORITY_INVALID" -> -202;
                case "net::ERR_TOO_MANY_REDIRECTS" -> -310;
                default -> -2;
            };
        } catch (JSONException malformed) {
            return -2;
        }
    }

    private static int code(OwnerInput.Key key) {
        return switch (key) {
            case ENTER -> KeyEvent.KEYCODE_ENTER;
            case TAB -> KeyEvent.KEYCODE_TAB;
            case BACKSPACE -> KeyEvent.KEYCODE_DEL;
            case DELETE -> KeyEvent.KEYCODE_FORWARD_DEL;
            case ESCAPE -> KeyEvent.KEYCODE_ESCAPE;
            case LEFT -> KeyEvent.KEYCODE_DPAD_LEFT;
            case RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT;
            case UP -> KeyEvent.KEYCODE_DPAD_UP;
            case DOWN -> KeyEvent.KEYCODE_DPAD_DOWN;
            case HOME -> KeyEvent.KEYCODE_MOVE_HOME;
            case END -> KeyEvent.KEYCODE_MOVE_END;
            case PAGE_UP -> KeyEvent.KEYCODE_PAGE_UP;
            case PAGE_DOWN -> KeyEvent.KEYCODE_PAGE_DOWN;
            case SPACE -> KeyEvent.KEYCODE_SPACE;
        };
    }

    private static String withoutFragment(String url) {
        int hash = url.indexOf('#');
        return hash < 0 ? url : url.substring(0, hash);
    }

    private static Frame encode(Bitmap picture, boolean png, int quality) throws BrowserException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256 * 1024);
        if (!picture.compress(png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, quality, out)) {
            throw BrowserException.failed("screenshot_failed", "The page could not be captured.");
        }
        return new Frame(out.toByteArray(), png ? "image/png" : "image/jpeg", picture.getWidth(), picture.getHeight());
    }
}
