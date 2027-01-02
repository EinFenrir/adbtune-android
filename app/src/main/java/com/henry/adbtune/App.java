package com.henry.adbtune;

import android.app.Application;
import android.app.usage.UsageEvents;
import android.app.usage.UsageStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class App extends Application implements Core.Host {
    static final int PORT = 8765;
    static App it;

    final ExecutorService background = Executors.newSingleThreadExecutor();
    Adb adb;
    Core core;
    Web web;
    String webError;
    private final Map<String, String> labels = new HashMap<>();

    @Override
    public void onCreate() {
        super.onCreate();
        it = this;
        try {
            adb = new Adb(this);
            core = new Core(this, getFilesDir());
            adb.onConnected = core::restoreLeftover;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        core.touch();
        startWeb();
        keepListener();
        Notif.show(this, null);
        // Every 10 s: close the app if it has been idle, otherwise refresh the free RAM while the screen is on.
        Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (idle()) closeSelf();
                else if (getSystemService(PowerManager.class).isInteractive()) Notif.show(App.this, null);
                h.postDelayed(this, 10000);
            }
        }, 10000);
    }

    // ---- closing ourselves when idle

    /** Minutes without use before the app closes itself. 0 means never. */
    int idleMinutes() { return prefs().getInt("idle", 5); }

    private boolean idle() {
        int minutes = idleMinutes();
        return minutes > 0 && !MainActivity.visible && core.idle(minutes * 60000L);
    }

    /** A bound listener is what makes Android keep this app running, and restart it if it dies. */
    private void keepListener() {
        try {
            NotificationListenerService.requestRebind(new ComponentName(this, Listener.class));
        } catch (RuntimeException ignored) {
        }
    }

    /** Frees the app's memory. The notification stays, and its button starts the app again. */
    private void closeSelf() {
        if (Listener.bound != null) Listener.bound.requestUnbind();   // or Android restarts us at once
        if (MainActivity.current != null) MainActivity.current.finishAndRemoveTask();
        Notif.asleep(this);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (idle()) android.os.Process.killProcess(android.os.Process.myPid());
            else keepListener();   // something came in at the last moment
        }, 1500);
    }

    SharedPreferences prefs() { return getSharedPreferences("app", MODE_PRIVATE); }

    String token() {
        String t = prefs().getString("token", null);
        if (t == null) {
            byte[] b = new byte[24];
            new SecureRandom().nextBytes(b);
            StringBuilder s = new StringBuilder();
            for (byte x : b) s.append(String.format("%02x", x));
            t = s.toString();
            prefs().edit().putString("token", t).apply();
        }
        return t;
    }

    synchronized void startWeb() {
        if (web != null) web.stop();
        web = null;
        try (InputStream in = getAssets().open("page.html")) {
            ByteArrayOutputStream page = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) page.write(buf, 0, n);
            web = new Web(core, page.toString("UTF-8"), token(), prefs().getBoolean("wifi", false) ? "on" : null, PORT);
            webError = null;
        } catch (IOException e) {
            webError = "Port " + PORT + " is busy. Close the old adbtune in Termux, then reopen this app.";
        }
    }

    /** Turns Wireless debugging on and connects. Used after pairing, boot and restarts. */
    void connect() {
        background.execute(() -> {
            adb.retryNow();
            if (adb.ensure() == null) adb.sh("appops set " + getPackageName() + " GET_USAGE_STATS allow", 30);
        });
    }

    /** Right after pairing: let the app give itself what it needs. */
    String grantAll() {
        adb.retryNow();
        String error = adb.ensure();
        if (error != null) return error;
        String me = getPackageName();
        String cmd = "pm grant " + me + " android.permission.WRITE_SECURE_SETTINGS; "
                + "cmd notification allow_listener " + me + "/" + me + ".Listener; "
                + "cmd deviceidle whitelist +" + me;
        if (Build.VERSION.SDK_INT >= 33) cmd += "; pm grant " + me + " android.permission.POST_NOTIFICATIONS";
        Core.Result r = adb.sh(cmd, 30);
        Notif.show(this, null);
        if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED)
            return "The phone refused the extra permission. " + r.out;
        return null;
    }

    // ---- Core.Host

    @Override
    public Map<String, Long> lastUsed() {
        Map<String, Long> out = new HashMap<>();
        long now = System.currentTimeMillis();
        for (android.app.usage.UsageStats u : getSystemService(UsageStatsManager.class)
                .queryAndAggregateUsageStats(now - 90L * 86400000, now).values())
            out.put(u.getPackageName(), u.getLastTimeUsed());
        return out;
    }

    @Override
    public Set<String> onScreen() {
        long now = System.currentTimeMillis();
        UsageEvents events = getSystemService(UsageStatsManager.class).queryEvents(now - 6 * 3600000L, now);
        UsageEvents.Event event = new UsageEvents.Event();
        String last = null;
        while (events != null && events.getNextEvent(event))
            if (event.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) last = event.getPackageName();
        Set<String> out = new HashSet<>();
        if (last != null) out.add(last);
        return out;
    }

    @Override public long clock() { return SystemClock.elapsedRealtime(); }

    @Override public Core.Result sh(String command, int seconds) { return adb.sh(command, seconds); }

    @Override public int sdk() { return Build.VERSION.SDK_INT; }

    @Override public List<Core.App> apps() { return installed(true); }

    @Override public List<Core.App> packages() { return installed(false); }

    private synchronized List<Core.App> installed(boolean names) {
        PackageManager pm = getPackageManager();
        Set<String> launchable = new HashSet<>();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo r : pm.queryIntentActivities(launcher, PackageManager.MATCH_DISABLED_COMPONENTS))
            launchable.add(r.activityInfo.packageName);
        List<Core.App> out = new ArrayList<>();
        for (ApplicationInfo a : pm.getInstalledApplications(0)) {
            String name = labels.get(a.packageName);
            if (name == null && !names) name = a.packageName;
            if (name == null) {
                name = String.valueOf(a.loadLabel(pm)).trim();
                labels.put(a.packageName, name);
            }
            out.add(new Core.App(a.packageName, name, (a.flags & ApplicationInfo.FLAG_SYSTEM) == 0, !a.enabled,
                    (a.flags & ApplicationInfo.FLAG_STOPPED) != 0, launchable.contains(a.packageName)));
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
                if (p[0].equals("MemAvailable:")) available = Integer.parseInt(p[1]) / 1024;
                if (p[0].equals("MemTotal:")) total = Integer.parseInt(p[1]) / 1024;
            }
        } catch (IOException ignored) {
        }
        return new int[]{available, total};
    }

    @Override
    public JSONObject battery() throws JSONException {
        JSONObject out = new JSONObject();
        Intent b = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return out;
        int level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0) out.put("level", level * 100 / scale);
        out.put("temp", b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0);
        out.put("voltage", Math.round(b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) / 10.0) / 100.0);
        String[] names = {"Unknown", "Unknown", "Charging", "Discharging", "Not charging", "Full"};
        int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, 1);
        if (status >= 1 && status <= 5) out.put("status", names[status]);
        return out;
    }
}
