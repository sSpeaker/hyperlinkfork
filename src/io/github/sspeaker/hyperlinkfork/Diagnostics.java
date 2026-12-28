package io.github.sspeaker.hyperlinkfork;

import android.content.Context;

import java.io.IOException;
import java.security.GeneralSecurityException;

/** Only in builds made with "apk --diag": reads, never changes, what Android knows about recent links. */
final class Diagnostics {
    private Diagnostics() {}

    static String run(Context c) throws IOException, GeneralSecurityException, InterruptedException {
        String self = c.getPackageName(), apps = self + "|com.android.chrome|com.google.android.youtube|com.android.vending";
        String url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ", query = " --brief -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -c android.intent.category.DEFAULT -d '" + url + "'";
        return Setup.shell(c, String.join("; ",
                "date", "getprop ro.product.model", "getprop ro.build.display.id",
                "for p in " + self + " com.google.android.youtube com.android.chrome; do echo \"== $p\"; dumpsys package $p | grep -E 'versionName|firstInstallTime|lastUpdateTime|enabled=|disabledComponents' | sort -u; done",
                "echo '== links'", "pm get-app-links " + self + " | grep -E 'ID:|youtu'", "pm get-app-links com.google.android.youtube",
                "echo '== who opens'", "cmd package query-activities" + query, "cmd package resolve-activity" + query,
                "echo '== activities'", "dumpsys usagestats | grep -E 'ACTIVITY_(RESUMED|STOPPED|PAUSED)' | grep -E '" + apps + "' | sed -E 's/ (instanceId|taskRoot[A-Za-z]*|flags)=[^ ]*//g' | sort -u | tail -n 250",
                "echo '== starts'", "logcat -d -b system,main -v time -s ActivityTaskManager:I HyperLinkFork:V cr_UrlHandler:V | grep -E 'youtu|HyperLinkFork|" + self + "' | tail -n 120"));
    }
}
