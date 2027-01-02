package com.henry.adbtune;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

public class Receiver extends BroadcastReceiver {
    static final String CLOSE_ALL = "com.henry.adbtune.CLOSE_ALL";
    static final String PAIR = "com.henry.adbtune.PAIR";
    static final String REPOST = "com.henry.adbtune.REPOST";

    @Override
    public void onReceive(Context context, Intent intent) {
        App app = App.it;
        String action = String.valueOf(intent.getAction());
        switch (action) {
            case CLOSE_ALL: {
                app.core.begin();
                Notif.show(app, "Closing apps…");
                PendingResult pending = goAsync();
                app.background.execute(() -> {
                    String out;
                    try {
                        app.adb.retryNow();
                        // After a self-close the connection has to be found again first, so say so.
                        if (!app.adb.isConnected()) Notif.show(app, "Connecting…");
                        // A toast is drawn underneath the notification panel, so close the panel first.
                        app.adb.sh("cmd statusbar collapse", 10);
                        Notif.show(app, "Closing apps…");
                        out = app.core.close(null).out;
                    } catch (Exception e) {
                        out = "Failed: " + e.getMessage();
                    }
                    String result = out;
                    Notif.show(app, result);
                    new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                        android.widget.Toast.makeText(app, result, android.widget.Toast.LENGTH_LONG).show();
                        app.core.end();
                        pending.finish();
                    });
                });
                break;
            }
            case PAIR: {
                app.core.touch();
                Bundle input = RemoteInput.getResultsFromIntent(intent);
                if (input != null) Pairing.pair(app, String.valueOf(input.getCharSequence(Notif.KEY_CODE)).trim());
                break;
            }
            case REPOST:
                Notif.show(app, null);
                break;
            default:   // boot finished, or the app was updated
                Notif.show(app, null);
                app.connect();
        }
    }
}
