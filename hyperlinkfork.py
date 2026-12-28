#!/usr/bin/env python3
"""Build and install HyperLinkFork for one phone (Android 12+, adb).

  hyperlinkfork.py [-s SERIAL] install           read the link filters of all installed apps, build, install, approve
  hyperlinkfork.py [-s SERIAL] list              only show which apps and hosts would be covered
  hyperlinkfork.py [-s SERIAL] own on|off [PKG]  let the apps open their own links, or not; without PKG: every covered app
  hyperlinkfork.py apk [FILE]                    no phone needed: APK for catalog.txt plus FILE ("Share list of other apps" in the app)
  hyperlinkfork.py aab                           the same as a bundle for Google Play, signed with the upload key
  hyperlinkfork.py [-s SERIAL] uninstall         remove it; every app opens its links as before

Run install again after adding new apps; the switches in the app are kept.
Package names in exclude.txt (one per line) are left alone.
"""
import argparse, re, secrets, shutil, subprocess, sys, zipfile
from pathlib import Path
from xml.sax.saxutils import quoteattr

ROOT = Path(__file__).resolve().parent
BUILD = ROOT / "build"
SDK = Path("/opt/android-sdk")
BT = SDK / "build-tools/35.0.0"
JAR = SDK / "platforms/android-36/android.jar"
BUNDLETOOL = Path("/opt/bundletool/bundletool.jar")
VERSION = (8, "1.3.0")
KEYSTORE = Path.home() / ".android/hyperlinkfork.keystore"
# Google Play knows the developer by this key. Lose it and only Google support can replace it.
UPLOAD_KEY = Path.home() / ".android/hyperlinkfork-upload.keystore"
UPLOAD_PASS = Path.home() / ".android/hyperlinkfork-upload.pass"
PKG = "io.github.sspeaker.hyperlinkfork"
# Google Play services uses links for sign-in flows; WebAPKs are opened by Chrome itself.
SKIP = {"com.google.android.gms", PKG}
WEBAPK = "org.chromium.webapk."
PATHS = {"LITERAL": "path", "PREFIX": "pathPrefix", "GLOB": "pathPattern",
         "ADVANCED_GLOB": "pathAdvancedPattern", "SUFFIX": "pathSuffix"}


def run(*cmd):
    r = subprocess.run([str(c) for c in cmd], capture_output=True, text=True)
    if r.returncode:
        sys.exit(f"failed: {' '.join(map(str, cmd[:6]))}\n{r.stdout}{r.stderr}")
    return r.stdout


def parse_filters(dump):
    """Yield (package, schemes, hosts, paths) for each web link filter in `dumpsys package -f resolvers activity`."""
    head = re.compile(r"^\s+[0-9a-f]+ ([\w.]+)/\S+ filter ([0-9a-f]+)\s*$")
    seen, cur, out = set(), None, []
    for line in dump.splitlines():
        m = head.match(line)
        if m:
            cur = None
            if m[2] not in seen:
                seen.add(m[2])
                cur = {"pkg": m[1], "Action": [], "Category": [], "Scheme": [], "Authority": [], "Path": [], "Type": []}
                out.append(cur)
            continue
        m = re.match(r'^\s+(Action|Category|Scheme|Authority|Path|Type|StaticType): "(.*?)"(.*)$', line)
        if m and cur:
            key = "Type" if m[1] == "StaticType" else m[1]
            cur[key].append((m[2], m[3]))
        elif not line.strip() or not line.startswith("          "):
            cur = None
    for f in out:
        cats, schemes = {c for c, _ in f["Category"]}, {s for s, _ in f["Scheme"]} & {"http", "https"}
        if ("android.intent.action.VIEW", "") not in f["Action"] or not schemes or f["Type"]:
            continue
        if not {"android.intent.category.DEFAULT", "android.intent.category.BROWSABLE"} <= cats:
            continue
        hosts = set()
        for host, rest in f["Authority"]:
            port = re.search(r":\s*(-?\d+)", rest)
            if port and port[1] != "-1":
                continue
            # The dump prints wildcard hosts without the leading "*" and marks them WILD.
            hosts.add("*" + host.lstrip("*") if "WILD" in rest else host)
        hosts = {h for h in hosts if re.fullmatch(r"(\*\.)?[\w-]+(\.[\w-]+)+", h)}
        paths = set()
        for p, _ in f["Path"]:
            m = re.fullmatch(r"PatternMatcher\{(\w+): (.*)\}", p)
            if m and m[1] in PATHS:
                paths.add((PATHS[m[1]], m[2]))
        if hosts:
            yield f["pkg"], frozenset(schemes), frozenset(hosts), frozenset(paths)


def read_catalog(*files):
    """Lines of "package host host/path ..." -> the same tuples parse_filters() yields."""
    for file in files:
        for line in Path(file).read_text().splitlines():
            pkg, *links = line.partition("#")[0].split() or [""]
            if not re.fullmatch(r"\w+(\.\w+)+", pkg):
                continue
            by_path = {}
            for link in links:
                host, slash, path = link.partition("/")
                if re.fullmatch(r"(\*\.)?[\w-]+(\.[\w-]+)+", host):
                    by_path.setdefault(slash + path, set()).add(host)
            for path, hosts in by_path.items():
                yield pkg, frozenset({"http", "https"}), frozenset(hosts), frozenset({("pathPrefix", path)} if path else ())


def alias(pkg):
    return "ask." + pkg.replace(".", "_")


def manifest(filters, diag=False, extend=False):
    x = ['<?xml version="1.0" encoding="utf-8"?>',
         f'<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="{PKG}" android:versionCode="{VERSION[0]}" android:versionName="{VERSION[1]}{"-diag" if diag else ""}">',
         # Both only for automatic setup: the debugging service on 127.0.0.1, and the notification that takes the pairing code.
         '<uses-permission android:name="android.permission.INTERNET"/>',
         '<uses-permission android:name="android.permission.POST_NOTIFICATIONS"/>',
         '<queries>',
         '<intent><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.BROWSABLE"/><data android:scheme="https" android:host="*"/></intent>',
         '<intent><action android:name="android.intent.action.VIEW"/><category android:name="android.intent.category.BROWSABLE"/><data android:scheme="http" android:host="*"/></intent>',
         *([f'<package android:name="{PKG}.more"/>'] if extend else []),
         '</queries>',
         '<application android:label="@string/app_name" android:icon="@mipmap/icon" android:theme="@style/Main" android:allowBackup="true" android:backupAgent=".Backup" android:fullBackupOnly="true" android:dataExtractionRules="@xml/backup" android:enableOnBackInvokedCallback="true">',
         '<activity android:name=".MainActivity" android:exported="true" android:windowSoftInputMode="stateHidden|adjustResize">',
         '<intent-filter><action android:name="android.intent.action.MAIN"/><category android:name="android.intent.category.LAUNCHER"/></intent-filter>',
         '</activity>',
         '<activity android:name=".SetupActivity" android:exported="false" android:parentActivityName=".MainActivity"/>',
         '<receiver android:name=".SetupReceiver" android:exported="false"/>',
         # Shell holds DUMP, other apps cannot: only hyperlinkfork.py may restore the switches.
         '<receiver android:name=".RestoreReceiver" android:exported="true" android:permission="android.permission.DUMP"/>',
         '<activity android:name=".ChooserActivity" android:exported="false" android:excludeFromRecents="true" android:taskAffinity=""',
         ' android:theme="@android:style/Theme.Translucent.NoTitleBar" android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize|uiMode"/>']
    if extend: # the way in for the extension built on the phone
        x.append('<activity-alias android:name=".More" android:targetActivity=".ChooserActivity" android:exported="true"/>')
    esc = lambda s: quoteattr(s.replace("\\", "\\\\"))
    for pkg in sorted({f[0] for f in filters}):
        x += [f'<activity-alias android:name=".{alias(pkg)}" android:targetActivity=".ChooserActivity" android:exported="true">',
              f'<meta-data android:name="app" android:value="{pkg}"/>',
              f'<meta-data android:name="hosts" android:value="{" ".join(sorted(set().union(*(f[2] for f in filters if f[0] == pkg))))}"/>']
        for schemes, hosts, paths in sorted({f[1:] for f in filters if f[0] == pkg}, key=lambda f: [sorted(p) for p in f]):
            # Without autoVerify adb could not approve the links.
            x += ['<intent-filter android:autoVerify="true">', '<action android:name="android.intent.action.VIEW"/>',
                  '<category android:name="android.intent.category.DEFAULT"/>', '<category android:name="android.intent.category.BROWSABLE"/>']
            x += [f'<data android:scheme="{s}"/>' for s in sorted(schemes)]
            x += [f'<data android:host={quoteattr(h)}/>' for h in sorted(hosts)]
            x += [f'<data android:{k}={esc(v)}/>' for k, v in sorted(paths)]
            x.append('</intent-filter>')
        x.append('</activity-alias>')
    return "\n".join(x + ['</application>', '</manifest>', ''])


def build(filters, skip, bundle=False, diag=False):
    shutil.rmtree(BUILD, ignore_errors=True)
    (BUILD / "classes").mkdir(parents=True)
    shutil.copytree(ROOT / "res", BUILD / "res")
    (BUILD / "res/values/skipped.xml").write_text('<resources><string-array name="skipped">'
        + "".join(f"<item>{p}</item>" for p in sorted(skip)) + f"</string-array><bool name=\"diag\">{str(diag).lower()}</bool><bool name=\"extend\">{str(not bundle).lower()}</bool></resources>")
    (BUILD / "AndroidManifest.xml").write_text(manifest(filters, diag, not bundle))
    run(BT / "aapt2", "compile", "--dir", BUILD / "res", "-o", BUILD / "res.zip")
    run(BT / "aapt2", "link", "-o", BUILD / "raw.apk", "-I", JAR, "--manifest", BUILD / "AndroidManifest.xml", "--java", BUILD / "gen",
        "--min-sdk-version", "31", "--target-sdk-version", "36", *(["--proto-format"] if bundle else []), BUILD / "res.zip")
    run("javac", "--release", "17", "-encoding", "UTF-8", "-classpath", JAR, "-d", BUILD / "classes",
        *ROOT.glob("src/**/*.java"), *BUILD.glob("gen/**/*.java"))
    run(BT / "d8", "--release", "--min-api", "31", "--lib", JAR, "--output", BUILD, *BUILD.glob("classes/**/*.class"))
    if bundle:
        return build_bundle()
    with zipfile.ZipFile(BUILD / "raw.apk", "a", zipfile.ZIP_DEFLATED) as z:
        z.write(BUILD / "classes.dex", "classes.dex")
        # The code of the extension. Not in the bundle: Google Play does not allow an app to install others.
        (BUILD / "more").mkdir()
        run("javac", "--release", "17", "-classpath", JAR, "-d", BUILD / "more", ROOT / "more/Open.java")
        run(BT / "d8", "--release", "--min-api", "31", "--lib", JAR, "--output", BUILD / "more", *(BUILD / "more").glob("**/*.class"))
        z.write(BUILD / "more/classes.dex", "assets/more.dex")
    run(BT / "zipalign", "-f", "4", BUILD / "raw.apk", BUILD / "aligned.apk")
    if not KEYSTORE.exists():
        KEYSTORE.parent.mkdir(exist_ok=True)
        run("keytool", "-genkeypair", "-keystore", KEYSTORE, "-storepass", "hyperlinkfork", "-alias", "hyperlinkfork",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "36500", "-dname", "CN=HyperLinkFork")
    apk = BUILD / "hyperlinkfork.apk"
    run(BT / "apksigner", "sign", "--ks", KEYSTORE, "--ks-pass", "pass:hyperlinkfork", "--out", apk, BUILD / "aligned.apk")
    return apk


def build_bundle():
    """Repack the linked files into the layout of a bundle module."""
    with zipfile.ZipFile(BUILD / "raw.apk") as src, zipfile.ZipFile(BUILD / "base.zip", "w", zipfile.ZIP_DEFLATED) as dst:
        for name in src.namelist():
            dst.writestr("manifest/AndroidManifest.xml" if name == "AndroidManifest.xml" else name, src.read(name))
        dst.write(BUILD / "classes.dex", "dex/classes.dex")
    aab = BUILD / f"HyperLinkFork-{VERSION[1]}.aab"
    run("java", "-jar", BUNDLETOOL, "build-bundle", f"--modules={BUILD / 'base.zip'}", f"--output={aab}")
    if not UPLOAD_KEY.exists():
        UPLOAD_PASS.touch(0o600)
        UPLOAD_PASS.write_text(secrets.token_urlsafe(24))
        run("keytool", "-genkeypair", "-keystore", UPLOAD_KEY, "-storepass:file", UPLOAD_PASS, "-alias", "upload",
            "-keyalg", "RSA", "-keysize", "4096", "-validity", "10950", "-dname", "CN=HyperLinkFork")
        UPLOAD_KEY.chmod(0o600)
    run("jarsigner", "-keystore", UPLOAD_KEY, "-storepass:file", UPLOAD_PASS, "-sigalg", "SHA256withRSA", "-digestalg", "SHA-256", aab, "upload")
    return aab


def install_times(dump):
    """Package -> first install time, from `dumpsys package packages`."""
    out, pkg = {}, None
    for line in dump.splitlines():
        if m := re.match(r"  Package \[([\w.]+)\]", line):
            pkg = m[1]
        elif (m := re.match(r"\s+firstInstallTime=(.+)", line)) and pkg:
            out[pkg] = max(out.get(pkg, ""), m[1].strip())
    return out


def install(adb, user, found, skip):
    apps = sorted({f[0] for f in found})
    apk = build(found, skip)
    times = install_times(run(*adb, "shell", "dumpsys", "package", "packages"))
    off = []
    if PKG in times and any(times.get(p, "") >= times[PKG] for p in apps):
        # Among approved apps Android picks the one installed last, so HyperLinkFork has to be installed anew.
        state = run(*adb, "shell", "dumpsys", "package", PKG).partition("disabledComponents:")[2]
        names = set(re.findall(re.escape(PKG) + r"\.(ask\.\w+)", state.partition("enabledComponents:")[0]))
        off = [p for p in apps if alias(p) in names]
        run(*adb, "uninstall", PKG)
    print(run(*adb, "install", "-r", "--user", user, apk).strip().splitlines()[-1])
    run(*adb, "shell", "pm", "set-app-links", "--package", PKG, "2", "all")
    state = run(*adb, "shell", "pm", "get-app-links", PKG)
    ok, total = len(re.findall(r": approved", state)), len(set().union(*(f[2] for f in found)))
    print(f"approved {ok} of {total} hosts of {len(apps)} apps")
    if off:
        r = run(*adb, "shell", "am", "broadcast", "--user", user, "--include-stopped-packages",
                "-n", f"{PKG}/.RestoreReceiver", "--es", "off", ",".join(off))
        print(f"switches kept off: {', '.join(off)}" if "restored" in r else f"could not restore the switches of {off}: {r}")
    if ok < total:
        sys.exit(state)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("-s", "--serial")
    ap.add_argument("--diag", action="store_true", help="apk: add Diagnostics to the menu and log each link; not for Google Play")
    ap.add_argument("command", choices=["install", "list", "own", "apk", "aab", "uninstall"])
    ap.add_argument("args", nargs="*")
    a = ap.parse_args()
    if a.command == "own" and a.args[:1] not in (["on"], ["off"]):
        ap.error("own needs on or off")
    extra = ROOT / "exclude.txt"
    skip = SKIP | (set(extra.read_text().split()) if extra.exists() else set())
    if a.command in ("apk", "aab"):
        files = [ROOT / "catalog.txt", *(a.args if a.command == "apk" else [])]
        print(build([f for f in read_catalog(*files) if f[0] not in skip], skip, bundle=a.command == "aab", diag=a.diag and a.command == "apk"))
        return
    adb = ["adb"] + (["-s", a.serial] if a.serial else [])
    sdk = int(run(*adb, "shell", "getprop", "ro.build.version.sdk"))
    if sdk < 31:
        sys.exit(f"Android 12+ needed, this device has API {sdk}")
    user = run(*adb, "shell", "am", "get-current-user").strip()
    if a.command == "uninstall":
        print(run(*adb, "uninstall", PKG).strip())
        return
    found = [f for f in parse_filters(run(*adb, "shell", "dumpsys", "package", "-f", "resolvers", "activity"))
             if f[0] not in skip and not f[0].startswith(WEBAPK)]
    if not found:
        sys.exit("no app link filters found")
    if a.command == "own":
        for pkg in a.args[1:] or sorted({f[0] for f in found}):
            run(*adb, "shell", "pm", "set-app-links-allowed", "--user", user, "--package", pkg, "true" if a.args[0] == "on" else "false")
            print(f"{pkg}: own links {a.args[0]}")
        return
    for pkg in sorted({f[0] for f in found}):
        hosts = sorted(set().union(*(f[2] for f in found if f[0] == pkg)))
        print(f"{pkg}: {len(hosts)} hosts: {', '.join(hosts[:4])}{' ...' if len(hosts) > 4 else ''}")
    if a.command == "install":
        install(adb, user, found, skip)


if __name__ == "__main__":
    main()
