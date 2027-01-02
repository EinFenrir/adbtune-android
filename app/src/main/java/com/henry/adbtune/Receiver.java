package com.henry.adbtune;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import java.util.concurrent.atomic.AtomicBoolean;

public class Receiver extends BroadcastReceiver {
    static final String CLOSE_ALL = "com.henry.adbtune.CLOSE_ALL";
    static final String PAIR = "com.henry.adbtune.PAIR";
    static final String REPOST = "com.henry.adbtune.REPOST";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? "null" : String.valueOf(intent.getAction());
        App app = App.it;
        if (app == null) {
            AppLog.w("Receiver.onReceive(" + action + "): App.it is null");
            return;
        }
        AppLog.d("Receiver.onReceive action=" + action);
        Keep.start(app);
        switch (action) {
            case CLOSE_ALL: {
                app.core.begin();
                Notif.show(app, "Closing apps\u2026");
                PendingResult pending = goAsync();
                AtomicBoolean finished = new AtomicBoolean(false);
                Handler main = new Handler(Looper.getMainLooper());
                Runnable finish = () -> {
                    if (finished.compareAndSet(false, true)) {
                        try {
                            pending.finish();
                        } catch (IllegalStateException ignored) {
                        }
                    }
                };
                main.postDelayed(finish, 9000L);
                long t0 = SystemClock.elapsedRealtime();
                app.actions.execute(() -> {
                    String result;
                    try {
                        app.adb.retryNow();
                        Core.Result r = app.core.close(null);
                        long elapsed = SystemClock.elapsedRealtime() - t0;
                        // Only retry quickly on a connection error, never run a full 60s close loop twice inside goAsync.
                        if (r.code != 0 && elapsed < 8000L
                                && (r.out.contains("Not connected") || r.out.contains("connection dropped"))) {
                            AppLog.w("Receiver.CLOSE_ALL: quick retry after " + elapsed + "ms: " + r.out);
                            app.adb.retryNow();
                            r = app.core.close(null);
                        }
                        result = r.out;
                    } catch (Throwable e) {
                        AppLog.e("Receiver.CLOSE_ALL failed", e);
                        result = "Failed: " + e.getMessage();
                    } finally {
                        app.core.end();
                    }
                    Notif.show(app, result);
                    String summary = result.split("\n", 2)[0];
                    main.post(() -> {
                        main.removeCallbacks(finish);
                        try {
                            Toast.makeText(app, summary, Toast.LENGTH_LONG).show();
                        } finally {
                            finish.run();
                        }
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
                Listener.requestRebindIfEnabled(app);
                Notif.show(app, null);
                app.connect();
                break;
            default:   // boot finished, or the app was updated
                Listener.requestRebindIfEnabled(app);
                Notif.show(app, null);
                app.connect();
        }
    }
}
