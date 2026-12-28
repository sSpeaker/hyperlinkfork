package io.github.sspeaker.hyperlinkfork;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Apps the build does not know. Android takes hosts only from the manifest of an installed package, so HyperLinkFork writes a
 * second small package with the hosts of the chosen apps and installs it through its own adb.
 */
final class Extension {
    private Extension() {}

    static final String PKG = "io.github.sspeaker.hyperlinkfork.more";
    private static final String KEY = "extension", APPS = "apps", OFF = "off", PENDING = "pending", VERSION = "version";

    private static final Pattern HOST = Pattern.compile("(\\*\\.)?[a-z0-9-]+(\\.[a-z0-9-]+)+");
    // A question in the middle of a sign-in or a payment could break it.
    private static final Pattern DELICATE = Pattern.compile("(^|[.-])(auth\\d*|accounts?|login|oauth\\w*|identity\\w*|payments?|checkout|secure|id|familycenter)([.-]|$)");
    // Claimed by several system apps for a few pages only.
    private static final Set<String> GENERAL = Set.of("google.com", "www.google.com", "*.google.com", "g.co", "play.google.com", "android.com", "www.android.com", "android.google.com");

    static boolean available(Context c) { return Setup.available() && c.getResources().getBoolean(R.bool.extend); }

    static boolean usable(String host) { return HOST.matcher(host).matches() && !DELICATE.matcher(host).find() && !GENERAL.contains(host); }

    private static SharedPreferences prefs(Context c) { return c.getSharedPreferences("extension", Context.MODE_PRIVATE); }

    /** App -> its hosts in the installed extension. */
    static Map<String, Set<String>> apps(Context c) { return Rules.installed(c.getPackageManager(), PKG) ? read(c, APPS) : Map.of(); }

    private static Map<String, Set<String>> read(Context c, String name) {
        Map<String, Set<String>> out = new TreeMap<>();
        for (String line : prefs(c).getStringSet(name, Set.of())) {
            String[] parts = line.split(" ");
            Set<String> hosts = new TreeSet<>();
            for (int i = 1; i < parts.length; i++) hosts.add(parts[i]);
            out.put(parts[0], hosts);
        }
        return out;
    }

    private static Set<String> lines(Map<String, Set<String>> apps) {
        Set<String> out = new HashSet<>();
        apps.forEach((app, hosts) -> out.add(app + " " + String.join(" ", hosts)));
        return out;
    }

    /** The app a link from the extension belongs to, or null. */
    static String owner(Context c, String host) {
        String found = null;
        for (Map.Entry<String, Set<String>> app : read(c, APPS).entrySet())
            for (String h : app.getValue())
                if (h.equals(host)) return app.getKey();
                else if (h.startsWith("*.") && host != null && host.endsWith(h.substring(1))) found = app.getKey();
        return found;
    }

    static boolean asks(Context c, String app) { return !prefs(c).getStringSet(OFF, Set.of()).contains(app); }

    /** The extension is a package of its own, so its links cannot be disabled here; a link of an app that is off is passed on at once. */
    static void setAsks(Context c, String app, boolean on) {
        Set<String> off = new HashSet<>(prefs(c).getStringSet(OFF, Set.of()));
        if (on) off.remove(app); else off.add(app);
        prefs(c).edit().putStringSet(OFF, off).apply();
    }

    /** Remembers the choice; it survives the pairing that may be needed first. */
    static void choose(Context c, Map<String, Set<String>> apps) { prefs(c).edit().putBoolean("waiting", true).putStringSet(PENDING, lines(apps)).apply(); }

    static boolean waiting(Context c) { return prefs(c).getBoolean("waiting", false); }

    /** After a restore on another phone the extension itself is missing: the next pairing builds it again with the same apps. */
    static void restored(Context c) {
        Set<String> apps = prefs(c).getStringSet(APPS, Set.of());
        if (available(c) && !apps.isEmpty() && !Rules.installed(c.getPackageManager(), PKG))
            prefs(c).edit().putBoolean("waiting", true).putStringSet(PENDING, apps).commit();
    }

    /** Builds, installs and approves the chosen apps. */
    static synchronized void install(Context c) throws IOException, GeneralSecurityException, InterruptedException {
        Map<String, Set<String>> apps = read(c, PENDING);
        Set<String> hosts = new TreeSet<>();
        apps.values().forEach(hosts::addAll);
        String user = " --user " + android.os.Process.myUid() / 100000 + " ";
        if (hosts.isEmpty()) {
            if (Rules.installed(c.getPackageManager(), PKG)) Setup.shell(c, "pm uninstall" + user + PKG);
        } else {
            int version = prefs(c).getInt(VERSION, 0) + 1;
            byte[] dex;
            try (InputStream in = c.getAssets().open("more.dex")) { dex = in.readAllBytes(); }
            KeyStore.PrivateKeyEntry key = key();
            byte[] apk = Apk.build(PKG, c.getString(R.string.extension_name), version, hosts, dex, key.getPrivateKey(), (X509Certificate) key.getCertificate());
            File file = new File(c.getExternalFilesDir(null), "extension.apk"); // a place adb can read
            Files.write(file.toPath(), apk);
            try {
                String install = "cat '" + file + "' | pm install -r" + user + "-S " + apk.length + " 2>&1";
                // Among approved apps Android picks the one installed last, so for newer apps the extension has to be installed anew.
                // The same when an update is refused, for example because the key was lost with the app's data.
                boolean anew = apps.keySet().stream().anyMatch(app -> Rules.installTime(c, app) >= Rules.installTime(c, PKG));
                String output = Setup.shell(c, (anew ? "pm uninstall" + user + PKG + " >/dev/null 2>&1; " + install
                        : install + " || { pm uninstall" + user + PKG + " >/dev/null 2>&1; " + install + "; }")
                        + "; pm set-app-links --package " + PKG + " 2 all 2>&1");
                if (!Rules.installed(c.getPackageManager(), PKG) || version(c) != version) throw new IOException(output);
                if (!Rules.approved(c, PKG)) throw new IOException(output.isEmpty() ? "Android did not accept the approval" : output);
            } finally { file.delete(); }
            prefs(c).edit().putInt(VERSION, version).commit();
        }
        Set<String> off = new HashSet<>(prefs(c).getStringSet(OFF, Set.of()));
        off.retainAll(apps.keySet()); // an app added again later starts with asking on
        prefs(c).edit().putStringSet(OFF, off).putStringSet(APPS, lines(apps)).remove(PENDING).remove("waiting").commit();
    }

    private static long version(Context c) {
        try { return c.getPackageManager().getPackageInfo(PKG, 0).getLongVersionCode(); }
        catch (android.content.pm.PackageManager.NameNotFoundException e) { return 0; }
    }

    private static KeyStore.PrivateKeyEntry key() throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(KEY)) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1")).setDigests(KeyProperties.DIGEST_SHA256).build());
            generator.generateKeyPair();
        }
        return (KeyStore.PrivateKeyEntry) store.getEntry(KEY, null);
    }
}
