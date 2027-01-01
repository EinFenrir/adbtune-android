import com.henry.adbtune.*;
import org.json.*;
import java.util.*;
import java.net.*;
import java.net.http.*;
import java.io.File;

public class Test {
    static List<String> ran = new ArrayList<>();
    static void check(boolean b, String what) { System.out.println((b ? "ok   " : "FAIL ") + what); }
    public static void main(String[] args) throws Exception {
        Core.Host host = new Core.Host() {
            public Core.Result sh(String c, int s) {
                ran.add(c);
                if (c.startsWith("wm size; ")) return new Core.Result(0, "Physical size: 720x1600\nPhysical density: 320");
                if (c.startsWith("settings get secure default_input_method")) return new Core.Result(0, "com.kb/.Ime\n\nnull\n\nnull\npriority=0\ncom.launcher/.Home\nnull\ncom.front");
                if (c.startsWith("cmd game list-configs")) return new Core.Result(0, "[Name:x,Scaling:0.7,Fps:60]");
                return new Core.Result(0, "");
            }
            public int sdk() { return 34; }
            public List<Core.App> apps() {
                List<Core.App> l = new ArrayList<>();
                for (String p : new String[]{"com.kb", "com.launcher", "com.front", "com.a", "com.b", "com.henry.adbtune"})
                    l.add(new Core.App(p, p, true, false, false, true));
                l.add(new Core.App("com.stopped", "s", true, false, true, true));
                return l;
            }
            public int[] memory() { return new int[]{900, 3000}; }
            public JSONObject battery() throws JSONException { return new JSONObject().put("level", 50); }
        };
        File dir = new File("/tmp/coretest" + System.nanoTime()); dir.mkdirs();
        Core core = new Core(host, dir);
        check(core.ramState().getJSONArray("running").length() == 2, "running skips keyboard, launcher, front app, self, stopped");
        core.act(new JSONObject("{\"action\":\"ram_keep\",\"pkgs\":[\"com.b\"]}"));
        ran.clear();
        core.close(null);
        check(ran.stream().filter(c -> c.startsWith("am force-stop")).toList().equals(List.of("am force-stop com.a")), "close all respects kept");
        Core.Result r = core.act(new JSONObject("{\"action\":\"screen_apply\",\"value\":\"540:0\"}"));
        check(r.out.equals("540x1200 at 240 DPI"), "resolution maths: " + r.out);
        check(core.screenState().getInt("left") > 0, "pending");
        core.undo();
        check(ran.contains("wm size reset && wm density reset"), "undo");
        check(core.act(new JSONObject("{\"action\":\"stop\",\"pkg\":\"x;reboot\"}")).code == 1, "rejects bad package");
        check(core.gameInfo("com.a").getString("scale").equals("0.7"), "game info");

        Web web = new Web(core, "PAGE", "tok", "secret1", 18765);
        HttpClient c = HttpClient.newHttpClient();
        String base = "http://127.0.0.1:18765";
        var s = HttpResponse.BodyHandlers.ofString();
        check(c.send(HttpRequest.newBuilder(URI.create(base + "/api/ram")).build(), s).statusCode() == 403, "no cookie refused");
        var login = c.send(HttpRequest.newBuilder(URI.create(base + "/login")).POST(HttpRequest.BodyPublishers.ofString("p=secret1")).build(), s);
        check(login.statusCode() == 303 && login.headers().firstValue("set-cookie").orElse("").startsWith("k=tok"), "login");
        var ram = c.send(HttpRequest.newBuilder(URI.create(base + "/api/ram")).header("Cookie", "k=tok").build(), s);
        check(ram.body().contains("\"available\":900"), "ram over http");
        var act = c.send(HttpRequest.newBuilder(URI.create(base + "/api/act")).header("Cookie", "k=tok").POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"screen_anim\",\"value\":\"0.5\"}")).build(), s);
        check(act.body().contains("\"ok\":true"), "action over http");
        web.stop();
        System.exit(0);
    }
}
