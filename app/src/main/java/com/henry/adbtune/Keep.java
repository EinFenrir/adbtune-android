package com.henry.adbtune;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps the process (web page and notification) alive. The same notification is also the
 * foreground-service notification. Android restarts it if the app resets itself when idle.
 */
public class Keep extends Service {
    static void start(Context c) {
        if (c == null) return;
        try {
            c.startForegroundService(new Intent(c, Keep.class));
        } catch (Exception e) {
            AppLog.w("Keep.start: startForegroundService failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            try {
                c.startService(new Intent(c, Keep.class));
                AppLog.d("Keep.start: startService fallback succeeded");
            } catch (Exception e2) {
                AppLog.e("Keep.start: fallback startService failed: " + e2.getClass().getSimpleName() + ": " + e2.getMessage());
            }
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.i("Keep.onCreate pid=" + android.os.Process.myPid());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        AppLog.d("Keep.onStartCommand startId=" + startId + " flags=" + flags
                + " intent=" + (intent == null ? "null(STICKY)" : intent.getAction()));
        try {
            Notification n = Notif.build(this, null);
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(Notif.MAIN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(Notif.MAIN, n);
        } catch (Exception e) {
            AppLog.e("Keep.onStartCommand: startForeground failed, stopping self", e);
            stopSelf();
        }
        if (App.it != null) App.it.connect();
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        AppLog.w("Keep.onTaskRemoved");
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        AppLog.w("Keep.onDestroy pid=" + android.os.Process.myPid());
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
