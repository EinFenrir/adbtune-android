package com.henry.adbtune;

import java.net.InetAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.muntashirakon.adb.android.AdbMdns;

final class Pairing {
    static void pair(App app, String code) {
        AppLog.i("Pairing.pair started");
        Notif.pairing(app, "Pairing\u2026 keep the box open.");
        app.actions.execute(() -> {
            if (!code.matches("\\d{6}")) {
                AppLog.w("Pairing: invalid code length=" + code.length());
                Notif.pairing(app, "Code must be 6 digits. Try again.");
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
                    AppLog.w("Pairing: mDNS pairing box not found");
                    Notif.pairing(app, "Pairing box not found. Try again.");
                    return;
                }
                AppLog.i("Pairing: found " + host[0] + ":" + port[0]);
                app.adb.pair(host[0], port[0], code);
                Thread.sleep(1000);
                String error = app.grantAll();
                AppLog.i("Pairing: grantAll error=" + error);
                Notif.pairing(app, error == null ? "Done. adbtune is ready." : "Paired, but: " + error);
            } catch (Throwable e) {
                AppLog.e("Pairing failed", e);
                Notif.pairing(app, "Pairing failed (" + e.getClass().getSimpleName() + ").");
            } finally {
                mdns.stop();
            }
        });
    }
}
