import com.henry.adbtune.*;
import org.json.*;
import java.util.*;
import java.net.*;
import java.net.http.*;
import java.io.File;
import java.nio.file.Files;

public class Test {
    static List<String> ran = new ArrayList<>();
    static int free = 900;
    static long now = 1000;
    static final String ACTIVE = "com.a\ncom.b:svc\ncom.plugin\ncom.used\ncom.late\ncom.front\ncom.kb\ncom.henry.adbtune\n";

    static void check(boolean b, String what) { System.out.println((b ? "ok   " : "FAIL ") + what); }

    public static void main(String[] args) throws Exception {
        Core.Host host = new Core.Host() {
            public Core.Result sh(String c, int s) {
                ran.add(c);
                if (c.equals("ps -A -o NAME")) return new Core.Result(0, ACTIVE);
                if (c.startsWith("settings list secure")) {
                    return new Core.Result(0,
                            "default_input_method=com.kb/.Ime\n"
                            + "dialer_default_application=null\n"
                            + "enabled_accessibility_services=com.acc/.Svc\n"
                            + "\n@1@\n"
                            + "priority=0 com.launcher/.Home\n"
                            + "\n@2@\n"
                            + "topResumedActivity=ActivityRecord{1 u0 com.front/.Main t1}\n"
                            + "\n@3@\n"
                            + (c.contains("ps -A -o NAME") ? ACTIVE : ""));
                }
                if (c.startsWith("wm size; ")) return new Core.Result(0, "Physical size: 720x1600\nPhysical density: 320");
                if (c.startsWith("for p in ")) {
                    List<String> pkgs = Arrays.asList(c.substring(9, c.indexOf(';')).trim().split(" "));
                    StringBuilder out = new StringBuilder();
                    int closed = 0;
                    for (String p : pkgs) {
                        if (p.equals("com.late")) out.append("spared ").append(p);
                        else { out.append("closed ").append(p); closed++; }
                        out.append('\n');
                    }
                    if (closed > 0) free = 1200;
                    return new Core.Result(0, out.toString().trim());
                }
                if (c.startsWith("cmd game list-configs")) return new Core.Result(0, "[Name:x,Scaling:0.7,Fps:60]");
                return new Core.Result(0, "");
            }
            public int sdk() { return 34; }
            public List<Core.App> apps() {
                List<Core.App> l = new ArrayList<>();
                for (String p : new String[]{"com.kb", "com.launcher", "com.front", "com.a", "com.b",
                        "com.henry.adbtune", "com.plugin", "com.used", "com.late"})
                    l.add(new Core.App(p, p, true, false, false, true));
                l.add(new Core.App("com.stopped", "s", true, false, true, true));
                return l;
            }
            public int[] memory() { return new int[]{free, 3000}; }
            public Set<String> onScreen() { return new HashSet<>(List.of("com.used")); }
            public Set<String> protectedApps() { return new HashSet<>(List.of("com.kb", "com.launcher", "com.front")); }
            public long clock() { return now; }
            public JSONObject battery() throws JSONException { return new JSONObject().put("level", 50); }
        };
        File dir = Files.createTempDirectory("coretest").toFile();
        Core core = new Core(host, dir);
        check(core.ramState().getJSONArray("running").length() == 4,
                "running lists only active background apps (no kb, launcher, front, self, on-screen, stopped)");
        core.act(new JSONObject("{\"action\":\"ram_keep\",\"pkgs\":[\"com.b\"]}"));

        ran.clear();
        free = 900;
        Core.Result closed = core.close(null);
        List<String> scripts = ran.stream().filter(c -> c.startsWith("for p in ")).toList();
        check(scripts.size() == 1, "one command for the whole batch");
        check(ran.stream().filter(c -> c.equals("ps -A -o NAME")).count() == 1,
                "one shell prep for active apps; protected apps come from Android");
        String list = scripts.get(0).substring(9, scripts.get(0).indexOf(';')).trim();
        check(list.equals("com.a com.late com.plugin"),
                "spares kept, on screen, foreground, keyboard, launcher and self: " + list);
        check(scripts.get(0).contains("oom_score_adj"), "re-checks oom_score_adj before each kill");
        check(closed.out.equals("Freed 300 MB \u00b7 closed 2 apps"), "result: " + closed.out);
        check(!closed.out.contains("left open"), "no left-open count");

        ran.clear();
        free = 900;
        Core.Result picked = core.act(new JSONObject("{\"action\":\"ram_close\",\"pkgs\":[\"com.a\"]}"));
        check(ran.stream().anyMatch(c -> c.startsWith("for p in com.a;")), "picked app is closed");
        check(picked.out.equals("Freed 300 MB \u00b7 closed 1 app"), "picked result: " + picked.out);

        ran.clear();
        Core.Result keptPick = core.act(new JSONObject("{\"action\":\"ram_close\",\"pkgs\":[\"com.b\"]}"));
        check(keptPick.out.startsWith("Nothing to close."), "kept app not closed");
        check(ran.stream().noneMatch(c -> c.startsWith("for p in ")), "no close command when nothing closable");

        core.touch();
        check(!core.idle(60000), "not idle right after use");
        now += 61000;
        check(core.idle(60000), "idle after a minute");
        core.begin();
        now += 61000;
        check(!core.idle(60000), "never idle during an action");
        core.end();

        Core.Result r = core.act(new JSONObject("{\"action\":\"screen_apply\",\"value\":\"540:0\"}"));
        check(r.out.equals("540x1200 at 240 DPI"), "resolution maths: " + r.out);
        check(core.screenState().getInt("left") > 0, "pending");
        now += 61000;
        check(!core.idle(60000), "not idle while a resolution change waits for Keep");
        core.undo();
        check(ran.contains("wm size reset && wm density reset"), "undo");
        check(core.act(new JSONObject("{\"action\":\"stop\",\"pkg\":\"x;reboot\"}")).code == 1, "rejects bad package");
        check(core.gameInfo("com.a").getString("scale").equals("0.7"), "game info");

        free = 900;
        Web web = new Web(core, "PAGE", "tok", "secret1", 18765);
        HttpClient c = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:18765";
        var s = HttpResponse.BodyHandlers.ofString();
        check(c.send(HttpRequest.newBuilder(URI.create(base + "/api/ram")).build(), s).statusCode() == 403, "no cookie refused");
        var ram = c.send(HttpRequest.newBuilder(URI.create(base + "/api/ram")).header("Cookie", "k=tok").build(), s);
        check(ram.body().contains("\"available\":900"), "ram over http");
        var st = c.send(HttpRequest.newBuilder(URI.create(base + "/api/status")).header("Cookie", "k=tok").build(), s);
        check(st.body().contains("\"version\"") && st.body().contains("\"closing\":false"), "cheap ram status over http");
        now += 61000;
        c.send(HttpRequest.newBuilder(URI.create(base + "/api/mem")).header("Cookie", "k=tok").build(), s);
        c.send(HttpRequest.newBuilder(URI.create(base + "/api/screen")).header("Cookie", "k=tok").build(), s);
        check(core.idle(60000), "background polling does not count as use");
        c.send(HttpRequest.newBuilder(URI.create(base + "/")).header("Cookie", "k=tok").build(), s);
        check(!core.idle(60000), "opening the page counts as use");
        now += 61000;
        check(core.idle(60000), "idle again later");
        var act = c.send(HttpRequest.newBuilder(URI.create(base + "/api/act")).header("Cookie", "k=tok")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"screen_anim\",\"value\":\"0.5\"}")).build(), s);
        check(act.body().contains("\"ok\":true"), "action over http");
        check(!core.idle(60000), "an action counts as use");
        web.stop();
        System.exit(0);
    }
}
