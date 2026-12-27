package me.hyunseob.droidpod;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.net.Uri;
import android.view.WindowManager;
import android.webkit.MimeTypeMap;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import me.hyunseob.droidpod.browser.ManagedBrowserEngine.Presentation;

/** One foreground window owns the answers. No page input goes to an implicit intent unchecked. */
public final class BrowserPrompts {
    private final BrowserActivity activity;
    private AlertDialog dialog;
    private Runnable cancel;
    private Consumer<String[]> picker;
    private int request;
    private boolean multiple;

    final Presentation token;

    BrowserPrompts(BrowserActivity activity, Presentation token) {
        this.activity = activity;
        this.token = token;
    }

    Presentation pendingPicker() { return picker == null ? null : token; }
    private boolean valid() { return activity.acceptsPrompt(token, false); }

    void dismiss() {
        if (dialog == null) return;
        AlertDialog old = dialog;
        Runnable pending = cancel;
        dialog = null;
        cancel = null;
        old.dismiss();
        if (pending != null) pending.run();
    }

    void destroy() {
        dismiss();
        complete(null);
    }

    void show(AlertDialog.Builder builder) {
        dismiss();
        AlertDialog next = builder.create();
        next.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        next.getWindow().getDecorView().setId(R.id.browser_private);
        next.setOnDismissListener(d -> {
            if (dialog == next) dismiss();
        });
        dialog = next;
        try {
            next.show();
        } catch (WindowManager.BadTokenException gone) {
            dismiss();
        }
    }

    /** Kept by one tab for one document, including through a change of activity. */
    public static final class Dialogs {
        private boolean seen, stopped;

        public void script(BrowserPrompts ui, String origin, String message, boolean alert, String initial,
                BiConsumer<Boolean, String> answer) {
            if (stopped) {
                answer.accept(false, "");
                return;
            }
            CheckBox stop = seen ? new CheckBox(ui.activity) : null;
            if (stop != null) stop.setText(R.string.browser_stop_dialogs);
            seen = true;
            ui.script(origin, message, alert, initial, stop, (ok, text) -> {
                if (stop != null && stop.isChecked()) stopped = true;
                answer.accept(ok, text);
            });
        }
    }

    private void script(String origin, String message, boolean alert, String initial, CheckBox stop,
            BiConsumer<Boolean, String> answer) {
        if (!valid() || dialog != null) {
            answer.accept(false, "");
            return;
        }
        EditText input = initial == null ? null : new EditText(activity);
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(origin.isEmpty() ? activity.getString(R.string.browser_embedded) : origin).setMessage(message);
        if (input != null) {
            input.setSaveEnabled(false);
            input.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
            input.setText(initial);
            input.selectAll();
        }
        if (stop != null || input != null) {
            LinearLayout controls = new LinearLayout(activity);
            controls.setOrientation(LinearLayout.VERTICAL);
            if (input != null) controls.addView(input);
            if (stop != null) controls.addView(stop);
            builder.setView(controls);
        }
        if (!alert) builder.setNegativeButton(android.R.string.cancel, null);
        show(builder.setPositiveButton(android.R.string.ok, (d, which) -> {
            if (dialog != d || cancel == null) return;
            cancel = null;
            if (valid()) answer.accept(true, input == null ? "" : input.getText().toString());
            else answer.accept(false, "");
        }));
        if (dialog == null) answer.accept(false, "");
        else cancel = () -> answer.accept(false, "");
    }

    /** Row positions are mapped back to the original HTML option indices by the engine. */
    public void select(String[] labels, int selected, boolean[] checked, Consumer<int[]> answer) {
        if (!valid() || dialog != null || labels.length == 0) {
            answer.accept(null);
            return;
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setNegativeButton(android.R.string.cancel, null);
        if (checked == null) {
            builder.setSingleChoiceItems(labels, selected, (d, row) -> {
                if (d != dialog || cancel == null) return;
                cancel = null;
                d.dismiss();
                answer.accept(valid() ? new int[] {row} : null);
            });
        } else {
            builder.setMultiChoiceItems(labels, checked, (d, row, yes) -> checked[row] = yes)
                    .setPositiveButton(android.R.string.ok, (d, which) -> {
                        if (d != dialog || cancel == null) return;
                        cancel = null;
                        answer.accept(valid() ? java.util.stream.IntStream.range(0, checked.length)
                                .filter(i -> checked[i]).toArray() : null);
                    });
        }
        show(builder);
        if (dialog == null) answer.accept(null);
        else cancel = () -> answer.accept(null);
    }

    public void choose(List<String> accepted, boolean many, Consumer<String[]> answer) {
        if (!valid() || picker != null) {
            answer.accept(null);
            return;
        }
        Set<String> types = new LinkedHashSet<>();
        for (String value : accepted) {
            String type = value.trim().toLowerCase(Locale.ROOT);
            if (type.startsWith(".")) type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.substring(1));
            if (type != null && type.contains("/")) types.add(type);
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(types.size() == 1 ? types.iterator().next() : "*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many);
        if (types.size() > 1) intent.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
        multiple = many;
        picker = values -> answer.accept(activity.acceptsPrompt(token, true) ? values : null);
        try {
            // Do not reuse a previous activity's outstanding request after recreation.
            request = android.view.View.generateViewId();
            activity.startActivityForResult(intent, request);
        } catch (RuntimeException unavailable) {
            complete(null);
            activity.hint(R.string.browser_no_app);
        }
    }

    boolean result(int code, int status, Intent data) {
        if (code != request || picker == null) return false;
        Set<String> uris = new LinkedHashSet<>();
        if (status == Activity.RESULT_OK && data != null) {
            ClipData clips = data.getClipData();
            if (clips != null) {
                for (int i = 0; i < clips.getItemCount() && (multiple || uris.isEmpty()); i++) {
                    addUri(uris, clips.getItemAt(i).getUri());
                }
            } else addUri(uris, data.getData());
        }
        complete(uris.isEmpty() ? null : uris.toArray(new String[0]));
        return true;
    }

    private void addUri(Set<String> uris, Uri uri) {
        if (uri == null || !"content".equals(uri.getScheme()) || uri.getAuthority() == null) return;
        // Never offer the app's own file providers to a document.
        var provider = activity.getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
        if (provider != null && activity.getPackageName().equals(provider.packageName)) return;
        uris.add(uri.toString());
    }

    private void complete(String[] values) {
        Consumer<String[]> pending = picker;
        picker = null;
        if (pending != null) pending.accept(values);
    }

    private static final Set<String> INTERNAL = Set.of("intent", "android-app", "file", "content", "javascript",
            "data", "blob", "about", "chrome", "chrome-native", "chrome-extension", "devtools", "view-source",
            "jar", "android.resource", "filesystem", "ftp", "ws", "wss");

    // Some SDKs supply the scheme both in the data and in the #Intent section.
    // Android prepends the second one, which would hide the actual authority.
    static Uri intentData(Intent parsed) {
        Uri data = parsed.getData();
        if (data != null && data.isOpaque() && data.getEncodedSchemeSpecificPart().startsWith(data.getScheme() + "://")) {
            return Uri.parse(data.toString().substring(data.getScheme().length() + 1));
        }
        return data;
    }

    static Intent externalView(Uri target, String pkg) {
        // Never carry caller-supplied actions, components, selectors, extras, ClipData or URI grants.
        return new Intent(Intent.ACTION_VIEW, target).addCategory(Intent.CATEGORY_BROWSABLE).setPackage(pkg);
    }

    public void external(String raw) {
        if (!valid() || dialog != null) {
            activity.hint(R.string.browser_no_app);
            return;
        }
        try {
            if (memoryUrl(raw)) {
                invalidDownload(raw);
                return;
            }
            Intent parsed = raw.startsWith("intent:") ? Intent.parseUri(raw, Intent.URI_INTENT_SCHEME) : null;
            Uri target = parsed == null ? Uri.parse(raw) : intentData(parsed);
            String fallback = parsed == null ? null : parsed.getStringExtra("browser_fallback_url");
            String pkg = parsed == null ? null : parsed.getPackage();
            String scheme = target == null ? null : target.getScheme();
            if (activity.getPackageName().equals(pkg)) {
                activity.hint(R.string.browser_invalid);
                return;
            }
            boolean packageOnly = parsed != null && target == null && pkg != null && !pkg.isEmpty();
            if (parsed != null && !packageOnly && scheme == null) {
                fallback(fallback);
                return;
            }
            if (!packageOnly && !validTarget(target)) {
                activity.hint(R.string.browser_invalid);
                return;
            }
            Intent launch = externalView(target, pkg);
            var resolved = launch.resolveActivity(activity.getPackageManager());
            if (resolved == null || activity.getPackageName().equals(resolved.getPackageName())) {
                fallback(fallback);
                return;
            }
            show(new AlertDialog.Builder(activity).setTitle(R.string.browser_open_external)
                    .setMessage(packageOnly ? resolved.getPackageName() : scheme + " · " + resolved.getPackageName())
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (d, which) -> {
                        if (!valid() || dialog != d
                                || !packageOnly && !validTarget(target)) return;
                        try {
                            activity.startActivity(launch);
                        } catch (RuntimeException gone) {
                            fallback(fallback);
                        }
                    }));
        } catch (URISyntaxException | RuntimeException invalid) {
            activity.hint(R.string.browser_invalid);
        }
    }

    boolean validTarget(Uri target) {
        String scheme = target == null ? null : target.getScheme();
        if (scheme == null || !scheme.matches("[a-zA-Z][a-zA-Z0-9+.-]*")
                || INTERNAL.contains(scheme.toLowerCase(Locale.ROOT))) return false;
        if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) return activity.allowed(target.toString());
        String authority = target.getEncodedAuthority();
        // Some payment apps put a parameter list in the authority instead of a host.
        // Keep host checks for all other authorities, including encoded names and userinfo.
        return authority == null || authority.isEmpty()
                || authority.matches("[A-Za-z][A-Za-z0-9_]*=[A-Za-z0-9_+=&.-]*")
                || activity.allowed("https://" + authority);
    }

    private void fallback(String url) {
        if (!valid()) return;
        if (url == null) activity.hint(R.string.browser_no_app);
        else activity.follow(url);
    }

    public void context(String link, String image, Consumer<String> download) {
        if (!valid()) return;
        List<String> labels = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        if (activity.allowed(link)) {
            labels.add(activity.getString(R.string.browser_new_link));
            actions.add(() -> activity.openTab(link));
            labels.add(activity.getString(R.string.browser_copy_link));
            actions.add(() -> activity.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("", link)));
            labels.add(activity.getString(R.string.browser_share_link));
            actions.add(() -> activity.startActivity(Intent.createChooser(
                    new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), null)));
        }
        if (activity.allowed(image)) {
            labels.add(activity.getString(R.string.browser_save_image));
            actions.add(() -> download.accept(image));
        }
        if (labels.isEmpty()) {
            invalidDownload(image);
            return;
        }
        show(new AlertDialog.Builder(activity).setItems(labels.toArray(new String[0]), (d, index) -> {
            if (dialog != d || !valid()) return;
            try {
                actions.get(index).run();
            } catch (RuntimeException unavailable) {
                activity.hint(R.string.toast_browser_failed);
            }
        }));
    }

    public void tabLimit() { activity.hint(R.string.browser_popups_blocked); }
    private static boolean memoryUrl(String url) {
        return url != null && (url.startsWith("blob:") || url.startsWith("data:"));
    }

    public void invalidDownload(String url) {
        activity.hint(memoryUrl(url) ? R.string.browser_memory_download : R.string.browser_invalid);
    }

    public void invalid() { activity.hint(R.string.browser_invalid); }
    public void fullscreen(boolean active) { activity.fullscreen(active); }
}
