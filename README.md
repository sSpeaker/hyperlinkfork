# HyperLinkFork

Asks "app or browser?" when a web link that belongs to an installed app is tapped, also inside Chrome. Android 12+.
No ads, no tracking, no servers. [Download the APK](https://github.com/sSpeaker/hyperlinkfork/releases/latest) · [F-Droid repository](https://sspeaker.github.io/hyperlinkfork/) · [Privacy](PRIVACY.md)

<img src="docs/dialog.png" width="240"> <img src="docs/apps.png" width="240"> <img src="docs/details.png" width="240">

After installing, the app has to be [set up](#setup-on-the-phone) once: Android gives links only to the app that owns the site.
"Add apps" covers installed apps that the built-in list does not know (Android 16+).

The app lists every app that registered web domains and has two switches for each:

- **HyperLinkFork handles links**: asks each time, or always opens the app or the browser. The dialog can remember the choice
  for all links of the app, for a site, a section or one page. The app's card in the list changes these rules and adds others;
  the longest matching address wins, then the rule for the whole app. Off = the filters are really removed, Android decides.
- **App opens its own links**: the system's own setting. No normal app can change it for another one, so the switch shows
  the real state and opens the system screen. Hidden after setup through adb: the choices above do the same.

| Handles | Own links | A tapped link |
|---|---|---|
| on | any | shows the dialog, or does what was remembered |
| off | on | opens in the app |
| off | off | opens in the browser, same tab |

## Backup

Android's own backup includes everything you chose: switches, remembered choices, address rules and the list of added apps.
After a restore on another phone only [setup](#setup-on-the-phone) has to be done again; it also brings the added apps back.

## Build

    ./hyperlinkfork.py apk [FILE]    build/hyperlinkfork.apk for the apps in catalog.txt, plus FILE
    ./hyperlinkfork.py aab           the same as a bundle for Google Play, signed with the upload key
    ./hyperlinkfork.py [-s SERIAL] list | install | own on|off [PACKAGE...] | uninstall

FILE is the text that "Share list of other apps" in the app's menu gives. `install` ignores the catalog: it reads the link
filters of every app on the phone over adb and builds for exactly those; run it again after adding apps, the switches are
kept. `exclude.txt` (one package per line) leaves apps out. No Gradle: javac, aapt2, d8 and apksigner from
`/opt/android-sdk`, bundletool from `/opt/bundletool`. No libraries.

## Setup on the phone

Android gives a link only to the app that owns the domain, until HyperLinkFork is approved. Once, in one of these ways:

1. **Automatic** (Android 16+): the app is its own adb client. It pairs with Wireless debugging of the same phone (the code
   goes into a notification, because the system closes the code when its screen is left) and runs one command, the one below.
   Wireless debugging can go off afterwards. After an update that adds domains, "Finish without a code" is enough while
   Wireless debugging is on.
2. **With a computer**: `adb shell pm set-app-links --package io.github.sspeaker.hyperlinkfork 2 all`
3. **By hand**, for each app: its own links off, then HyperLinkFork > Open by default > Add link. Not possible for
   www.google.com, docs.google.com and *.app.goo.gl, which several Google apps own.

The approval survives reboots, changes no other app and goes away on uninstall.

## How it works

- Chrome hands a link to an app only if that app declares the exact host, so generic link handlers never see links tapped
  inside Chrome. A manifest cannot change at run time, hence the fixed list: one activity-alias per app, holding its hosts;
  the switch enables or disables the alias.
- `pm set-app-links` works only for filters with `autoVerify`. Among approved apps Android picks the one installed last, so
  a covered app installed later keeps its links until its own links are turned off; the app says so.
- `Adb.java`, `Spake2.java`, `Setup.java`: pairing (TLS 1.3, SPAKE2, AES-GCM), one shell command, port discovery. The key is in
  the Android Keystore. Android 16 is needed for the public `SSLSockets.exportKeyingMaterial`.
- Chrome keeps a link in the browser when it leads to the host of the current page and no new app handles it
  ("Same host, no new resolvers" in ExternalNavigationHandler), also typed addresses, bookmarks, Back and form submits.
  Nothing can change that; the About text says so. Checked with Chrome 159.
- Whole hosts are covered, but many apps accept only some paths. For the rest the link goes to the browser with a short
  message, so it does not look as if the link was missed.
- A domain an app owns but the catalog lacks goes straight to that app without a question (found with Discord:
  discord.gift). The catalog leaves out sign-in and payment hosts, banks, device-pairing and government apps on purpose: a question
  in the middle of a sign-in could break it.
  A new build with new domains needs setup again (in the app, or `pm set-app-links --package PKG 2 all`).
- Amazon's app turns its web link handler off by itself while it runs. Shop links then go through its own scheme
  (`Rules.forms`); short links (amzn.to, amzn.eu, a.co) cannot, so they open in the browser with a message.
- "Add apps" (`Extension.java`, `Apk.java`, not in the Google Play bundle): Android takes hosts only from an installed manifest,
  so the app writes a second package `PKG.more` on the phone (binary manifest, zip, v2 signature with a Keystore key), installs
  it with `pm install` and approves it through its own adb. Its only code (`more/Open.java`) passes the link on. Hosts come from
  DomainVerificationManager; sign-in and payment hosts and google.com are left out. Applying the list again reads them anew.
- "Chrome" in the dialog opens a new tab; Back returns to the page with the link. From Incognito it opens a normal tab.
- Permissions: INTERNET (only 127.0.0.1) and POST_NOTIFICATIONS (the pairing code), both only for automatic setup.

Signing keys are created in `~/.android` on the first build: `hyperlinkfork.keystore` for APKs, `hyperlinkfork-upload.keystore`
for the bundle. An APK you build yourself has another signature than the released one.

## Tested

- Android 16 emulator, Chrome 133: all three kinds of setup, wrong code, no pairing window, update with new domains, app
  installed later, switches, reboot.
- OnePlus 10 Pro, Android 16, Chrome 159: links tapped in Chrome, "Add apps" with one app and with all (904 domains), its
  switch, removing them.
- Not tested: "Add apps" before the first pairing, and with Wireless debugging off.

## License

GPL-3.0-only. Not affiliated with the listed apps; their names belong to their owners.
