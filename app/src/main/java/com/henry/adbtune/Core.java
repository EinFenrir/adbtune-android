package com.henry.adbtune;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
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
        default Result sh(String command, int seconds, int idleSeconds, int retries, Consumer<String> onLine) {
            return sh(command, seconds);
        }
        int sdk();
        List<App> apps();
        /** {availableMB, totalMB} */
        int[] memory();
        JSONObject battery() throws JSONException;
        default Map<String, Long> lastUsed() { return new HashMap<>(); }
        /** The app Android last brought to the front, if it will tell us. */
        default Set<String> onScreen() { return new HashSet<>(); }
        /** Keyboard, launcher, dialer, SMS and accessibility apps on this phone. */
        default Set<String> protectedApps() { return new HashSet<>(); }
        /** Like apps(), but may skip the slow loading of app names. */
        default List<App> packages() { return apps(); }
        /** Milliseconds, including time the phone slept. */
        default long clock() { return System.nanoTime() / 1_000_000; }
        /** Optional log hook. */
        default void log(String message) {}
    }

    public static final int UNDO_SECONDS = 15, MIN_SHORT = 320;
    private static final int BATCH = 15;
    private static final double MAX_RATIO = 2.4;
    private static final long LEFTOVER_UNDO_TTL_MS = 120_000L;
    private static final long SCREEN_CACHE_MS = 4000L;
    private static final Pattern PKG = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)*$");
    private static final Pattern LIST_NAME = Pattern.compile("^[A-Za-z0-9_-]+$");
    private static final Pattern BAD = Pattern.compile("^(Error|Failure)|Exception|Unknown command", Pattern.MULTILINE);
    private static final Set<String> CORE = new HashSet<>(Arrays.asList(
            "android", "com.android.systemui", "com.android.settings", "com.android.phone", "com.android.shell",
            "com.termux", "moe.shizuku.privileged.api", "com.rom1v.sndcpy", "com.android.deskclock",
            "com.google.android.deskclock", "com.transsion.deskclock", "com.transsion.camera", "com.henry.adbtune"));

    private final Host host;
    private final File dir;
    // Separate locks so screen Keep/Undo, file lists, and idle checks never wait behind slow ADB calls.
    private final Object screenLock = new Object();
    private final Object fileLock = new Object();
    private final Object use = new Object();
    private final AtomicBoolean screenChanging = new AtomicBoolean(false);
    private final AtomicBoolean closingFlag = new AtomicBoolean(false);

    private Timer timer;
    private volatile String pendingUndo;
    private long pendingUntil;
    private long undoSeq;
    private Screen cachedScreen;
    private long cachedScreenAt;
    private long lastUse;
    private boolean usedSinceStart;
    private int working;
    private volatile int ramVersion;

    /** Goes up after RAM is closed, so open pages know to refresh the list. */
    public int ramVersion() { return ramVersion; }

    /** Cheap status for open pages: no ADB shell call. */
    public JSONObject ramStatus() throws JSONException {
        int[] mem = host.memory();
        return new JSONObject().put("available", mem[0]).put("total", mem[1])
                .put("version", ramVersion).put("closing", closingFlag.get());
    }

    public Core(Host host, File dir) {
        this.host = host;
        this.dir = dir;
        this.lastUse = host.clock();
        new File(dir, "lists").mkdirs();
    }

    static boolean isPkg(String s) { return PKG.matcher(s).matches(); }

    // ---- idle tracking, for one-shot clean restart after real use

    public void touch() { synchronized (use) { usedSinceStart = true; lastUse = host.clock(); } }

    public void markUsed() { synchronized (use) { usedSinceStart = true; lastUse = host.clock(); } }

    /** Wrap anything that must not be cut off between begin() and end(). */
    public void begin() { synchronized (use) { working++; lastUse = host.clock(); } }

    public void end() { synchronized (use) { working--; lastUse = host.clock(); } }

    /** True when real activity happened in this process and nothing currently blocks a restart. */
    public boolean armedForIdle() {
        boolean hasUndo;
        synchronized (screenLock) { hasUndo = pendingUndo != null; }
        synchronized (use) {
            return usedSinceStart && working == 0 && !hasUndo && !screenChanging.get() && !closingFlag.get();
        }
    }

    public boolean idle(long millis) {
        boolean hasUndo;
        synchronized (screenLock) { hasUndo = pendingUndo != null; }
        synchronized (use) {
            return usedSinceStart && working == 0 && !hasUndo && !screenChanging.get() && !closingFlag.get()
                    && host.clock() - lastUse >= millis;
        }
    }

    private Result sh(String command) { return host.sh(command, 60); }

    private static Result ok(String s) { return new Result(0, s); }

    private static Result fail(String s) { return new Result(1, s); }

    private static boolean isPreExecConnectionError(String out) {
        return out != null && (out.startsWith("Not connected") || out.startsWith("Tap Allow")
                || out.startsWith("ADB is busy"));
    }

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
        final Set<String> active = new HashSet<>();
    }

    private Set<String> protectedBase() {
        Set<String> keep = new HashSet<>(CORE);
        Set<String> local = host.protectedApps();
        if (local != null) for (String p : local) {
            if (p != null && isPkg(p.trim())) keep.add(p.trim());
        }
        return keep;
    }

    private Set<String> protectedNow() {
        Set<String> keep = protectedBase();
        keep.addAll(host.onScreen());
        return keep;
    }

    private Snap snap(boolean active) {
        Snap s = new Snap();
        s.keep.addAll(protectedNow());
        if (active) {
            Result r = host.sh("ps -A -o NAME", 8, 3, 1, null);
            if (r.code != 0) throw new IllegalStateException(r.out);
            for (String line : r.out.split("\n")) {
                String name = line.trim();
                int colon = name.indexOf(':');
                if (colon >= 0) name = name.substring(0, colon);
                if (name.indexOf('.') > 0 && isPkg(name)) s.active.add(name);
            }
        }
        return s;
    }

    private Set<String> protectedApps() {
        return protectedNow();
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

    private static Screen copyScreen(Screen s) {
        Screen c = new Screen();
        c.w = s.w;
        c.h = s.h;
        c.dpi = s.dpi;
        c.nowDpi = s.nowDpi;
        c.now = s.now;
        c.undo = s.undo;
        return c;
    }

    private Screen readScreen() {
        return readScreen(false);
    }

    private Screen readScreen(boolean force) {
        synchronized (screenLock) {
            if (!force && cachedScreen != null
                    && (pendingUndo != null || host.clock() - cachedScreenAt < SCREEN_CACHE_MS)) {
                return copyScreen(cachedScreen);
            }
        }
        Result r = host.sh("wm size; wm density", 8, 3, 1, null);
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
        synchronized (screenLock) {
            cachedScreen = copyScreen(s);
            cachedScreenAt = host.clock();
        }
        return s;
    }

    private JSONObject screenJson(Screen s) throws JSONException {
        long left;
        synchronized (screenLock) {
            left = pendingUndo == null ? 0 : Math.max(1, Math.round((pendingUntil - System.currentTimeMillis()) / 1000.0));
        }
        return new JSONObject().put("w", s.w).put("h", s.h).put("dpi", s.dpi).put("now", s.now)
                .put("nowDpi", s.nowDpi).put("left", left).put("undoSeconds", UNDO_SECONDS).put("minShort", MIN_SHORT);
    }

    /** No ADB call: returns the cached screen state plus live Keep countdown, or null if unknown. */
    public JSONObject screenSnapshot() throws JSONException {
        Screen s;
        synchronized (screenLock) {
            if (cachedScreen == null) return null;
            s = copyScreen(cachedScreen);
        }
        return screenJson(s);
    }

    public JSONObject screenState() throws JSONException {
        return screenJson(readScreen(false));
    }

    private Result apply(int shortSide, double ratio, boolean wide) {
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

    private Result change(Screen s, String size, int dpi) {
        if (!screenChanging.compareAndSet(false, true)) {
            return fail("Another screen change is already running. Wait a moment.");
        }
        try {
            boolean alreadySame;
            synchronized (screenLock) {
                alreadySame = pendingUndo == null && size.equals(s.now) && dpi == s.nowDpi;
            }
            if (alreadySame) {
                host.log("Core.change: already " + size + " @" + dpi + ", skipping");
                return ok("Already " + size + " at " + dpi + " DPI.");
            }
            final String undoCmd;
            final long mySeq;
            synchronized (screenLock) {
                // While an earlier change is unconfirmed, keep its undo point.
                undoCmd = pendingUndo != null ? pendingUndo : s.undo;
                mySeq = ++undoSeq;
                if (timer != null) {
                    timer.cancel();
                    timer = null;
                }
                writeLines(undoFile(), Arrays.asList(
                        undoCmd,
                        String.valueOf(System.currentTimeMillis()),
                        s.now + ":" + s.nowDpi
                ));
            }
            host.log("Core.change: applying " + size + " @" + dpi + " (undo=" + undoCmd + ", seq=" + mySeq + ")");
            Result r = host.sh("wm size " + size + " && wm density " + dpi, 10, 4, 1, null);
            boolean failed = r.code != 0 || BAD.matcher(r.out).find();
            if (failed) {
                host.log("Core.change: apply failed rc=" + r.code + " out=" + r.out);
                if (isPreExecConnectionError(r.out)) {
                    // Never even reached the phone; do not leave a stale undo bomb on disk.
                    synchronized (screenLock) {
                        if (undoSeq == mySeq && pendingUndo == null) undoFile().delete();
                    }
                    return fail(r.out);
                }
                // Check actual screen state before rolling back in case wm applied before stalling.
                Screen check = null;
                try {
                    check = readScreen(true);
                } catch (IllegalStateException ignored) {
                }
                if (check != null && size.equals(check.now) && dpi == check.nowDpi) {
                    host.log("Core.change: verified target " + size + " @" + dpi + " after error; starting Keep countdown");
                    failed = false;
                } else {
                    boolean noUnconfirmed;
                    synchronized (screenLock) {
                        noUnconfirmed = pendingUndo == null;
                    }
                    if (noUnconfirmed && check != null && s.now.equals(check.now) && s.nowDpi == check.nowDpi) {
                        synchronized (screenLock) {
                            if (undoSeq == mySeq && pendingUndo == null) undoFile().delete();
                        }
                        return fail(r.out.isEmpty() ? "The phone rejected the new resolution." : r.out);
                    }
                }
            }
            if (failed) {
                // Command may have partially run before failing/timing out; try to roll back cleanly.
                Result ur = host.sh(undoCmd, 10, 4, 1, null);
                synchronized (screenLock) {
                    if (undoSeq == mySeq) {
                        pendingUndo = null;
                        cachedScreen = null;
                        if (ur.code == 0) undoFile().delete();
                    }
                }
                host.log("Core.change: rollback rc=" + ur.code + " out=" + ur.out);
                return fail(r.out.isEmpty() ? "The phone rejected the new resolution." : r.out);
            }

            // Start the 15-second Keep countdown AFTER wm finishes so slow calls do not eat the window.
            synchronized (screenLock) {
                if (undoSeq == mySeq) {
                    pendingUndo = undoCmd;
                    pendingUntil = System.currentTimeMillis() + UNDO_SECONDS * 1000L;
                    if (cachedScreen != null) {
                        cachedScreen.now = size;
                        cachedScreen.nowDpi = dpi;
                        cachedScreen.undo = "wm size " + size + " && wm density " + dpi;
                        cachedScreenAt = host.clock();
                    }
                    timer = new Timer(true);
                    timer.schedule(new TimerTask() {
                        @Override public void run() {
                            undoNow(mySeq);
                        }
                    }, UNDO_SECONDS * 1000L);
                }
            }
            return ok(size + " at " + dpi + " DPI");
        } finally {
            screenChanging.set(false);
        }
    }

    private void forget() {
        synchronized (screenLock) {
            undoSeq++;
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
            pendingUndo = null;
            undoFile().delete();
        }
        host.log("Core.forget: resolution kept, undo cleared");
    }

    /** Changes back. Keeps undo.txt briefly (TTL-bounded) if offline so a quick reconnect finishes rollback. */
    public void undo() {
        markUsed();
        undoNow(-1);
    }

    private Result undoNow(long expectedSeq) {
        final String cmd;
        final long activeSeq;
        synchronized (screenLock) {
            if (expectedSeq >= 0 && expectedSeq != undoSeq) return ok("Superseded.");
            if (pendingUndo != null) {
                cmd = pendingUndo;
            } else {
                List<String> lines = readLines(undoFile());
                if (expectedSeq >= 0 || lines.isEmpty()
                        || !lines.get(0).matches("wm size (reset|\\d+x\\d+) && wm density (reset|\\d+)")) {
                    return ok("Nothing to undo.");
                }
                cmd = lines.get(0);
            }
            activeSeq = ++undoSeq;
            if (timer != null) {
                timer.cancel();
                timer = null;
            }
        }
        host.log("Core.undo: running " + cmd + " (expectedSeq=" + expectedSeq + ")");
        Result r = host.sh(cmd, 10, 4, 1, null);
        synchronized (screenLock) {
            if (undoSeq == activeSeq) {
                pendingUndo = null;
                cachedScreen = null;
                if (r.code == 0) undoFile().delete();
            }
        }
        if (r.code == 0) {
            host.log("Core.undo: ok");
            return ok("Changed back.");
        }
        host.log("Core.undo: failed rc=" + r.code + " out=" + r.out);
        return fail(r.out.isEmpty() ? "Could not change back." : r.out);
    }

    /** Call after connecting: finishes a recent leftover undo without randomly wiping the screen hours later. */
    public void restoreLeftover() {
        final String cmd;
        final String prevNow;
        synchronized (screenLock) {
            if (pendingUndo != null || screenChanging.get()) return;
            List<String> lines = readLines(undoFile());
            if (lines.isEmpty()) return;
            String line0 = lines.get(0).trim();
            if (!line0.matches("wm size (reset|\\d+x\\d+) && wm density (reset|\\d+)")) {
                undoFile().delete();
                return;
            }
            if (lines.size() >= 2) {
                try {
                    long ageMs = System.currentTimeMillis() - Long.parseLong(lines.get(1).trim());
                    if (ageMs > LEFTOVER_UNDO_TTL_MS || ageMs < 0) {
                        host.log("Core.restoreLeftover: discarding stale undo.txt (age=" + (ageMs / 1000) + "s): " + line0);
                        undoFile().delete();
                        return;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            cmd = line0;
            prevNow = lines.size() >= 3 ? lines.get(2).trim() : null;
        }
        // Skip resetting if the phone is already at the previous screen size and DPI.
        if (prevNow != null) {
            try {
                Screen cur = readScreen();
                if ((cur.now + ":" + cur.nowDpi).equals(prevNow)) {
                    synchronized (screenLock) {
                        if (pendingUndo == null && !screenChanging.get()) undoFile().delete();
                    }
                    host.log("Core.restoreLeftover: screen already at " + prevNow + ", cleared undo.txt");
                    return;
                }
            } catch (IllegalStateException e) {
                host.log("Core.restoreLeftover: could not verify current screen: " + e.getMessage());
                return;
            }
        }
        synchronized (screenLock) {
            if (pendingUndo != null || screenChanging.get()) return;
        }
        host.log("Core.restoreLeftover: executing " + cmd);
        if (host.sh(cmd, 10, 4, 1, null).code == 0) {
            synchronized (screenLock) {
                cachedScreen = null;
                if (pendingUndo == null && !screenChanging.get()) undoFile().delete();
            }
            host.log("Core.restoreLeftover: reverted and cleared undo.txt");
        }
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
                return undoNow(-1);
            case "screen_reset": {
                forget();
                host.log("Core.screen_reset: resetting to default");
                Result r = host.sh("wm size reset && wm density reset", 10, 4, 1, null);
                synchronized (screenLock) { cachedScreen = null; }
                return new Result(r.code, r.out.isEmpty() ? "Resolution and DPI reset to the phone's defaults." : r.out);
            }
            case "screen_density": {
                int dpi = (int) number(value, 120, 640);
                Result r = host.sh("wm density " + dpi, 10, 4, 1, null);
                synchronized (screenLock) { cachedScreen = null; }
                return new Result(r.code, r.out.isEmpty() ? "Density set to " + dpi + " DPI." : r.out);
            }
            case "screen_anim": {
                String t = fmt(number(value, 0, 2));
                for (String key : new String[]{"window_animation_scale", "transition_animation_scale", "animator_duration_scale"}) {
                    Result r = host.sh("settings put global " + key + " " + t, 15);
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
        Result r = host.sh(newer ? "cmd game list-configs " + pkg : "device_config get game_overlay " + pkg, 15);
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
        markUsed();
        String action = data.optString("action"), pkg = data.optString("pkg"), value = data.optString("value");
        try {
            if (action.startsWith("screen_")) return screen(action, value);
            if (action.startsWith("ram_")) return ramAction(action, data);
            if (!isPkg(pkg)) return fail("Bad package name.");
            if ((action.equals("disable") || action.equals("restrict"))
                    && protectedApps().contains(pkg)) return fail("Protected app, not touching it.");
            if (action.equals("stop") && protectedBase().contains(pkg))
                return fail("Protected app, not touching it.");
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
        Result ps = host.sh("ps -A -o NAME", 8, 3, 1, null);
        if (ps.code == 0) {
            for (String line : ps.out.split("\n")) {
                String name = line.trim().split(":")[0];
                if (name.indexOf('.') > 0 && isPkg(name)) active.add(name);
            }
        } else {
            host.log("Core.listApps: ps failed: " + ps.out);
        }
        Map<String, Long> used = host.lastUsed();
        JSONArray out = new JSONArray();
        for (App a : apps)
            out.put(new JSONObject().put("pkg", a.pkg).put("name", a.name).put("user", a.user).put("disabled", a.disabled)
                    .put("active", !a.stopped && active.contains(a.pkg)).put("used", used.getOrDefault(a.pkg, 0L)));
        return out;
    }

    private JSONArray listNames() {
        JSONArray out = new JSONArray();
        String[] files;
        synchronized (fileLock) {
            files = new File(dir, "lists").list();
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
        }
        return out;
    }

    public JSONObject ramState() throws JSONException {
        Snap s = snap(true);
        Set<String> kept;
        synchronized (fileLock) { kept = kept(); }
        Set<String> keep = new HashSet<>(s.keep);
        keep.addAll(kept);
        List<App> apps = host.apps();
        Map<String, String> names = new HashMap<>();
        for (App a : apps) names.put(a.pkg, a.name);
        JSONArray running = new JSONArray(), keptOut = new JSONArray();
        for (App a : running(s.active, keep, apps)) running.put(new JSONObject().put("pkg", a.pkg).put("name", a.name));
        for (String p : kept) keptOut.put(new JSONObject().put("pkg", p).put("name", names.getOrDefault(p, p)));
        int[] mem = host.memory();
        return new JSONObject().put("available", mem[0]).put("total", mem[1]).put("battery", host.battery())
                .put("running", running).put("kept", keptOut).put("lists", listNames())
                .put("version", ramVersion).put("closing", closingFlag.get());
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

    private Set<String> topResumed() {
        Set<String> out = new HashSet<>();
        Result r = host.sh(
                "dumpsys activity activities 2>/dev/null | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity' | head -n 5",
                4);
        if (r.code == 0 && r.out != null) {
            Matcher m = Pattern.compile("\\s([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)/").matcher(r.out);
            while (m.find()) {
                String pkg = m.group(1);
                if (isPkg(pkg)) out.add(pkg);
            }
        }
        return out;
    }

    static String closeScript(List<String> pkgs) {
        return closeScript(pkgs, false);
    }

    static String closeScript(List<String> pkgs, boolean forceSelected) {
        if (forceSelected) {
            return "for p in " + String.join(" ", pkgs) + "; do "
                    + "if cmd activity force-stop $p >/dev/null 2>&1; then echo closed $p; "
                    + "else echo failed $p; fi; done";
        }
        return "for p in " + String.join(" ", pkgs) + "; do s=; "
                + "for i in $(pidof $p 2>/dev/null); do read -r a 2>/dev/null </proc/$i/oom_score_adj"
                + " && [ -n \"$a\" ] && [ \"$a\" -le -700 ] && s=$a; done; "
                + "if [ -n \"$s\" ]; then echo spared $p $s; "
                + "elif cmd activity force-stop $p >/dev/null 2>&1; then echo closed $p; "
                + "else echo failed $p; fi; done";
    }

    /** items == null closes everything that is running. */
    public Result close(List<String> items) {
        markUsed();
        if (!closingFlag.compareAndSet(false, true)) {
            return ok("Already closing apps\u2026");
        }
        try {
            return closeNow(items);
        } finally {
            closingFlag.set(false);
            ramVersion++;
        }
    }

    private Result closeNow(List<String> items) {
        Snap s;
        try {
            s = snap(true);
        } catch (IllegalStateException e) {
            return fail(e.getMessage());
        }
        boolean forceSelected = items != null;
        Set<String> keep = new HashSet<>(forceSelected ? protectedBase() : s.keep);
        synchronized (fileLock) { keep.addAll(kept()); }
        if (!forceSelected) {
            Set<String> top = topResumed();
            if (!top.isEmpty()) host.log("Core.close: on-screen " + top);
            keep.addAll(top);
            items = new ArrayList<>();
            for (App a : running(s.active, keep, host.packages())) items.add(a.pkg);
        }
        List<String> closable = new ArrayList<>();
        for (String p : items) if (isPkg(p) && !keep.contains(p)) closable.add(p);
        if (closable.isEmpty()) return ok("Nothing to close.");

        int closed = 0;
        List<String> failed = new ArrayList<>();
        for (int i = 0; i < closable.size(); i += BATCH) {
            List<String> batch = closable.subList(i, Math.min(i + BATCH, closable.size()));
            Set<String> unanswered = Collections.synchronizedSet(new LinkedHashSet<>(batch));
            AtomicInteger batchClosed = new AtomicInteger(0);
            List<String> batchFailed = Collections.synchronizedList(new ArrayList<>());
            Consumer<String> onLine = line -> {
                String[] w = line.trim().split(" ");
                if (w.length < 2 || !unanswered.remove(w[1])) return;
                if (w[0].equals("closed")) batchClosed.incrementAndGet();
                else if (w[0].equals("spared")) {
                    host.log("Core.close: spared " + w[1]
                            + (w.length >= 3 ? " (oom_score_adj=" + w[2] + ")" : ""));
                } else batchFailed.add(w[1]);
            };
            int cap = Math.max(15, batch.size() * 4);
            Result br = host.sh(closeScript(batch, forceSelected), cap, 5, 0, onLine);
            if (!unanswered.isEmpty()) {
                host.log("Core.close: batch incomplete (" + unanswered.size()
                        + " unanswered), retrying remaining; rc=" + br.code + " out=" + br.out);
                List<String> retry = new ArrayList<>(unanswered);
                br = host.sh(closeScript(retry, forceSelected), Math.max(12, retry.size() * 4), 5, 0, onLine);
            }
            closed += batchClosed.get();
            failed.addAll(batchFailed);
            if (!unanswered.isEmpty()) {
                host.log("Core.close: still unanswered after retry (" + unanswered.size()
                        + "), rc=" + br.code + " out=" + br.out);
                failed.addAll(unanswered);
                failed.addAll(closable.subList(i + batch.size(), closable.size()));
                break;
            }
        }
        if (closed == 0 && failed.isEmpty()) return ok("Nothing to close.");
        try {
            Thread.sleep(600);   // give Android a moment to take the memory back
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        String msg = closed > 0 ? "Done." : "Could not close apps";
        if (!failed.isEmpty())
            msg += "\nFailed: " + String.join(", ", failed.subList(0, Math.min(5, failed.size())))
                    + (failed.size() > 5 ? " and " + (failed.size() - 5) + " more" : "");
        host.log("Core.close: " + msg.replace('\n', ' '));
        return new Result(closed > 0 || failed.isEmpty() ? 0 : 1, msg);
    }

    private Result ramAction(String action, JSONObject data) {
        if (action.equals("ram_close"))
            return close(data.has("pkgs") ? pkgList(data.optJSONArray("pkgs")) : null);
        synchronized (fileLock) {
            String name = data.optString("name").trim(), pkg = data.optString("pkg");
            switch (action) {
                case "ram_keep": {
                    Set<String> all = kept();
                    int before = all.size();
                    all.addAll(pkgList(data.optJSONArray("pkgs")));
                    writeLines(keptFile(), all);
                    int added = all.size() - before;
                    ramVersion++;
                    return ok(added > 0 ? "Kept " + added + " app(s)." : "Already kept.");
                }
                case "ram_unkeep": {
                    Set<String> all = kept();
                    all.remove(pkg);
                    writeLines(keptFile(), all);
                    ramVersion++;
                    return ok("Removed from kept apps.");
                }
                case "ram_list_save": {
                    if (!LIST_NAME.matcher(name).matches()) return fail("Use letters, digits, - or _ for the list name.");
                    List<String> pkgs = pkgList(data.optJSONArray("pkgs"));
                    if (pkgs.isEmpty()) return fail("Pick at least one app first.");
                    writeLines(listFile(name), pkgs);
                    ramVersion++;
                    return ok("Saved '" + name + "' with " + pkgs.size() + " app(s).");
                }
                case "ram_list_delete":
                    if (!LIST_NAME.matcher(name).matches() || !listFile(name).delete())
                        return fail("That list does not exist.");
                    ramVersion++;
                    return ok("Deleted '" + name + "'.");
                default:
                    return fail("Unknown action.");
            }
        }
    }
}
