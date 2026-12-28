package io.github.sspeaker.hyperlinkfork;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Browser;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Receives web links that belong to installed apps and asks where to open them. */
public class ChooserActivity extends Activity {
    private static final class Target {
        final String pkg, label; final ComponentName component; final Drawable icon; final Uri uri;
        Target(String pkg, String label, ComponentName component, Drawable icon, Uri uri) {
            this.pkg = pkg; this.label = label; this.component = component; this.icon = icon; this.uri = uri;
        }
    }

    private String caller;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri uri = getIntent().getData();
        if (uri == null) { finish(); return; }

        // Chrome puts the page address here; without it getReferrer() names the calling app.
        getIntent().removeExtra(Intent.EXTRA_REFERRER);
        getIntent().removeExtra(Intent.EXTRA_REFERRER_NAME);
        Uri from = getReferrer();
        caller = from != null && "android-app".equals(from.getScheme()) ? from.getHost() : null;
        boolean extended = Extension.PKG.equals(caller); // only the extension may name another caller
        if (extended) caller = getIntent().getStringExtra("from");

        PackageManager pm = getPackageManager();
        Set<String> browsers = Rules.browsers(pm);
        String owner = extended ? Extension.owner(this, uri.getHost()) : Rules.app(pm, getComponentName());

        List<Target> targets = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Uri link : Rules.forms(pm, uri)) {
            for (ResolveInfo r : pm.queryIntentActivities(Rules.view(link), PackageManager.MATCH_ALL)) {
                String pkg = r.activityInfo.packageName;
                if (pkg.equals(getPackageName()) || pkg.equals(Extension.PKG) || browsers.contains(pkg) || !r.activityInfo.exported || !seen.add(pkg)) continue;
                targets.add(new Target(pkg, r.activityInfo.applicationInfo.loadLabel(pm).toString(),
                        new ComponentName(pkg, r.activityInfo.name), icon(r.activityInfo.applicationInfo.loadIcon(pm)), link));
            }
        }

        Target browser = browser(pm, browsers, uri);
        if (getResources().getBoolean(R.bool.diag))
            Log.i("HyperLinkFork", "link " + uri.getHost() + " from " + caller + ": " + targets.size() + " apps, browsers " + browsers);
        if (extended && owner != null && !Extension.asks(this, owner))
            for (Target t : targets) if (t.pkg.equals(owner)) { open(t); return; }
        if (targets.isEmpty()) Rules.sync(this); // probably the app was removed
        if (targets.isEmpty() && browser != null) {
            // Say why there is no question, or it looks as if HyperLinkFork had missed the link.
            String off = Rules.turnedOff(pm, uri, owner);
            String app = off != null ? null : Rules.label(pm, owner);
            if (off != null) Toast.makeText(this, getString(R.string.turned_off, off), Toast.LENGTH_LONG).show();
            else if (app != null) Toast.makeText(this, getString(R.string.not_this_page, app), Toast.LENGTH_SHORT).show();
            open(browser);
            return;
        }
        String always = Rules.target(this, owner, uri);
        if (Rules.BROWSER.equals(always) && browser != null) { open(browser); return; }
        for (Target t : targets) if (t.pkg.equals(always)) { open(t); return; } // asks again if that app is gone
        if (browser != null) targets.add(browser);
        if (targets.isEmpty()) { finish(); return; }
        ask(uri, targets, owner);
    }

    /** The browser the link was tapped in, otherwise the default one. */
    private Target browser(PackageManager pm, Set<String> browsers, Uri uri) {
        String pkg = caller;
        if (pkg == null || !browsers.contains(pkg)) {
            ResolveInfo def = pm.resolveActivity(Rules.view(Uri.parse("https://hyperlinkfork.invalid/")), PackageManager.MATCH_DEFAULT_ONLY);
            pkg = def != null && browsers.contains(def.activityInfo.packageName) ? def.activityInfo.packageName
                    : browsers.isEmpty() ? null : browsers.iterator().next();
        }
        if (pkg == null) return null;
        try {
            var info = pm.getApplicationInfo(pkg, 0);
            return new Target(pkg, info.loadLabel(pm).toString(), null, icon(info.loadIcon(pm)), uri);
        } catch (PackageManager.NameNotFoundException e) { return null; }
    }

    private void ask(Uri uri, List<Target> targets, String owner) {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int theme = night ? android.R.style.Theme_DeviceDefault_Dialog_Alert : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert;
        AlertDialog.Builder b = new AlertDialog.Builder(this, theme);
        int pad = dp(16);
        ArrayAdapter<Target> adapter = new ArrayAdapter<>(b.getContext(), android.R.layout.simple_list_item_1, targets) {
            @Override public View getView(int i, View old, ViewGroup parent) {
                TextView v = (TextView) super.getView(i, old, parent);
                v.setText(getItem(i).label);
                v.setCompoundDrawablesRelative(getItem(i).icon, null, null, null);
                v.setCompoundDrawablePadding(pad);
                v.setPaddingRelative(dp(24), dp(8), dp(24), dp(8));
                return v;
            }
        };
        String name = Rules.label(getPackageManager(), owner);
        View box = LayoutInflater.from(b.getContext()).inflate(R.layout.remember, null);
        CheckBox remember = box.findViewById(R.id.remember);
        Spinner scope = box.findViewById(R.id.scope);
        List<String> addresses = scopes(uri);
        if (name != null) {
            List<String> names = new ArrayList<>();
            names.add(getString(R.string.scope_app, name));
            for (String a : addresses) names.add(getString(a.indexOf('/') < 0 ? R.string.scope_site
                    : a.equals(Rules.address(uri)) ? R.string.scope_page : R.string.scope_section, a));
            ArrayAdapter<String> scopes = new ArrayAdapter<>(b.getContext(), android.R.layout.simple_spinner_item, names);
            scopes.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            scope.setAdapter(scopes);
            remember.setOnCheckedChangeListener((v, on) -> scope.setVisibility(on ? View.VISIBLE : View.GONE));
            b.setView(box);
        }
        b.setTitle(getString(R.string.open_in, uri.getHost()))
                .setAdapter(adapter, (d, i) -> {
                    Target t = targets.get(i);
                    if (remember.isChecked()) {
                        String target = t.component == null ? Rules.BROWSER : t.pkg;
                        int at = scope.getSelectedItemPosition();
                        if (at > 0) Rules.setAddress(this, addresses.get(at - 1), owner, target);
                        else Rules.setAlways(this, owner, target);
                        Toast.makeText(this, R.string.remembered, Toast.LENGTH_LONG).show();
                    }
                    open(t);
                })
                .setNeutralButton(R.string.settings, (d, i) -> startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(d -> finish())
                .show();
    }

    /** Addresses to offer, from the whole site to exactly this page. The app can hold any other one. */
    private static List<String> scopes(Uri uri) {
        String page = Rules.address(uri);
        int host = page.indexOf('/'), section = host < 0 ? -1 : page.indexOf('/', host + 1);
        List<String> out = new ArrayList<>();
        if (host >= 0) out.add(page.substring(0, host));
        if (section >= 0) out.add(page.substring(0, section));
        out.add(page);
        return out;
    }

    private void open(Target t) {
        Intent i = Rules.view(t.uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (t.component != null) i.setComponent(t.component);
        else {
            i.setPackage(t.pkg);
            // Back to the browser the link came from: Chrome then ties the page to the current tab,
            // so the Back button returns to the page with the link.
            if (t.pkg.equals(caller)) i.putExtra(Browser.EXTRA_APPLICATION_ID, t.pkg);
        }
        try { startActivity(i); }
        catch (RuntimeException e) { Toast.makeText(this, getString(R.string.cannot_open, t.label), Toast.LENGTH_LONG).show(); }
        finish();
    }

    private Drawable icon(Drawable d) { d.setBounds(0, 0, dp(40), dp(40)); return d; }
    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
}
