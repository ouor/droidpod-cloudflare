package me.hyunseob.droidpod;

import android.content.Context;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The activity log as tsfunnel reports it (tsfunnel/activity.go), in words for
 * the owner. An entry carries no argument, text, app name or URL: only who
 * called what, when, and how it ended.
 */
final class ActivityLog {
    static final class Entry {
        /** "call" for a tool call, else the access change it stands for. */
        final String kind;
        final String clientId;
        final String clientName;
        final String tool;
        final String script;
        final int steps;
        final String result;
        final String errorCode;
        final String detail;
        /** Unix milliseconds; for a repeated call, the last time. */
        final long lastAt;
        final int count;

        private Entry(JSONObject o) {
            kind = o.optString("kind", "");
            clientId = o.optString("client_id", "");
            clientName = o.optString("client_name", "");
            tool = o.optString("tool", "");
            script = o.optString("script", "");
            steps = o.optInt("steps", 0);
            result = o.optString("result", "");
            errorCode = o.optString("error_code", "");
            detail = o.optString("detail", "");
            lastAt = o.optLong("last_at", 0L);
            count = o.optInt("count", 1);
        }

        boolean isCall() {
            return "call".equals(kind);
        }

        /** Whether the owner may want to look twice: the call did not do what it was meant to, or nobody knows. */
        boolean isProblem() {
            return "not_sent".equals(result) || "failed".equals(result) || "unknown".equals(result)
                    || "sent_failed".equals(result)
                    || "pairing_failed".equals(kind) || "pairing_locked".equals(kind);
        }
    }

    static List<Entry> parse(JSONObject answer) {
        JSONArray raw = answer.optJSONArray("entries");
        if (raw == null) return Collections.emptyList();
        List<Entry> out = new ArrayList<>(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            JSONObject o = raw.optJSONObject(i);
            if (o != null) out.add(new Entry(o));
        }
        return out;
    }

    /** What happened, for example "Tapped the screen ×3". */
    static String title(Context ctx, Entry e) {
        String what = e.isCall() ? toolText(ctx, e) : eventText(ctx, e);
        if (!e.script.isEmpty()) what = ctx.getString(R.string.activity_with_script, what, e.script);
        return e.count > 1 ? ctx.getString(R.string.activity_repeated, what, e.count) : what;
    }

    /** Who, when and how it ended. when is the formatted time. */
    static String meta(Context ctx, Entry e, String when) {
        StringBuilder out = new StringBuilder();
        // A client picks its own name, so the start of its id, as the Home tab
        // shows it, tells two of the same name apart.
        if (!e.clientName.isEmpty()) out.append(e.clientName).append(" · ");
        if (!e.clientId.isEmpty()) out.append(e.clientId).append("… · ");
        out.append(when);
        String result = resultText(ctx, e.result);
        if (!result.isEmpty()) out.append(" · ").append(result);
        if (e.steps > 0) {
            out.append(" · ").append(ctx.getResources().getQuantityString(R.plurals.activity_steps, e.steps, e.steps));
        }
        if (!e.errorCode.isEmpty()) out.append(" (").append(e.errorCode).append(')');
        return out.toString();
    }

    /** By the names of the tools in 1.0 and those before, which the log of an updated phone still holds. */
    private static String toolText(Context ctx, Entry e) {
        switch (e.tool) {
            case "help":
                return ctx.getString(R.string.activity_tool_help);
            case "request_control":
            case "phone_request_control":
                return ctx.getString(R.string.activity_tool_request_control);
            case "status":
            case "phone_status":
                return ctx.getString(R.string.activity_tool_status);
            case "phone_get_tree":
                return ctx.getString(R.string.activity_tool_get_tree);
            case "screenshot":
            case "phone_screenshot":
                return ctx.getString(R.string.activity_tool_screenshot);
            case "phone_wait":
                return ctx.getString(R.string.activity_tool_wait);
            case "phone_list_apps":
                return ctx.getString(R.string.activity_tool_list_apps);
            case "phone_notifications":
                return ctx.getString(R.string.activity_tool_notifications);
            case "phone_click":
                return ctx.getString(R.string.activity_tool_click);
            case "phone_clipboard":
                return ctx.getString(R.string.activity_tool_clipboard);
            case "files":
            case "phone_files":
                if ("write".equals(e.detail)) return ctx.getString(R.string.activity_tool_files_write);
                if ("list".equals(e.detail)) return ctx.getString(R.string.activity_tool_files_list);
                if ("get".equals(e.detail)) return ctx.getString(R.string.activity_tool_files_get);
                if ("upload".equals(e.detail)) return ctx.getString(R.string.activity_tool_files_upload);
                if ("download".equals(e.detail)) return ctx.getString(R.string.activity_tool_files_download);
                return ctx.getString(R.string.activity_tool_files);
            case "phone_type":
                return ctx.getString(R.string.activity_tool_type);
            case "phone_scroll":
                return ctx.getString(R.string.activity_tool_scroll);
            case "phone_drag":
                return ctx.getString(R.string.activity_tool_drag);
            case "phone_pinch":
                return ctx.getString(R.string.activity_tool_pinch);
            case "phone_key":
                return ctx.getString(R.string.activity_tool_key);
            case "phone_global_action":
                return ctx.getString(R.string.activity_tool_global_action);
            case "phone_open_app":
                return ctx.getString(R.string.activity_tool_open_app);
            case "phone_open_url":
                return ctx.getString(R.string.activity_tool_open_url);
            case "release":
            case "phone_release":
                return ctx.getString(R.string.activity_tool_release);
            case "phone_notification_action":
                return ctx.getString(R.string.activity_tool_notification_action);
            case "phone_reply_notification":
                return ctx.getString(R.string.activity_tool_reply_notification);
            case "phone_read_list":
                return ctx.getString(R.string.activity_tool_read_list);
            case "update":
            case "phone_update":
                return ctx.getString(R.string.activity_tool_update);
            case "run":
            case "phone_script":
            case "phone_run_script":
                return ctx.getString(R.string.activity_tool_run_script);
            case "scripts":
            case "phone_scripts":
                if ("save".equals(e.detail)) return ctx.getString(R.string.activity_tool_save_script);
                if ("delete".equals(e.detail)) return ctx.getString(R.string.activity_tool_delete_script);
                return ctx.getString(R.string.activity_tool_read_scripts);
            default:
                return ctx.getString(R.string.activity_tool_unknown);
        }
    }

    private static String eventText(Context ctx, Entry e) {
        switch (e.kind) {
            case "paired":
                return ctx.getString("read".equals(e.detail)
                        ? R.string.activity_event_paired_read : R.string.activity_event_paired);
            case "pairing_failed":
                return ctx.getString(R.string.activity_event_pairing_failed);
            case "pairing_locked":
                return ctx.getString(R.string.activity_event_pairing_locked);
            case "pairing_unlocked":
                return ctx.getString(R.string.activity_event_pairing_unlocked);
            case "owner_signed_in":
                return ctx.getString(R.string.activity_event_owner_signed_in);
            case "client_revoked":
                return ctx.getString(R.string.activity_event_client_revoked);
            case "all_revoked":
                return ctx.getString(R.string.activity_event_all_revoked);
            case "paused":
                return ctx.getString(R.string.activity_event_paused);
            case "resumed":
                return ctx.getString(R.string.activity_event_resumed);
            case "script_approved":
                return ctx.getString(R.string.activity_event_script_approved);
            case "script_denied":
                return ctx.getString(R.string.activity_event_script_denied);
            case "script_withdrawn":
                return ctx.getString(R.string.activity_event_script_withdrawn);
            case "script_enabled":
                return ctx.getString(R.string.activity_event_script_enabled);
            case "script_disabled":
                return ctx.getString(R.string.activity_event_script_disabled);
            case "script_deleted":
                return ctx.getString(R.string.activity_event_script_deleted);
            case "script_policy_changed":
                return ctx.getString(R.string.activity_event_script_policy, policyText(ctx, e.detail));
            default:
                return ctx.getString(R.string.activity_event_other);
        }
    }

    private static String policyText(Context ctx, String policy) {
        switch (policy) {
            case "off":
                return ctx.getString(R.string.script_policy_off);
            case "saved_only":
                return ctx.getString(R.string.script_policy_saved_only);
            case "run_approve_save":
                return ctx.getString(R.string.script_policy_run_approve_save);
            case "temp_full":
                return ctx.getString(R.string.activity_policy_temp_full);
            default:
                return ctx.getString(R.string.script_policy_full);
        }
    }

    private static String resultText(Context ctx, String result) {
        switch (result) {
            case "ok":
            case "sent":
                return ctx.getString(R.string.activity_result_done);
            case "not_sent":
                return ctx.getString(R.string.activity_result_not_sent);
            case "sent_failed":
                return ctx.getString(R.string.activity_result_sent_failed);
            case "failed":
                return ctx.getString(R.string.activity_result_failed);
            case "unknown":
                return ctx.getString(R.string.activity_result_unknown);
            default:
                return "";
        }
    }

    private ActivityLog() {
    }
}
