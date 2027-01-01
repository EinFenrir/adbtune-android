package com.henry.adbtune;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.sun.security.x509.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Date;
import java.util.Random;
import java.util.concurrent.*;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbStream;

/** The app's own ADB connection to this phone's Wireless debugging. */
public class Adb extends AbsAdbConnectionManager {
    private final Context context;
    private final PrivateKey key;
    private final Certificate cert;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private long failedAt;
    private String lastError = "";
    /** Runs once after each new connection. */
    Runnable onConnected;

    Adb(Context context) throws Exception {
        this.context = context;
        setApi(Build.VERSION.SDK_INT);
        setTimeout(10, TimeUnit.SECONDS);
        setThrowOnUnauthorised(true);
        File keyFile = new File(context.getFilesDir(), "adb.key");
        File certFile = new File(context.getFilesDir(), "adb.cert");
        if (keyFile.exists() && certFile.exists()) {
            key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(keyFile.toPath())));
            try (InputStream in = new FileInputStream(certFile)) {
                cert = CertificateFactory.getInstance("X.509").generateCertificate(in);
            }
        } else {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair pair = g.generateKeyPair();
            key = pair.getPrivate();
            cert = certificate(pair);
            Files.write(keyFile.toPath(), key.getEncoded());
            Files.write(certFile.toPath(), cert.getEncoded());
        }
    }

    private static Certificate certificate(KeyPair pair) throws Exception {
        String algorithm = "SHA512withRSA";
        Date from = new Date(), to = new Date(System.currentTimeMillis() + 30L * 365 * 86400000);
        CertificateExtensions ext = new CertificateExtensions();
        ext.set("SubjectKeyIdentifier", new SubjectKeyIdentifierExtension(new KeyIdentifier(pair.getPublic()).getIdentifier()));
        ext.set("PrivateKeyUsage", new PrivateKeyUsageExtension(from, to));
        X500Name name = new X500Name("CN=adbtune");
        X509CertInfo info = new X509CertInfo();
        info.set("version", new CertificateVersion(2));
        info.set("serialNumber", new CertificateSerialNumber(new Random().nextInt() & Integer.MAX_VALUE));
        info.set("algorithmID", new CertificateAlgorithmId(AlgorithmId.get(algorithm)));
        info.set("subject", new CertificateSubjectName(name));
        info.set("key", new CertificateX509Key(pair.getPublic()));
        info.set("validity", new CertificateValidity(from, to));
        info.set("issuer", new CertificateIssuerName(name));
        info.set("extensions", ext);
        X509CertImpl c = new X509CertImpl(info);
        c.sign(pair.getPrivate(), algorithm);
        return c;
    }

    @Override protected PrivateKey getPrivateKey() { return key; }
    @Override protected Certificate getCertificate() { return cert; }
    @Override protected String getDeviceName() { return "adbtune"; }

    /** Turns Wireless debugging on, if we have been given the permission to. */
    boolean enableWirelessDebugging() {
        try {
            if (Settings.Global.getInt(context.getContentResolver(), "adb_wifi_enabled", 0) != 1) {
                Settings.Global.putInt(context.getContentResolver(), "adb_wifi_enabled", 1);
                Thread.sleep(1500);
            }
            return true;
        } catch (SecurityException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Returns null when connected, otherwise what is wrong. */
    synchronized String ensure() {
        if (isConnected()) return null;
        // The page asks every second; don't retry that often.
        if (System.currentTimeMillis() - failedAt < 5000) return lastError;
        try {
            enableWirelessDebugging();
            disconnect();
            if (!connectTls(context, 8000) && !isConnected()) throw new IOException("connection refused");
        } catch (Exception e) {
            failedAt = System.currentTimeMillis();
            lastError = "Not connected. Check Wi-Fi and Wireless debugging, or pair again under Setup. ("
                    + e.getClass().getSimpleName() + ")";
            return lastError;
        }
        if (onConnected != null) pool.execute(onConnected);
        return null;
    }

    void retryNow() { failedAt = 0; }

    Core.Result sh(String command, int seconds) {
        String error = ensure();
        if (error != null) return new Core.Result(1, error);
        Future<Core.Result> job = pool.submit(() -> {
            // The shell service gives no exit code, so print it ourselves.
            try (AdbStream stream = openStream("shell:{ " + command + "\n} 2>&1; echo \"@@rc=$?\"")) {
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                InputStream in = stream.openInputStream();
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) all.write(buf, 0, n);
                } catch (IOException closed) {
                    // some phones end the stream with an error instead of EOF
                }
                String out = new String(all.toByteArray(), StandardCharsets.UTF_8).replace("\r", "");
                int i = out.lastIndexOf("@@rc=");
                if (i < 0) return new Core.Result(1, "The connection dropped.");
                return new Core.Result(Integer.parseInt(out.substring(i + 5).trim()), out.substring(0, i).trim());
            }
        });
        try {
            return job.get(seconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            job.cancel(true);
            try {
                disconnect();
            } catch (IOException ignored) {
            }
            return new Core.Result(1, e instanceof TimeoutException ? "timed out" : "The connection dropped.");
        }
    }
}
