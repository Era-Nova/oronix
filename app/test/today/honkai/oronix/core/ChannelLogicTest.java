package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ChannelLogicTest {
    private static final String ROOT = "/nix/store/b1ah5kc4zm65mn0rhwwhs9kbkkgjyl75-oronix-channel-packages";
    private static final String CORE = "/nix/store/yn2f1vr6f9982qr9blrwb8lxm3n1mswq-oronix-core";
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private interface Body {
        void run() throws IOException;
    }

    private static void checkRejected(Body body, String msg) {
        try {
            body.run();
        } catch (IOException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IOException): " + msg);
    }

    private static String channelJson(int schemaVersion, String channel, String system, long seq) {
        return "{\"channel\":\"" + channel + "\",\"schemaVersion\":" + schemaVersion
            + ",\"seq\":" + seq + ",\"system\":\"" + system + "\"}";
    }

    public static void main(String[] args) throws IOException {
        ChannelLogic.Spec spec = ChannelLogic.PACKAGES;

        check(ROOT.equals(ChannelLogic.parsePointer(ROOT + "\n")), "pointer is one store path");
        checkRejected(() -> ChannelLogic.parsePointer(""), "empty pointer");
        checkRejected(() -> ChannelLogic.parsePointer("/nix/store/short"), "malformed pointer");
        checkRejected(() -> ChannelLogic.parsePointer(ROOT + "\n" + CORE), "two paths in a pointer");
        check(spec.pointerUrl("aarch64-linux").equals(
            "https://raw.githubusercontent.com/Era-Nova/oronix-channel-packages/pointer/aarch64-linux"),
            "pointer lives on the pointer branch");
        check("/nix/var/nix/profiles/oronix/channels/packages".equals(spec.profilePath()), "channel profile path");

        check(ChannelLogic.parseChannelJson(channelJson(1, "packages", "aarch64-linux", 42L), spec,
            "aarch64-linux").seq == 42L, "seq read from channel.json");
        check(ChannelLogic.parseChannelJson(channelJson(1, "packages", "aarch64-linux", 42L), spec,
            "aarch64-linux").glibc.isEmpty(), "glibc is optional");
        check("2.42".equals(ChannelLogic.parseChannelJson(
            "{\"channel\":\"packages\",\"glibc\":\"2.42\",\"schemaVersion\":1,\"seq\":1,\"system\":\"aarch64-linux\"}",
            spec, "aarch64-linux").glibc), "glibc read from channel.json");
        checkRejected(() -> ChannelLogic.parseChannelJson(
            "{\"channel\":\"packages\",\"glibc\":\"two\",\"schemaVersion\":1,\"seq\":1,\"system\":\"aarch64-linux\"}",
            spec, "aarch64-linux"), "malformed glibc");
        checkRejected(() -> ChannelLogic.parseChannelJson(channelJson(2, "packages", "aarch64-linux", 1L), spec,
            "aarch64-linux"), "unknown schemaVersion");
        checkRejected(() -> ChannelLogic.parseChannelJson(channelJson(1, "gpu", "aarch64-linux", 1L), spec,
            "aarch64-linux"), "root of another channel");
        checkRejected(() -> ChannelLogic.parseChannelJson(channelJson(1, "packages", "x86_64-linux", 1L), spec,
            "aarch64-linux"), "root for another system");
        checkRejected(() -> ChannelLogic.parseChannelJson(
            "{\"channel\":\"packages\",\"schemaVersion\":1,\"system\":\"aarch64-linux\"}", spec, "aarch64-linux"),
            "root without seq");

        check("2026-12-28".equals(ChannelLogic.seqDate(1798427511L)), "seq shown as its UTC date");
        check(ChannelLogic.acceptsSeq(spec, spec.minSeq, 0L), "floor seq accepted on a fresh install");
        check(!ChannelLogic.acceptsSeq(spec, spec.minSeq - 1, 0L), "seq below the APK floor rejected");
        check(ChannelLogic.acceptsSeq(spec, spec.minSeq + 5, spec.minSeq + 5), "same seq accepted again");
        check(!ChannelLogic.acceptsSeq(spec, spec.minSeq + 4, spec.minSeq + 5), "older seq rejected");

        check(ChannelLogic.isInputAddressed("{\"" + ROOT + "\":{\"ca\":null,\"narSize\":40792,\"references\":[]}}"),
            "input-addressed root accepted");
        check(!ChannelLogic.isInputAddressed("{\"" + ROOT + "\":{\"narSize\":1,\"ca\":\"fixed:r:sha256:abc\"}}"),
            "content-addressed root rejected");
        checkRejected(() -> ChannelLogic.isInputAddressed("{\"" + ROOT + "\":{\"narSize\":1}}"), "path-info without ca");

        Map<String, String> outputs = ChannelLogic.parseOutputs(new ByteArrayInputStream((
            "{\"bases\":{\"cli\":{\"config\":\"/nix/store/40rfdxa26y4zrfv6ndxf52d4hz0qp32y-oronix-config-cli\"}},"
                + "\"core\":\"" + CORE + "\"}").getBytes(StandardCharsets.UTF_8)));
        check(CORE.equals(outputs.get("core")), "top-level output");
        check("/nix/store/40rfdxa26y4zrfv6ndxf52d4hz0qp32y-oronix-config-cli".equals(outputs.get("bases.cli.config")),
            "nested outputs flattened to dotted attributes");
        checkRejected(() -> ChannelLogic.parseOutputs(new ByteArrayInputStream(
            "{\"core\":\"/tmp/x\"}".getBytes(StandardCharsets.UTF_8))), "output that is not a store path");

        Map<String, java.util.List<String>> tpl = ChannelLogic.parseTemplatePackages(new ByteArrayInputStream((
            "{\"kde-desktop\":{\"base\":\"desktop\",\"packages\":[\"dolphin\",\"kdialog\"],"
                + "\"name\":{\"en\":\"KDE\"}},\"minimal\":{\"base\":\"cli\"}}").getBytes(StandardCharsets.UTF_8)));
        check(Arrays.asList("dolphin", "kdialog").equals(tpl.get("kde-desktop")), "template packages read in order");
        check(tpl.get("minimal").isEmpty(), "template without packages lists none");

        check("starter-desktop".equals(ChannelLogic.bundledPresetTemplate(
            "/nix/store/i3aizra1rzg9877w17h1cd1hcv7zxs22-oronix-preset-starter")), "bundled preset maps to its template");
        check(ChannelLogic.bundledPresetTemplate("/nix/store/i3aizra1rzg9877w17h1cd1hcv7zxs22-oronix-preset-office-fonts") == null,
            "preset without a template is no split");
        check(ChannelLogic.bundledPresetTemplate("/nix/store/i3aizra1rzg9877w17h1cd1hcv7zxs22-kitty-0.44") == null,
            "ordinary package is no bundled preset");

        check(Arrays.asList("runtime", "config").equals(
            new java.util.ArrayList<>(ChannelLogic.baseAttrs("cli").keySet())), "cli base links");
        check("bases.desktop.opengl-driver".equals(ChannelLogic.baseAttrs("desktop").get("opengl-driver")),
            "desktop base includes the OpenGL driver");

        String conf = ChannelLogic.nixConfLines();
        check(conf.contains("extra-substituters = https://oronix-channel-packages.cachix.org\n"), "cache added");
        check(conf.contains("extra-trusted-public-keys = " + spec.publicKey + "\n"), "channel key trusted");

        String fetch = ChannelLogic.buildFetchRootCmd(spec, ROOT, 5, 20);
        check(fetch.contains(" --option trusted-public-keys '" + spec.publicKey + "' '" + ROOT + "' >/dev/null"),
            "root fetched trusting only the channel key");
        check(fetch.contains("--option max-jobs 0"), "root is never built");
        check(fetch.contains(" --option extra-substituters '" + spec.cacheUrl + "'"), "root fetched from the channel cache");
        check(ChannelLogic.NIXPKGS_INDEX.pointerUrl("aarch64-linux/latest").equals(
            "https://raw.githubusercontent.com/Era-Nova/oronix-channel-nixpkgs-index/pointer/aarch64-linux/latest"),
            "index pointer per revision");
        check(!conf.contains(ChannelLogic.NIXPKGS_INDEX.cacheUrl), "index cache serves only roots");
        check(fetch.endsWith("nix path-info --json --json-format 1 '" + ROOT + "' 2>/dev/null"),
            "path info printed for the ca check");
        check("{\"a\":1}".equals(ChannelLogic.lastLine("copying path x\n{\"a\":1}\n")), "last output line");
        check(ChannelLogic.buildSetProfileCmd(spec, ROOT).endsWith(
            "nix-env -p '/nix/var/nix/profiles/oronix/channels/packages' --set '" + ROOT + "'"), "channel profile set");

        Map<String, String> links = new LinkedHashMap<>();
        links.put("/nix/var/nix/gcroots/oronix/core", CORE);
        String link = ChannelLogic.buildLinkCmd(links, Arrays.asList("/nix/var/nix/gcroots/oronix/i/fonts-conf"), 5, 20);
        check(link.contains("nix-store -r --option max-jobs 0"), "outputs substituted, never built");
        check(link.contains(" && ln -sfn '" + CORE + "' '/nix/var/nix/gcroots/oronix/core'"), "GC root linked");
        check(link.endsWith(" && rm -f '/nix/var/nix/gcroots/oronix/i/fonts-conf'"), "stale GC root removed");

        ChannelLogic.Package pkg = new ChannelLogic.Package("box64-wine", CORE, "", "1.0");
        check(!ChannelLogic.Target.of(pkg).replacesInstall()
            && ChannelLogic.Target.split(Arrays.asList(pkg)).replacesInstall()
            && ChannelLogic.Target.move(pkg).replacesInstall()
            && ChannelLogic.Target.move(pkg).kind == ChannelLogic.Target.Kind.MOVE,
            "splits and moves replace the installed element; updates do not");

        System.out.println("ChannelLogicTest: " + passed + " checks passed");
    }
}
