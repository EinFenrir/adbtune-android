package com.henry.adbtune;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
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
                        .setItems(new String[]{"Setup", "Wi-Fi access", "Auto-close"}, (d, i) -> {
                            if (i == 0) setup(); else if (i == 1) wifi(); else autoClose();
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
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }

    private void autoClose() {
        int[] minutes = {1, 5, 15, 0};
        String[] names = {"After 1 minute", "After 5 minutes", "After 15 minutes", "Never"};
        int checked = 1;
        for (int i = 0; i < minutes.length; i++) if (minutes[i] == App.it.idleMinutes()) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("Close adbtune when idle")
                .setSingleChoiceItems(names, checked, (d, i) -> {
                    App.it.prefs().edit().putInt("idle", minutes[i]).apply();
                    d.dismiss();
                })
                .setNegativeButton("Close", null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Notif.show(this, null);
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
        new AlertDialog.Builder(this)
                .setTitle("Setup")
                .setMessage((App.it.adb.isConnected() ? "Connected." : "Not connected.")
                        + (granted ? "\nPaired before." : "")
                        + "\n\nTo pair: tap Pair, then open Developer options > Wireless debugging > "
                        + "Pair device with pairing code. Leave that box open, pull down the notifications "
                        + "and type the code into \"Pair adbtune\".")
                .setPositiveButton("Pair", (d, w) -> {
                    Notif.pairing(this, "Open \"Pair device with pairing code\", then enter the code here.");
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
                .setMessage("PC address: http://" + address() + ":" + App.PORT + "/\n"
                        + "No password: anyone on this Wi-Fi can control the phone while it's on.")
                .setPositiveButton(on ? "Turn off" : "Turn on", (d, w) -> {
                    App.it.prefs().edit().putBoolean("wifi", !on).apply();
                    App.it.startWeb();
                    load();
                })
                .setNegativeButton("Close", null)
                .show();
    }
}
