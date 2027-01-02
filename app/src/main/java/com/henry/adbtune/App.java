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
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class App extends Application implements Core.Host {
    static final int PORT = 8765;
    static App it;

    final ExecutorService background = Executors.newSingleThreadExecutor();
    /** Actions (Close all, pairing) never wait behind a slow connection attempt. */
    final ExecutorService actions = Executors.newCachedThreadPool();
    private final java.util.concurrent.atomic.AtomicBoolean connecting = new java.util.concurrent.atomic.AtomicBoolean();
    Adb adb;
    Core core;
    Web web;
    String webError;
    private final Map<String, String> labels = new HashMap<>();
    private final Set<String> launchable = new HashSet<>();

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
        Notif.show(this, null);
        // Every 10 s: reset the process if it has been idle, otherwise refresh free RAM while the screen is on.
        Handler h = new Handler(Looper.getMainLooper());
        h.postDelayed(new Runnable() {
            @Override public void run() {
                if (idle()) closeSelf();
                else if (getSystemService(PowerManager.class).isInteractive()) Notif.show(App.this, null);
                h.postDelayed(this, 10000);
            }
        }, 10000);
    }

    // ---- resetting ourselves when idle

    /** Minutes without use before the app restarts itself fresh. 0 means never. */
    int idleMinutes() { return prefs().getInt("idle", 5); }

    private boolean idle() {
        int minutes = idleMinutes();
        return minutes > 0 && !MainActivity.visible && core.idle(minutes * 60000L);
    }

    /**
     * Frees the app's memory. The bound notification listener makes Android start the app again;
     * an alarm 2 s later makes sure of it, so the notification (with RAM) and the PC page keep working.
     */
    private void closeSelf() {
        if (MainActivity.current != null) MainActivity.current.finishAndRemoveTask();
        PendingIntent again = PendingIntent.getBroadcast(this, 99,
                new Intent(this, Receiver.class).setAction(Receiver.REPOST),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        AlarmManager am = getSystemService(AlarmManager.class);
        long when = System.currentTimeMillis() + 2000;
        try {
            if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms())
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, again);
            else am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, again);
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, again);
        }
        // The sticky foreground service brings the process straight back.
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

    /** Connects (or reconnects) ADB. Used after pairing, boot and restarts. */
    void connect() {
        if (!connecting.compareAndSet(false, true)) return;
        background.execute(() -> {
            try {
                adb.retryNow();
                if (adb.ensure() == null && !usageGranted())
                    adb.sh("appops set " + getPackageName() + " GET_USAGE_STATS allow", 30);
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
        Set<String> out = new HashSet<>();
        long now = System.currentTimeMillis();
        try {
            // A full day covers apps left open on screen for a long time.
            UsageEvents events = getSystemService(UsageStatsManager.class).queryEvents(now - 24L * 3600000, now);
            UsageEvents.Event event = new UsageEvents.Event();
            String last = null;
            while (events != null && events.getNextEvent(event))
                if (event.getEventType() == UsageEvents.Event.ACTIVITY_RESUMED) last = event.getPackageName();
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

    @Override public int sdk() { return Build.VERSION.SDK_INT; }

    @Override public List<Core.App> apps() { return installed(true); }

    @Override public List<Core.App> packages() { return installed(false); }

    private synchronized List<Core.App> installed(boolean names) {
        PackageManager pm = getPackageManager();
        if (launchable.isEmpty()) {
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            for (ResolveInfo r : pm.queryIntentActivities(launcher, PackageManager.MATCH_DISABLED_COMPONENTS))
                launchable.add(r.activityInfo.packageName);
        }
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
