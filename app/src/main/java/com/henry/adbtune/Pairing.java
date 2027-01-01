package com.henry.adbtune;


import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.android.AdbMdns;

final class Pairing {
    static void pair(App app, String code) {
        Notif.pairing(app, "Pairing… keep the pairing box open.");
        app.background.execute(() -> {
            if (!code.matches("\\d{6}")) {
                Notif.pairing(app, "The code must be 6 digits. Try again.");
                return;
            }
            String[] host = new String[1];
            int[] port = {-1};
            CountDownLatch found = new CountDownLatch(1);
            AdbMdns mdns = new AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING, (InetAddress a, int p) -> {
                if (a != null && p > 0) {
                    host[0] = a.getHostAddress();
                    port[0] = p;
                    found.countDown();
                }
            });
            try {
                mdns.start();
                if (!found.await(10, TimeUnit.SECONDS)) {
                    Notif.pairing(app, "Pairing box not found. Keep \"Pair device with pairing code\" open and enter the code again.");
                    return;
                }
                app.adb.pair(host[0], port[0], code);
                Thread.sleep(1000);
                String error = app.grantAll();
                Notif.pairing(app, error == null ? "Done. adbtune is ready." : "Paired, but: " + error);
            } catch (Throwable e) {
                Notif.pairing(app, "Pairing failed (" + e.getClass().getSimpleName() + "). Check the code and try again.");
            } finally {
                mdns.stop();
            }
        });
    }
}
