package com.henry.adbtune;

import android.service.notification.NotificationListenerService;

/**
 * Reads no notifications. It is here because Android keeps an enabled listener running and
 * starts the app again when its process dies, which also keeps the notification and PC page alive.
 */
public class Listener extends NotificationListenerService {
    @Override
    public void onListenerConnected() {
        Notif.show(this, null);
        Keep.start(this);
        App.it.connect();
    }
}
