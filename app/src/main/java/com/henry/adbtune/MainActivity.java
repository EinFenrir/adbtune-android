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
import android.text.InputType;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.*;

import java.net.*;
import java.util.Collections;

public class MainActivity extends Activity {
    private WebView web;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(14, 17, 22));
        root.setFitsSystemWindows(true);

        LinearLayout bar = new LinearLayout(this);
        bar.addView(button("Setup", this::setup), new LinearLayout.LayoutParams(0, -2, 1));
        bar.addView(button("Wi-Fi access", this::wifi), new LinearLayout.LayoutParams(0, -2, 1));
        root.addView(bar);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(false);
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

    private Button button(String text, Runnable run) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(v -> run.run());
        return b;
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
        String current = App.it.prefs().getString("password", null);
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint(current == null ? "Password, 6 or more characters" : "New password (optional)");
        AlertDialog.Builder d = new AlertDialog.Builder(this)
                .setTitle("Wi-Fi access: " + (current == null ? "off" : "on"))
                .setMessage("Lets your PC open http://" + address() + ":" + App.PORT + "/\n"
                        + "Only use it on your own Wi-Fi: the connection is not encrypted.")
                .setView(input)
                .setPositiveButton(current == null ? "Turn on" : "Change password", (x, w) -> {
                    String p = input.getText().toString();
                    if (p.length() < 6) {
                        Toast.makeText(this, "Use 6 or more characters", Toast.LENGTH_LONG).show();
                        return;
                    }
                    save(p);
                })
                .setNegativeButton("Close", null);
        if (current != null) d.setNeutralButton("Turn off", (x, w) -> save(null));
        d.show();
    }

    private void save(String password) {
        // A new token signs out everyone who used the old password.
        App.it.prefs().edit().putString("password", password).remove("token").apply();
        App.it.startWeb();
        load();
    }
}
