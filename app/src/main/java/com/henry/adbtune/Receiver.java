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
                Notif.show(app, "Closing apps…");
                PendingResult pending = goAsync();
                app.background.execute(() -> {
                    try {
                        app.adb.retryNow();
                        String out = app.core.close(null).out;
                        Notif.show(app, out);
                        new android.os.Handler(android.os.Looper.getMainLooper()).post(() ->
                                android.widget.Toast.makeText(app, out, android.widget.Toast.LENGTH_LONG).show());
                    } catch (Exception e) {
                        Notif.show(app, "Failed: " + e.getMessage());
                    } finally {
                        pending.finish();
                    }
                });
                break;
            }
            case PAIR: {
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
