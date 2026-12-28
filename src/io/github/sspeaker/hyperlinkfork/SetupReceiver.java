package io.github.sspeaker.hyperlinkfork;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/**
 * Takes the pairing code from a notification. The system shows the code only while its own screen stays open,
 * so there is no way to type it inside the app.
 */
public class SetupReceiver extends BroadcastReceiver {
    private static final String CHANNEL = "setup", CODE = "code";

    @Override public void onReceive(Context c, Intent i) {
        Bundle input = RemoteInput.getResultsFromIntent(i);
        String code = input == null ? "" : String.valueOf(input.getCharSequence(CODE)).replaceAll("\\D", "");
        if (code.length() != 6) { ask(c, c.getString(R.string.code_six)); return; }
        show(c, c.getString(R.string.working), null, false);
        PendingResult result = goAsync();
        new Thread(() -> {
            try {
                Setup.pair(c, code);
                Setup.approve(c);
                if (Extension.waiting(c)) Extension.install(c);
                show(c, c.getString(R.string.setup_done), c.getString(R.string.setup_done_text), false);
            } catch (Exception e) {
                Log.w("HyperLinkFork", "setup", e);
                ask(c, reason(c, e));
            } finally { result.finish(); }
        }).start();
    }

    static String reason(Context c, Exception e) {
        return e instanceof Adb.WrongCode ? c.getString(R.string.code_wrong)
                : e instanceof Setup.NotFound ? c.getString(R.string.setup_not_found) : c.getString(R.string.setup_failed, e.getMessage());
    }

    static void ask(Context c, String text) { show(c, c.getString(R.string.code_title), text, true); }

    static void cancel(Context c) { c.getSystemService(NotificationManager.class).cancel(1); }

    private static void show(Context c, String title, String text, boolean code) {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, c.getString(R.string.setup_channel), NotificationManager.IMPORTANCE_HIGH));
        Notification.Builder b = new Notification.Builder(c, CHANNEL).setSmallIcon(R.drawable.fork).setColor(c.getColor(R.color.icon))
                .setContentTitle(title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text)).setAutoCancel(!code)
                .setContentIntent(PendingIntent.getActivity(c, 0, new Intent(c, code ? SetupActivity.class : MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE));
        if (code) b.addAction(new Notification.Action.Builder(null, c.getString(R.string.code_enter),
                PendingIntent.getBroadcast(c, 0, new Intent(c, SetupReceiver.class), PendingIntent.FLAG_MUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .addRemoteInput(new RemoteInput.Builder(CODE).setLabel(c.getString(R.string.code_hint)).build()).build());
        manager.notify(1, b.build());
    }
}
