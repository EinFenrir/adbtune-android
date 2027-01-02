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
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.muntashirakon.adb.AbsAdbConnectionManager;
import io.github.muntashirakon.adb.AdbAuthenticationFailedException;
import io.github.muntashirakon.adb.AdbStream;

/** The app's own ADB connection to this phone's Wireless debugging or loopback port 5555. */
public class Adb extends AbsAdbConnectionManager {
    private static final Pattern RC_PATTERN = Pattern.compile("(\\d+)");
    private static final long RETRY_COOLDOWN_MS = 5000L;
    private static final AtomicLong CMD_SEQ = new AtomicLong(1);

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

    private void closeStreamAsync(AdbStream st, long waitMs) {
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
        if (waitMs > 0) {
            try {
                done.await(waitMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    Core.Result sh(String command, int seconds) {
        return sh(command, seconds, seconds, 0, null);
    }

    Core.Result sh(String command, int seconds, int idleSeconds, int retries, Consumer<String> onLine) {
        boolean acquired = false;
        long waitSec = Math.max(6, Math.min(seconds, Math.max(idleSeconds, 6) + 2));
        try {
            acquired = shellSlots.tryAcquire(waitSec, TimeUnit.SECONDS);
            if (!acquired) {
                AppLog.w("Adb.sh: busy (no slot after " + waitSec + "s): " + shortCmd(command));
                return new Core.Result(1, "ADB is busy. Try again in a moment.");
            }
            Core.Result last = null;
            for (int attempt = 0; attempt <= retries; attempt++) {
                boolean canRetry = attempt < retries;
                Core.Result r = shOnce(command, seconds, idleSeconds, onLine, attempt == 0);
                if (r == null) {
                    // openStream failed or connection dropped; reconnect once immediately and retry safely.
                    retryNow();
                    r = shOnce(command, seconds, idleSeconds, onLine, false);
                    if (r == null) r = new Core.Result(1, "The connection dropped.");
                }
                last = r;
                if (r.code == 0 || !canRetry) return r;
                if (!r.out.equals("timed out") && !r.out.equals("The connection dropped.")) return r;
                AppLog.d("Adb.sh: retrying (" + (attempt + 1) + "/" + retries + ") for " + shortCmd(command));
                retryNow();
            }
            return last != null ? last : new Core.Result(1, "The connection dropped.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Core.Result(1, "Interrupted.");
        } finally {
            if (acquired) shellSlots.release();
        }
    }

    private Core.Result shOnce(String command, int seconds, int idleSeconds,
                               Consumer<String> onLine, boolean allowRetryOnOpenError) {
        String error = ensure();
        if (error != null) return new Core.Result(1, error);

        final long myGen = connGen.get();
        final long t0 = SystemClock.elapsedRealtime();
        final String marker = "@@rc" + Long.toHexString(CMD_SEQ.incrementAndGet()) + "=";
        final Pattern sentinel = Pattern.compile("(?:^|\\n)" + Pattern.quote(marker) + "(\\d+)@@");

        final AtomicReference<AdbStream> streamRef = new AtomicReference<>();
        final AtomicBoolean opened = new AtomicBoolean(false);
        final AtomicBoolean openFailed = new AtomicBoolean(false);
        final AtomicBoolean aborted = new AtomicBoolean(false);
        final AtomicLong lastByteAt = new AtomicLong(t0);
        final AtomicInteger byteCount = new AtomicInteger(0);
        final Object bufLock = new Object();
        final ByteArrayOutputStream all = new ByteArrayOutputStream();

        Future<Core.Result> job = pool.submit(() -> {
            AdbStream stream;
            try {
                // Save $? before echo so echo does not overwrite it; close stdin with </dev/null.
                stream = openStream("shell:{ " + command + "\n} </dev/null 2>&1; _at_rc=$?; echo; echo \""
                        + marker + "$_at_rc@@\"");
                streamRef.set(stream);
                opened.set(true);
                lastByteAt.set(SystemClock.elapsedRealtime());
            } catch (Exception e) {
                openFailed.set(true);
                AppLog.w("Adb.sh: openStream failed (gen=" + myGen + "): " + e.getClass().getSimpleName() + ": " + e.getMessage());
                return new Core.Result(1, "The connection dropped.");
            }
            try {
                byte[] buf = new byte[8192];
                InputStream in = stream.openInputStream();
                IOException readErr = null;
                int lineStart = 0;
                try {
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (n == 0) continue;
                        lastByteAt.set(SystemClock.elapsedRealtime());
                        byteCount.addAndGet(n);
                        byte[] data;
                        synchronized (bufLock) {
                            all.write(buf, 0, n);
                            data = all.toByteArray();
                        }
                        if (onLine != null) {
                            for (int i = lineStart; i < data.length; i++) {
                                if (data[i] == '\n') {
                                    String line = new String(data, lineStart, i - lineStart, StandardCharsets.UTF_8)
                                            .replace("\r", "");
                                    lineStart = i + 1;
                                    if (!line.isEmpty() && !line.startsWith(marker)) {
                                        try {
                                            onLine.accept(line);
                                        } catch (Exception ignored) {
                                        }
                                    }
                                }
                            }
                        }
                        String full = new String(data, StandardCharsets.UTF_8).replace("\r", "");
                        Matcher m = sentinel.matcher(full);
                        if (m.find()) {
                            int rc = Integer.parseInt(m.group(1));
                            return new Core.Result(rc, full.substring(0, m.start()).trim());
                        }
                    }
                } catch (IOException closed) {
                    // Some phones end every shell stream with an IOException instead of EOF.
                    readErr = closed;
                }
                String full;
                synchronized (bufLock) {
                    full = new String(all.toByteArray(), StandardCharsets.UTF_8).replace("\r", "");
                }
                Matcher m = sentinel.matcher(full);
                if (!m.find()) {
                    if (readErr != null && !aborted.get()) {
                        AppLog.d("Adb.sh: truncated read (" + readErr.getClass().getSimpleName()
                                + ", bytes=" + byteCount.get() + ") for " + shortCmd(command));
                    }
                    return new Core.Result(1, "The connection dropped.");
                }
                int rc = Integer.parseInt(m.group(1));
                return new Core.Result(rc, full.substring(0, m.start()).trim());
            } finally {
                AdbStream st = streamRef.getAndSet(null);
                // Close asynchronously so a hung CLSE ack cannot stall a completed command.
                closeStreamAsync(st, 0);
            }
        });

        long deadline = t0 + Math.max(1, seconds) * 1000L;
        long idleMs = Math.max(1, idleSeconds) * 1000L;
        try {
            Core.Result r;
            while (true) {
                try {
                    r = job.get(250, TimeUnit.MILLISECONDS);
                    break;
                } catch (TimeoutException tick) {
                    long now = SystemClock.elapsedRealtime();
                    if (now >= deadline || now - lastByteAt.get() >= idleMs) {
                        throw tick;
                    }
                }
            }
            long ms = SystemClock.elapsedRealtime() - t0;
            if (openFailed.get()) {
                disconnectIfSameGen(myGen, "openStream failed");
                return allowRetryOnOpenError ? null : r;
            }
            if (r.out.equals("The connection dropped.") && !isConnected()) {
                disconnectIfSameGen(myGen, "stream dropped without marker");
                return allowRetryOnOpenError ? null : r;
            }
            if (connGen.get() == myGen) consecutiveTimeouts.set(0);
            if (r.code != 0 || ms >= 1500) {
                AppLog.d("Adb.sh rc=" + r.code + " (" + ms + "ms, bytes=" + byteCount.get() + "): "
                        + shortCmd(command) + (r.code != 0 ? " -> " + shortCmd(r.out) : ""));
            }
            return r;
        } catch (TimeoutException e) {
            aborted.set(true);
            job.cancel(true);
            AdbStream st = streamRef.getAndSet(null);
            long now = SystemClock.elapsedRealtime();
            long ms = now - t0;
            long idleElapsed = now - lastByteAt.get();
            int bytes = byteCount.get();
            String tail;
            synchronized (bufLock) {
                String raw = new String(all.toByteArray(), StandardCharsets.UTF_8)
                        .replace('\r', ' ').replace('\n', ' ').trim();
                tail = raw.length() > 100 ? "..." + raw.substring(raw.length() - 100) : raw;
            }
            if (connGen.get() != myGen) {
                closeStreamAsync(st, 150);
                AppLog.d("Adb.sh stale stall ignored (gen=" + myGen + "->" + connGen.get()
                        + ", " + ms + "ms, bytes=" + bytes + "): " + shortCmd(command));
                return new Core.Result(1, "timed out");
            }
            int n = consecutiveTimeouts.incrementAndGet();
            AppLog.w("Adb.sh stall #" + n + " (idle=" + idleElapsed + "ms, total=" + ms
                    + "ms, opened=" + opened.get() + ", bytes=" + bytes
                    + ", gen=" + myGen + ", tail=\"" + tail + "\"): " + shortCmd(command));
            // Drop the socket immediately so the blocked read unblocks and retry gets a fresh 30ms connection.
            disconnectIfSameGen(myGen, !opened.get() ? "openStream stalled" : "shell stalled (bytes=" + bytes + ")");
            closeStreamAsync(st, 50);
            return new Core.Result(1, "timed out");
        } catch (Exception e) {
            aborted.set(true);
            job.cancel(true);
            AdbStream st = streamRef.getAndSet(null);
            AppLog.w("Adb.sh error: " + e.getClass().getSimpleName() + ": " + e.getMessage() + " for " + shortCmd(command));
            disconnectIfSameGen(myGen, "shell exception");
            closeStreamAsync(st, 50);
            return new Core.Result(1, "The connection dropped.");
        }
    }
}
