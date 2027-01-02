package com.henry.adbtune;

import android.app.AlarmManager;
import android.app.AppOpsManager;
import android.app.Application;
import android.app.PendingIntent;
import android.app.admin.DevicePolicyManager;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.provider.Telephony;
import android.telecom.TelecomManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

public class App extends Application implements Core.Host {
    static final int PORT = 8765;
    static App it;

    final ExecutorService background = Executors.newSingleThreadExecutor();
    /** Actions (Close all, pairing) never wait behind a slow connection attempt. */
    final ExecutorService actions = Executors.newCachedThreadPool();
    private final AtomicBoolean connecting = new AtomicBoolean();
    Adb adb;
    Core core;
    Web web;
    String webError;
    private final Map<String, String> labels = new ConcurrentHashMap<>();
    private final Map<String, Long> labelVersions = new ConcurrentHashMap<>();
    private volatile Set<String> launchable = Collections.emptySet();
    private final Object labelDiskLock = new Object();
    private volatile boolean labelCacheLoaded;
    private volatile long lastNotifAt;

    @Override
    public void onCreate() {
        super.onCreate();
        it = this;
        AppLog.init(this);
        Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            AppLog.e("UNCAUGHT on thread " + t.getName(), e);
            if (prev != null) prev.uncaughtException(t, e);
        });
        AppLog.i("App.onCreate v1.4.4 pid=" + android.os.Process.myPid()
                + " sdk=" + Build.VERSION.SDK_INT + " " + selfMemSummary());

        try {
            adb = new Adb(this);
            core = new Core(this, getFilesDir());
            adb.onConnected = core::restoreLeftover;
        } catch (Exception e) {
            AppLog.e("App.onCreate init failed", e);
            throw new IllegalStateException(e);
        }
        // Do NOT call core.touch() here: a clean auto-close restart stays quiet until actually used again.
        startWeb();
        Notif.show(this, null);
        // Ensure foreground service and ADB reconnect even if Listener.onListenerConnected lags or was skipped.
        Listener.requestRebindIfEnabled(this);
        Keep.start(this);
        connect();

        // Check idle every 2 s once used (for accurate short timers), otherwise wake every 10 s for notification refresh.
        lastNotifAt = SystemClock.elapsedRealtime();
        Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                long now = SystemClock.elapsedRealtime();
                if (idle()) {
                    closeSelf();
                    return;
                }
                if (now - lastNotifAt >= 10000L) {
                    lastNotifAt = now;
                    PowerManager pm = getSystemService(PowerManager.class);
                    if (pm != null && pm.isInteractive()) Notif.show(App.this, null);
                }
                boolean fast = idleSeconds() > 0 && !MainActivity.visible && core.armedForIdle();
                h.postDelayed(this, fast ? 2000L : 10000L);
            }
        }, 10000L);
    }

    static String selfMemSummary() {
        long rssKb = -1, anonKb = -1;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/status"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("VmRSS:")) rssKb = parseKb(line);
                else if (line.startsWith("RssAnon:")) anonKb = parseKb(line);
                if (rssKb >= 0 && anonKb >= 0) break;
            }
        } catch (IOException ignored) {
        }
        if (rssKb < 0 && anonKb < 0) return "mem=?";
        return "rss=" + (rssKb >= 0 ? (rssKb / 1024) + "MB" : "?")
                + " anon=" + (anonKb >= 0 ? (anonKb / 1024) + "MB" : "?");
    }

    private static long parseKb(String line) {
        String[] p = line.trim().split("\\s+");
        if (p.length >= 2) {
            try {
                return Long.parseLong(p[1]);
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    // ---- one-shot reset after actual use

    /** Seconds without use before a clean one-shot restart. 0 means never. */
    int idleSeconds() {
        SharedPreferences p = prefs();
        if (p.contains("idle_sec")) return p.getInt("idle_sec", 60);
        return Math.max(0, p.getInt("idle", 5)) * 60;
    }

    /** Kept for compatibility with any caller referencing minutes. */
    int idleMinutes() { return idleSeconds() / 60; }

    private boolean idle() {
        int seconds = idleSeconds();
        return seconds > 0 && !MainActivity.visible && core.idle(seconds * 1000L);
    }

    /**
     * Frees the app's memory (e.g. Chromium WebView native memory left after closing the UI).
     * The bound notification listener and 2 s alarm bring the process back fresh and unarmed,
     * so it will not restart again until you actually use the app.
     */
    private void closeSelf() {
        if (MainActivity.current != null) MainActivity.current.finishAndRemoveTask();
        PendingIntent again = PendingIntent.getBroadcast(this, 99,
                new Intent(this, Receiver.class).setAction(Receiver.REPOST),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager am = getSystemService(AlarmManager.class);
        long when = SystemClock.elapsedRealtime() + 2000L;
        String mode = "none";
        if (am != null) {
            try {
                if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, again);
                    mode = "inexact";
                } else {
                    am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, again);
                    mode = "exact";
                }
            } catch (SecurityException e) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, when, again);
                mode = "inexact-sec";
            }
        }
        AppLog.i("closeSelf: idle=" + idleSeconds() + "s " + selfMemSummary()
                + " alarm=" + mode + " killing pid=" + android.os.Process.myPid());
        android.os.Process.killProcess(android.os.Process.myPid());
    }

    SharedPreferences prefs() { return getSharedPreferences("app", MODE_PRIVATE); }

    synchronized String token() {
        String t = prefs().getString("token", null);
        if (t == null) {
            byte[] b = new byte[24];
            new SecureRandom().nextBytes(b);
            StringBuilder s = new StringBuilder();
            for (byte x : b) s.append(String.format("%02x", x));
            t = s.toString();
            // commit, not apply: the process can be reset a moment later.
            prefs().edit().putString("token", t).commit();
        }
        return t;
    }

    synchronized void startWeb() {
        if (web != null) {
            web.stop();
            web = null;
        }
        boolean wifi = prefs().getBoolean("wifi", false);
        try (InputStream in = getAssets().open("page.html")) {
            ByteArrayOutputStream page = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) page.write(buf, 0, n);
            web = new Web(core, page.toString("UTF-8"), token(), wifi ? "on" : null, PORT);
            web.setLogger(AppLog::d);
            webError = null;
            AppLog.i("startWeb: listening on " + (wifi ? "0.0.0.0" : "127.0.0.1") + ":" + PORT);
        } catch (IOException e) {
            webError = "Port " + PORT + " is busy. Close the old adbtune in Termux, then reopen this app.";
            AppLog.e("startWeb failed on port " + PORT, e);
        }
    }

    /** Connects (or reconnects) ADB. Used after pairing, boot and restarts. */
    void connect() {
        if (!connecting.compareAndSet(false, true)) return;
        background.execute(() -> {
            try {
                adb.retryNow();
                String err = adb.ensure();
                if (err == null && !usageGranted()) {
                    Core.Result r = adb.sh("appops set " + getPackageName() + " GET_USAGE_STATS allow", 30);
                    AppLog.i("connect: granted GET_USAGE_STATS rc=" + r.code);
                } else if (err != null) {
                    AppLog.d("connect: " + err);
                }
            } catch (Throwable e) {
                AppLog.e("connect failed", e);
            } finally {
                connecting.set(false);
            }
        });
    }

    private boolean usageGranted() {
        AppOpsManager ops = getSystemService(AppOpsManager.class);
        return ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), getPackageName()) == AppOpsManager.MODE_ALLOWED;
    }

    /** Right after pairing: let the app give itself what it needs. */
    String grantAll() {
        adb.retryNow();
        String error = adb.ensure();
        if (error != null) return error;
        String me = getPackageName();
        String cmd = "pm grant " + me + " android.permission.WRITE_SECURE_SETTINGS; "
                + "appops set " + me + " GET_USAGE_STATS allow; "
                + "cmd notification allow_listener " + me + "/" + me + ".Listener; "
                + "cmd deviceidle whitelist +" + me;
        if (Build.VERSION.SDK_INT >= 33) cmd += "; pm grant " + me + " android.permission.POST_NOTIFICATIONS";
        Core.Result r = adb.sh(cmd, 30);
        AppLog.i("grantAll rc=" + r.code + " out=" + r.out);
        Notif.show(this, null);
        if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED)
            return "The phone refused the extra permission. " + r.out;
        return null;
    }

    // ---- persistent app label cache (avoids slow loadLabel() burst after every auto-close restart)

    private File labelCacheFile() { return new File(getFilesDir(), "labels.cache"); }

    private void loadLabelCache() {
        if (labelCacheLoaded) return;
        synchronized (labelDiskLock) {
            if (labelCacheLoaded) return;
            File f = labelCacheFile();
            if (f.exists()) {
                try {
                    for (String line : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
                        int t1 = line.indexOf('\t');
                        int t2 = t1 >= 0 ? line.indexOf('\t', t1 + 1) : -1;
                        if (t1 > 0 && t2 > t1) {
                            String pkg = line.substring(0, t1);
                            long ver = Long.parseLong(line.substring(t1 + 1, t2));
                            String name = line.substring(t2 + 1);
                            if (!name.isEmpty()) {
                                labels.put(pkg, name);
                                labelVersions.put(pkg, ver);
                            }
                        }
                    }
                } catch (Exception e) {
                    AppLog.w("loadLabelCache failed: " + e.getMessage());
                }
            }
            labelCacheLoaded = true;
        }
    }

    private void saveLabelCache() {
        synchronized (labelDiskLock) {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : labels.entrySet()) {
                Long ver = labelVersions.get(e.getKey());
                if (ver == null) continue;
                String clean = e.getValue().replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
                sb.append(e.getKey()).append('\t').append(ver).append('\t').append(clean).append('\n');
            }
            try {
                Files.write(labelCacheFile().toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
            } catch (IOException e) {
                AppLog.w("saveLabelCache failed: " + e.getMessage());
            }
        }
    }

    // ---- Core.Host

    @Override public void log(String message) { AppLog.d(message); }

    @Override
    public Map<String, Long> lastUsed() {
        Map<String, Long> out = new HashMap<>();
        long now = System.currentTimeMillis();
        UsageStatsManager usm = getSystemService(UsageStatsManager.class);
        if (usm == null) return out;
        try {
            for (android.app.usage.UsageStats u : usm
                    .queryAndAggregateUsageStats(now - 90L * 86400000, now).values())
                out.put(u.getPackageName(), u.getLastTimeUsed());
        } catch (RuntimeException e) {
            AppLog.w("lastUsed failed: " + e.getMessage());
        }
        return out;
    }

    @Override
    public Set<String> onScreen() {
        Set<String> out = new HashSet<>();
        long now = System.currentTimeMillis();
        try {
            UsageStatsManager usm = getSystemService(UsageStatsManager.class);
            if (usm == null) return out;
            // A full day covers apps left open on screen for a long time.
            UsageEvents events = usm.queryEvents(now - 24L * 3600000, now);
            UsageEvents.Event event = new UsageEvents.Event();
            String last = null;
            while (events != null && events.getNextEvent(event)) {
                int type = event.getEventType();
                String pkg = event.getPackageName();
                if (pkg == null) continue;
                if (type == UsageEvents.Event.ACTIVITY_RESUMED) {
                    last = pkg;
                } else if ((type == UsageEvents.Event.ACTIVITY_PAUSED
                        || type == UsageEvents.Event.ACTIVITY_STOPPED)
                        && pkg.equals(last)) {
                    last = null;
                }
            }
            if (last != null) out.add(last);
        } catch (RuntimeException ignored) {
        }
        return out;
    }

    private static void addComponent(Set<String> out, String value) {
        if (value == null) return;
        value = value.trim();
        int slash = value.indexOf('/');
        if (slash >= 0) value = value.substring(0, slash);
        if (Core.isPkg(value)) out.add(value);
    }

    private static void addComponents(Set<String> out, String value) {
        if (value == null) return;
        for (String part : value.split(":")) addComponent(out, part);
    }

    @Override
    public Set<String> protectedApps() {
        Set<String> out = new HashSet<>();
        PackageManager pm = getPackageManager();
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        for (ResolveInfo r : pm.queryIntentActivities(home, 0))
            if (r.activityInfo != null) out.add(r.activityInfo.packageName);
        try {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null)
                for (InputMethodInfo ime : imm.getEnabledInputMethodList()) out.add(ime.getPackageName());
        } catch (RuntimeException ignored) {
        }
        try {
            TelecomManager tm = getSystemService(TelecomManager.class);
            if (tm != null) out.add(tm.getDefaultDialerPackage());
        } catch (RuntimeException ignored) {
        }
        try {
            out.add(Telephony.Sms.getDefaultSmsPackage(this));
        } catch (RuntimeException ignored) {
        }
        try {
            DevicePolicyManager dpm = getSystemService(DevicePolicyManager.class);
            if (dpm != null)
                for (ComponentName cn : dpm.getActiveAdmins())
                    if (cn != null) out.add(cn.getPackageName());
        } catch (RuntimeException ignored) {
        }
        android.content.ContentResolver cr = getContentResolver();
        addComponents(out, Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        addComponents(out, Settings.Secure.getString(cr, "enabled_notification_listeners"));
        addComponent(out, Settings.Secure.getString(cr, Settings.Secure.DEFAULT_INPUT_METHOD));
        addComponent(out, Settings.Secure.getString(cr, "dialer_default_application"));
        addComponent(out, Settings.Secure.getString(cr, "sms_default_application"));
        out.remove(null);
        out.add(getPackageName());
        return out;
    }

    @Override public long clock() { return SystemClock.elapsedRealtime(); }

    @Override public Core.Result sh(String command, int seconds) { return adb.sh(command, seconds); }

    @Override public Core.Result sh(String command, int seconds, int idleSeconds, int retries, Consumer<String> onLine) {
        return adb.sh(command, seconds, idleSeconds, retries, onLine);
    }

    @Override public int sdk() { return Build.VERSION.SDK_INT; }

    @Override public List<Core.App> apps() { return installed(true); }

    @Override public List<Core.App> packages() { return installed(false); }

    private List<Core.App> installed(boolean names) {
        long t0 = SystemClock.elapsedRealtime();
        PackageManager pm = getPackageManager();
        if (names) loadLabelCache();
        Set<String> lnch = launchable;
        if (lnch.isEmpty()) {
            Set<String> found = new HashSet<>();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (ResolveInfo r : pm.queryIntentActivities(launcher, PackageManager.MATCH_DISABLED_COMPONENTS))
                if (r.activityInfo != null) found.add(r.activityInfo.packageName);
            launchable = lnch = found;
        }
        List<Core.App> out = new ArrayList<>();
        boolean dirty = false;
        for (PackageInfo pi : pm.getInstalledPackages(0)) {
            ApplicationInfo a = pi.applicationInfo;
            if (a == null) continue;
            String pkg = a.packageName;
            String name = labels.get(pkg);
            if (!names) {
                if (name == null) name = pkg;
            } else {
                long updated = pi.lastUpdateTime;
                Long cachedVer = labelVersions.get(pkg);
                if (name == null || cachedVer == null || cachedVer != updated) {
                    name = String.valueOf(a.loadLabel(pm)).trim();
                    labels.put(pkg, name);
                    labelVersions.put(pkg, updated);
                    dirty = true;
                }
            }
            out.add(new Core.App(pkg, name, (a.flags & ApplicationInfo.FLAG_SYSTEM) == 0, !a.enabled,
                    (a.flags & ApplicationInfo.FLAG_STOPPED) != 0, lnch.contains(pkg)));
        }
        if (dirty) {
            actions.execute(this::saveLabelCache);
            AppLog.d("installed(names=true): refreshed labels in " + (SystemClock.elapsedRealtime() - t0) + "ms");
        }
        return out;
    }

    @Override
    public int[] memory() {
        int available = 0, total = 0;
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/meminfo"))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split("\\s+");
                if (p.length >= 2) {
                    if (p[0].equals("MemAvailable:")) available = Integer.parseInt(p[1]) / 1024;
                    if (p[0].equals("MemTotal:")) total = Integer.parseInt(p[1]) / 1024;
                }
            }
        } catch (IOException | NumberFormatException ignored) {
        }
        return new int[]{available, total};
    }

    @Override
    public JSONObject battery() throws JSONException {
        JSONObject out = new JSONObject();
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return out;
        int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) out.put("level", level * 100 / scale);
        out.put("temp", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
        out.put("voltage", Math.round(b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) / 10.0) / 100.0);
        String[] names = {"Unknown", "Unknown", "Charging", "Discharging", "Not charging", "Full"};
        int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, 1);
        if (status >= 1 && status <= 5) out.put("status", names[status]);
        return out;
    }
}
