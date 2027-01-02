package com.henry.adbtune;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.*;

import java.net.*;
import java.util.Collections;

public class MainActivity extends Activity {
    static MainActivity current;
    static boolean visible;
    private WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = this;
        AppLog.d("MainActivity.onCreate");
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(14, 17, 22));
        root.setFitsSystemWindows(true);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
        web.addJavascriptInterface(new Object() {
            @android.webkit.JavascriptInterface public void menu() {
                runOnUiThread(() -> new AlertDialog.Builder(MainActivity.this)
                        .setItems(new String[]{"Setup", "Wi-Fi access", "Auto-close", "Log"}, (d, i) -> {
                            if (i == 0) setup();
                            else if (i == 1) wifi();
                            else if (i == 2) autoClose();
                            else showLog();
                        })
                        .show());
            }
        }, "Native");
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());   // shows confirm() and prompt()
        web.setBackgroundColor(Color.rgb(14, 17, 22));
        root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        load();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        Notif.show(this, null);
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onStop() {
        super.onStop();
        visible = false;
        App.it.core.touch();   // the idle time counts from when you leave
        AppLog.d("MainActivity.onStop");
    }

    @Override
    protected void onDestroy() {
        AppLog.d("MainActivity.onDestroy " + App.selfMemSummary());
        if (current == this) current = null;
        if (web != null) {
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    private void autoClose() {
        int[] seconds = {10, 15, 30, 60, 300, 900, 0};
        String[] names = {
                "After 10 seconds",
                "After 15 seconds",
                "After 30 seconds",
                "After 1 minute",
                "After 5 minutes",
                "After 15 minutes",
                "Never"
        };
        int cur = App.it.idleSeconds();
        int checked = 3;
        for (int i = 0; i < seconds.length; i++) if (seconds[i] == cur) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("Auto-close after use")
                .setSingleChoiceItems(names, checked, (d, i) -> {
                    App.it.prefs().edit().putInt("idle_sec", seconds[i]).apply();
                    String label = seconds[i] == 0 ? "never"
                            : (seconds[i] < 60 ? seconds[i] + "s" : (seconds[i] / 60) + "m");
                    AppLog.i("Auto-close set to " + label);
                    d.dismiss();
                })
                .show();
    }

    private void showLog() {
        String text = AppLog.tail(16000);
        ScrollView sv = new ScrollView(this);
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(11);
        tv.setTextColor(Color.rgb(220, 226, 236));
        tv.setPadding(24, 20, 24, 20);
        tv.setTextIsSelectable(true);
        sv.addView(tv);
        sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
        new AlertDialog.Builder(this)
                .setTitle("adbtune log (v1.4.3)")
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> {
                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("adbtune log", text));
                        Toast.makeText(this, "Copied log", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNeutralButton("Clear", (d, w) -> {
                    AppLog.clear();
                    Toast.makeText(this, "Log cleared", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        App.it.core.touch();
        Notif.show(this, null);
        Listener.requestRebindIfEnabled(this);
        Keep.start(this);
        App.it.connect();
        if (App.it.web == null) load();
    }

    private void load() {
        App app = App.it;
        if (app.web == null) app.startWeb();
        if (app.web == null) {
            web.loadData(app.webError, "text/plain", "UTF-8");
            return;
        }
        String url = "http://127.0.0.1:" + App.PORT + "/";
        CookieManager.getInstance().setCookie(url, "k=" + app.token() + "; HttpOnly; SameSite=Strict; Path=/");
        web.loadUrl(url);
    }

    private void setup() {
        boolean granted = checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
        String err = App.it.adb.lastError();
        String status = App.it.adb.isConnected() ? "Connected." : ("Not connected." + (err.isEmpty() ? "" : "\n" + err));
        new AlertDialog.Builder(this)
                .setTitle("Setup")
                .setMessage(status
                        + (granted ? "\nPaired." : "")
                        + "\n\nPair: tap Pair, then type the code from Wireless debugging into the notification."
                        + "\nMobile data: run adb tcpip 5555 (e.g. in LADB) first, then tap Allow once.")
                .setPositiveButton("Pair", (d, w) -> {
                    Notif.pairing(this, "Type the code from Wireless debugging.");
                    try {
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
                    } catch (ActivityNotFoundException e) {
                        Toast.makeText(this, "Open Developer options yourself", Toast.LENGTH_LONG).show();
                    }
                })
                .setNeutralButton("Notification access",
                        (d, w) -> startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)))
                .setNegativeButton("Close", null)
                .show();
    }

    private static String address() {
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.getName().startsWith("wlan")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address) return a.getHostAddress();
            }
        } catch (SocketException ignored) {
        }
        return "(phone's IP)";
    }

    private void wifi() {
        boolean on = App.it.prefs().getBoolean("wifi", false);
        new AlertDialog.Builder(this)
                .setTitle("Wi-Fi access: " + (on ? "on" : "off"))
                .setMessage("http://" + address() + ":" + App.PORT + "/\nNo password.")
                .setPositiveButton(on ? "Turn off" : "Turn on", (d, w) -> {
                    App.it.prefs().edit().putBoolean("wifi", !on).apply();
                    App.it.startWeb();
                    load();
                })
                .setNegativeButton("Close", null)
                .show();
    }
}
