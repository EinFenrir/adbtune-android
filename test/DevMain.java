import com.henry.adbtune.Core;
import com.henry.adbtune.Web;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class DevMain {
    private static final String DEVICE = "192.168.0.161:5555";
    private static final int PORT = 8765;
    private static final String TOKEN = "dev";

    private static Core.Result adbShell(String command, int seconds) {
        try {
            Process p = new ProcessBuilder("adb", "-s", DEVICE, "shell", command)
                    .redirectErrorStream(true)
                    .start();
            byte[] bytes = p.getInputStream().readAllBytes();
            boolean done = p.waitFor(Math.max(1, seconds), TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return new Core.Result(1, "Timed out after " + seconds + "s");
            }
            return new Core.Result(p.exitValue(), new String(bytes, StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return new Core.Result(1, String.valueOf(e.getMessage()));
        }
    }

    private static int firstInt(String text, String regex, int fallback) {
        Matcher m = Pattern.compile(regex).matcher(text);
        return m.find() ? Integer.parseInt(m.group(1)) : fallback;
    }

    public static void main(String[] args) throws Exception {
        String page = Files.readString(Path.of("app", "src", "main", "assets", "page.html"), StandardCharsets.UTF_8);
        File stateDir = new File("out", "dev-state");
        stateDir.mkdirs();

        Core.Host host = new Core.Host() {
            @Override
            public Core.Result sh(String command, int seconds) {
                System.out.println("[adb] " + command);
                return adbShell(command, seconds);
            }

            @Override
            public int sdk() {
                String out = adbShell("getprop ro.build.version.sdk", 5).out;
                return firstInt(out, "(\\d+)", 33);
            }

            @Override
            public List<Core.App> apps() {
                String out = adbShell("pm list packages -3", 10).out;
                List<Core.App> list = new ArrayList<>();
                for (String line : out.split("\\R")) {
                    if (line.startsWith("package:")) {
                        String pkg = line.substring("package:".length()).trim();
                        if (!pkg.isEmpty()) {
                            list.add(new Core.App(pkg, pkg, true, false, false, true));
                        }
                    }
                }
                return list;
            }

            @Override
            public int[] memory() {
                String out = adbShell("cat /proc/meminfo", 5).out;
                int availKb = firstInt(out, "MemAvailable:\\s+(\\d+)", 0);
                int totalKb = firstInt(out, "MemTotal:\\s+(\\d+)", 0);
                return new int[]{availKb / 1024, totalKb / 1024};
            }

            @Override
            public JSONObject battery() throws JSONException {
                String out = adbShell("dumpsys battery", 5).out;
                int level = firstInt(out, "level:\\s+(\\d+)", -1);
                return new JSONObject().put("level", level);
            }
        };

        Core core = new Core(host, stateDir);
        new Web(core, page, TOKEN, "", PORT);
        System.out.println("Live on http://127.0.0.1:" + PORT + "/?token=" + TOKEN + " -> " + DEVICE);
        Thread.currentThread().join();
    }
}
