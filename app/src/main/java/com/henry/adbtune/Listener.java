package com.henry.adbtune;

import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;

/**
 * Reads no notifications. It is here because Android keeps an enabled listener running and
 * starts the app again when its process dies, which also keeps the notification and PC page alive.
 */
public class Listener extends NotificationListenerService {
    static void requestRebindIfEnabled(Context c) {
        try {
            String enabled = Settings.Secure.getString(c.getContentResolver(), "enabled_notification_listeners");
            if (enabled != null && enabled.contains(c.getPackageName() + "/")) {
                requestRebind(new ComponentName(c, Listener.class));
                AppLog.d("Listener.requestRebindIfEnabled: requested");
            }
        } catch (Throwable e) {
            AppLog.w("Listener.requestRebindIfEnabled failed: " + e.getMessage());
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        AppLog.i("Listener.onCreate pid=" + android.os.Process.myPid());
    }

    @Override
    public void onListenerConnected() {
        AppLog.i("Listener.onListenerConnected pid=" + android.os.Process.myPid());
        Notif.show(this, null);
        Keep.start(this);
        if (App.it != null) App.it.connect();
    }

    @Override
    public void onListenerDisconnected() {
        AppLog.w("Listener.onListenerDisconnected pid=" + android.os.Process.myPid());
        try {
            requestRebind(new ComponentName(this, Listener.class));
            AppLog.d("Listener.onListenerDisconnected: requestRebind sent");
        } catch (Throwable e) {
            AppLog.e("Listener.onListenerDisconnected: requestRebind failed", e);
        }
    }

    @Override
    public void onDestroy() {
        AppLog.w("Listener.onDestroy pid=" + android.os.Process.myPid());
        super.onDestroy();
    }
}
