package com.henry.adbtune;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

public class Receiver extends BroadcastReceiver {
    static final String CLOSE_ALL = "com.henry.adbtune.CLOSE_ALL";
    static final String PAIR = "com.henry.adbtune.PAIR";
    static final String REPOST = "com.henry.adbtune.REPOST";

    @Override
    public void onReceive(Context context, Intent intent) {
        App app = App.it;
        Keep.start(app);
        String action = String.valueOf(intent.getAction());
        switch (action) {
            case CLOSE_ALL: {
                app.core.begin();
                Notif.show(app, "Closing apps…");
                PendingResult pending = goAsync();
                app.actions.execute(() -> {
                    String result;
                    try {
                        app.adb.retryNow();
                        Core.Result r = app.core.close(null);
                        if (r.code != 0) {   // the old connection may have died (e.g. Wi-Fi went away)
                            app.adb.retryNow();
                            r = app.core.close(null);
                        }
                        result = r.out;
                    } catch (Throwable e) {
                        result = "Failed: " + e.getMessage();
                    }
                    Notif.show(app, result);
                    // A toast shows one or two lines, so use only the summary line.
                    String summary = result.split("\n", 2)[0];
                    new Handler(Looper.getMainLooper()).post(() -> {
                        Toast.makeText(app, summary, Toast.LENGTH_LONG).show();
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
                app.connect();
                break;
            default:   // boot finished, or the app was updated
                Notif.show(app, null);
                app.connect();
        }
    }
}
