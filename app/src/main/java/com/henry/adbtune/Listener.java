package com.henry.adbtune;

import android.service.notification.NotificationListenerService;

/**
 * Reads no notifications. It is here because Android keeps an enabled listener
 * running and reconnects it, which also brings the rest of the app back.
 */
public class Listener extends NotificationListenerService {
    static Listener bound;

    @Override
    public void onListenerConnected() {
        bound = this;
        Notif.show(this, null);
        App.it.connect();
    }

    @Override
    public void onListenerDisconnected() {
        bound = null;
    }
}
