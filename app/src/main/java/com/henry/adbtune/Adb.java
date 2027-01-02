package com.henry.adbtune;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.sun.security.x509.*;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Date;
import java.util.Random;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbAuthenticationFailedException;
import io.github.muntashirakon.adb.AdbStream;

/** The app's own ADB connection to this phone's Wireless debugging or loopback port 5555. */
public class Adb extends AbsAdbConnectionManager {
    private static final Pattern RC_PATTERN = Pattern.compile("(\\d+)");
    private static final long RETRY_COOLDOWN_MS = 5000L;

    private final Context context;
    private final PrivateKey key;
    private final Certificate cert;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Object connectLock = new Object();
    // Strictly serialize shell streams to prevent overlapping-stream hangs on 127.0.0.1:5555.
    private final Semaphore shellSlots = new Semaphore(1, true);
    private final AtomicLong connGen = new AtomicLong(0);
    private final AtomicInteger consecutiveTimeouts = new AtomicInteger(0);
    private volatile long failedAt;
    private volatile String lastError = "";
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

    String lastError() { return lastError; }

    /** Turns Wireless debugging on, if we have been given the permission to. */
    boolean enableWirelessDebugging() {
        try {
            int val = Settings.Global.getInt(context.getContentResolver(), "adb_wifi_enabled", 0);
            if (val != 1) {
                Settings.Global.putInt(context.getContentResolver(), "adb_wifi_enabled", 1);
                AppLog.i("Adb: enabled adb_wifi_enabled (was 0)");
                Thread.sleep(1500);
            }
            return true;
        } catch (SecurityException e) {
            AppLog.w("Adb: cannot enable wireless debugging (no WRITE_SECURE_SETTINGS)");
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean portOpen(int port) {
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), 300);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private boolean onWifi() {
        ConnectivityManager cm = context.getSystemService(ConnectivityManager.class);
        if (cm == null) return false;
        Network n = cm.getActiveNetwork();
        NetworkCapabilities caps = n == null ? null : cm.getNetworkCapabilities(n);
        return caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET));
    }

    private void connected(String via) {
        long gen = connGen.incrementAndGet();
        consecutiveTimeouts.set(0);
        failedAt = 0;
        lastError = "";
        AppLog.i("Adb: connected via " + via + " (gen=" + gen + ")");
        if (onConnected != null) pool.execute(onConnected);
    }

    private void safeDisconnect(String reason) {
        try {
            disconnect();
        } catch (Exception e) {
            AppLog.w("Adb: disconnect(" + reason + ") error: " + e.getMessage());
        }
    }

    /** Only disconnects if nobody has already replaced the connection with a newer one. */
    private void disconnectIfSameGen(long expectedGen, String reason) {
        synchronized (connectLock) {
            if (connGen.get() != expectedGen) {
                AppLog.d("Adb: skipped stale disconnect (" + reason + "), gen moved " + expectedGen + "->" + connGen.get());
                return;
            }
            AppLog.w("Adb: disconnecting (gen=" + expectedGen + "): " + reason);
            connGen.incrementAndGet();
            consecutiveTimeouts.set(0);
            safeDisconnect(reason);
        }
    }

    private void closeStreamSoon(AdbStream st) {
        if (st == null) return;
        CountDownLatch done = new CountDownLatch(1);
        pool.execute(() -> {
            try {
                st.close();
            } catch (Exception ignored) {
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(400, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Returns null when connected, otherwise what is wrong.
     * Tries 127.0.0.1:5555 first, then Wireless debugging over Wi-Fi (mDNS).
     */
    String ensure() {
        if (isConnected()) return null;
        synchronized (connectLock) {
            if (isConnected()) return null;
            long now = SystemClock.elapsedRealtime();
            if (failedAt > 0 && now - failedAt < RETRY_COOLDOWN_MS) {
                return lastError;
            }
            long t0 = SystemClock.elapsedRealtime();
            boolean allowHint = false;
            boolean port5555Open = portOpen(5555);
            boolean wifi = onWifi();
            AppLog.d("Adb.ensure: start port5555=" + port5555Open + " wifi=" + wifi);

            // 1. adb tcpip 5555, reachable inside the phone without any network.
            if (port5555Open) {
                try {
                    safeDisconnect("pre-5555");
                    setThrowOnUnauthorised(false);
                    setTimeout(12, TimeUnit.SECONDS);
                    if (connect("127.0.0.1", 5555) || isConnected()) {
                        connected("127.0.0.1:5555 in " + (SystemClock.elapsedRealtime() - t0) + "ms");
                        return null;
                    }
                    allowHint = true;
                    AppLog.w("Adb.ensure: 5555 did not authorize in time");
                } catch (AdbAuthenticationFailedException e) {
                    allowHint = true;
                    AppLog.w("Adb.ensure: 5555 unauthorized (Allow prompt expected)");
                } catch (Exception e) {
                    AppLog.w("Adb.ensure: 5555 connect failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
                safeDisconnect("post-5555-fail");
            }

            // 2. Wireless debugging over Wi-Fi (mDNS). Skip if 5555 explicitly popped the Allow dialog.
            if (!allowHint && wifi) {
                try {
                    safeDisconnect("pre-tls");
                    setThrowOnUnauthorised(true);
                    setTimeout(8, TimeUnit.SECONDS);
                    enableWirelessDebugging();
                    if (connectTls(context, 6000) || isConnected()) {
                        connected("TLS mDNS in " + (SystemClock.elapsedRealtime() - t0) + "ms");
                        return null;
                    }
                    AppLog.w("Adb.ensure: connectTls returned false");
                } catch (Exception e) {
                    AppLog.w("Adb.ensure: TLS connect failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
                }
                safeDisconnect("post-tls-fail");
            }

            failedAt = SystemClock.elapsedRealtime();
            if (allowHint) lastError = "Tap Allow on the phone, then try again.";
            else if (!wifi) lastError = "Not connected. On mobile data, turn on port 5555 (adb tcpip 5555) first.";
            else lastError = "Not connected. Check Wireless debugging or pair again.";
            AppLog.w("Adb.ensure: failed in " + (SystemClock.elapsedRealtime() - t0) + "ms -> " + lastError);
            return lastError;
        }
    }

    void retryNow() {
        failedAt = 0;
    }

    private static String shortCmd(String cmd) {
        if (cmd == null) return "";
        String one = cmd.replace('\n', ' ').replace('\r', ' ');
        return one.length() > 90 ? one.substring(0, 90) + "..." : one;
    }

    Core.Result sh(String command, int seconds) {
        boolean acquired = false;
        try {
            acquired = shellSlots.tryAcquire(Math.max(6, seconds), TimeUnit.SECONDS);
            if (!acquired) {
                AppLog.w("Adb.sh: busy (no slot after " + Math.max(6, seconds) + "s): " + shortCmd(command));
                return new Core.Result(1, "ADB is busy. Try again in a moment.");
            }
            Core.Result r = shOnce(command, seconds, true);
            if (r == null) {
                // Stream failed to open on a stale connection; reconnect once and retry safely.
                retryNow();
                r = shOnce(command, seconds, false);
            }
            return r != null ? r : new Core.Result(1, "The connection dropped.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Core.Result(1, "Interrupted.");
        } finally {
            if (acquired) shellSlots.release();
        }
    }

    private Core.Result shOnce(String command, int seconds, boolean allowRetryOnOpenError) {
        String error = ensure();
        if (error != null) return new Core.Result(1, error);

        final long myGen = connGen.get();
        final long t0 = SystemClock.elapsedRealtime();
        final AtomicReference<AdbStream> streamRef = new AtomicReference<>();
        final AtomicBoolean opened = new AtomicBoolean(false);
        final AtomicBoolean openFailed = new AtomicBoolean(false);
        final AtomicBoolean aborted = new AtomicBoolean(false);

        Future<Core.Result> job = pool.submit(() -> {
            // The shell service gives no exit code, so print it ourselves.
            AdbStream stream;
            try {
                stream = openStream("shell:{ " + command + "\n} 2>&1; echo \"@@rc=$?\"");
                streamRef.set(stream);
                opened.set(true);
            } catch (Exception e) {
                openFailed.set(true);
                AppLog.w("Adb.sh: openStream failed (gen=" + myGen + "): " + e.getClass().getSimpleName() + ": " + e.getMessage());
                return new Core.Result(1, "The connection dropped.");
            }
            try (AdbStream s = stream) {
                ByteArrayOutputStream all = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                InputStream in = s.openInputStream();
                IOException readErr = null;
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) all.write(buf, 0, n);
                } catch (IOException closed) {
                    // Some phones end every shell stream with an IOException instead of EOF.
                    readErr = closed;
                }
                String out = new String(all.toByteArray(), StandardCharsets.UTF_8).replace("\r", "");
                int i = out.lastIndexOf("@@rc=");
                if (i < 0) {
                    if (readErr != null && !aborted.get()) {
                        AppLog.d("Adb.sh: truncated read (" + readErr.getClass().getSimpleName() + ") for " + shortCmd(command));
                    }
                    return new Core.Result(1, "The connection dropped.");
                }
                Matcher m = RC_PATTERN.matcher(out.substring(i + 5).trim());
                int rc = m.find() ? Integer.parseInt(m.group(1)) : 1;
                return new Core.Result(rc, out.substring(0, i).trim());
            } finally {
                streamRef.set(null);
            }
        });

        try {
            Core.Result r = job.get(Math.max(1, seconds), TimeUnit.SECONDS);
            long ms = SystemClock.elapsedRealtime() - t0;
            if (openFailed.get()) {
                disconnectIfSameGen(myGen, "openStream failed");
                return allowRetryOnOpenError ? null : r;
            }
            if (r.out.equals("The connection dropped.") && !isConnected()) {
                disconnectIfSameGen(myGen, "stream dropped without @@rc");
                return allowRetryOnOpenError ? null : r;
            }
            if (connGen.get() == myGen) consecutiveTimeouts.set(0);
            if (r.code != 0 || ms >= 1500) {
                AppLog.d("Adb.sh rc=" + r.code + " (" + ms + "ms): " + shortCmd(command)
                        + (r.code != 0 ? " -> " + shortCmd(r.out) : ""));
            }
            return r;
        } catch (TimeoutException e) {
            aborted.set(true);
            job.cancel(true);
            AdbStream st = streamRef.getAndSet(null);
            long ms = SystemClock.elapsedRealtime() - t0;
            closeStreamSoon(st);
            if (connGen.get() != myGen) {
                AppLog.d("Adb.sh stale timeout ignored (gen=" + myGen + "->" + connGen.get()
                        + ", " + ms + "ms): " + shortCmd(command));
                return new Core.Result(1, "timed out");
            }
            int n = consecutiveTimeouts.incrementAndGet();
            AppLog.w("Adb.sh timeout #" + n + " (" + ms + "ms, opened=" + opened.get()
                    + ", gen=" + myGen + "): " + shortCmd(command));
            if (!opened.get() || n >= 2) {
                disconnectIfSameGen(myGen, !opened.get() ? "openStream timed out" : "repeated command timeouts");
            }
            return new Core.Result(1, "timed out");
        } catch (Exception e) {
            aborted.set(true);
            job.cancel(true);
            AdbStream st = streamRef.getAndSet(null);
            closeStreamSoon(st);
            AppLog.w("Adb.sh error: " + e.getClass().getSimpleName() + ": " + e.getMessage() + " for " + shortCmd(command));
            disconnectIfSameGen(myGen, "shell exception");
            return new Core.Result(1, "The connection dropped.");
        }
    }
}
