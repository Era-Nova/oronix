package today.honkai.oronix.distro;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Pure-JVM unit tests for the channel compat.json parser and its use by launch scripts. */
public final class AppCompatLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static AppCompatLogic.Rules parse(String json) throws IOException {
        return AppCompatLogic.parse(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static boolean rejects(String json) {
        try {
            parse(json);
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    public static void main(String[] args) throws Exception {
        AppCompatLogic.Rules rules = parse("{\n"
            + "  \"env\": {\n"
            + "    \"myelec\": { \"FOO_BAR\": \"hello world\" },\n"
            + "    \"org.demo.app\": { \"FOO_BAR\": \"by-stem\", \"DEMO_FLAG\": \"1\" },\n"
            + "    \"evil\": { \"LD_PRELOAD\": \"/tmp/x.so\", \"SAFE\": \"ok\" }\n"
            + "  },\n"
            + "  \"recipes\": {\n"
            + "    \"firefox\": [\"myfox\"],\n"
            + "    \"electron\": [\"myelec\", \"mycode\"],\n"
            + "    \"vscode\": [\"mycode\"],\n"
            + "    \"paseo\": [\"custompaseo\"],\n"
            + "    \"future\": [\"someapp\"]\n"
            + "  },\n"
            + "  \"later\": { \"nested\": [1, 2, 3] }\n"
            + "}\n");

        check(rules.has(AppCompatLogic.FIREFOX, "myfox"), "recipe membership");
        check(rules.has(AppCompatLogic.ELECTRON, "mycode") && rules.has(AppCompatLogic.VSCODE, "mycode"),
            "an app may belong to several recipes");
        check(!rules.has(AppCompatLogic.WINE, "myfox") && !rules.has(AppCompatLogic.FIREFOX, "other"),
            "absent recipe or app does not match");
        check(rules.has("future", "someapp"), "recipes the app does not know are kept but never consulted");

        Map<String, String> merged = rules.envFor("MyElec", "org.demo.app.desktop");
        check("by-stem".equals(merged.get("FOO_BAR")) && "1".equals(merged.get("DEMO_FLAG")),
            "desktop key overrides exec name");
        check(rules.envFor("unknown", "unknown.desktop").isEmpty(), "unmatched app has no env");
        check(AppCompatLogic.EMPTY.envFor("myelec", "").isEmpty()
            && !AppCompatLogic.EMPTY.has(AppCompatLogic.FIREFOX, "firefox"), "EMPTY matches nothing");

        check(rejects(""), "rejects empty input");
        check(rejects("{\"recipes\":{\"firefox\":[123]}}"), "rejects non-string app name");
        check(rejects("{\"env\":{\"demo\":{\"K\":1}}}"), "rejects non-string env value");

        try {
            DesktopEntryLogic.setActiveRules(rules);
            check(DesktopEntryLogic.matchRecipe("myfox", "", "") == DesktopEntryLogic.RECIPE_FIREFOX,
                "active rules drive matchRecipe");
            check(DesktopEntryLogic.isPaseoApp("custompaseo", "", ""), "active rules drive isPaseoApp");
            String code = DesktopEntryLogic.buildLaunchScript(
                "mycode", "mycode", "", "mycode.desktop", DesktopEntryLogic.RECIPE_ELECTRON,
                "", true, true, true, "", "");
            check(code.contains("--user-data-dir=/root/.config/Code"),
                "vscode recipe adds --user-data-dir under fakeRoot");
            String evil = DesktopEntryLogic.buildLaunchScript(
                "evil", "evil", "", "evil.desktop", DesktopEntryLogic.RECIPE_NONE,
                "", false, true, true, "", "");
            check(!evil.contains("LD_PRELOAD") && evil.contains("export SAFE='ok'"),
                "dangerous compat env keys are dropped at launch");
        } finally {
            DesktopEntryLogic.setActiveRules(AppCompatLogic.EMPTY);
        }
        check(DesktopEntryLogic.matchRecipe("myfox", "", "") == DesktopEntryLogic.RECIPE_NONE,
            "EMPTY rules match no recipe");

        System.out.println("AppCompatLogicTest: " + passed + " checks passed");
    }
}
