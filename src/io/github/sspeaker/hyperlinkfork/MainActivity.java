package io.github.sspeaker.hyperlinkfork;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.verify.domain.DomainVerificationManager;
import android.content.pm.verify.domain.DomainVerificationUserState;
import android.graphics.Insets;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The list of apps that registered web domains, with a switch for each. */
public class MainActivity extends Activity {
    private static final class App {
        String pkg, label; Drawable icon; ComponentName alias; // alias is null for an app the build does not know
        Set<String> hosts = new TreeSet<>();
        boolean more, asks, ownAllowed, ownActive, approved, works; // approved: by adb, not by hand; works: Android really gives the links to HyperLinkFork
        Set<String> declared = Set.of(), allowed = new TreeSet<>(); // domains HyperLinkFork asked for, and those it may receive
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final List<App> all = new ArrayList<>(), shown = new ArrayList<>();
    private final Adapter adapter = new Adapter();
    private EditText search;
    private TextView notice;
    private AlertDialog details;
    private String detailsPkg;
    private Button setup;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.main);
        setActionBar(findViewById(R.id.toolbar));
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom;
            v.setPadding(bars.left, bars.top, bars.right, keyboard);
            findViewById(R.id.list).setPadding(0, 0, 0, keyboard > 0 ? 0 : bars.bottom); // the list scrolls under the gesture bar
            return WindowInsets.CONSUMED;
        });
        notice = findViewById(R.id.notice);
        setup = findViewById(R.id.setup_all);
        search = findViewById(R.id.search);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(Editable e) { filter(); }
        });
        ListView list = findViewById(R.id.list);
        list.setAdapter(adapter);
        list.setEmptyView(findViewById(R.id.empty));
        list.setOnItemClickListener((p, v, i, id) -> showDetails(shown.get(i)));
    }

    // Also runs on return from the system settings screen, so the states are always the real ones.
    @Override protected void onResume() { super.onResume(); reload(); }

    @Override protected void onDestroy() {
        worker.shutdown();
        if (details != null) details.dismiss();
        super.onDestroy();
    }

    private void reload() {
        if (worker.isShutdown()) return;
        worker.execute(() -> {
            List<App> apps = load();
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                all.clear();
                all.addAll(apps);
                showNotice();
                filter();
                if (details != null && details.isShowing())
                    for (App a : all) if (a.pkg.equals(detailsPkg)) { showDetails(a); break; }
            });
        });
    }

    private List<App> load() {
        Rules.sync(this);
        PackageManager pm = getPackageManager();
        Map<String, Set<String>> declared = Rules.hosts(this);
        Map<String, Integer> granted = new java.util.HashMap<>(Rules.granted(this, getPackageName()));
        Map<String, Set<String>> more = Extension.apps(this);
        if (!more.isEmpty()) Rules.granted(this, Extension.PKG).forEach(granted::putIfAbsent);
        long since = Rules.installTime(this, getPackageName()), sinceMore = Rules.installTime(this, Extension.PKG);
        DomainVerificationManager dvm = getSystemService(DomainVerificationManager.class);
        Map<String, ComponentName> aliases = Rules.aliases(this);
        Set<String> browsers = Rules.browsers(pm);
        Set<String> skipped = Set.of(getResources().getStringArray(R.array.skipped));
        List<App> out = new ArrayList<>();
        for (ApplicationInfo info : pm.getInstalledApplications(0)) {
            String pkg = info.packageName;
            if (!info.enabled || pkg.equals(getPackageName()) || pkg.equals(Extension.PKG) || pkg.startsWith("org.chromium.webapk.")) continue;
            App a = new App();
            a.alias = aliases.get(pkg);
            if (a.alias == null && (browsers.contains(pkg) || skipped.contains(pkg))) continue;
            try {
                DomainVerificationUserState s = dvm.getDomainVerificationUserState(pkg);
                if (s == null) continue;
                a.ownAllowed = s.isLinkHandlingAllowed();
                for (Map.Entry<String, Integer> h : s.getHostToStateMap().entrySet()) {
                    if (h.getKey().indexOf('.') < 0) continue;
                    a.hosts.add(h.getKey());
                    if (h.getValue() != DomainVerificationUserState.DOMAIN_STATE_NONE) a.ownActive = true;
                }
            } catch (PackageManager.NameNotFoundException e) { continue; }
            if (a.hosts.isEmpty()) continue;
            a.ownActive &= a.ownAllowed;
            a.pkg = pkg;
            a.label = info.loadLabel(pm).toString();
            a.icon = info.loadIcon(pm);
            a.more = more.containsKey(pkg);
            a.asks = a.alias != null ? Rules.asks(this, a.alias) : a.more && Extension.asks(this, pkg);
            a.declared = new TreeSet<>(declared.getOrDefault(pkg, Set.of()));
            a.declared.addAll(more.getOrDefault(pkg, Set.of()));
            for (String host : a.declared) {
                int state = granted.getOrDefault(host, DomainVerificationUserState.DOMAIN_STATE_NONE);
                if (state != DomainVerificationUserState.DOMAIN_STATE_NONE) a.allowed.add(host);
                if (state == DomainVerificationUserState.DOMAIN_STATE_VERIFIED) a.approved = true;
            }
            // An app that opens its own links wins over a manual permission, and over an approval older than the app.
            a.works = a.asks && !a.allowed.isEmpty() && (!a.ownActive || a.approved && Rules.installTime(this, pkg) < (a.alias == null ? sinceMore : since));
            out.add(a);
        }
        Collator order = Collator.getInstance();
        out.sort((x, y) -> covered(x) != covered(y) ? (covered(x) ? -1 : 1) : order.compare(x.label, y.label));
        return out;
    }

    private static boolean covered(App a) { return a.alias != null || a.more; }

    /** Domains Android gave to the app and HyperLinkFork could still ask about. */
    private Set<String> missing(App a, Set<String> known) {
        Set<String> out = new TreeSet<>(a.hosts);
        out.removeIf(h -> !Extension.usable(h) || known.contains(h));
        return out;
    }

    /** Lets the user pick apps for the extension. The domains are read again each time, so this also refreshes them. */
    private void addApps(String preselected) {
        Set<String> known = new java.util.HashSet<>();
        Rules.hosts(this).values().forEach(known::addAll);
        List<App> apps = new ArrayList<>();
        Map<App, Set<String>> hosts = new java.util.HashMap<>();
        for (App a : all) {
            Set<String> missing = missing(a, known);
            if (!missing.isEmpty()) { apps.add(a); hosts.put(a, missing); }
        }
        apps.sort((x, y) -> Boolean.compare(x.alias != null, y.alias != null)); // unknown apps first, the order by name stays
        String[] names = new String[apps.size()];
        boolean[] on = new boolean[apps.size()];
        for (int i = 0; i < names.length; i++) {
            App a = apps.get(i);
            int n = hosts.get(a).size();
            names[i] = a.label + "\n" + getResources().getQuantityString(a.alias == null ? R.plurals.add_domains : R.plurals.add_more_domains, n, n);
            on[i] = a.more || a.pkg.equals(preselected);
        }
        TextView title = new TextView(this);
        title.setText(R.string.add_note);
        title.setTextSize(14);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        title.setPadding(pad, pad, pad, pad / 3);
        AlertDialog d = new AlertDialog.Builder(this).setCustomTitle(title).setMultiChoiceItems(names, on, (x, i, checked) -> on[i] = checked)
                .setNeutralButton(R.string.add_select_all, null).setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.add_apply, (x, w) -> {
                    Map<String, Set<String>> chosen = new java.util.TreeMap<>();
                    for (int i = 0; i < on.length; i++) if (on[i]) chosen.put(apps.get(i).pkg, hosts.get(apps.get(i)));
                    Extension.choose(this, chosen);
                    extend();
                }).show();
        // Set here, not in the builder, or the button would close the dialog.
        d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
            boolean value = false;
            for (boolean b : on) value |= !b;
            for (int i = 0; i < on.length; i++) { on[i] = value; d.getListView().setItemChecked(i, value); }
        });
        for (int i = 0; i < on.length; i++) if (preselected != null && apps.get(i).pkg.equals(preselected)) d.getListView().setSelection(i);
    }

    private void extend() {
        if (!Setup.paired(this)) { startActivity(new Intent(this, SetupActivity.class)); return; }
        AlertDialog wait = new AlertDialog.Builder(this).setMessage(R.string.add_working).setCancelable(false).show();
        new Thread(() -> {
            Exception problem = null;
            try { Extension.install(getApplicationContext()); } catch (Exception e) { problem = e; android.util.Log.w("HyperLinkFork", "extension", e); }
            Exception e = problem;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                wait.dismiss();
                reload();
                if (!Setup.paired(this)) { startActivity(new Intent(this, SetupActivity.class)); return; }
                AlertDialog.Builder b = new AlertDialog.Builder(this).setMessage(e == null ? getString(R.string.add_done)
                        : e instanceof Setup.NotFound ? getString(R.string.add_off) : getString(R.string.setup_failed, e.getMessage()));
                if (e != null) b.setPositiveButton(R.string.add_again, (x, w) -> extend()).setNegativeButton(android.R.string.cancel, null);
                else b.setPositiveButton(R.string.done, null);
                if (e instanceof Setup.NotFound) b.setNeutralButton(R.string.step_wireless_button, (x, w) -> startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)));
                b.show();
            });
        }).start();
    }

    private void showNotice() {
        int todo = 0, newer = 0, other = 0;
        for (App a : all) {
            if (a.asks && !a.works) { if (a.allowed.containsAll(a.declared)) newer++; else todo++; }
            if (!covered(a) && (!Extension.available(this) || a.hosts.stream().anyMatch(Extension::usable))) other++;
        }
        notice.setVisibility(todo + newer + other > 0 ? View.VISIBLE : View.GONE);
        notice.setText(todo > 0 ? getResources().getQuantityString(R.plurals.need_setup, todo, todo)
                : newer > 0 ? getResources().getQuantityString(R.plurals.need_own_off, newer, newer)
                : getResources().getQuantityString(R.plurals.not_covered, other, other));
        boolean add = todo + newer == 0 && other > 0 && Extension.available(this);
        setup.setVisibility(todo > 0 || add ? View.VISIBLE : View.GONE);
        setup.setText(add ? R.string.add : R.string.setup);
        setup.setOnClickListener(v -> { if (add) addApps(null); else startActivity(new Intent(this, SetupActivity.class)); });
    }

    private void filter() {
        String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        shown.clear();
        for (App a : all)
            if (a.label.toLowerCase(Locale.ROOT).contains(q) || a.hosts.stream().anyMatch(h -> h.contains(q))) shown.add(a);
        adapter.notifyDataSetChanged();
    }

    private void setAsks(App a, boolean on) {
        store(a, on);
        a.asks = on;
        adapter.notifyDataSetChanged();
        reload();
    }

    private void store(App a, boolean on) {
        if (a.alias != null) Rules.setAsks(this, a.alias, on);
        if (a.more) Extension.setAsks(this, a.pkg, on);
    }

    /** The remembered app is usually the owner of the links, but another one that opens them can be chosen too. */
    private String name(App a, String target) {
        String label = target.equals(a.pkg) ? a.label : Rules.label(getPackageManager(), target);
        return label == null ? target : label;
    }

    private String describe(App a, String target) {
        return Rules.ASK.equals(target) ? getString(R.string.result_ask) : Rules.BROWSER.equals(target) ? getString(R.string.always_browser)
                : getString(R.string.always_app, name(a, target));
    }

    private String result(App a) {
        int rules = 0;
        for (String[] rule : Rules.addresses(this).values()) if (rule[0].equals(a.pkg)) rules++;
        String main = mainResult(a);
        return a.works && rules > 0 ? getResources().getQuantityString(R.plurals.address_count, rules, main, rules) : main;
    }

    private String mainResult(App a) {
        String always = Rules.always(this, a.pkg);
        if (a.works && always != null) return describe(a, always);
        if (a.works) return a.allowed.size() < a.declared.size() ? getString(R.string.result_some, a.allowed.size(), a.declared.size())
                : getString(a.ownAllowed || a.approved ? R.string.result_ask : R.string.result_ask_own_off);
        String where = getString(a.ownActive ? R.string.result_app : R.string.result_browser);
        return !covered(a) ? getString(R.string.result_new, where) : a.asks ? getString(R.string.result_setup, where) : where;
    }

    /** Adds a rule for an address, or changes the given one. */
    private void editAddress(App a, String old, String target) {
        View v = getLayoutInflater().inflate(R.layout.address, null);
        EditText field = v.findViewById(R.id.address);
        field.setText(old != null ? old : a.declared.stream().filter(h -> !h.startsWith("*.")).min(java.util.Comparator.comparingInt(String::length)).orElse("").replaceFirst("^www\\.", "") + "/");
        field.setSelection(field.length());
        String app = target == null || target.equals(Rules.BROWSER) || target.equals(Rules.ASK) ? a.pkg : target;
        ((RadioButton) v.findViewById(R.id.choice_app)).setText(getString(R.string.always_app, name(a, app)));
        RadioGroup choice = v.findViewById(R.id.choice);
        choice.check(Rules.ASK.equals(target) ? R.id.choice_ask : Rules.BROWSER.equals(target) ? R.id.choice_browser : R.id.choice_app);
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(R.string.address_edit).setView(v)
                .setPositiveButton(R.string.save, null).setNegativeButton(android.R.string.cancel, null);
        if (old != null) b.setNeutralButton(R.string.delete, (d, w) -> { Rules.setAddress(this, old, a.pkg, null); reload(); });
        AlertDialog dialog = b.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(w -> { // stays open if the address is wrong
            String typed = field.getText().toString().trim();
            String address = Rules.address(Uri.parse(typed.contains("://") ? typed : "https://" + typed));
            if (address == null || !owns(a, address)) { field.setError(getString(R.string.address_wrong, a.label)); return; }
            int id = choice.getCheckedRadioButtonId();
            if (old != null) Rules.setAddress(this, old, a.pkg, null);
            Rules.setAddress(this, address, a.pkg, id == R.id.choice_ask ? Rules.ASK : id == R.id.choice_browser ? Rules.BROWSER : app);
            dialog.dismiss();
            reload();
        });
    }

    /** HyperLinkFork only sees links of the declared domains, a rule for another one would never be used. */
    private static boolean owns(App a, String address) {
        String host = address.split("/")[0];
        return a.declared.stream().anyMatch(d -> d.startsWith("*.") ? host.endsWith(d.substring(1)) || host.equals(d.substring(2)) : d.replaceFirst("^www\\.", "").equals(host));
    }

    private void showDetails(App a) {
        if (details != null) details.dismiss();
        View v = getLayoutInflater().inflate(R.layout.details, null);
        TextView result = v.findViewById(R.id.result);
        result.setText(result(a));
        Switch ask = v.findViewById(R.id.ask);
        ask.setChecked(a.asks);
        ask.setEnabled(covered(a));
        ask.setOnCheckedChangeListener((b, on) -> setAsks(a, on));
        String always = Rules.always(this, a.pkg), app = always == null || always.equals(Rules.BROWSER) ? a.pkg : always;
        RadioGroup choice = v.findViewById(R.id.choice);
        choice.setVisibility(a.asks ? View.VISIBLE : View.GONE);
        ((RadioButton) v.findViewById(R.id.choice_app)).setText(getString(R.string.always_app, name(a, app)));
        choice.check(always == null ? R.id.choice_ask : always.equals(Rules.BROWSER) ? R.id.choice_browser : R.id.choice_app);
        choice.setOnCheckedChangeListener((g, id) -> {
            Rules.setAlways(this, a.pkg, id == R.id.choice_ask ? null : id == R.id.choice_browser ? Rules.BROWSER : app);
            result.setText(result(a));
            adapter.notifyDataSetChanged();
        });
        v.findViewById(R.id.addresses).setVisibility(a.asks ? View.VISIBLE : View.GONE);
        v.findViewById(R.id.address_add).setOnClickListener(b -> editAddress(a, null, null));
        ViewGroup list = v.findViewById(R.id.address_list);
        Rules.addresses(this).forEach((address, rule) -> {
            if (!rule[0].equals(a.pkg)) return;
            TextView row = new TextView(this);
            row.setText(getString(R.string.address_rule, address, describe(a, rule[1])));
            row.setTextSize(15);
            row.setTextColor(result.getCurrentTextColor());
            int gap = Math.round(8 * getResources().getDisplayMetrics().density);
            row.setPadding(0, gap, 0, gap);
            row.setOnClickListener(b -> editAddress(a, address, rule[1]));
            list.addView(row);
        });
        v.findViewById(R.id.addresses_title).setVisibility(list.getChildCount() > 0 ? View.VISIBLE : View.GONE);
        boolean partly = a.asks && a.allowed.size() < a.declared.size();
        TextView steps = v.findViewById(R.id.setup);
        steps.setVisibility(a.asks && !a.works ? View.VISIBLE : View.GONE);
        steps.setText(a.ownActive && partly ? R.string.setup_both : a.ownActive ? R.string.setup_own : R.string.setup_allow);
        Button allow = v.findViewById(R.id.allow);
        allow.setVisibility(partly ? View.VISIBLE : View.GONE);
        allow.setOnClickListener(b -> openByDefault(getPackageName()));
        Set<String> rest = new TreeSet<>(a.hosts);
        rest.removeIf(h -> a.declared.contains(h) || h.startsWith("*.") && a.declared.stream().anyMatch(d -> d.endsWith(h.substring(1))));
        Switch own = v.findViewById(R.id.own);
        own.setChecked(a.ownAllowed);
        // After setup through adb the choices above replace this setting, except for an app that is newer than HyperLinkFork
        // and for domains HyperLinkFork does not cover, if the setting keeps them out of the app.
        boolean needed = !covered(a) || !a.approved || a.asks && !a.works || !a.ownAllowed && !rest.isEmpty();
        own.setVisibility(needed ? View.VISIBLE : View.GONE);
        v.findViewById(R.id.own_note).setVisibility(needed ? View.VISIBLE : View.GONE);
        // Android lets no normal app change this for another one, so the system screen opens.
        own.setOnClickListener(b -> {
            own.setChecked(a.ownAllowed);
            openByDefault(a.pkg);
        });
        StringBuilder text = new StringBuilder();
        for (String host : a.declared) text.append(a.allowed.contains(host) ? "\u2713 " : "\u2013 ").append(host).append('\n');
        if (!rest.isEmpty()) {
            if (covered(a)) text.append('\n').append(getString(needed ? R.string.other_hosts : R.string.other_hosts_android)).append('\n');
            text.append(String.join("\n", rest));
        }
        ((TextView) v.findViewById(R.id.hosts_title)).setText(!covered(a) ? getString(R.string.not_covered_hosts)
                : getString(R.string.allowed_hosts, a.allowed.size(), a.declared.size()));
        ((TextView) v.findViewById(R.id.hosts)).setText(text.toString().trim());
        detailsPkg = a.pkg;
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(a.label).setIcon(a.icon).setView(v).setPositiveButton(R.string.done, null);
        if (!covered(a) && Extension.available(this)) b.setNeutralButton(R.string.add, (d, w) -> addApps(a.pkg));
        details = b.show();
    }

    private void openByDefault(String pkg) {
        startActivity(new Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Uri.fromParts("package", pkg, null)));
    }

    /** Apps this build does not cover, in the format of catalog.txt. */
    private void shareList() {
        StringBuilder text = new StringBuilder();
        for (App a : all) if (!covered(a)) text.append(a.pkg).append(' ').append(String.join(" ", a.hosts)).append('\n');
        if (text.length() == 0) { Toast.makeText(this, R.string.all_covered, Toast.LENGTH_LONG).show(); return; }
        startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text.toString()), null));
    }

    private void diagnose(boolean computer) {
        Toast.makeText(this, R.string.working, Toast.LENGTH_LONG).show();
        new Thread(() -> {
            String text;
            try { if (computer) { Setup.openToComputer(getApplicationContext()); text = getString(R.string.diag_opened); } else text = Diagnostics.run(getApplicationContext()); }
            catch (Setup.NotFound e) { text = getString(R.string.setup_off); }
            catch (Exception e) { text = e.toString(); }
            String shown = text;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                new AlertDialog.Builder(this).setTitle(R.string.diag).setMessage(shown)
                        .setPositiveButton(R.string.diag_share, (d, i) -> startActivity(Intent.createChooser(
                                new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shown), null)))
                        .setNegativeButton(android.R.string.cancel, null).show();
            });
        }).start();
    }

    private void showAbout() {
        try {
            String version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            new AlertDialog.Builder(this).setTitle(R.string.app_name).setMessage(getString(R.string.about_text, version))
                    .setPositiveButton(R.string.done, null).show();
        } catch (PackageManager.NameNotFoundException e) { throw new IllegalStateException(e); }
    }

    @Override public boolean onCreateOptionsMenu(Menu menu) {
        menu.add(0, 1, 0, R.string.ask_all);
        menu.add(0, 0, 1, R.string.ask_none);
        if (Extension.available(this)) menu.add(0, 7, 2, R.string.add);
        menu.add(0, 2, 2, R.string.share_list);
        menu.add(0, 4, 3, R.string.setup);
        menu.add(0, 3, 4, R.string.about);
        if (getResources().getBoolean(R.bool.diag)) { menu.add(0, 5, 5, R.string.diag); menu.add(0, 6, 6, R.string.diag_computer); }
        return true;
    }

    @Override public boolean onOptionsItemSelected(MenuItem item) {
        if (item.getItemId() == 2) shareList();
        else if (item.getItemId() == 3) showAbout();
        else if (item.getItemId() == 7) addApps(null);
        else if (item.getItemId() == 5) diagnose(false);
        else if (item.getItemId() == 6) diagnose(true);
        else if (item.getItemId() == 4) startActivity(new Intent(this, SetupActivity.class));
        else {
            boolean on = item.getItemId() == 1;
            for (App a : shown) if (covered(a)) { store(a, on); if (on) Rules.setAlways(this, a.pkg, null); }
            reload();
        }
        return true;
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public App getItem(int i) { return shown.get(i); }
        @Override public long getItemId(int i) { return i; }

        @Override public View getView(int i, View v, ViewGroup parent) {
            if (v == null) v = getLayoutInflater().inflate(R.layout.row, parent, false);
            App a = shown.get(i);
            ((ImageView) v.findViewById(R.id.icon)).setImageDrawable(a.icon);
            ((TextView) v.findViewById(R.id.name)).setText(a.label);
            String first = a.hosts.iterator().next();
            ((TextView) v.findViewById(R.id.hosts)).setText(a.hosts.size() == 1 ? first : getString(R.string.and_more, first, a.hosts.size() - 1));
            ((TextView) v.findViewById(R.id.result)).setText(result(a));
            Switch s = v.findViewById(R.id.ask);
            s.setOnCheckedChangeListener(null);
            s.setChecked(a.asks);
            s.jumpDrawablesToCurrentState();
            s.setEnabled(covered(a));
            s.setContentDescription(getString(R.string.ask_for, a.label));
            s.setOnCheckedChangeListener((b, on) -> setAsks(a, on));
            return v;
        }
    }
}
