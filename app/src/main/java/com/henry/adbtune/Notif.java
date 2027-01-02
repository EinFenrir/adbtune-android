package com.henry.adbtune;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

final class Notif {
    private static final int MAIN = 1, PAIR = 2;
    static final String KEY_CODE = "code";

    private static NotificationManager manager(Context c) {
        NotificationManager m = c.getSystemService(NotificationManager.class);
        m.createNotificationChannel(new NotificationChannel("main", "adbtune", NotificationManager.IMPORTANCE_LOW));
        m.createNotificationChannel(new NotificationChannel("pair", "Pairing", NotificationManager.IMPORTANCE_HIGH));
        return m;
    }

    private static PendingIntent action(Context c, String name, int flags) {
        return PendingIntent.getBroadcast(c, name.hashCode(),
                new Intent(c, Receiver.class).setAction(name), PendingIntent.FLAG_UPDATE_CURRENT | flags);
    }

    private static PendingIntent open(Context c) {
        return PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    }

    private static String last;

    /** The permanent notification with the button. */
    static void show(Context c, String text) {
        if (text != null) last = text;   // the last result stays as the title
        int[] m = App.it.memory();
        post(c, "Free RAM: " + m[0] + " of " + m[1] + " MB");
    }

    /** Left behind when the app closes itself. No RAM figure, because nothing would update it. */
    static void asleep(Context c) {
        post(c, "Closed to save RAM. Close all still works.");
    }

    private static void post(Context c, String ram) {
        String[] p = last == null ? new String[]{"adbtune"} : last.split("\\. |\n", 2);
        Notification.Action close = new Notification.Action.Builder(
                Icon.createWithResource(c, R.drawable.ic_stat), "Close all apps",
                action(c, Receiver.CLOSE_ALL, PendingIntent.FLAG_IMMUTABLE)).build();
        manager(c).notify(MAIN, new Notification.Builder(c, "main")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(p[0])
                .setContentText(ram)
                .setStyle(new Notification.BigTextStyle().bigText(p.length > 1 ? ram + "\n" + p[1] : ram))
                .setContentIntent(open(c))
                .setDeleteIntent(action(c, Receiver.REPOST, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(close)
                .build());
    }

    /** A notification you can type the pairing code into without leaving Settings. */
    static void pairing(Context c, String text) {
        RemoteInput input = new RemoteInput.Builder(KEY_CODE).setLabel("6-digit pairing code").build();
        Notification.Action reply = new Notification.Action.Builder(
                Icon.createWithResource(c, R.drawable.ic_stat), "Enter code",
                action(c, Receiver.PAIR, PendingIntent.FLAG_MUTABLE)).addRemoteInput(input).build();
        manager(c).notify(PAIR, new Notification.Builder(c, "pair")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Pair adbtune")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .addAction(reply)
                .build());
    }
}
