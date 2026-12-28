package io.github.sspeaker.hyperlinkfork;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Puts the switches back after a reinstall. Only adb can call it (see android:permission in the manifest). */
public class RestoreReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {
        String off = i.getStringExtra("off");
        if (off == null) return;
        var aliases = Rules.aliases(c);
        for (String pkg : off.split(",")) if (aliases.containsKey(pkg)) Rules.setAsks(c, aliases.get(pkg), false);
        setResultData("restored");
    }
}
