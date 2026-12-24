package me.hyunseob.droidpod;

import android.app.Activity;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** The Cloudflare Tunnel settings on the Network card, and the tunnel's errors on the screen. */
final class CloudflareUi {
    // The tokens of DESIGN.md, as in MainActivity.
    private static final int BG = 0xFF141619;
    private static final int STROKE = 0xFF353D47;
    private static final int BUTTON = 0xFF262C34;
    private static final int TEXT = 0xFFF1F3F5;
    private static final int TEXT_DIM = 0xFF9AA4B0;
    private static final int HINT = 0xFF8B96A3;

    /** Lets the tunnel's own screen test show the card that upstream's tests run without. */
    static boolean shownInTest;

    private CloudflareUi() {
    }

    /**
     * Turns upstream's Network card into the tunnel's. Of upstream's views the
     * title and the buttons directly on the card (the diagnostics) stay; the
     * rest is about Tailscale. The views are hidden, not removed, since
     * MainActivity keeps using them.
     */
    static void install(Activity a, LinearLayout card) {
        if (!a.getResources().getBoolean(R.bool.cf_replaces_tailscale) && !shownInTest) return;
        for (int i = 1; i < card.getChildCount(); i++) {
            View child = card.getChildAt(i);
            if (!(child instanceof Button)) child.setVisibility(View.GONE);
        }
        int at = 1;
        card.addView(text(a, R.string.cf_card_desc, 12, false), at++, below(a, 4));

        card.addView(text(a, R.string.cf_token_label, 13, true), at++, below(a, 14));
        // A password field: PhoneAccessibilityService never reads one back to a client.
        EditText token = field(a, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        token.setHint(CloudflareTunnel.hasToken(a) ? R.string.cf_token_hint_saved : R.string.cf_token_hint);
        card.addView(token, at++, below(a, 8));

        card.addView(text(a, R.string.cf_hostname_label, 13, true), at++, below(a, 12));
        EditText host = field(a, InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        host.setHint(R.string.cf_hostname_hint);
        host.setText(CloudflareTunnel.hostname(a));
        card.addView(host, at++, below(a, 8));
        card.addView(text(a, R.string.cf_hostname_desc, 12, false), at++, below(a, 6));

        Button save = button(a, R.string.action_save_and_restart);
        save.setOnClickListener(v -> save(a, token, host));
        card.addView(save, at++, below(a, 12));
        card.addView(text(a, R.string.cf_privacy_note, 12, false), at, below(a, 12));
    }

    private static void save(Activity a, EditText token, EditText host) {
        String pasted = token.getText().toString().trim();
        String newToken = CloudflareRules.token(pasted);
        if (newToken.isEmpty() && (!pasted.isEmpty() || !CloudflareTunnel.hasToken(a))) {
            Toast.makeText(a, R.string.cf_toast_token_invalid, Toast.LENGTH_LONG).show();
            return;
        }
        String typed = host.getText().toString().trim();
        String hostname = CloudflareRules.hostname(typed);
        if (hostname.isEmpty() && !typed.isEmpty()) {
            Toast.makeText(a, R.string.cf_toast_hostname_invalid, Toast.LENGTH_LONG).show();
            return;
        }
        token.setText("");
        token.setHint(R.string.cf_token_hint_saved);
        token.clearFocus();
        host.setText(hostname);
        host.clearFocus();
        CloudflareTunnel.save(a, newToken, hostname);
        Toast.makeText(a, R.string.cf_toast_saved, Toast.LENGTH_SHORT).show();
    }

    /** Puts what is wrong with the tunnel where upstream shows that Tailscale did not start. */
    static MainUi adjust(Context ctx, MainUi ui) {
        String code = ui.st.tsStartError;
        if (code.isEmpty()) return ui;
        // Upstream's own codes, such as a failed reset, keep upstream's text.
        if (TsEvents.normalizeStartError(code).equals(code)) return ui;
        String message = CloudflareTunnel.message(ctx, code);
        if (opensSettings(ui.tsRun)) ui.tsDesc = message;
        if (opensSettings(ui.statusRun)) ui.statusDetail = message;
        return ui;
    }

    private static boolean opensSettings(MainUi.Action action) {
        return action != null && action.act == MainUi.Act.OPEN_SETTINGS;
    }

    // ---- Views in the style of MainActivity, whose own helpers are private

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    private static LinearLayout.LayoutParams below(Context c, int margin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, margin);
        return lp;
    }

    private static TextView text(Context c, int id, int sp, boolean label) {
        TextView t = new TextView(c);
        t.setText(id);
        t.setTextSize(sp);
        t.setTextColor(TEXT_DIM);
        if (label) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        else t.setLineSpacing(dp(c, 2), 1f);
        return t;
    }

    private static GradientDrawable box(Context c, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(c, 8));
        d.setColor(color);
        d.setStroke(dp(c, 1), STROKE);
        return d;
    }

    private static EditText field(Context c, int inputType) {
        EditText e = new EditText(c);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setTypeface(Typeface.MONOSPACE);
        e.setTextSize(14);
        e.setTextColor(TEXT);
        e.setHintTextColor(HINT);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        e.setPadding(dp(c, 12), 0, dp(c, 12), 0);
        e.setMinimumHeight(dp(c, 48));
        e.setBackground(box(c, BG));
        return e;
    }

    private static Button button(Context c, int id) {
        Button b = new Button(c);
        b.setText(id);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTextColor(TEXT);
        b.setStateListAnimator(null);
        b.setMinimumHeight(dp(c, 48));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), box(c, BUTTON), null));
        return b;
    }
}
