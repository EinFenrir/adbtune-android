package com.henry.adbtune;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.BatteryManager;
import android.os.Build;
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
        startWeb();
        Notif.show(this, null);
        // Refresh the free RAM in the notification, only while the screen is on.
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (getSystemService(android.os.PowerManager.class).isInteractive()) Notif.show(App.this, null);
                h.postDelayed(this, 10000);
            }
        }, 10000);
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
        for (android.app.usage.UsageStats u : getSystemService(android.app.usage.UsageStatsManager.class)
                .queryAndAggregateUsageStats(now - 90L * 86400000, now).values())
            out.put(u.getPackageName(), u.getLastTimeUsed());
        return out;
    }

    @Override public Core.Result sh(String command, int seconds) { return adb.sh(command, seconds); }

    @Override public int sdk() { return Build.VERSION.SDK_INT; }

    @Override
    public synchronized List<Core.App> apps() {
        PackageManager pm = getPackageManager();
        Set<String> launchable = new HashSet<>();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo r : pm.queryIntentActivities(launcher, PackageManager.MATCH_DISABLED_COMPONENTS))
            launchable.add(r.activityInfo.packageName);
        List<Core.App> out = new ArrayList<>();
        for (ApplicationInfo a : pm.getInstalledApplications(0)) {
            String name = labels.get(a.packageName);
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
