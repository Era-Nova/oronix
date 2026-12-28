package today.honkai.oronix.core;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class GlibcLogicTest {
    private static final String APP_OLD = "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-firefox-150.0";
    private static final String APP_NEW = "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-hello-2.12";
    private static final String GLIBC_240 = "/nix/store/cccccccccccccccccccccccccccccccc-glibc-2.40-66";
    private static final String GLIBC_242 = "/nix/store/dddddddddddddddddddddddddddddddd-glibc-2.42-47";
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) throws Exception {
        check("2.40".equals(GlibcLogic.versionOf(GLIBC_240)), "glibc path with a release suffix");
        check("2.42".equals(GlibcLogic.versionOf("/nix/store/dddddddddddddddddddddddddddddddd-glibc-2.42-47-bin")),
            "glibc output path");
        check("2.39".equals(GlibcLogic.versionOf("/nix/store/eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee-glibc-2.39")),
            "glibc path without a release suffix");
        check(GlibcLogic.versionOf("/nix/store/ffffffffffffffffffffffffffffffff-glibc-locales-2.40-66").isEmpty()
            && GlibcLogic.versionOf("/nix/store/ffffffffffffffffffffffffffffffff-glibcLocales-2.40").isEmpty()
            && GlibcLogic.versionOf("/nix/store/ffffffffffffffffffffffffffffffff-getconf-glibc-2.40-66").isEmpty()
            && GlibcLogic.versionOf(APP_OLD).isEmpty(),
            "other packages are not glibc");

        check(GlibcLogic.compare("2.40", "2.42") < 0 && GlibcLogic.compare("2.42", "2.40") > 0
            && GlibcLogic.compare("2.40", "2.40") == 0 && GlibcLogic.compare("2.9", "2.10") < 0,
            "versions compare numerically");
        check(GlibcLogic.isValidVersion("2.42") && !GlibcLogic.isValidVersion("") && !GlibcLogic.isValidVersion("2"),
            "version validation");

        String out = APP_OLD + "\t" + GLIBC_242 + "\n"
            + APP_OLD + "\t" + GLIBC_240 + "\n"
            + APP_NEW + "\t" + GLIBC_242 + "\n"
            + APP_NEW + "\t/nix/store/ffffffffffffffffffffffffffffffff-glibc-locales-2.42-47\n";
        Map<String, GlibcLogic.Range> ranges = GlibcLogic.parseClosureGlibc(out);
        check("2.40".equals(ranges.get(APP_OLD).oldest) && "2.42".equals(ranges.get(APP_OLD).newest)
            && "2.42".equals(ranges.get(APP_NEW).oldest) && ranges.size() == 2,
            "the glibc range of each closure");
        check(Collections.singletonList(APP_OLD).equals(GlibcLogic.olderThan(ranges, "2.42")),
            "a package on an older glibc than the driver's");
        check(GlibcLogic.olderThan(ranges, "2.40").isEmpty(), "a driver on the oldest glibc suits every package");

        checkClosureCmd();
        System.out.println("GlibcLogicTest: " + passed + " checks passed");
    }

    /** Runs the closure command against a stub nix-store. */
    private static void checkClosureCmd() throws Exception {
        if (!new File("/bin/sh").canExecute()) return;
        Path tmp = Files.createTempDirectory("oronix-glibc-");
        Path stub = tmp.resolve("nix-store");
        Files.write(stub, ("#!/bin/sh\n"
            + "[ \"$1\" = -qR ] || exit 2\n"
            + "case \"$2\" in\n"
            + "  " + APP_OLD + ") printf '%s\\n' \"$2\" " + GLIBC_240 + " ;;\n"
            + "  " + APP_NEW + ") printf '%s\\n' \"$2\" " + GLIBC_242 + " ;;\n"
            + "  *) exit 1 ;;\n"
            + "esac\n").getBytes(StandardCharsets.UTF_8));
        stub.toFile().setExecutable(true);
        List<String> paths = Arrays.asList(APP_OLD, APP_NEW);
        ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", GlibcLogic.buildClosureGlibcCmd(paths));
        pb.environment().put("PATH", tmp + ":" + pb.environment().getOrDefault("PATH", "/usr/bin:/bin"));
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        check(p.waitFor() == 0 && (APP_OLD + "\t" + GLIBC_240 + "\n" + APP_NEW + "\t" + GLIBC_242 + "\n").equals(output),
            "closure command lists each package's glibc: " + output);

        ProcessBuilder bad = new ProcessBuilder("/bin/sh", "-c",
            GlibcLogic.buildClosureGlibcCmd(Collections.singletonList(
                "/nix/store/9999999999999999999999999999999z-missing")));
        bad.environment().put("PATH", tmp + ":" + bad.environment().getOrDefault("PATH", "/usr/bin:/bin"));
        Process pb2 = bad.start();
        pb2.getInputStream().readAllBytes();
        check(pb2.waitFor() != 0, "a failed closure query fails the command");
    }
}
