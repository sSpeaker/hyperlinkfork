package io.github.sspeaker.hyperlinkfork;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.net.Uri;
import android.os.Bundle;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Which apps HyperLinkFork asks about. The build adds one activity-alias per app, holding a copy of that app's link filters.
 * Disabling the alias takes those links off HyperLinkFork completely, so Android treats them as if it were not installed.
 */
final class Rules {
    private Rules() {}

    /** App package -> its alias, for every app this build knows. */
    static Map<String, ComponentName> aliases(Context c) {
        Map<String, ComponentName> out = new TreeMap<>();
        try {
            int flags = PackageManager.GET_ACTIVITIES | PackageManager.GET_META_DATA | PackageManager.MATCH_DISABLED_COMPONENTS;
            for (ActivityInfo a : c.getPackageManager().getPackageInfo(c.getPackageName(), flags).activities) {
                String app = a.targetActivity == null || a.metaData == null ? null : a.metaData.getString("app");
                if (app != null) out.put(app, new ComponentName(a.packageName, a.name));
            }
        } catch (PackageManager.NameNotFoundException e) { throw new IllegalStateException(e); }
        return out;
    }

    /** Hosts the build declared for each app. */
    static Map<String, Set<String>> hosts(Context c) {
        Map<String, Set<String>> out = new TreeMap<>();
        aliases(c).forEach((app, alias) -> {
            try {
                Bundle data = c.getPackageManager().getActivityInfo(alias, PackageManager.GET_META_DATA | PackageManager.MATCH_DISABLED_COMPONENTS).metaData;
                out.put(app, Set.of(data.getString("hosts").split(" ")));
            } catch (PackageManager.NameNotFoundException e) { throw new IllegalStateException(e); }
        });
        return out;
    }

    /** Domain -> state of the right of HyperLinkFork, or of its extension, to receive its links. */
    static Map<String, Integer> granted(Context c, String pkg) {
        try {
            DomainVerificationUserState own = c.getSystemService(DomainVerificationManager.class).getDomainVerificationUserState(pkg);
            return own == null || !own.isLinkHandlingAllowed() ? Map.of() : own.getHostToStateMap();
        } catch (PackageManager.NameNotFoundException e) { return Map.of(); }
    }

    /** True once adb has approved every domain, by automatic setup or from a computer. */
    static boolean approved(Context c) { return approved(c, c.getPackageName()); }

    static boolean approved(Context c, String pkg) {
        Map<String, Integer> granted = granted(c, pkg);
        return !granted.isEmpty() && granted.values().stream().allMatch(state -> state == DomainVerificationUserState.DOMAIN_STATE_VERIFIED);
    }

    /** Links of an app that is not installed must stay with the browser; its switch returns when the app does. */
    static void sync(Context c) {
        SharedPreferences prefs = c.getSharedPreferences("rules", Context.MODE_PRIVATE);
        Set<String> parked = new HashSet<>(prefs.getStringSet("parked", Set.of()));
        aliases(c).forEach((app, alias) -> {
            boolean installed = installed(c.getPackageManager(), app);
            if (!installed && asks(c, alias)) { setAsks(c, alias, false); parked.add(app); }
            else if (installed && parked.remove(app)) setAsks(c, alias, true);
        });
        prefs.edit().putStringSet("parked", parked).apply();
    }

    static boolean asks(Context c, ComponentName alias) {
        return c.getPackageManager().getComponentEnabledSetting(alias) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
    }

    static void setAsks(Context c, ComponentName alias, boolean on) {
        c.getPackageManager().setComponentEnabledSetting(alias, on ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
    }

    /** For the backup: the system keeps the switches and does not back them up. An app parked by sync() counts as on. */
    static void saveSwitches(Context c) {
        Set<String> parked = c.getSharedPreferences("rules", Context.MODE_PRIVATE).getStringSet("parked", Set.of()), off = new HashSet<>();
        aliases(c).forEach((app, alias) -> { if (!asks(c, alias) && !parked.contains(app)) off.add(app); });
        c.getSharedPreferences("switches", Context.MODE_PRIVATE).edit().putStringSet("off", off).commit();
    }

    /** Gives the saved switches back to the system. Apps that are not installed yet are left to sync(). */
    static void restoreSwitches(Context c) {
        Set<String> off = c.getSharedPreferences("switches", Context.MODE_PRIVATE).getStringSet("off", null);
        if (off == null) return;
        c.getSharedPreferences("rules", Context.MODE_PRIVATE).edit().remove("parked").commit();
        aliases(c).forEach((app, alias) -> setAsks(c, alias, !off.contains(app)));
    }

    /** Remembered instead of a package: the browser the link comes from. */
    static final String BROWSER = "browser";

    /** Where links of this app always go: a package, BROWSER, or null to ask. */
    static String always(Context c, String app) {
        return app == null ? null : c.getSharedPreferences("always", Context.MODE_PRIVATE).getString(app, null);
    }

    static void setAlways(Context c, String app, String target) {
        c.getSharedPreferences("always", Context.MODE_PRIVATE).edit().putString(app, target).apply();
    }

    /** Remembered for an address only: ask there, whatever the rule for the whole app says. */
    static final String ASK = "ask";

    /** A link as an address rule names it: host without www, then the path. Null if there is no host. */
    static String address(Uri uri) {
        String host = uri.getHost(), path = uri.getPath();
        if (host == null || host.isEmpty()) return null;
        return host.toLowerCase(Locale.ROOT).replaceFirst("^www\\.", "") + (path == null ? "" : path.replaceFirst("/+$", ""));
    }

    /** Address -> { app, target }. */
    static Map<String, String[]> addresses(Context c) {
        Map<String, String[]> out = new TreeMap<>();
        c.getSharedPreferences("addresses", Context.MODE_PRIVATE).getAll().forEach((address, rule) -> out.put(address, ((String) rule).split(" ")));
        return out;
    }

    /** A null target removes the rule. */
    static void setAddress(Context c, String address, String app, String target) {
        c.getSharedPreferences("addresses", Context.MODE_PRIVATE).edit().putString(address, target == null ? null : app + " " + target).apply();
    }

    /** Where this link goes: a package, BROWSER, or null to ask. The longest matching address wins, then the rule for the app. */
    static String target(Context c, String app, Uri uri) {
        String link = address(uri);
        Map<String, String[]> rules = addresses(c);
        for (String a = link; a != null; a = a.indexOf('/') < 0 ? null : a.substring(0, a.lastIndexOf('/'))) {
            String[] rule = rules.get(a);
            if (rule != null) return ASK.equals(rule[1]) ? null : rule[1];
        }
        return always(c, app);
    }

    static Intent view(Uri uri) {
        return new Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE);
    }

    private static final String AMAZON = "com.amazon.mShop.android.shopping";

    /**
     * The link, and its other form if the app has one. Amazon's app turns its web links off and on by itself while it runs,
     * and does not list the addresses without www at all. Its own scheme always works, but only for the shop's hosts.
     */
    static List<Uri> forms(PackageManager pm, Uri uri) {
        String host = uri.getHost();
        if (host == null || !host.matches("(www\\.)?amazon\\.[a-z.]+")) return List.of(uri);
        String www = host.startsWith("www.") ? host : "www." + host;
        // Pages Amazon keeps out of its app, such as sign-in for other sites, stay with the browser.
        if (owner(pm, uri.buildUpon().authority(www).build(), AMAZON) == null) return List.of(uri);
        return List.of(uri, uri.buildUpon().scheme("com.amazon.mobile.shopping.web").authority(www).build());
    }

    /** Name of the covered app if it would open the link but has turned its own link handling off, or null. */
    static String turnedOff(PackageManager pm, Uri uri, String app) {
        ActivityInfo a = owner(pm, uri, app);
        return a == null ? null : a.applicationInfo.loadLabel(pm).toString();
    }

    /** The app this alias stands for, or null. */
    static String app(PackageManager pm, ComponentName alias) {
        try {
            Bundle data = pm.getActivityInfo(alias, PackageManager.GET_META_DATA | PackageManager.MATCH_DISABLED_COMPONENTS).metaData;
            return data == null ? null : data.getString("app");
        } catch (PackageManager.NameNotFoundException e) { return null; }
    }

    /** Name of an installed app, or null. */
    static String label(PackageManager pm, String app) {
        try { return app == null || !installed(pm, app) ? null : pm.getApplicationInfo(app, 0).loadLabel(pm).toString(); }
        catch (PackageManager.NameNotFoundException e) { return null; }
    }

    /** The app's activity for the link, even a turned off one. */
    private static ActivityInfo owner(PackageManager pm, Uri uri, String app) {
        if (app == null || !installed(pm, app)) return null;
        int flags = PackageManager.MATCH_ALL | PackageManager.MATCH_DISABLED_COMPONENTS;
        List<ResolveInfo> found = pm.queryIntentActivities(view(uri).setPackage(app), flags);
        return found.isEmpty() ? null : found.get(0).activityInfo;
    }

    /** Whatever opens a site no app can claim is a browser. */
    static Set<String> browsers(PackageManager pm) {
        Set<String> out = new HashSet<>();
        for (ResolveInfo r : pm.queryIntentActivities(view(Uri.parse("https://hyperlinkfork.invalid/")), PackageManager.MATCH_ALL))
            out.add(r.activityInfo.packageName);
        return out;
    }

    static long installTime(Context c, String pkg) {
        try { return c.getPackageManager().getPackageInfo(pkg, 0).firstInstallTime; }
        catch (PackageManager.NameNotFoundException e) { return 0; }
    }

    static boolean installed(PackageManager pm, String pkg) {
        try { return pm.getApplicationInfo(pkg, 0).enabled; } catch (PackageManager.NameNotFoundException e) { return false; }
    }
}
