package com.henry.adbtune;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** adbtune.py in Java. Has no Android imports, so it can be tested on a PC. */
public class Core {
    public static final class Result {
        public final int code;
        public final String out;
        public Result(int code, String out) { this.code = code; this.out = out; }
    }

    public static final class App {
        public final String pkg, name;
        public final boolean user, disabled, stopped, launchable;
        public App(String pkg, String name, boolean user, boolean disabled, boolean stopped, boolean launchable) {
            this.pkg = pkg; this.name = name; this.user = user; this.disabled = disabled;
            this.stopped = stopped; this.launchable = launchable;
        }
    }

    /** What the phone provides. */
    public interface Host {
        Result sh(String command, int seconds);
        int sdk();
        List<App> apps();
        /** {availableMB, totalMB} */
        int[] memory();
        JSONObject battery() throws JSONException;
        default Map<String, Long> lastUsed() { return new HashMap<>(); }
        /** The app Android last brought to the front, if it will tell us. */
        default Set<String> onScreen() { return new HashSet<>(); }
        /** Like apps(), but may skip the slow loading of app names. */
        default List<App> packages() { return apps(); }
        /** Milliseconds, including time the phone slept. */
        default long clock() { return System.nanoTime() / 1_000_000; }
    }

    public static final int UNDO_SECONDS = 15, MIN_SHORT = 320;
    private static final int BATCH = 25;
    private static final double MAX_RATIO = 2.4;
    private static final Pattern PKG = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*$");
    private static final Pattern LIST_NAME = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final Pattern BAD = Pattern.compile("^(Error|Failure)|Exception|Unknown command", Pattern.MULTILINE);
    private static final Set<String> CORE = new HashSet<>(Arrays.asList(
            "android", "com.android.systemui", "com.android.settings", "com.android.phone", "com.android.shell",
            "com.termux", "moe.shizuku.privileged.api", "com.rom1v.sndcpy", "com.android.deskclock",
            "com.google.android.deskclock", "com.transsion.deskclock", "com.henry.adbtune"));

    private final Host host;
    private final File dir;
    private Timer timer;
    private volatile String pendingUndo;
    private long pendingUntil;
    // Idle tracking has its own lock, so the main thread never waits behind a slow command.
    private final Object use = new Object();
    private long lastUse;
    private int working;

    public Core(Host host, File dir) {
        this.host = host;
        this.dir = dir;
        new File(dir, "lists").mkdirs();
    }

    static boolean isPkg(String s) { return PKG.matcher(s).matches(); }

    // ---- idle tracking, for closing the app itself

    public void touch() { synchronized (use) { lastUse = host.clock(); } }

    /** Wrap anything that must not be cut off between begin() and end(). */
    public void begin() { synchronized (use) { working++; lastUse = host.clock(); } }

    public void end() { synchronized (use) { working--; lastUse = host.clock(); } }

    public boolean idle(long millis) {
        synchronized (use) {
            return working == 0 && pendingUndo == null && host.clock() - lastUse >= millis;
        }
    }

    private Result sh(String command) { return host.sh(command, 60); }

    private static Result ok(String s) { return new Result(0, s); }

    private static Result fail(String s) { return new Result(1, s); }

    private static String find(String regex, String text) {
        Matcher m = Pattern.compile(regex, Pattern.MULTILINE).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    // ---- files

    private List<String> readLines(File f) {
        try {
            return new ArrayList<>(Files.readAllLines(f.toPath(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            return new ArrayList<>();
        }
    }

    private void writeLines(File f, Collection<String> lines) {
        try {
            Files.write(f.toPath(), lines, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not save: " + e.getMessage());
        }
    }

    private File keptFile() { return new File(dir, "exclude.txt"); }

    private File listFile(String name) { return new File(dir, "lists/" + name + ".txt"); }

    private File undoFile() { return new File(dir, "undo.txt"); }

    private Set<String> kept() {
        Set<String> out = new TreeSet<>();
        for (String line : readLines(keptFile())) if (isPkg(line.trim())) out.add(line.trim());
        return out;
    }

    // ---- protected, foreground and running apps

    private static final class Snap {
        final Set<String> keep = new HashSet<>();
        final Set<String> foreground = new HashSet<>();
        final Set<String> active = new HashSet<>();
    }

    private static void addComponent(Set<String> out, String value) {
        value = value.trim();
        if (value.isEmpty() || value.equals("null")) return;
        int slash = value.indexOf('/');
        String pkg = slash >= 0 ? value.substring(0, slash) : value;
        if (isPkg(pkg)) out.add(pkg);
    }

    private static final Pattern COMPONENT = Pattern.compile("([A-Za-z][\\w.]*)/");

    private static void addMatches(Set<String> out, String text) {
        Matcher m = COMPONENT.matcher(text);
        while (m.find()) out.add(m.group(1));
    }

    private static String[] splitSections(String out, int n) {
        String[] res = new String[n];
        int start = 0;
        for (int i = 0; i < n; i++) {
            if (i == n - 1) {
                res[i] = out.substring(start);
                break;
            }
            String marker = "\n@" + (i + 1) + "@\n";
            int idx = out.indexOf(marker, start);
            if (idx < 0) return null;
            res[i] = out.substring(start, idx);
            start = idx + marker.length();
        }
        return res;
    }

    /**
     * One shell call for protected apps, the app on screen and (optionally) active processes.
     * Every ADB round trip is slow on low-end phones, so this stays one command.
     */
    private Snap snap(boolean active) {
        String cmd = "settings list secure; echo; echo '@1@'; "
                + "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME; echo; echo '@2@'; "
                + "dumpsys activity activities | grep ResumedActivity | head -n 1; echo; echo '@3@'"
                + (active ? "; ps -A -o NAME" : "");
        Result r = host.sh(cmd, 15);
        // Without this list we could close the keyboard or launcher, so refuse.
        if (r.code != 0) throw new IllegalStateException(r.out);
        String[] sec = splitSections(r.out, active ? 4 : 3);
        if (sec == null) throw new IllegalStateException("Could not read running apps.");
        Snap s = new Snap();
        s.keep.addAll(CORE);
        for (String line : sec[0].split("\n")) {
            int eq = line.indexOf('=');
            if (eq < 0) continue;
            String key = line.substring(0, eq).trim(), value = line.substring(eq + 1).trim();
            if (key.equals("default_input_method") || key.equals("dialer_default_application")
                    || key.equals("sms_default_application")) {
                addComponent(s.keep, value);
            } else if (key.equals("enabled_accessibility_services")) {
                for (String part : value.split(":")) addComponent(s.keep, part);
            }
        }
        // launcher: "priority=0 package/.Activity" or a bare package name
        for (String line : sec[1].split("\n")) addComponent(s.keep, line);
        addMatches(s.keep, sec[1]);
        // app on screen: "topResumedActivity=ActivityRecord{... u0 package/.Activity}"
        for (String line : sec[2].split("\n")) addComponent(s.foreground, line);
        addMatches(s.foreground, sec[2]);
        s.keep.addAll(s.foreground);
        if (active) for (String line : sec[3].split("\n")) {
            String name = line.trim();
            int colon = name.indexOf(':');
            if (colon >= 0) name = name.substring(0, colon);
            if (name.indexOf('.') > 0 && isPkg(name)) s.active.add(name);
        }
        return s;
    }

    private Set<String> protectedApps() {
        return snap(false).keep;
    }

    private List<App> running(Set<String> active, Set<String> keep, List<App> apps) {
        List<App> out = new ArrayList<>();
        for (App a : apps)
            if (active.contains(a.pkg) && !a.disabled && (a.user || a.launchable) && !keep.contains(a.pkg)) out.add(a);
        out.sort(Comparator.comparing((App a) -> a.name.toLowerCase(Locale.ROOT)));
        return out;
    }

    // ---- resolution and DPI

    private static final class Screen {
        int w, h, dpi, nowDpi;
        String now, undo;
    }

    private Screen readScreen() {
        Result r = host.sh("wm size; wm density", 15);
        String w = find("Physical size: (\\d+)x\\d+", r.out), h = find("Physical size: \\d+x(\\d+)", r.out);
        String d = find("Physical density: (\\d+)", r.out);
        if (r.code != 0 || w == null || d == null)
            throw new IllegalStateException(r.code != 0 ? r.out : "Could not read the screen size and DPI.");
        String over = find("Override size: (\\d+x\\d+)", r.out), overDpi = find("Override density: (\\d+)", r.out);
        Screen s = new Screen();
        s.w = Integer.parseInt(w);
        s.h = Integer.parseInt(h);
        s.dpi = Integer.parseInt(d);
        s.now = over != null ? over : s.w + "x" + s.h;
        s.nowDpi = overDpi != null ? Integer.parseInt(overDpi) : s.dpi;
        s.undo = (over != null ? "wm size " + over : "wm size reset") + " && "
                + (overDpi != null ? "wm density " + overDpi : "wm density reset");
        return s;
    }

    public JSONObject screenState() throws JSONException {
        Screen s = readScreen();
        long left;
        synchronized (this) {
            left = pendingUndo == null ? 0 : Math.max(1, Math.round((pendingUntil - System.currentTimeMillis()) / 1000.0));
        }
        return new JSONObject().put("w", s.w).put("h", s.h).put("dpi", s.dpi).put("now", s.now)
                .put("nowDpi", s.nowDpi).put("left", left).put("undoSeconds", UNDO_SECONDS).put("minShort", MIN_SHORT);
    }

    private synchronized Result apply(int shortSide, double ratio, boolean wide) {
        Screen s = readScreen();
        int sp = Math.min(s.w, s.h), lp = Math.max(s.w, s.h);
        if (ratio == 0) ratio = (double) lp / sp;
        if (!(ratio >= 1 && ratio <= MAX_RATIO)) return fail("Aspect ratio must be between 1:1 and 2.4:1.");
        int limit = Math.min(sp, (int) (lp / ratio + 1e-6) / 2 * 2);
        if (wide) limit = Math.min(limit, (int) (sp / ratio + 1e-6) * 2);   // wm caps width at twice the panel
        if (shortSide < MIN_SHORT || shortSide > limit)
            return fail("Resolution must be between 320 and " + limit + " at this aspect ratio.");
        int longSide = (int) (shortSide * ratio / 2 + 0.5) * 2;
        int dpi = (int) ((double) s.dpi * shortSide / sp + 0.5);
        String size = !wide && s.w < s.h ? shortSide + "x" + longSide : longSide + "x" + shortSide;

        return change(s, size, dpi);
    }

    private synchronized Result change(Screen s, String size, int dpi) {
        // While an earlier change is unconfirmed, keep its undo point.
        if (pendingUndo == null) pendingUndo = s.undo;
        writeLines(undoFile(), Collections.singletonList(pendingUndo));
        if (timer != null) timer.cancel();
        timer = new Timer(true);
        pendingUntil = System.currentTimeMillis() + UNDO_SECONDS * 1000L;
        timer.schedule(new TimerTask() {
            @Override public void run() { undo(); }
        }, UNDO_SECONDS * 1000L);

        Result r = sh("wm size " + size + " && wm density " + dpi);
        if (r.code != 0 || BAD.matcher(r.out).find()) {
            undo();
            return fail(r.out.isEmpty() ? "The phone rejected the new resolution." : r.out);
        }
        return ok(size + " at " + dpi + " DPI");
    }

    private synchronized void forget() {
        if (timer != null) timer.cancel();
        timer = null;
        pendingUndo = null;
        undoFile().delete();
    }

    /** Changes back. Stays on disk if the phone can't be reached, and is retried on connect. */
    public synchronized void undo() {
        if (pendingUndo == null) return;
        if (sh(pendingUndo).code == 0) {
            forget();
        } else {
            if (timer != null) timer.cancel();
            pendingUndo = null;
        }
    }

    /** Call after connecting: finishes an undo that was cut off by a crash or force stop. */
    public synchronized void restoreLeftover() {
        List<String> lines = readLines(undoFile());
        if (pendingUndo == null && !lines.isEmpty()
                && lines.get(0).matches("wm size (reset|\\d+x\\d+) && wm density (reset|\\d+)")
                && sh(lines.get(0)).code == 0) undoFile().delete();
    }

    private static double number(String value, double low, double high) {
        double n;
        try {
            n = Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            n = Double.NaN;
        }
        if (!(n >= low && n <= high))
            throw new IllegalArgumentException("Value must be between " + fmt(low) + " and " + fmt(high) + ".");
        return n;
    }

    private static String fmt(double d) {
        return d == Math.rint(d) ? String.valueOf((long) d) : String.valueOf(d);
    }

    private Result screen(String action, String value) {
        switch (action) {
            case "screen_apply": {
                String[] p = value.split(":");
                try {
                    return apply(Integer.parseInt(p[0]), p.length < 2 || p[1].isEmpty() ? 0 : Double.parseDouble(p[1]), p.length > 2);
                } catch (NumberFormatException e) {
                    return fail("Invalid resolution request.");
                }
            }
            case "screen_profile": {
                String[] p = value.split(":");
                if (p.length != 2 || !p[0].matches("\\d{3,4}x\\d{3,4}")) return fail("Invalid profile.");
                return change(readScreen(), p[0], (int) number(p[1], 72, 640));
            }
            case "screen_keep":
                forget();
                return ok("Resolution kept.");
            case "screen_undo":
                undo();
                return ok("Changed back.");
            case "screen_reset": {
                forget();
                Result r = sh("wm size reset && wm density reset");
                return new Result(r.code, r.out.isEmpty() ? "Resolution and DPI reset to the phone's defaults." : r.out);
            }
            case "screen_density": {
                int dpi = (int) number(value, 120, 640);
                Result r = sh("wm density " + dpi);
                return new Result(r.code, r.out.isEmpty() ? "Density set to " + dpi + " DPI." : r.out);
            }
            case "screen_anim": {
                String t = fmt(number(value, 0, 2));
                for (String key : new String[]{"window_animation_scale", "transition_animation_scale", "animator_duration_scale"}) {
                    Result r = sh("settings put global " + key + " " + t);
                    if (r.code != 0) return r;
                }
                return ok("Animation speed set to " + t + ".");
            }
            default:
                return fail("Unknown action.");
        }
    }

    // ---- per-app tweaks

    private Result game(String pkg, String scale, String fps) {
        int v = host.sdk();
        if (v < 31) return fail("Per-app scaling needs Android 12 or newer.");
        scale = scale.isEmpty() ? null : fmt(number(scale, 0.3, 0.9));
        fps = fps.isEmpty() ? null : String.valueOf((int) number(fps, 20, 144));
        if (scale == null && fps == null) return fail("Choose a scale or an FPS value first.");
        if (v >= 34) {
            return sh("cmd game set --downscale " + (scale == null ? "disable" : scale)
                    + (fps == null ? "" : " --fps " + fps) + " " + pkg);
        }
        if (fps != null && v < 33) return fail("Per-app FPS needs Android 13 or newer.");
        String cfg = "mode=2" + (scale == null ? "" : ",downscaleFactor=" + scale) + (fps == null ? "" : ",fps=" + fps);
        Result r = sh("device_config put game_overlay " + pkg + " " + cfg);
        return r.code != 0 ? r : sh("cmd game mode performance " + pkg);
    }

    private Result gameReset(String pkg) {
        if (host.sdk() >= 34) return sh("cmd game reset " + pkg);
        sh("device_config delete game_overlay " + pkg);
        return sh("cmd game mode standard " + pkg);
    }

    public JSONObject gameInfo(String pkg) throws JSONException {
        if (!isPkg(pkg)) return new JSONObject().put("ok", false).put("error", "Bad package name.");
        boolean newer = host.sdk() >= 34;
        Result r = sh(newer ? "cmd game list-configs " + pkg : "device_config get game_overlay " + pkg);
        if (r.code != 0) return new JSONObject().put("ok", false).put("error", r.out);
        String scale = null, fps = null;
        if (!r.out.contains("No intervention found")) {
            scale = find(newer ? "Scaling:([0-9.]+)" : "downscaleFactor=([0-9.]+)", r.out);
            fps = find(newer ? "\\bFps:(\\d+)" : "(?:^|,)\\s*fps=(\\d+)", r.out);
        }
        if (scale != null) {
            double d = Double.parseDouble(scale);
            scale = d > 0 && d < 1 ? fmt(d) : null;
        }
        return new JSONObject().put("ok", true).put("scale", scale == null ? "" : scale).put("fps", fps == null ? "" : fps);
    }

    // ---- actions

    public Result act(JSONObject data) {
        String action = data.optString("action"), pkg = data.optString("pkg"), value = data.optString("value");
        try {
            if (action.startsWith("screen_")) return screen(action, value);
            if (action.startsWith("ram_")) return ramAction(action, data);
            if (!isPkg(pkg)) return fail("Bad package name.");
            if ((action.equals("stop") || action.equals("disable") || action.equals("restrict"))
                    && protectedApps().contains(pkg)) return fail("Protected app, not touching it.");
            switch (action) {
                case "stop": return sh("am force-stop " + pkg);
                case "disable": return sh("pm disable-user --user 0 " + pkg);
                case "enable": return sh("pm enable " + pkg);
                case "restrict": return sh("cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND ignore");
                case "unrestrict": return sh("cmd appops set " + pkg + " RUN_ANY_IN_BACKGROUND allow");
                case "launch": return sh("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1");
                case "compile": return host.sh("cmd package compile -m speed -f " + pkg, 600);
                case "compile_reset": return host.sh("cmd package compile --reset " + pkg, 600);
                case "game": return game(pkg, data.optString("scale"), data.optString("fps"));
                case "game_reset": return gameReset(pkg);
                default: return fail("Unknown action.");
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            return fail(e.getMessage());
        }
    }

    // ---- RAM

    int[] memory() { return host.memory(); }

    public JSONArray listApps() throws JSONException {
        List<App> apps = new ArrayList<>(host.apps());
        apps.sort(Comparator.comparing((App a) -> a.name.toLowerCase(Locale.ROOT)).thenComparing(a -> a.pkg));
        Set<String> active = new HashSet<>();
        for (String line : sh("ps -A -o NAME").out.split("\n")) active.add(line.trim().split(":")[0]);
        Map<String, Long> used = host.lastUsed();
        JSONArray out = new JSONArray();
        for (App a : apps)
            out.put(new JSONObject().put("pkg", a.pkg).put("name", a.name).put("user", a.user).put("disabled", a.disabled)
                    .put("active", !a.stopped && active.contains(a.pkg)).put("used", used.getOrDefault(a.pkg, 0L)));
        return out;
    }

    private JSONArray listNames() {
        JSONArray out = new JSONArray();
        String[] files = new File(dir, "lists").list();
        if (files == null) return out;
        Arrays.sort(files);
        for (String f : files) {
            if (!f.endsWith(".txt")) continue;
            String name = f.substring(0, f.length() - 4);
            List<String> pkgs = readLines(listFile(name));
            try {
                out.put(new JSONObject().put("name", name).put("count", pkgs.size()).put("pkgs", new JSONArray(pkgs)));
            } catch (JSONException e) {
                throw new IllegalStateException(e);
            }
        }
        return out;
    }

    public JSONObject ramState() throws JSONException {
        Snap s = snap(true);
        Set<String> kept = kept();
        Set<String> keep = new HashSet<>(s.keep);
        keep.addAll(kept);
        keep.addAll(host.onScreen());
        List<App> apps = host.apps();
        Map<String, String> names = new HashMap<>();
        for (App a : apps) names.put(a.pkg, a.name);
        JSONArray running = new JSONArray(), keptOut = new JSONArray();
        for (App a : running(s.active, keep, apps)) running.put(new JSONObject().put("pkg", a.pkg).put("name", a.name));
        for (String p : kept) keptOut.put(new JSONObject().put("pkg", p).put("name", names.getOrDefault(p, p)));
        int[] mem = host.memory();
        return new JSONObject().put("available", mem[0]).put("total", mem[1]).put("battery", host.battery())
                .put("running", running).put("kept", keptOut).put("lists", listNames());
    }

    private static List<String> pkgList(JSONArray items) {
        if (items == null) throw new IllegalArgumentException("No apps picked.");
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < items.length(); i++) {
            String p = items.optString(i);
            if (!isPkg(p)) throw new IllegalArgumentException("Bad package name.");
            out.add(p);
        }
        return new ArrayList<>(out);
    }

    /**
     * One shell command that force stops a whole batch. Each app is checked first: a process Android
     * ranks as foreground or visible (oom_score_adj below 200) is spared, so the app on screen is safe
     * even if the foreground check above missed it.
     */
    static String closeScript(List<String> pkgs) {
        return "for p in " + String.join(" ", pkgs) + "; do s=; "
                + "for i in $(pidof $p 2>/dev/null); do read -r a 2>/dev/null </proc/$i/oom_score_adj"
                + " && [ \"$a\" -lt 200 ] && s=1; done; "
                + "if [ \"$s\" ]; then echo spared $p; "
                + "elif cmd activity force-stop $p >/dev/null 2>&1; then echo closed $p; "
                + "else echo failed $p; fi; done";
    }

    /** items == null closes everything that is running. */
    public Result close(List<String> items) {
        long start = host.clock();
        Snap s;
        try {
            s = snap(true);
        } catch (IllegalStateException e) {
            return fail(e.getMessage());
        }
        Set<String> keep = new HashSet<>(s.keep);
        keep.addAll(kept());
        keep.addAll(host.onScreen());
        boolean all = items == null;
        if (all) {
            items = new ArrayList<>();
            for (App a : running(s.active, keep, host.packages())) items.add(a.pkg);
        }
        List<String> closable = new ArrayList<>();
        for (String p : items) if (isPkg(p) && !keep.contains(p)) closable.add(p);
        int left = items.size() - closable.size();
        if (closable.isEmpty()) return ok("Nothing to close." + (left > 0 ? "\nLeft open: " + left : ""));

        int before = host.memory()[0], closed = 0;
        List<String> failed = new ArrayList<>();
        for (int i = 0; i < closable.size(); i += BATCH) {
            List<String> batch = closable.subList(i, Math.min(i + BATCH, closable.size()));
            Set<String> unanswered = new LinkedHashSet<>(batch);
            for (String line : host.sh(closeScript(batch), 20).out.split("\n")) {
                String[] w = line.trim().split(" ");
                if (w.length != 2 || !unanswered.remove(w[1])) continue;
                if (w[0].equals("closed")) closed++;
                else if (w[0].equals("spared")) left++;
                else failed.add(w[1]);
            }
            if (!unanswered.isEmpty()) {   // the connection dropped, so the rest was not tried
                failed.addAll(unanswered);
                failed.addAll(closable.subList(i + batch.size(), closable.size()));
                break;
            }
        }
        if (closed == 0 && failed.isEmpty())
            return ok("Nothing to close." + (left > 0 ? "\nLeft open: " + left : ""));
        try {
            Thread.sleep(600);   // give Android a moment to take the memory back
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int after = host.memory()[0];
        long seconds = Math.max(1, Math.round((host.clock() - start) / 1000.0));
        // The first line goes in a toast, so keep it short.
        String msg = "Freed " + Math.max(0, after - before) + " MB · closed " + closed + (closed == 1 ? " app" : " apps")
                + "\nFree RAM " + before + " → " + after + " MB · " + seconds + " s"
                + (left > 0 ? " · left open " + left : "");
        if (!failed.isEmpty())
            msg += "\nFailed: " + String.join(", ", failed.subList(0, Math.min(5, failed.size())))
                    + (failed.size() > 5 ? " and " + (failed.size() - 5) + " more" : "");
        return new Result(closed > 0 || failed.isEmpty() ? 0 : 1, msg);
    }

    private Result ramAction(String action, JSONObject data) {
        if (action.equals("ram_close"))
            return close(data.has("pkgs") ? pkgList(data.optJSONArray("pkgs")) : null);
        synchronized (this) {
            String name = data.optString("name").trim(), pkg = data.optString("pkg");
            switch (action) {
                case "ram_keep": {
                    Set<String> all = kept();
                    int before = all.size();
                    all.addAll(pkgList(data.optJSONArray("pkgs")));
                    writeLines(keptFile(), all);
                    int added = all.size() - before;
                    return ok(added > 0 ? "Kept " + added + " app(s)." : "Already kept.");
                }
                case "ram_unkeep": {
                    Set<String> all = kept();
                    all.remove(pkg);
                    writeLines(keptFile(), all);
                    return ok("Removed from kept apps.");
                }
                case "ram_list_save": {
                    if (!LIST_NAME.matcher(name).matches()) return fail("Use letters, digits, - or _ for the list name.");
                    List<String> pkgs = pkgList(data.optJSONArray("pkgs"));
                    if (pkgs.isEmpty()) return fail("Pick at least one app first.");
                    writeLines(listFile(name), pkgs);
                    return ok("Saved '" + name + "' with " + pkgs.size() + " app(s).");
                }
                case "ram_list_delete":
                    if (!LIST_NAME.matcher(name).matches() || !listFile(name).delete())
                        return fail("That list does not exist.");
                    return ok("Deleted '" + name + "'.");
                default:
                    return fail("Unknown action.");
            }
        }
    }
}
