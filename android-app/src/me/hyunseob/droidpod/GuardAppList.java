package me.hyunseob.droidpod;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.provider.Settings;
import java.text.Collator;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What the owner picks protected apps from: the apps on the launcher, the
 * entries saved earlier, and any package name or prefix typed into the search
 * field. Which of them are protected is not kept here; {@link SensitiveApps}
 * says so.
 */
final class GuardAppList {
    static final class Row {
        /** A package name, or a prefix ending in ".*". */
        final String entry;
        /** The app's name, or null for an entry that is not an app on the launcher. */
        final String label;

        Row(String entry, String label) {
            this.entry = entry;
            this.label = label;
        }

        String title() {
            return label != null ? label : entry;
        }
    }

    private final List<Row> rows;
    private final Set<String> installed;
    /**
     * Package -> name of what is on screen whatever app is open: the system
     * UI, the home screen, the keyboard, and DroidPod itself. The guard looks
     * at every window, so protecting one of these would lock clients out of
     * the whole phone.
     */
    private Map<String, String> everywhere;

    private GuardAppList(List<Row> rows, Set<String> installed, Map<String, String> everywhere) {
        this.rows = rows;
        this.installed = installed;
        this.everywhere = everywhere;
    }

    /** Reads the installed apps. Slow: it loads every app's name. */
    static GuardAppList load(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        SensitiveApps list = Prefs.sensitiveApps(ctx);
        Map<String, String> everywhere = everywhere(ctx);

        Set<String> installed = new HashSet<>();
        for (ApplicationInfo app : pm.getInstalledApplications(0)) installed.add(app.packageName);

        Map<String, String> launchable = new LinkedHashMap<>();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo ri : pm.queryIntentActivities(main, 0)) {
            String pkg = ri.activityInfo.packageName;
            if (!launchable.containsKey(pkg)) launchable.put(pkg, ri.loadLabel(pm).toString());
        }

        Set<String> saved = new LinkedHashSet<>(list.added());
        saved.addAll(list.allowed());
        List<Row> rows = new ArrayList<>();
        for (String entry : saved) {
            if (!launchable.containsKey(entry)) rows.add(new Row(entry, null));
        }
        List<Row> listed = new ArrayList<>();
        List<Row> others = new ArrayList<>();
        for (Map.Entry<String, String> app : launchable.entrySet()) {
            Row row = new Row(app.getKey(), app.getValue());
            if (list.covers(row.entry) || saved.contains(row.entry)) listed.add(row);
            else if (!everywhere.containsKey(row.entry)) others.add(row);
        }
        Collator order = Collator.getInstance();
        for (List<Row> part : java.util.Arrays.asList(listed, others)) {
            part.sort((a, b) -> {
                int byName = order.compare(a.label, b.label);
                return byName != 0 ? byName : a.entry.compareTo(b.entry);
            });
            rows.addAll(part);
        }
        return new GuardAppList(rows, installed, everywhere);
    }

    static String homePackage(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo launcher = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
        return launcher != null && launcher.activityInfo != null ? launcher.activityInfo.packageName : null;
    }

    private static Map<String, String> everywhere(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        String ime = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        ComponentName keyboard = ime == null ? null : ComponentName.unflattenFromString(ime);
        Map<String, String> out = new LinkedHashMap<>();
        for (String pkg : new String[] {
                PhoneAccessibilityService.SYSTEM_UI,
                homePackage(ctx),
                keyboard != null ? keyboard.getPackageName() : null,
                BridgeService.PACKAGE}) {
            if (pkg != null) out.put(pkg, name(pm, pkg));
        }
        return out;
    }

    /** Asks again which home app and keyboard are in use; the keyboard can be changed while the list is open. */
    void refresh(Context ctx) {
        everywhere = everywhere(ctx);
    }

    private static String name(PackageManager pm, String pkg) {
        try {
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return pkg;
        }
    }

    /**
     * An app's icon, drawn size pixels wide, or the system's stand-in when the
     * app is not installed. A small copy, because the original of every app on
     * the phone would be too much to keep. Slow: it reads from the app's APK.
     */
    static Bitmap icon(Context ctx, String pkg, int size) {
        PackageManager pm = ctx.getPackageManager();
        try {
            return draw(pm.getApplicationIcon(pkg), size);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            // Not installed, or an icon that cannot be drawn.
            return draw(pm.getDefaultActivityIcon(), size);
        }
    }

    private static Bitmap draw(Drawable icon, int size) {
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        icon.setBounds(0, 0, size, size);
        icon.draw(new Canvas(b));
        return b;
    }

    /**
     * The rows query finds by name or package. A package name or prefix typed
     * in full that is not among them gets a row of its own, so it can be
     * protected before the app is installed: a prefix above the apps it
     * covers, a package name below what else was found.
     */
    List<Row> find(String query) {
        String q = query.trim();
        if (q.isEmpty()) return new ArrayList<>(rows);
        String needle = q.toLowerCase(Locale.ROOT);
        boolean entry = SensitiveApps.isEntry(q);
        boolean prefix = entry && SensitiveApps.isPrefix(q);
        boolean known = false;
        List<Row> found = new ArrayList<>();
        for (Row row : rows) {
            known |= row.entry.equals(q);
            if (row.entry.toLowerCase(Locale.ROOT).contains(needle)
                    || (row.label != null && row.label.toLowerCase(Locale.ROOT).contains(needle))
                    || (prefix && SensitiveApps.entryCovers(q, row.entry))) {
                found.add(row);
            }
        }
        if (entry && !known) found.add(prefix ? 0 : found.size(), new Row(q, null));
        return found;
    }

    /** Keeps the row of a typed entry once it has been switched, so that it can be found and switched back. */
    void keep(Row row) {
        for (Row r : rows) {
            if (r.entry.equals(row.entry)) return;
        }
        rows.add(0, row);
    }

    /** How many installed apps entry covers. */
    int installedUnder(String entry) {
        int n = 0;
        for (String pkg : installed) {
            if (SensitiveApps.entryCovers(entry, pkg)) n++;
        }
        return n;
    }

    /** The name of what keeps entry from being protected, because it is on every screen; null when nothing does. */
    String refusedFor(String entry) {
        for (Map.Entry<String, String> e : everywhere.entrySet()) {
            if (SensitiveApps.entryCovers(entry, e.getKey())) return e.getValue();
        }
        return null;
    }
}
