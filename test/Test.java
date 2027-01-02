import com.henry.adbtune.*;
import org.json.*;
import java.util.*;
import java.net.*;
import java.net.http.*;
import java.io.File;

public class Test {
    static List<String> ran = new ArrayList<>();
    static int free = 900;
    static long now = 1000;
    static void check(boolean b, String what) { System.out.println((b ? "ok   " : "FAIL ") + what); }
    public static void main(String[] args) throws Exception {
        Core.Host host = new Core.Host() {
            public Core.Result sh(String c, int s) {
                ran.add(c);
                if (c.startsWith("wm size; ")) return new Core.Result(0, "Physical size: 720x1600\nPhysical density: 320");
                if (c.startsWith("settings get secure default_input_method")) return new Core.Result(0, "com.kb/.Ime\n\nnull\n\nnull\npriority=0\ncom.launcher/.Home\nnull\ncom.front");
                if (c.startsWith("am stack list")) return new Core.Result(0, "mFocusedApp=ActivityRecord{1 u0 com.front/.Main t1}\n---");
                if (c.startsWith("dumpsys activity processes")) return new Core.Result(0, "  *APP* UID 10001 ProcessRecord{1a 100:com.front/u0a1}\n    packageDependencies={com.plugin, com.webview}\n"
                        + "  *APP* UID 10002 ProcessRecord{2b 101:com.a/u0a2}\n    packageDependencies={com.b}");
                if (c.startsWith("for p in ")) {
                    StringBuilder out = new StringBuilder();
                    for (String p : c.substring(9, c.indexOf(';')).split(" "))
                        out.append(p.equals("com.late") ? "spared " : "closed ").append(p).append('\n');
                    if (c.contains("com.a ") || c.contains("com.a;")) free = 1200;
                    return new Core.Result(0, out.toString().trim());
                }
                if (c.startsWith("cmd game list-configs")) return new Core.Result(0, "[Name:x,Scaling:0.7,Fps:60]");
                return new Core.Result(0, "");
            }
            public int sdk() { return 34; }
            public List<Core.App> apps() {
                List<Core.App> l = new ArrayList<>();
                for (String p : new String[]{"com.kb", "com.launcher", "com.front", "com.a", "com.b", "com.henry.adbtune", "com.plugin", "com.used", "com.late"})
                    l.add(new Core.App(p, p, true, false, false, true));
                l.add(new Core.App("com.stopped", "s", true, false, true, true));
                return l;
            }
            public int[] memory() { return new int[]{free, 3000}; }
            public Set<String> onScreen() { return new HashSet<>(List.of("com.used")); }
            public long clock() { return now; }
            public JSONObject battery() throws JSONException { return new JSONObject().put("level", 50); }
        };
        File dir = new File("/tmp/coretest" + System.nanoTime()); dir.mkdirs();
        Core core = new Core(host, dir);
        check(core.ramState().getJSONArray("running").length() == 5, "running skips keyboard, launcher, front app, self, stopped");
        core.act(new JSONObject("{\"action\":\"ram_keep\",\"pkgs\":[\"com.b\"]}"));
        ran.clear();
        Core.Result closed = core.close(null);
        List<String> scripts = ran.stream().filter(c -> c.startsWith("for p in ")).toList();
        check(scripts.size() == 1, "one command for the whole batch");
        String list = scripts.get(0).substring(9, scripts.get(0).indexOf(';'));
        check(list.equals("com.a com.late"), "spares kept, on screen, used app and loaded plugin: " + list);
        check(scripts.get(0).contains("oom_score_adj"), "close all re-checks before each kill");
        check(closed.out.startsWith("Freed 300 MB \u00b7 closed 1 app\nFree RAM 900 \u2192 1200 MB"), "result: " + closed.out);
        check(closed.out.contains("Left open: 1"), "reports the app spared at the last moment");
        ran.clear();
        core.act(new JSONObject("{\"action\":\"ram_close\",\"pkgs\":[\"com.a\"]}"));
        check(ran.stream().anyMatch(c -> c.startsWith("for p in com.a;") && !c.contains("oom_score_adj")), "picked apps close without the re-check");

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
        now += 61000;
        c.send(HttpRequest.newBuilder(URI.create(base + "/api/mem")).header("Cookie", "k=tok").build(), s);
        check(core.idle(60000), "background polling does not count as use");
        c.send(HttpRequest.newBuilder(URI.create(base + "/")).header("Cookie", "k=tok").build(), s);
        check(!core.idle(60000), "opening the page counts as use");
        var act = c.send(HttpRequest.newBuilder(URI.create(base + "/api/act")).header("Cookie", "k=tok").POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"screen_anim\",\"value\":\"0.5\"}")).build(), s);
        check(act.body().contains("\"ok\":true"), "action over http");
        web.stop();
        System.exit(0);
    }
}
