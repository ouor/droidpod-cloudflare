package me.hyunseob.droidpod;

import android.content.Context;
import android.os.SystemClock;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;

/** The app's side of tsfunnel's loopback control API: connected clients, revoke, pause, pairing lock. */
final class ControlClient {
    private static final String LOCAL_CONTROL_BASE = "http://127.0.0.1:" + BridgeService.LOCAL_CONTROL_PORT;

    static final ExecutorService controlPool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-control");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean controlSyncQueued = new AtomicBoolean();
    /** Tracks the last delivery already described in BridgeState; reset on locale change. */
    private static volatile long webhookLastAt = -1;

    static void resetWebhookLocaleCache() {
        webhookLastAt = -1;
    }

    /** Refreshes {@link BridgeState#clientCount} in the background; at most one refresh waits at a time. */
    public static void pollControl(Context ctx) {
        Context app = ctx.getApplicationContext();
        if (!controlSyncQueued.compareAndSet(false, true)) return;
        controlPool.execute(() -> {
            controlSyncQueued.set(false);
            syncControl(app);
        });
    }

    /** Reads tsfunnel's state and makes its pause flag match the preference. */
    static synchronized void syncControl(Context ctx) {
        BridgeState before = BridgeState.get();
        long started = before.childStartedAt;
        try {
            Object pending = TakeControl.pendingNotificationReturn(ctx);
            JSONObject st = control("GET", "/control/status", null);
            if (Boolean.FALSE.equals(st.opt("take_blocked"))) {
                TakeControl.confirmNotificationReturn(ctx, pending);
            }
            InputPauseGuard state = InputPauseGuard.capture(ctx);
            // A pause and resume between polls still invalidates existing scripts.
            if (st.optBoolean("paused", false) != state.pausedAtArrival
                    || st.optLong("pause_epoch", 0) != state.epoch) {
                control("POST", "/control/pause", new JSONObject().put("paused", state.pausedAtArrival)
                        .put("pause_epoch", state.epoch));
            }
            StringBuilder names = new StringBuilder();
            List<BridgeState.ConnectedClient> list = new ArrayList<>();
            JSONArray clients = st.optJSONArray("clients");
            for (int i = 0; clients != null && i < clients.length(); i++) {
                JSONObject item = clients.getJSONObject(i);
                String id = item.optString("client_id", "").trim();
                String name = item.optString("client_name", "").trim();
                long createdAt = item.optLong("created_at", 0L);
                if (name.isEmpty()) name = id;
                if (!id.isEmpty()) {
                    list.add(new BridgeState.ConnectedClient(id, name, createdAt));
                }
                if (name.isEmpty()) continue;
                if (names.length() > 0) names.append(", ");
                names.append(name);
            }
            JSONObject pairing = st.optJSONObject("pairing");
            long lockedForMs = pairing == null ? 0L : pairing.optLong("locked_for_ms", 0L);
            List<BridgeState.SavedScript> scripts = new ArrayList<>();
            JSONArray saved = st.optJSONArray("scripts");
            for (int i = 0; saved != null && i < saved.length(); i++) {
                JSONObject item = saved.getJSONObject(i);
                String name = item.optString("name", "").trim();
                if (name.isEmpty()) continue;
                scripts.add(new BridgeState.SavedScript(name, item.optString("description", ""),
                        item.optString("created_by", ""), item.optBoolean("approved", false),
                        item.optBoolean("enabled", false), item.optLong("run_count", 0L),
                        item.optLong("last_run_at", 0L), item.optString("code_hash", "")));
            }
            JSONObject hook = st.optJSONObject("webhook");
            JSONObject last = hook == null ? null : hook.optJSONObject("last");
            // Only notification deliveries are picked up here: a test reports
            // its own result, with more detail, in sendTestWebhook.
            String hookLine = null;
            boolean hookOk = false;
            if (last != null && "notification".equals(last.optString("event"))
                    && last.optLong("at") != webhookLastAt) {
                webhookLastAt = last.optLong("at");
                hookOk = last.optBoolean("ok", false);
                hookLine = Webhooks.describeDelivery(ctx, "notification", hookOk, last.optInt("status", 0),
                        last.optString("error", ""), webhookLastAt);
            }
            JSONObject activity = st.optJSONObject("activity");
            JSONObject ts = st.optJSONObject("tailscale");
            String runtimeAuthUrl = ts == null ? "" : SafeUrls.tailscaleOrEmpty(ts.optString("auth_url", "").trim());
            final String line = hookLine;
            final boolean ok = hookOk;
            long observedAt = System.currentTimeMillis();
            boolean sampled = Diagnostics.sample(ctx, before, st.optJSONObject("transport"), ts, observedAt);
            // One answer, one change: a reader never sees the clients of this
            // answer with the scripts or the owner sessions of the last one.
            BridgeState after = BridgeState.update(bs -> {
                if (started == bs.childStartedAt) {
                    bs.hasListenerSample = sampled;
                    bs.controlResult = "ok";
                    bs.controlCheckedAt = bs.controlOkAt = observedAt;
                }
                bs.connectedClients = Collections.unmodifiableList(list);
                bs.clientNames = names.toString();
                bs.clientCount = st.optInt("client_count", list.size());
                bs.ownerSessionCount = st.optInt("owner_session_count", 0);
                bs.passkeyCount = st.optInt("passkey_count", 0);
                bs.takeBlocked = st.optBoolean("take_blocked", false);
                bs.pairingFailures = pairing == null ? 0 : pairing.optInt("failures", 0);
                bs.pairingLockedUntilElapsed = lockedForMs > 0 ? SystemClock.elapsedRealtime() + lockedForMs : 0L;
                bs.scriptPolicy = st.optString("script_policy", "");
                bs.effectiveScriptPolicy = st.optString("effective_script_policy", bs.scriptPolicy);
                bs.tempPolicyUntil = st.optLong("temp_policy_until", 0L);
                bs.savedScripts = Collections.unmodifiableList(scripts);
                bs.activityLastAt = activity == null ? 0L : activity.optLong("last_at", 0L);
                bs.activityLastClient = activity == null ? "" : activity.optString("last_client", "");
                if (line != null) {
                    bs.webhookLastOk = ok;
                    bs.webhookLast = line;
                }
                if (ts != null) {
                    bs.tsBackendState = ts.optString("backend_state", "");
                    bs.tsOnline = ts.optBoolean("online", true);
                    bs.tsKeyExpired = ts.optBoolean("key_expired", false);
                    bs.tsKeyExpiryAt = ts.optLong("key_expiry_at", 0L);
                    bs.tsKeyExpiringSoon = ts.optBoolean("key_expiring_soon", false);
                    if (!runtimeAuthUrl.isEmpty()) {
                        bs.authUrl = runtimeAuthUrl;
                        bs.funnelReady = false;
                    } else if (bs.tsOnline && !bs.tsKeyExpired && "Running".equals(bs.tsBackendState)
                            && !bs.mcpUrl.isEmpty()) {
                        bs.authUrl = "";
                    }
                }
            });
            if (started != 0 && started == after.childStartedAt && !"ok".equals(before.controlResult)) {
                Diagnostics.record(ctx, Diagnostics.Event.CONTROL_OK);
            }
        } catch (Exception e) {
            // tsfunnel is starting or restarting; the next poll asks again.
            BridgeState after = BridgeState.update(bs -> {
                if (started == bs.childStartedAt) {
                    bs.hasListenerSample = false;
                    bs.controlResult = Diagnostics.failure(e);
                    bs.controlCheckedAt = System.currentTimeMillis();
                }
                bs.clientCount = -1;
                bs.ownerSessionCount = -1;
                bs.passkeyCount = 0;
                bs.clientNames = "";
                bs.connectedClients = Collections.emptyList();
                bs.scriptPolicy = "";
                bs.effectiveScriptPolicy = "";
                bs.tempPolicyUntil = 0L;
                bs.savedScripts = Collections.emptyList();
            });
            if (started != 0 && started == after.childStartedAt
                    && (before.controlResult == null || "ok".equals(before.controlResult))) {
                Diagnostics.record(ctx, Diagnostics.Event.CONTROL_LOST);
            }
        }
        BridgeService.refreshPowerAndDataState(ctx);
        BridgeService.refreshAlertNotification(ctx);
    }

    /**
     * Revokes one client's registration, tokens, pending approvals and active
     * screen lease in tsfunnel. Blocking; call it off the main thread.
     *
     * @return true if the client was revoked, false if it was already gone
     */
    public static boolean revokeClient(Context ctx, String clientId) throws Exception {
        TakeControl.freeze();
        NotificationBridgeService.clearActions(clientId);
        JSONObject res;
        try {
            res = controlCall("POST", "/control/revoke", new JSONObject().put("client_id", clientId), 4000);
        } finally {
            // Whatever the answer: tsfunnel also cuts a client off when it cannot write that down.
            NotificationBridgeService.clearActions(clientId);
            Updater.cancelAgentUpdate(clientId);
            FileTransferStore.shared().clearClient(clientId);
        }
        int status = res.optInt("http_status", 0);
        if (status == 404) {
            dropCachedClient(clientId);
            return false;
        }
        if (status != 200 || !res.optBoolean("ok", false)) {
            throw new IOException("revoke failed (" + status + "): " + res.optString("error", "unknown"));
        }
        dropCachedClient(clientId);
        PhoneAccessibilityService.releaseScreenHold();
        PhoneAccessibilityService.hideOverlayNow();
        if (ctx != null) LegacyScreenCapture.release(ctx);
        PhoneAccessibilityService.clearScreenshotsNow();
        return true;
    }

    private static void dropCachedClient(String clientId) {
        BridgeState.update(bs -> {
            List<BridgeState.ConnectedClient> next = new ArrayList<>(bs.connectedClients.size());
            StringBuilder names = new StringBuilder();
            for (BridgeState.ConnectedClient c : bs.connectedClients) {
                if (c.clientId.equals(clientId)) continue;
                next.add(c);
                if (!c.clientName.isEmpty()) {
                    if (names.length() > 0) names.append(", ");
                    names.append(c.clientName);
                }
            }
            bs.connectedClients = Collections.unmodifiableList(next);
            bs.clientNames = names.toString();
            bs.clientCount = next.size();
        });
    }

    /** Milliseconds until pairing opens again, or 0 if it is not locked. */
    public static long pairingLockRemainingMs() {
        long until = BridgeState.get().pairingLockedUntilElapsed;
        if (until <= 0L) return 0L;
        return Math.max(0L, until - SystemClock.elapsedRealtime());
    }

    /**
     * Lifts the pairing lockout and clears the wrong-code count in tsfunnel.
     * Blocking; call it off the main thread.
     */
    public static void unlockPairing() throws Exception {
        JSONObject res = control("POST", "/control/pairing_unlock", new JSONObject());
        if (!res.optBoolean("ok", false)) {
            throw new IOException("pairing_unlock failed: " + res.optString("error", "unknown"));
        }
        BridgeState.update(bs -> {
            bs.pairingLockedUntilElapsed = 0L;
            bs.pairingFailures = 0;
        });
    }

    /**
     * Revokes every client, token and pending approval in tsfunnel. Blocking;
     * call it off the main thread.
     *
     * @return how many connected clients lost access
     */
    public static int revokeAll(Context ctx) throws Exception {
        TakeControl.freeze();
        NotificationBridgeService.clearActions(null);
        JSONObject res;
        try {
            res = control("POST", "/control/revoke_all", new JSONObject());
        } finally {
            NotificationBridgeService.clearActions(null);
            Updater.cancelAgentUpdate(null);
            FileTransferStore.shared().clear();
        }
        if (!res.optBoolean("ok", false)) {
            throw new IOException("revoke_all failed: " + res.optString("error", "unknown"));
        }
        BridgeState.update(bs -> {
            bs.clientCount = 0;
            bs.ownerSessionCount = 0;
            bs.passkeyCount = 0;
            bs.clientNames = "";
            bs.connectedClients = Collections.emptyList();
        });
        PhoneAccessibilityService.releaseScreenHold();
        PhoneAccessibilityService.hideOverlayNow();
        if (ctx != null) LegacyScreenCapture.release(ctx);
        PhoneAccessibilityService.clearScreenshotsNow();
        return res.optInt("revoked_clients", 0);
    }

    /** Explicit local recovery. Go drops the viewer and calls back through take_end. */
    static void endTakeControl() throws Exception {
        TakeControl.freeze();
        JSONObject res = controlCall("POST", "/control/take-end", new JSONObject(), 15000);
        if (res.optInt("http_status") != 200 || !res.optBoolean("ok")) {
            throw new IOException("Could not end Take Control.");
        }
        BridgeState.update(bs -> bs.takeBlocked = false);
    }

    static int stopRunningScripts() throws Exception {
        return control("POST", "/control/script-stop", new JSONObject()).getInt("stopped");
    }

    /**
     * Sets the owner's script policy (off, saved_only, run_approve_save, full)
     * and/or ends a temporary elevation. Blocking; call it off the main thread.
     */
    public static void setScriptPolicy(String policy, boolean clearTemp) throws Exception {
        JSONObject body = new JSONObject().put("clear_temp", clearTemp);
        if (policy != null) body.put("policy", policy);
        JSONObject res = control("POST", "/control/script-policy", body);
        String applied = res.optString("script_policy", "");
        String effective = res.optString("effective_script_policy", applied);
        long until = res.optLong("temp_policy_until", 0L);
        BridgeState.update(bs -> {
            bs.scriptPolicy = applied;
            bs.effectiveScriptPolicy = effective;
            bs.tempPolicyUntil = until;
        });
    }

    /**
     * The script was replaced (or deleted) since the phone read it: the change
     * was not made, and the owner must look at the new code first.
     */
    static final class ScriptChangedException extends IOException {
        ScriptChangedException() {
            super("script_changed");
        }
    }

    /**
     * Approves / withdraws or enables / disables a saved script; a null flag
     * is left as it is. codeHash is the hash of the code the owner was shown:
     * tsfunnel changes nothing when the script holds other code now
     * ({@link ScriptChangedException}). Blocking; call it off the main thread.
     */
    public static void updateScript(String name, String codeHash, Boolean approved, Boolean enabled)
            throws Exception {
        JSONObject body = new JSONObject().put("name", name).put("code_hash", codeHash == null ? "" : codeHash);
        if (approved != null) body.put("approved", approved.booleanValue());
        if (enabled != null) body.put("enabled", enabled.booleanValue());
        JSONObject res = controlCall("POST", "/control/script-update", body, 4000);
        int status = res.optInt("http_status", 0);
        if (status == 409) throw new ScriptChangedException();
        if (status != 200) throw new IOException("script-update answered " + status);
        JSONObject s = res.optJSONObject("script");
        if (s == null) return;
        boolean ap = s.optBoolean("approved", false);
        boolean en = s.optBoolean("enabled", false);
        String hash = s.optString("code_hash", codeHash);
        BridgeState.update(bs -> {
            List<BridgeState.SavedScript> next = new ArrayList<>(bs.savedScripts.size());
            for (BridgeState.SavedScript c : bs.savedScripts) {
                next.add(c.name.equals(name)
                        ? new BridgeState.SavedScript(c.name, c.description, c.createdBy, ap, en, c.runCount,
                                c.lastRunAt, hash)
                        : c);
            }
            bs.savedScripts = Collections.unmodifiableList(next);
        });
    }

    /**
     * Deletes a saved script, if it still holds the code with hash codeHash
     * ({@link ScriptChangedException} otherwise). Blocking; call it off the
     * main thread.
     */
    public static void deleteScript(String name, String codeHash) throws Exception {
        JSONObject body = new JSONObject().put("name", name).put("code_hash", codeHash == null ? "" : codeHash);
        JSONObject res = controlCall("POST", "/control/script-delete", body, 4000);
        int status = res.optInt("http_status", 0);
        if (status == 409) throw new ScriptChangedException();
        if (status != 200 && status != 404) throw new IOException("script-delete answered " + status);
        BridgeState.update(bs -> {
            List<BridgeState.SavedScript> next = new ArrayList<>(bs.savedScripts.size());
            for (BridgeState.SavedScript c : bs.savedScripts) if (!c.name.equals(name)) next.add(c);
            bs.savedScripts = Collections.unmodifiableList(next);
        });
    }

    /** A saved script's code and the hash of that code. */
    static final class ScriptCode {
        final String code;
        final String hash;

        ScriptCode(String code, String hash) {
            this.code = code;
            this.hash = hash;
        }
    }

    /**
     * A saved script's code, for the owner to read on the phone, with its
     * hash: an approval given after reading it is bound to that code.
     * Blocking; call it off the main thread.
     */
    public static ScriptCode scriptCode(String name) throws Exception {
        JSONObject res = control("POST", "/control/script-get", new JSONObject().put("name", name));
        JSONObject s = res.optJSONObject("script");
        if (s == null) return new ScriptCode("", "");
        String hash = res.optString("code_hash", "");
        if (hash.isEmpty()) hash = s.optString("code_hash", "");
        return new ScriptCode(s.optString("code", ""), hash);
    }

    /** The activity log, latest first. Blocking; call it off the main thread. */
    public static List<ActivityLog.Entry> activity() throws Exception {
        return ActivityLog.parse(control("GET", "/control/activity", null));
    }

    /** Deletes the activity log. Blocking; call it off the main thread. */
    public static void clearActivity() throws Exception {
        control("POST", "/control/activity-clear", new JSONObject());
        BridgeState.update(bs -> {
            bs.activityLastAt = 0L;
            bs.activityLastClient = "";
        });
    }

    /** A control call that must answer 200. */
    private static JSONObject control(String method, String path, JSONObject body) throws Exception {
        JSONObject res = controlCall(method, path, body, 4000);
        int status = res.optInt("http_status", 0);
        if (status != 200) throw new IOException("control " + path + " answered " + status);
        return res;
    }

    /**
     * Calls tsfunnel's control API over the sealed local link and returns its
     * JSON answer, with the status as http_status. Nothing is sent unless the
     * process on the control port proves it holds this launch's secret.
     */
    static JSONObject controlCall(String method, String path, JSONObject body, int readTimeoutMs)
            throws Exception {
        byte[] payload = body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8);
        LocalLink.Answer answer = BridgeService.localLink.call(LOCAL_CONTROL_BASE, method, path, payload, 1500, readTimeoutMs);
        String text = new String(answer.body, StandardCharsets.UTF_8);
        JSONObject res = text.trim().isEmpty() ? new JSONObject() : new JSONObject(text);
        return res.put("http_status", answer.status);
    }

    private ControlClient() {
    }
}
