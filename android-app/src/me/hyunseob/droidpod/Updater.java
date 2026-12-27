package me.hyunseob.droidpod;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Finds out that a newer release exists and installs it over this app.
 *
 * <p>The owner can start an update on DroidPod's own screen. Any paired client
 * can also start one with the update tool while the owner allows it.
 * Neither can choose what is installed: it is always the latest release of
 * the project, for this package, with a higher version code and the very
 * certificate this app is signed with. {@link #verify} checks that before a
 * byte reaches Android's installer, and Android checks it again. That is what
 * makes it safe to hold REQUEST_INSTALL_PACKAGES: never hand the installer
 * anything that did not come through {@link #install}.
 */
final class Updater {
    private static final String TAG = "DroidPod";
    static final String CHANNEL_ID = "droidpod_updates";
    private static final int NOTIFICATION_ID = 3;
    private static final long CHECK_EVERY_MS = TimeUnit.HOURS.toMillis(24);
    private static final long RETRY_AFTER_MS = TimeUnit.HOURS.toMillis(1);
    private static final long MAX_JOB_MS = TimeUnit.MINUTES.toMillis(20);
    /** Longest an install may hold back other inputs. Android normally restarts the app well before. */
    private static final long MAX_INSTALL_MS = TimeUnit.MINUTES.toMillis(3);
    private static final long MAX_APK_BYTES = 300L << 20;
    private static final int MAX_SUMS_BYTES = 64 << 10;

    /** GitHub, or what stands in for it in a test. */
    interface Net {
        /** Where the address of the latest release redirects to. */
        String latestRelease() throws IOException;

        /** Opens a file of a release, or returns null when the release does not have it. */
        Download open(String url) throws IOException;
    }

    static final class Download implements AutoCloseable {
        final InputStream in;
        /** In bytes, or -1 when the server does not say. */
        final long length;
        private final Runnable close;

        Download(InputStream in, long length, Runnable close) {
            this.in = in;
            this.length = length;
            this.close = close;
        }

        @Override
        public void close() {
            close.run();
        }
    }

    /** Why an update ended, as one of the codes in {@link UpdateRules}. */
    private static final class Failure extends Exception {
        final String code;

        Failure(String code) {
            super(code);
            this.code = code;
        }
    }

    /** One run from the download to the installer's answer. */
    private static final class Job {
        final Context ctx;
        final String version;
        /** The client that asked for it, or null when the owner did. */
        final String clientId;
        volatile boolean cancelled;
        volatile int session = -1;
        volatile Intent confirm;
        volatile long installingSince;

        Job(Context ctx, String version, String clientId) {
            this.ctx = ctx;
            this.version = version;
            this.clientId = clientId;
        }
    }

    /**
     * A client's call that still waits for GitHub. There is no job yet that
     * taking its access away could stop, so this is what remembers it.
     */
    private static final class Asking {
        final String clientId;
        boolean cancelled;

        Asking(String clientId) {
            this.clientId = clientId;
        }
    }

    private static volatile Net net = new GitHub();
    /** Checks and downloads, one at a time. */
    static final ExecutorService updatePool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-update");
        t.setDaemon(true);
        return t;
    });
    private static final Object LOCK = new Object();
    /** The update in progress, or null. */
    private static volatile Job job;
    /** Guarded by LOCK. Null unless a client's call is asking GitHub. */
    private static Asking asking;
    private static volatile long lastTryElapsed = -1L;

    private Updater() {
    }

    // ---- What is known ------------------------------------------------------

    static String currentVersion(Context ctx) {
        try {
            String v = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (PackageManager.NameNotFoundException e) {
            return "";
        }
    }

    /** Whether this copy is signed like the releases, which is what lets one be installed over it. */
    static boolean isOfficial(Context ctx) {
        try {
            PackageInfo own = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            Set<String> signers = signers(own);
            return signers.size() == 1 && signers.contains(UpdateRules.RELEASE_CERT);
        } catch (Exception e) {
            return false;
        }
    }

    /** Why an update cannot start now, as a code, or "". */
    static String blocker(Context ctx, boolean byAgent) {
        if (!isOfficial(ctx)) return UpdateRules.NOT_OFFICIAL;
        if (byAgent && !Prefs.agentUpdatesEnabled(ctx)) return UpdateRules.AGENTS_OFF;
        if (!ctx.getPackageManager().canRequestPackageInstalls()) return UpdateRules.PERMISSION_MISSING;
        return "";
    }

    /**
     * Whether the app is about to be replaced. Inputs are turned away then, so
     * that none is cut off half way and left with an unknown outcome.
     */
    static boolean installing() {
        Job j = job;
        return j != null && j.installingSince > 0L && j.confirm == null
                && SystemClock.elapsedRealtime() - j.installingSince < MAX_INSTALL_MS;
    }

    /** The update part of phone_status. */
    static JSONObject statusJson(Context ctx) throws JSONException {
        BridgeState st = BridgeState.get();
        JSONObject o = new JSONObject();
        o.put("current", currentVersion(ctx));
        boolean available = !st.updateLatest.isEmpty();
        o.put("available", available);
        if (available) o.put("latest", st.updateLatest);
        o.put("state", st.updatePhase);
        if (UpdateRules.DOWNLOADING.equals(st.updatePhase)) o.put("progress_percent", st.updatePercent);
        if (!st.updateError.isEmpty()) o.put("error_code", st.updateError);
        String blocked = available ? blocker(ctx, true) : "";
        if (!blocked.isEmpty()) o.put("blocked_by", blocked);
        if (st.updateCheckedAt > 0L) o.put("checked_at", st.updateCheckedAt);
        if (!Prefs.updateChecksEnabled(ctx)) o.put("auto_check", false);
        return o;
    }

    /**
     * What tsfunnel tells a client about a new version, or null when there is
     * none, or none that a client may install.
     */
    static JSONObject noticeJson(Context ctx) {
        String latest = BridgeState.get().updateLatest;
        if (latest.isEmpty() || job != null) return null;
        String blocked = blocker(ctx, true);
        if (!blocked.isEmpty() && !UpdateRules.PERMISSION_MISSING.equals(blocked)) return null;
        try {
            return new JSONObject().put("current", currentVersion(ctx)).put("latest", latest).put("blocked_by", blocked);
        } catch (JSONException e) {
            return null;
        }
    }

    // ---- Start of the process ------------------------------------------------

    /** Called when the service starts, so also right after an update. */
    static void onServiceStart(Context context) {
        Context ctx = context.getApplicationContext();
        SharedPreferences sp = ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
        String current = currentVersion(ctx);
        String latest = sp.getString(Prefs.KEY_UPDATE_LATEST, "");
        boolean newer = UpdateRules.newer(latest, current);
        long checkedAt = sp.getLong(Prefs.KEY_UPDATE_CHECKED_AT, 0L);
        BridgeState.update(bs -> {
            bs.updateLatest = newer ? latest : "";
            bs.updateCheckedAt = checkedAt;
        });
        String from = sp.getString(Prefs.KEY_UPDATE_FROM, "");
        if (!from.isEmpty() && job == null) {
            sp.edit().remove(Prefs.KEY_UPDATE_FROM).apply();
            if (!from.equals(current)) {
                Log.i(TAG, "updated from " + from + " to " + current);
                notify(ctx, ctx.getString(R.string.update_done_title, current),
                        ctx.getString(R.string.update_done_body));
            }
        }
        updatePool.execute(() -> {
            if (job != null) return;
            deleteDownloads(ctx);
            abandonSessions(ctx);
        });
    }

    // ---- Checking --------------------------------------------------------------

    /** Once a day, while the owner leaves the checks on. Called every few minutes by the service. */
    static void checkIfDue(Context context) {
        Context ctx = context.getApplicationContext();
        if (!Prefs.updateChecksEnabled(ctx)) return;
        long age = System.currentTimeMillis() - BridgeState.get().updateCheckedAt;
        // A negative age is a clock that was set back.
        if (age >= 0 && age < CHECK_EVERY_MS) return;
        long tried = lastTryElapsed;
        if (tried >= 0 && SystemClock.elapsedRealtime() - tried < RETRY_AFTER_MS) return;
        updatePool.execute(() -> check(ctx));
    }

    /** The owner's "Check now". */
    static void checkNow(Context context) {
        Context ctx = context.getApplicationContext();
        if (BridgeState.get().updateChecking) return;
        BridgeState.update(bs -> bs.updateChecking = true);
        updatePool.execute(() -> check(ctx));
    }

    /** Asks GitHub for the latest release. Returns whether it answered. Runs on {@link #updatePool}. */
    private static boolean check(Context ctx) {
        lastTryElapsed = SystemClock.elapsedRealtime();
        BridgeState.update(bs -> bs.updateChecking = true);
        String version = "";
        try {
            version = UpdateRules.versionOfRelease(net.latestRelease());
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "update check failed: " + e.getClass().getSimpleName());
        }
        if (version.isEmpty()) {
            BridgeState.update(bs -> {
                bs.updateChecking = false;
                bs.updateCheckFailed = true;
            });
            return false;
        }
        String latest = UpdateRules.newer(version, currentVersion(ctx)) ? version : "";
        long now = System.currentTimeMillis();
        SharedPreferences sp = ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE);
        sp.edit().putString(Prefs.KEY_UPDATE_LATEST, latest).putLong(Prefs.KEY_UPDATE_CHECKED_AT, now).apply();
        BridgeState.update(bs -> {
            bs.updateChecking = false;
            bs.updateCheckFailed = false;
            bs.updateCheckedAt = now;
            if (!latest.equals(bs.updateLatest)) {
                bs.updateLatest = latest;
                bs.updateError = "";
            }
        });
        Log.i(TAG, "update check: latest=" + version + " newer=" + !latest.isEmpty());
        if (!latest.isEmpty() && !latest.equals(sp.getString(Prefs.KEY_UPDATE_NOTIFIED, ""))) {
            sp.edit().putString(Prefs.KEY_UPDATE_NOTIFIED, latest).apply();
            notify(ctx, ctx.getString(R.string.update_available_title, latest),
                    ctx.getString(R.string.update_available_body));
        }
        return true;
    }

    // ---- Starting ----------------------------------------------------------------

    /** phone_update: looks for a newer release and starts installing it. It takes no argument that says which. */
    static JSONObject fromAgent(Context context, String clientId, long budgetMs) throws Exception {
        Context ctx = context.getApplicationContext();
        Asking me = new Asking(clientId);
        // Comes before the checks below: what is taken away after them finds it here.
        synchronized (LOCK) {
            asking = me;
        }
        try {
            return askAndStart(ctx, me, budgetMs);
        } finally {
            synchronized (LOCK) {
                if (asking == me) asking = null;
            }
        }
    }

    private static JSONObject askAndStart(Context ctx, Asking me, long budgetMs) throws Exception {
        if (Prefs.isPaused(ctx)) throw BridgeException.guarded("paused", "DroidPod is paused on the phone.");
        String blocked = blocker(ctx, true);
        // Without the permission it can still be said that there is nothing to install.
        if (!blocked.isEmpty() && !UpdateRules.PERMISSION_MISSING.equals(blocked)) throw refusal(blocked);
        if (job != null) {
            // Someone may have closed Android's question; this brings it back.
            showConfirmation();
            throw BridgeException.notSent(UpdateRules.RUNNING, "An update is already in progress.")
                    .put("update", statusJson(ctx));
        }
        boolean answered = false;
        try {
            answered = updatePool.submit(() -> check(ctx)).get(budgetMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            Log.w(TAG, "update check did not finish in time");
        }
        if (!answered) {
            throw BridgeException.notSent(UpdateRules.CHECK_FAILED,
                    "GitHub did not answer, so it is not known whether there is a newer version.");
        }
        String current = currentVersion(ctx);
        String latest = BridgeState.get().updateLatest;
        if (latest.isEmpty()) {
            return new JSONObject().put("outcome", BridgeException.NOT_SENT).put("up_to_date", true).put("current", current);
        }
        start(ctx, me);
        return new JSONObject().put("outcome", BridgeException.SENT)
                .put("from", current).put("to", latest).put("state", UpdateRules.DOWNLOADING);
    }

    private static BridgeException refusal(String blocked) {
        return BridgeException.notSent(blocked,
                UpdateRules.NOT_OFFICIAL.equals(blocked)
                        ? "This copy of DroidPod is not signed like the releases, so Android would refuse them as an update."
                : UpdateRules.AGENTS_OFF.equals(blocked)
                        ? "The owner does not let clients update DroidPod."
                : "Android does not let DroidPod install apps yet.");
    }

    /** The owner's "Update": starts the update to the version last found. */
    static void start(Context context) throws BridgeException {
        start(context.getApplicationContext(), (Asking) null);
    }

    /** by is the client's call that asks for it, or null when the owner does. */
    private static void start(Context ctx, Asking by) throws BridgeException {
        String clientId = by == null ? null : by.clientId;
        String blocked = blocker(ctx, by != null);
        Job next;
        synchronized (LOCK) {
            // Told before the reason it was taken away, which the client may not know about.
            if (by != null && by.cancelled) {
                throw BridgeException.notSent(UpdateRules.CANCELLED,
                        "The owner paused DroidPod or took this access away in the meantime.");
            }
            if (!blocked.isEmpty()) throw refusal(blocked);
            String version = BridgeState.get().updateLatest;
            if (job != null || version.isEmpty()) {
                throw BridgeException.notSent(UpdateRules.RUNNING, "An update is already in progress, or there is none.");
            }
            next = new Job(ctx, version, clientId);
            job = next;
            BridgeState.update(bs -> {
                bs.updatePhase = UpdateRules.DOWNLOADING;
                bs.updatePercent = 0;
                bs.updateError = "";
            });
        }
        Log.i(TAG, "update to " + next.version + " started by " + (clientId == null ? "the owner" : "a client"));
        updatePool.execute(() -> run(next));
    }

    /**
     * Stops an update a client started, unless Android is already installing
     * it: pausing, revoking and switching agent updates off all end what
     * clients have under way. clientId null means any client.
     */
    static void cancelAgentUpdate(String clientId) {
        synchronized (LOCK) {
            if (asking != null && (clientId == null || clientId.equals(asking.clientId))) asking.cancelled = true;
        }
        // Read after that: a job that starts meanwhile is either seen here, or sees it.
        Job j = job;
        if (j == null || j.clientId == null || (clientId != null && !clientId.equals(j.clientId))) return;
        j.cancelled = true;
        if (j.confirm != null) {
            abandon(j.ctx.getPackageManager().getPackageInstaller(), j.session);
            finish(j, UpdateRules.CANCELLED);
        }
    }

    // ---- Download, check, install --------------------------------------------------

    private static void run(Job j) {
        Context ctx = j.ctx;
        PowerManager.WakeLock awake = null;
        String code = UpdateRules.DOWNLOAD_FAILED;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                awake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DroidPod:Update");
                awake.acquire(MAX_JOB_MS);
            }
            File apk = new File(downloadDir(ctx), "droidpod.apk");
            String sha256 = download(j, apk);
            code = UpdateRules.VERIFY_FAILED;
            verify(j, apk);
            code = UpdateRules.INSTALL_FAILED;
            install(j, apk, sha256);
            // The installer's answer arrives in onInstallStatus, unless it replaces this process first.
        } catch (Failure e) {
            finish(j, e.code);
        } catch (Exception e) {
            // The class name only: messages of the network classes quote the address.
            Log.w(TAG, "update failed: " + e.getClass().getSimpleName());
            finish(j, code);
        } finally {
            deleteDownloads(ctx);
            if (awake != null && awake.isHeld()) awake.release();
        }
    }

    /** Fetches the APK into the app's private storage and returns its SHA-256, which matches the release's list. */
    private static String download(Job j, File apk) throws Exception {
        String name = UpdateRules.apkName(j.version, Build.SUPPORTED_ABIS);
        if (name.isEmpty()) throw new Failure(UpdateRules.NO_APK);
        String sums;
        try (Download d = net.open(UpdateRules.downloadUrl(j.version, UpdateRules.SUMS_FILE))) {
            if (d == null) throw new Failure(UpdateRules.NO_APK);
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            copy(d.in, text, MAX_SUMS_BYTES, null);
            sums = new String(text.toByteArray(), StandardCharsets.UTF_8);
        }
        String want = UpdateRules.sumOf(sums, name);
        // A release without the project's key names its files differently, so it ends here too.
        if (want.isEmpty()) throw new Failure(UpdateRules.NO_APK);

        deleteDownloads(j.ctx);
        File dir = apk.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no download directory");
        String got;
        try (Download d = net.open(UpdateRules.downloadUrl(j.version, name))) {
            if (d == null) throw new Failure(UpdateRules.NO_APK);
            // The file, the installer's copy of it, and the installed app with its unpacked library.
            if (d.length > 0 && dir.getUsableSpace() < 4 * d.length) throw new Failure(UpdateRules.STORAGE_FULL);
            try (FileOutputStream out = new FileOutputStream(apk)) {
                got = copy(d.in, out, MAX_APK_BYTES, total -> {
                    if (j.cancelled) throw new Failure(UpdateRules.CANCELLED);
                    if (d.length > 0) progress((int) Math.min(100, total * 100 / d.length));
                });
            }
        }
        if (!got.equals(want)) throw new Failure(UpdateRules.VERIFY_FAILED);
        return got;
    }

    private static void progress(int percent) {
        if (BridgeState.get().updatePercent != percent) BridgeState.update(bs -> bs.updatePercent = percent);
    }

    /**
     * Refuses a file that is not this app, newer, from the same signer. The
     * list of checksums comes from the same place as the file, so it only
     * finds a damaged download; the certificate is what proves the origin.
     */
    @SuppressWarnings("deprecation")
    private static void verify(Job j, File apk) throws Exception {
        PackageManager pm = j.ctx.getPackageManager();
        // Android 9 reads the certificates of a file only when the old flag is there too.
        int flags = PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES;
        PackageInfo next = pm.getPackageArchiveInfo(apk.getPath(), flags);
        PackageInfo own = pm.getPackageInfo(j.ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
        Set<String> ownSigners = signers(own);
        String problem = next == null ? "unreadable"
                : !own.packageName.equals(next.packageName) ? "another package"
                : next.getLongVersionCode() <= own.getLongVersionCode() ? "not a newer version code"
                : !j.version.equals(next.versionName) ? "not the version of the release"
                : ownSigners.isEmpty() || !ownSigners.equals(signers(next)) ? "another signer"
                : null;
        if (problem != null) {
            Log.w(TAG, "update refused: " + problem);
            throw new Failure(UpdateRules.VERIFY_FAILED);
        }
    }

    /** SHA-256 of each certificate the package is signed with. */
    private static Set<String> signers(PackageInfo info) throws Exception {
        Set<String> out = new HashSet<>();
        if (info.signingInfo == null) return out;
        Signature[] certs = info.signingInfo.getApkContentsSigners();
        if (certs == null) return out;
        for (Signature s : certs) out.add(hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray())));
        return out;
    }

    private static void install(Job j, File apk, String sha256) throws Exception {
        Context ctx = j.ctx;
        PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(ctx.getPackageName());
        params.setSize(apk.length());
        // An app that updates itself may ask to skip the system's question. Android
        // decides; when it wants an answer, onInstallStatus hears about it.
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED);
        }
        // "Downloaded file" would put the app back under Android's restricted settings.
        if (Build.VERSION.SDK_INT >= 33) params.setPackageSource(PackageInstaller.PACKAGE_SOURCE_OTHER);
        int id = installer.createSession(params);
        boolean committed = false;
        try (PackageInstaller.Session session = installer.openSession(id)) {
            String written;
            try (InputStream in = new FileInputStream(apk);
                    OutputStream out = session.openWrite("droidpod.apk", 0, apk.length())) {
                written = copy(in, out, MAX_APK_BYTES, null);
                session.fsync(out);
            }
            if (!written.equals(sha256)) throw new Failure(UpdateRules.VERIFY_FAILED);
            j.session = id;
            // Waits for the input that is running, so it can still report what it did.
            RpcDispatcher.betweenInputs(() -> {
                j.installingSince = SystemClock.elapsedRealtime();
                BridgeState.update(bs -> bs.updatePhase = UpdateRules.INSTALLING);
            });
            // The last look before the point of no return.
            if (j.cancelled || (j.clientId != null && (Prefs.isPaused(ctx) || !Prefs.agentUpdatesEnabled(ctx)))) {
                throw new Failure(UpdateRules.CANCELLED);
            }
            ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit()
                    .putString(Prefs.KEY_UPDATE_FROM, currentVersion(ctx)).commit();
            Intent result = new Intent(ctx, UpdateReceiver.class).setPackage(ctx.getPackageName());
            // Android fills in the result, which an immutable one would not let it do.
            int mutable = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
            session.commit(PendingIntent.getBroadcast(ctx, id, result,
                    PendingIntent.FLAG_UPDATE_CURRENT | mutable).getIntentSender());
            committed = true;
        } finally {
            if (!committed) abandon(installer, id);
        }
    }

    /** What Android's installer says about the session, through {@link UpdateReceiver}. */
    static void onInstallStatus(Context context, Intent result) {
        Context ctx = context.getApplicationContext();
        int status = result.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        int session = result.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        Log.i(TAG, "update installer status=" + status);
        Job j = job;
        // After a successful update this is the new version, which knows of no job.
        if (j == null || j.session != session) return;
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = result.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm == null) {
                finish(j, UpdateRules.INSTALL_FAILED);
                return;
            }
            j.confirm = confirm;
            BridgeState.update(bs -> bs.updatePhase = UpdateRules.CONFIRM);
            if (j.cancelled) {
                cancelAgentUpdate(j.clientId);
                return;
            }
            // The owner may not be looking at the phone when a client asked for the update.
            if (j.clientId != null) {
                notify(ctx, ctx.getString(R.string.update_confirm_title),
                        ctx.getString(R.string.update_confirm_body));
            }
            showConfirmation();
            return;
        }
        if (status == PackageInstaller.STATUS_SUCCESS) return;
        finish(j, status == PackageInstaller.STATUS_FAILURE_ABORTED ? UpdateRules.DECLINED
                : status == PackageInstaller.STATUS_FAILURE_STORAGE ? UpdateRules.STORAGE_FULL
                : UpdateRules.INSTALL_FAILED);
    }

    /** Opens the system's question again, for an owner who left it. */
    static void showConfirmation() {
        Job j = job;
        Intent confirm = j == null ? null : j.confirm;
        if (confirm == null) return;
        try {
            j.ctx.startActivity(new Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open the install confirmation: " + e.getClass().getSimpleName());
        }
    }

    /** Ends a job that did not replace the app. */
    private static void finish(Job j, String code) {
        synchronized (LOCK) {
            if (job != j) return;
            job = null;
            BridgeState.update(bs -> {
                bs.updatePhase = UpdateRules.IDLE;
                bs.updatePercent = 0;
                bs.updateError = code;
            });
        }
        j.ctx.getSharedPreferences(Prefs.PREFS, Context.MODE_PRIVATE).edit().remove(Prefs.KEY_UPDATE_FROM).apply();
        NotificationManager nm = (NotificationManager) j.ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.cancel(NOTIFICATION_ID);
        Log.w(TAG, "update to " + j.version + " ended: " + code);
    }

    private static void abandon(PackageInstaller installer, int session) {
        try {
            installer.abandonSession(session);
        } catch (RuntimeException ignored) {
            // Already gone.
        }
    }

    /** Sessions of an earlier process: nobody is waiting for them any more. */
    private static void abandonSessions(Context ctx) {
        try {
            PackageInstaller installer = ctx.getPackageManager().getPackageInstaller();
            for (PackageInstaller.SessionInfo s : installer.getMySessions()) abandon(installer, s.getSessionId());
        } catch (RuntimeException e) {
            Log.w(TAG, "could not clear old install sessions: " + e.getClass().getSimpleName());
        }
    }

    // ---- Files and network ------------------------------------------------------------

    /** Inside the app's private storage, where no other app can read or replace a file. */
    private static File downloadDir(Context ctx) {
        return new File(ctx.getNoBackupFilesDir(), "update");
    }

    private static void deleteDownloads(Context ctx) {
        File[] files = downloadDir(ctx).listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.delete()) Log.w(TAG, "could not delete a downloaded update");
        }
    }

    private interface Progress {
        void at(long total) throws Failure;
    }

    /** Copies everything, up to limit bytes, and returns its SHA-256. */
    private static String copy(InputStream in, OutputStream out, long limit, Progress progress) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[64 << 10];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > limit) throw new IOException("too large");
            sha.update(buf, 0, n);
            out.write(buf, 0, n);
            if (progress != null) progress.at(total);
        }
        out.flush();
        return hex(sha.digest());
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static final class GitHub implements Net {
        @Override
        public String latestRelease() throws IOException {
            HttpURLConnection c = connect(UpdateRules.LATEST, 8_000);
            try {
                c.setInstanceFollowRedirects(false);
                c.setRequestMethod("HEAD");
                int status = c.getResponseCode();
                if (status / 100 != 3) throw new IOException("status " + status);
                return c.getHeaderField("Location");
            } finally {
                c.disconnect();
            }
        }

        @Override
        public Download open(String url) throws IOException {
            // Follows GitHub's redirect to its file host. Java never follows one from https to http.
            HttpURLConnection c = connect(url, 30_000);
            boolean opened = false;
            try {
                int status = c.getResponseCode();
                if (status == HttpURLConnection.HTTP_NOT_FOUND) return null;
                if (status != HttpURLConnection.HTTP_OK) throw new IOException("status " + status);
                Download d = new Download(c.getInputStream(), c.getContentLengthLong(), c::disconnect);
                opened = true;
                return d;
            } finally {
                if (!opened) c.disconnect();
            }
        }

        private static HttpURLConnection connect(String url, int readTimeoutMs) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(8_000);
            c.setReadTimeout(readTimeoutMs);
            c.setUseCaches(false);
            // The default one names the phone's model and Android version.
            c.setRequestProperty("User-Agent", "DroidPod");
            return c;
        }
    }

    // ---- Notifications --------------------------------------------------------------------

    /** Tapping it opens the app. It never installs anything: an agent can tap a notification too. */
    private static void notify(Context ctx, String title, String body) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            createChannel(ctx, nm);
            nm.notify(NOTIFICATION_ID, new Notification.Builder(ctx, CHANNEL_ID)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setStyle(new Notification.BigTextStyle().bigText(body))
                    .setSmallIcon(R.drawable.ic_stat_droidpod)
                    .setContentIntent(BridgeService.launchMainIntent(ctx))
                    .setAutoCancel(true)
                    .build());
        } catch (RuntimeException e) {
            Log.w(TAG, "update notification failed: " + e.getClass().getSimpleName());
        }
    }

    static void createChannel(Context ctx, NotificationManager nm) {
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                ctx.getString(R.string.channel_updates_name), NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(ctx.getString(R.string.channel_updates_desc));
        nm.createNotificationChannel(ch);
    }
}
