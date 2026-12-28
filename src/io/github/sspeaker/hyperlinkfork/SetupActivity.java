package io.github.sspeaker.hyperlinkfork;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.TextView;

/** Two ways to let HyperLinkFork receive links: automatic, through Wireless debugging of this phone, or by hand. */
public class SetupActivity extends Activity {
    private TextView status;
    private Button again;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.setup);
        setActionBar(findViewById(R.id.toolbar));
        getActionBar().setDisplayHomeAsUpEnabled(true);
        findViewById(R.id.root).setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, 0);
            findViewById(R.id.steps).setPadding(0, 0, 0, bars.bottom);
            return WindowInsets.CONSUMED;
        });
        status = findViewById(R.id.status);
        again = findViewById(R.id.again);
        again.setOnClickListener(v -> approve());
        findViewById(R.id.notify).setOnClickListener(v -> requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 1));
        findViewById(R.id.developer).setOnClickListener(v -> open(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)));
        findViewById(R.id.wireless).setOnClickListener(v -> {
            SetupReceiver.ask(this, getString(R.string.code_text));
            // The extras make the system settings scroll to the switch and highlight it; without support they are ignored.
            Bundle args = new Bundle();
            args.putString(":settings:fragment_args_key", "toggle_adb_wireless");
            open(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
                    .putExtra(":settings:show_fragment_args", args).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
        });
        findViewById(R.id.allow).setOnClickListener(v ->
                open(new Intent(Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS, Uri.fromParts("package", getPackageName(), null))));
        ((TextView) findViewById(R.id.command)).setText("adb shell pm set-app-links --package " + getPackageName() + " 2 all");
    }

    @Override protected void onResume() { super.onResume(); update(); }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        // After two refusals Android stops asking; then only its settings screen can allow it.
        if (!notifications() && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))
            open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        update();
    }

    private boolean notifications() { return getSystemService(NotificationManager.class).areNotificationsEnabled(); }

    private void update() {
        boolean adding = Extension.waiting(this) && !Setup.paired(this), done = Rules.approved(this) && !adding, automatic = Setup.available() && !done, notify = notifications();
        boolean developer = Settings.Global.getInt(getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) != 0;
        status.setText(done ? R.string.setup_is_done : adding ? R.string.pair_to_add : Setup.available() ? R.string.setup_intro : R.string.setup_intro_old);
        findViewById(R.id.automatic).setVisibility(automatic ? View.VISIBLE : View.GONE);
        findViewById(R.id.manual).setVisibility(Rules.approved(this) ? View.GONE : View.VISIBLE);
        again.setVisibility(automatic && Setup.paired(this) ? View.VISIBLE : View.GONE);
        again.setEnabled(true);
        step(R.id.notify_text, R.string.step_notify, R.id.notify, notify);
        step(R.id.developer_text, R.string.step_developer, R.id.developer, developer);
        View wireless = findViewById(R.id.wireless);
        wireless.setEnabled(notify && developer);
        wireless.setAlpha(wireless.isEnabled() ? 1 : .4f);
    }

    private void step(int text, int string, int button, boolean done) {
        ((TextView) findViewById(text)).setText(done ? "\u2713 " + getString(string) : getString(string));
        findViewById(button).setVisibility(done ? View.GONE : View.VISIBLE);
    }

    /** Paired before, for example ahead of an update: no code needed. */
    private void approve() {
        again.setEnabled(false);
        status.setText(R.string.working);
        new Thread(() -> {
            String problem = null;
            try { Setup.approve(getApplicationContext()); } catch (Setup.NotFound e) { problem = getString(R.string.setup_off); } catch (Exception e) { problem = SetupReceiver.reason(this, e); }
            String text = problem;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                update();
                if (text != null) status.setText(text); else SetupReceiver.cancel(this);
            });
        }).start();
    }

    private void open(Intent i) {
        try { startActivity(i); } catch (ActivityNotFoundException e) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
    }

    @Override public boolean onNavigateUp() { finish(); return true; }
}
