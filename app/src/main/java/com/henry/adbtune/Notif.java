package com.henry.adbtune;

import android.app.*;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

final class Notif {
    static final int MAIN = 1;
    private static final int PAIR = 2;
    static final String KEY_CODE = "code";
    private static boolean channelsCreated;

    private static NotificationManager manager(Context c) {
        NotificationManager m = c.getSystemService(NotificationManager.class);
        if (!channelsCreated) {
            m.createNotificationChannel(new NotificationChannel("main", "adbtune", NotificationManager.IMPORTANCE_LOW));
            m.createNotificationChannel(new NotificationChannel("pair", "Pairing", NotificationManager.IMPORTANCE_HIGH));
            channelsCreated = true;
        }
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

    private static void saveText(Context c, String text) {
        if (text == null) {
            if (last == null && App.it != null) {
                String saved = App.it.prefs().getString("last", null);
                if (saved != null) {
                    int nl = saved.indexOf('\n');
                    if (nl >= 0) {
                        int failed = saved.indexOf("\nFailed:");
                        saved = saved.substring(0, nl) + (failed >= 0 ? saved.substring(failed) : "");
                    }
                }
                last = saved;
            }
            return;
        }
        last = text;
        if (App.it != null && !text.startsWith("Closing"))
            App.it.prefs().edit().putString("last", text).apply();
    }

    /** The permanent notification with the button, reused by the foreground service. */
    static Notification build(Context c, String text) {
        manager(c);
        saveText(c, text);
        int[] m = App.it == null ? new int[]{0, 0} : App.it.memory();
        String ram = "Free RAM: " + m[0] + " of " + m[1] + " MB";
        String raw = last == null ? "adbtune" : last;
        int nl = raw.indexOf('\n');
        String title = nl < 0 ? raw : raw.substring(0, nl);
        String detail = nl < 0 ? null : raw.substring(nl + 1);
        Notification.Action close = new Notification.Action.Builder(
                Icon.createWithResource(c, R.drawable.ic_stat), "Close all apps",
                action(c, Receiver.CLOSE_ALL, PendingIntent.FLAG_IMMUTABLE)).build();
        return new Notification.Builder(c, "main")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(title)
                .setContentText(ram)
                .setStyle(new Notification.BigTextStyle().bigText(detail == null ? ram : ram + "\n" + detail))
                .setContentIntent(open(c))
                .setDeleteIntent(action(c, Receiver.REPOST, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .addAction(close)
                .build();
    }

    /** The last result survives a restart. */
    static void show(Context c, String text) {
        try {
            manager(c).notify(MAIN, build(c, text));
        } catch (RuntimeException e) {
            AppLog.w("Notif.show failed: " + e.getMessage());
        }
    }

    /** A notification you can type the pairing code into without leaving Settings. */
    static void pairing(Context c, String text) {
        try {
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
        } catch (RuntimeException e) {
            AppLog.w("Notif.pairing failed: " + e.getMessage());
        }
    }
}
