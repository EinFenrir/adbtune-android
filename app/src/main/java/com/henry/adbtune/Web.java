package com.henry.adbtune;

import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

/** The small web server behind the page. Every request needs the secret cookie. */
public class Web {
    private static final Pattern BAD = Pattern.compile("^(Error|Failure)|Exception|Unknown command", Pattern.MULTILINE);
    private final Core core;
    private final String page, token, password;
    private final ServerSocket server;
    private final ExecutorService pool = Executors.newFixedThreadPool(8);

    /** password == null means this phone only. */
    public Web(Core core, String page, String token, String password, int port) throws IOException {
        this.core = core;
        this.page = page;
        this.token = token;
        this.password = password;
        server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(
                InetAddress.getByName(password == null ? "127.0.0.1" : "0.0.0.0"), port));
        new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    pool.execute(() -> handle(s));
                } catch (IOException ignored) {
                }
            }
        }, "web").start();
    }

    public void stop() {
        try {
            server.close();
        } catch (IOException ignored) {
        }
        pool.shutdown();
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != -1 && c != '\n') {
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) throw new IOException("line too long");
        }
        return b.toString();
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(OutputStream out, int code, String type, String body, String extra) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        String head = "HTTP/1.1 " + code + " OK\r\nContent-Type: " + type + "; charset=utf-8\r\nContent-Length: "
                + data.length + "\r\nCache-Control: no-store\r\nX-Frame-Options: DENY\r\nReferrer-Policy: no-referrer\r\n"
                + "X-Content-Type-Options: nosniff\r\nConnection: close\r\n" + extra + "\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(data);
        out.flush();
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String[] first = line(in).split(" ");
            if (first.length < 2) return;
            String method = first[0], target = first[1];
            Map<String, String> headers = new HashMap<>();
            String h;
            while (!(h = line(in)).isEmpty() && headers.size() < 100) {
                int i = h.indexOf(':');
                if (i > 0) headers.put(h.substring(0, i).toLowerCase(Locale.ROOT), h.substring(i + 1).trim());
            }
            int length = 0;
            try {
                length = Math.max(0, Math.min(65536, Integer.parseInt(headers.getOrDefault("content-length", "0"))));
            } catch (NumberFormatException ignored) {
            }
            byte[] body = new byte[length];
            new DataInputStream(in).readFully(body);
            String text = new String(body, StandardCharsets.UTF_8);

            boolean allowed = false;
            for (String c : headers.getOrDefault("cookie", "").split(";"))
                if (same(c.trim(), "k=" + token)) allowed = true;
            if (!allowed) {
                // No password: a browser on the Wi-Fi gets the cookie. IP addresses only, to block DNS rebinding.
                if (password != null && target.equals("/") && headers.getOrDefault("host", "").matches("[0-9.]+(:\\d+)?"))
                    send(out, 303, "text/html", "", "Location: /\r\nSet-Cookie: k=" + token
                            + "; HttpOnly; SameSite=Strict; Path=/; Max-Age=31536000\r\n");
                else send(out, 403, "text/plain", "Not allowed", "");
                return;
            }
            // Opening the page or running an action counts as using the app; background polling does not.
            if (target.equals("/") || method.equals("POST")) core.touch();
            if (method.equals("GET") && target.equals("/")) {
                send(out, 200, "text/html", page, "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; "
                        + "script-src 'unsafe-inline'; connect-src 'self'; img-src data:; base-uri 'none'\r\n");
                return;
            }
            JSONObject reply = new JSONObject();
            try {
                if (method.equals("GET") && target.equals("/api/screen")) reply = core.screenState();
                else if (method.equals("GET") && target.equals("/api/status")) reply = core.ramStatus();
                else if (method.equals("GET") && target.equals("/api/apps")) reply.put("apps", core.listApps());
                else if (method.equals("GET") && target.startsWith("/api/game?pkg="))
                    reply = core.gameInfo(URLDecoder.decode(target.substring("/api/game?pkg=".length()), "UTF-8"));
                else if (method.equals("GET") && target.equals("/api/mem")) {
                    int[] m = core.memory();
                    reply.put("available", m[0]).put("total", m[1]);
                }
                else if (method.equals("GET") && target.equals("/api/ram")) reply = core.ramState();
                else if (method.equals("POST") && target.equals("/api/act")) {
                    Core.Result r;
                    core.begin();
                    try {
                        r = core.act(new JSONObject(text));
                    } finally {
                        core.end();
                    }
                    String o = r.out.length() > 600 ? r.out.substring(r.out.length() - 600) : r.out;
                    reply.put("ok", r.code == 0 && !BAD.matcher(r.out).find()).put("output", o);
                } else {
                    send(out, 404, "application/json", "{\"error\":\"Not found\"}", "");
                    return;
                }
            } catch (Exception e) {
                reply = new JSONObject().put("error", String.valueOf(e.getMessage()));
            }
            send(out, 200, "application/json", reply.toString(), "");
        } catch (Exception ignored) {
        }
    }
}
