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
        try {
            c.startForegroundService(new Intent(c, Keep.class));
        } catch (Exception e) {
            try {
                c.startService(new Intent(c, Keep.class));
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            Notification n = Notif.build(this, null);
            if (Build.VERSION.SDK_INT >= 34)
                startForeground(Notif.MAIN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(Notif.MAIN, n);
        } catch (Exception e) {
            stopSelf();
        }
        if (App.it != null) App.it.connect();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
