package io.github.sspeaker.hyperlinkfork.more;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/** The only code of the extension HyperLinkFork builds on the phone: passes a link on to HyperLinkFork. */
public class Open extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri uri = getIntent().getData();
        getIntent().removeExtra(Intent.EXTRA_REFERRER);
        getIntent().removeExtra(Intent.EXTRA_REFERRER_NAME);
        Uri from = getReferrer();
        String caller = from != null && "android-app".equals(from.getScheme()) ? from.getHost() : null;
        if (uri != null) {
            String main = "io.github.sspeaker.hyperlinkfork";
            try { startActivity(new Intent(Intent.ACTION_VIEW, uri).setClassName(main, main + ".More").putExtra("from", caller)); }
            catch (RuntimeException gone) { // HyperLinkFork was removed: give the link back
                try { startActivity(new Intent(Intent.ACTION_VIEW, uri).setPackage(caller == null ? "com.android.chrome" : caller)); }
                catch (RuntimeException ignored) {}
            }
        }
        finish();
    }
}
