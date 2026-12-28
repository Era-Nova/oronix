package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.zip.GZIPOutputStream;

/** Pure-JVM unit tests for NixCommonLogic and JsonStream. */
public final class NixCommonLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static JsonStream stream(String s) {
        return new JsonStream(new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8)));
    }

    private static void writeTarEntry(ByteArrayOutputStream out, String name, byte type, byte[] content) throws IOException {
        byte[] hdr = new byte[512];
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nb, 0, hdr, 0, Math.min(nb.length, 100));
        putOctal(hdr, 100, 8, type == '5' ? 0755 : 0644);
        long size = content != null ? content.length : 0L;
        putOctal(hdr, 124, 12, size);
        putOctal(hdr, 136, 12, 1700000000L);
        hdr[156] = type;
        System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, hdr, 257, 6);
        hdr[263] = '0';
        hdr[264] = '0';
        for (int i = 148; i < 156; i++) hdr[i] = ' ';
        long sum = 0;
        for (byte b : hdr) sum += (b & 0xff);
        putOctal(hdr, 148, 8, sum);
        out.write(hdr);
        if (content != null && content.length > 0) {
            out.write(content);
            int pad = (512 - (content.length % 512)) % 512;
            if (pad > 0) out.write(new byte[pad]);
        }
    }

    private static void putOctal(byte[] buf, int off, int len, long val) {
        String oct = Long.toOctalString(val);
        int digits = len - 1;
        while (oct.length() < digits) oct = "0" + oct;
        byte[] b = oct.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, b.length - digits, buf, off, digits);
        buf[off + digits] = 0;
    }

    private static String paxRecord(String key, String value) {
        String body = " " + key + "=" + value + "\n";
        int total = body.getBytes(StandardCharsets.UTF_8).length + 1;
        while (true) {
            String s = total + body;
            int byteLen = s.getBytes(StandardCharsets.UTF_8).length;
            if (byteLen == total) return s;
            total = byteLen;
        }
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(raw);
        }
        return bos.toByteArray();
    }

    private static void testNixCommonLogic() throws Exception {
        check("https://raw.githubusercontent.com/Era-Nova/oronix-packages/master".equals(NixCommonLogic.ORONIX_PACKAGES_RAW_BASE), "raw base");
        check("default-opengl-driver".equals(NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_NAME), "default opengl-driver gcroot name");
        check("/nix/var/nix/gcroots/oronix/default-opengl-driver".equals(NixCommonLogic.DEFAULT_OPENGL_DRIVER_GCROOT_PATH),
            "default opengl-driver gcroot path");

        check(NixCommonLogic.isValidStorePath("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source"), "valid store path");
        check(!NixCommonLogic.isValidStorePath(null), "null store path");
        check(!NixCommonLogic.isValidStorePath("/nix/store/short-name"), "short hash rejected");
        check(!NixCommonLogic.isValidStorePath("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-a/b"), "nested slash rejected");
        check(!NixCommonLogic.isValidStorePath("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-a b"), "space rejected");

        check("github:qrzbing/oronix-packages".equals(NixCommonLogic.normalizeFlakeUrl("  github:qrzbing/oronix-packages  ")), "trim github url");
        check("path:/etc/oronix/flake".equals(NixCommonLogic.normalizeFlakeUrl("path:/etc/oronix/flake")), "path url");
        String localEnc = NixCommonLogic.buildLocalFlakeRef(
            "/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source",
            "sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=");
        check("path:/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source?narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2BrRwNQfgO/2MKego1Xoc%3D"
            .equals(localEnc), "buildLocalFlakeRef encodes + and =");
        check(localEnc.equals(NixCommonLogic.normalizeFlakeUrl(localEnc)), "normalizeFlakeUrl accepts percent-encoded path+narHash");
        String localRawB64 = "path:/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source?narHash=sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=";
        check(localRawB64.equals(NixCommonLogic.normalizeFlakeUrl(localRawB64)), "normalizeFlakeUrl accepts raw base64 path+narHash");
        check(NixCommonLogic.buildLocalFlakeRef("/tmp/bad", "sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=").isEmpty(),
            "buildLocalFlakeRef rejects non-store path");
        check("nar-vgmdc5mrvn9byp02".equals(NixCommonLogic.fallbackRevFromStorePath(
            "/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source")),
            "fallbackRevFromStorePath is deterministic content-addressed prefix");
        check(NixCommonLogic.fallbackRevFromStorePath("/tmp/bad").isEmpty()
            && NixCommonLogic.fallbackRevFromStorePath(null).isEmpty(),
            "fallbackRevFromStorePath rejects invalid store paths");
        check(NixCommonLogic.normalizeFlakeUrl("github:a/b#attr").isEmpty(), "reject # fragment");
        check(NixCommonLogic.normalizeFlakeUrl("github:a/b;id").isEmpty(), "reject shell metachar");
        check(NixCommonLogic.normalizeFlakeUrl("file:///etc/passwd").isEmpty(), "reject file://");

        check("boom".equals(NixCommonLogic.extractError(1, "\u001b[31merror:\u001b[0m boom\n")), "extracts ANSI error line");
        String kill = NixCommonLogic.extractError(137, "building...");
        check(kill.contains("137") && kill.contains("SIGKILL") && kill.contains("building..."), "137 prefixes SIGKILL");
        check("exit 137 (SIGKILL)".equals(NixCommonLogic.extractError(137, "")), "137 empty output");
        check("tail line".equals(NixCommonLogic.extractError(2, "tail line\n")), "falls back to tail output");

        /* Multi-line Nix error extraction & profile file-collision parsing */
        String nix223Collision =
            "\u001b[31;1merror:\u001b[0m An existing package already provides the following file:\n"
            + "\n"
            + "         \u001b[35;1m/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-dart-3.10.0/bin/dart\u001b[0m\n"
            + "\n"
            + "       This is the conflicting file from the new package:\n"
            + "\n"
            + "         \u001b[35;1m/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-flutter-3.50.3/bin/dart\u001b[0m\n"
            + "\n"
            + "       To remove the existing package:\n"
            + "\n"
            + "         nix profile remove dart\n"
            + "\n"
            + "       The new package can also be installed next to the existing one by assigning a different priority.\n"
            + "       The conflicting packages have a priority of 5.\n"
            + "       To prioritise the new package:\n"
            + "\n"
            + "         nix profile install 'path:/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source#flutter' --priority 4\n"
            + "\n"
            + "       To prioritise the existing package:\n"
            + "\n"
            + "         nix profile install 'path:/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source#flutter' --priority 6\n";
        NixCommonLogic.ProfileConflict pc223 = NixCommonLogic.parseProfileConflict(nix223Collision);
        check(pc223 != null
            && "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-dart-3.10.0/bin/dart".equals(pc223.existingFilePath)
            && "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-flutter-3.50.3/bin/dart".equals(pc223.newFilePath)
            && "bin/dart".equals(pc223.relativePath)
            && "/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-dart-3.10.0".equals(pc223.existingStorePath)
            && "dart-3.10.0".equals(pc223.existingPkgName)
            && "/nix/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-flutter-3.50.3".equals(pc223.newStorePath)
            && "flutter-3.50.3".equals(pc223.newPkgName)
            && "dart".equals(pc223.existingProfileKey)
            && pc223.hasConflictPriority && pc223.conflictPriority == 5
            && pc223.prioritizeNewPriority == 4 && pc223.prioritizeExistingPriority == 6,
            "parseProfileConflict extracts full Nix 2.23 collision details");
        String extracted223 = NixCommonLogic.extractError(1, nix223Collision);
        check(extracted223.contains("bin/dart")
            && extracted223.contains("dart-3.10.0")
            && extracted223.contains("flutter-3.50.3")
            && extracted223.contains("priority 5"),
            "extractError formats profile collision with file and both packages: " + extracted223);

        String nix235NegCollision =
            "error: An existing package already provides the following file:\n"
            + "  /nix/store/cccccccccccccccccccccccccccccccc-tool-a-1.0/share/man/man1/tool.1.gz\n"
            + "This is the conflicting file from the new package:\n"
            + "  /nix/store/dddddddddddddddddddddddddddddddd-tool-b-2.0/share/man/man1/tool.1.gz\n"
            + "To remove the existing package:\n"
            + "  nix profile remove --profile /nix/var/nix/profiles/oronix/inst/profile 'tool-a'\n"
            + "The conflicting packages have a priority of 0.\n"
            + "To prioritize the new package:\n"
            + "  nix profile add nixpkgs#tool-b --priority -1\n"
            + "To prioritize the existing package:\n"
            + "  nix profile add nixpkgs#tool-b --priority 1\n";
        NixCommonLogic.ProfileConflict pcNeg = NixCommonLogic.parseProfileConflict(nix235NegCollision);
        check(pcNeg != null
            && "share/man/man1/tool.1.gz".equals(pcNeg.relativePath)
            && "tool-a".equals(pcNeg.existingProfileKey)
            && pcNeg.conflictPriority == 0
            && pcNeg.prioritizeNewPriority == -1
            && pcNeg.prioritizeExistingPriority == 1,
            "parseProfileConflict handles Nix 2.24+ add syntax, quoted remove key, and negative priority");
        check(NixCommonLogic.parseProfileConflict("error: An existing package already provides the following file:\n") == null,
            "parseProfileConflict returns null when no conflicting paths are present");
        check(NixCommonLogic.parseProfileConflict("error: something else\n") == null,
            "parseProfileConflict ignores unrelated errors");

        String builderErr =
            "error: builder for '/nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-demo.drv' failed with exit code 1;\n"
            + "       last 10 log lines:\n"
            + "       > cc: fatal error: missing.h\n"
            + "       > compilation terminated.\n"
            + "warning: trailing warning ignored\n";
        String extractedBuilder = NixCommonLogic.extractError(1, builderErr);
        check(extractedBuilder.contains("failed with exit code 1;")
            && extractedBuilder.contains("last 10 log lines:")
            && extractedBuilder.contains("> cc: fatal error: missing.h")
            && !extractedBuilder.contains("trailing warning"),
            "extractError preserves indented continuation lines after trailing ';' and stops at warning");

        String evalWithTrace =
            "error:\n"
            + "       … while evaluating the attribute 'foo'\n"
            + "       error: attribute 'foo' missing\n"
            + "       at /nix/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-source/default.nix:10:5:\n"
            + "           9|   a = 1;\n";
        check("attribute 'foo' missing".equals(NixCommonLogic.extractError(1, evalWithTrace)),
            "extractError keeps complete single-line eval errors concise without trailing source snippet");

        /* Shared prefetch & flake.lock helpers */
        String preCmd = NixCommonLogic.buildPrefetchTarballCmd("/tmp/oronix-flake-1.tar.gz", "source");
        check(("exec /bin/sh '/etc/oronix/scripts/nix-query.sh' 'prefetch-tarball' 'source'"
                + " 'file:///tmp/oronix-flake-1.tar.gz'\n").equals(preCmd),
            "buildPrefetchTarballCmd delegates to nix-query.sh with quoted name and file:// url: " + preCmd);
        String preQuotedCmd = NixCommonLogic.buildPrefetchTarballCmd("/tmp/dir with space/a'b.tar.gz", "src-1");
        check(preQuotedCmd.startsWith("exec /bin/sh '/etc/oronix/scripts/nix-query.sh' 'prefetch-tarball' 'src-1' ")
            && preQuotedCmd.contains("a'\\''b.tar.gz"),
            "buildPrefetchTarballCmd safely quotes spaces and apostrophes");
        for (String[] badPre : new String[][]{
                { null, "source" }, { " ", "source" }, { "/tmp/a\nb", "source" }, { "/tmp/a\0b", "source" },
                { "/tmp/a", null }, { "/tmp/a", "" }, { "/tmp/a", "a/b" }, { "/tmp/a", "a\nb" } }) {
            boolean threw = false;
            try { NixCommonLogic.buildPrefetchTarballCmd(badPre[0], badPre[1]); }
            catch (IllegalArgumentException e) { threw = true; }
            check(threw, "buildPrefetchTarballCmd rejects invalid args");
        }
        NixCommonLogic.PrefetchResult pr = NixCommonLogic.parsePrefetchJson(
            "warning: noisy line\n{\"hash\":\"sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=\","
            + "\"storePath\":\"/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source\"}\n");
        check("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source".equals(pr.storePath)
            && "sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=".equals(pr.narHash),
            "NixCommonLogic.parsePrefetchJson parses valid output");
        List<String> lockPaths = NixCommonLogic.parseFlakeLockInputStorePaths(
            "{\"nodes\":{\"nixpkgs\":{\"locked\":{\"type\":\"github\",\"narHash\":\"sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=\"}},"
            + "\"local\":{\"locked\":{\"type\":\"path\",\"narHash\":\"sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=\"}}}}");
        check(lockPaths.size() == 1
            && "/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source".equals(lockPaths.get(0)),
            "NixCommonLogic.parseFlakeLockInputStorePaths computes non-path fixed-output store paths");
        String prePathsCmd = NixCommonLogic.buildPrefetchStorePathsCmd(
            Arrays.asList("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source", "bad/path"),
            "https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10");
        check(("exec /bin/sh '/etc/oronix/scripts/nix-query.sh' 'prefetch-store-paths'"
                + " 'https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10'"
                + " '/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source'\n").equals(prePathsCmd),
            "NixCommonLogic.buildPrefetchStorePathsCmd delegates to nix-query.sh and filters invalid paths: " + prePathsCmd);
        String prePathsNoSubCmd = NixCommonLogic.buildPrefetchStorePathsCmd(
            Collections.singletonList("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source"), null);
        check(("exec /bin/sh '/etc/oronix/scripts/nix-query.sh' 'prefetch-store-paths' ''"
                + " '/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source'\n").equals(prePathsNoSubCmd),
            "buildPrefetchStorePathsCmd passes empty substituter arg when null");
        check(NixCommonLogic.buildPrefetchStorePathsCmd(Collections.emptyList(), "").isEmpty(),
            "buildPrefetchStorePathsCmd empty on empty list");
        check(NixCommonLogic.buildPrefetchStorePathsCmd(Collections.singletonList("bad/path"), "").isEmpty(),
            "buildPrefetchStorePathsCmd empty when all paths invalid");
        if (new File("/bin/sh").canExecute()) {
            verifyNixQueryCommonShell(preCmd, preQuotedCmd, prePathsCmd, prePathsNoSubCmd);
        }
    }

    private static String rewriteNixQueryToRepo(String cmd) {
        String guest = GuestConfigLogic.shQuote(GuestScriptAssets.guestBinPath("nix-query.sh"));
        String local = GuestConfigLogic.shQuote(new File("app/assets/scripts/bin/nix-query.sh").getAbsolutePath());
        String out = cmd.replace(guest, local);
        check(!out.equals(cmd), "rewrote guest nix-query.sh path");
        return out;
    }

    private static void verifyNixQueryCommonShell(String preCmd, String preQuotedCmd,
                                                  String prePathsCmd, String prePathsNoSubCmd) throws Exception {
        Path tmp = Files.createTempDirectory("oronix-nix-query-common-");
        try {
            Path bin = Files.createDirectory(tmp.resolve("bin"));
            Path log = tmp.resolve("cmd.log");
            Path rcFile = tmp.resolve("store.rc");

            String nixStub = "#!/bin/sh\n"
                + "printf 'env NIX_REMOTE=%s SSL_CERT_FILE=%s NIX_SSL_CERT_FILE=%s\\n'"
                + " \"${NIX_REMOTE-UNSET}\" \"${SSL_CERT_FILE-UNSET}\" \"${NIX_SSL_CERT_FILE-UNSET}\" >> "
                + GuestConfigLogic.shQuote(log.toString()) + "\n"
                + "line='nix'\n"
                + "for a in \"$@\"; do line=\"$line [$a]\"; done\n"
                + "printf '%s\\n' \"$line\" >> " + GuestConfigLogic.shQuote(log.toString()) + "\n"
                + "printf '{\"ok\":true}\\n'\n";
            String storeStub = "#!/bin/sh\n"
                + "printf 'env NIX_REMOTE=%s SSL_CERT_FILE=%s NIX_SSL_CERT_FILE=%s\\n'"
                + " \"${NIX_REMOTE-UNSET}\" \"${SSL_CERT_FILE-UNSET}\" \"${NIX_SSL_CERT_FILE-UNSET}\" >> "
                + GuestConfigLogic.shQuote(log.toString()) + "\n"
                + "line='nix-store'\n"
                + "for a in \"$@\"; do line=\"$line [$a]\"; done\n"
                + "printf '%s\\n' \"$line\" >> " + GuestConfigLogic.shQuote(log.toString()) + "\n"
                + "if [ -f " + GuestConfigLogic.shQuote(rcFile.toString()) + " ]; then exit \"$(cat "
                + GuestConfigLogic.shQuote(rcFile.toString()) + ")\"; fi\n"
                + "exit 0\n";
            Path nixBin = bin.resolve("nix");
            Path storeBin = bin.resolve("nix-store");
            Files.write(nixBin, nixStub.getBytes(StandardCharsets.UTF_8));
            Files.write(storeBin, storeStub.getBytes(StandardCharsets.UTF_8));
            nixBin.toFile().setExecutable(true);
            storeBin.toFile().setExecutable(true);

            /* 1. prefetch-tarball execution, env, and safe quoting */
            ProcessBuilder pbPre = new ProcessBuilder("/bin/sh", "-c", rewriteNixQueryToRepo(preCmd));
            pbPre.environment().put("PATH", bin + ":" + pbPre.environment().getOrDefault("PATH", "/usr/bin:/bin"));
            Process pPre = pbPre.start();
            String outPre = new String(pPre.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int rcPre = pPre.waitFor();
            String logPre = Files.readString(log);
            check(rcPre == 0 && outPre.contains("{\"ok\":true}")
                && logPre.contains("env NIX_REMOTE= SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt")
                && logPre.contains("nix [store] [prefetch-file] [--unpack] [--json] [--name] [source] [file:///tmp/oronix-flake-1.tar.gz]"),
                "nix-query.sh prefetch-tarball passes exact argv and Nix env: " + logPre);

            Files.deleteIfExists(log);
            ProcessBuilder pbQ = new ProcessBuilder("/bin/sh", "-c", rewriteNixQueryToRepo(preQuotedCmd));
            pbQ.environment().put("PATH", bin + ":" + pbQ.environment().getOrDefault("PATH", "/usr/bin:/bin"));
            Process pQ = pbQ.start();
            pQ.getInputStream().readAllBytes();
            check(pQ.waitFor() == 0
                && Files.readString(log).contains("[file:///tmp/dir with space/a'b.tar.gz]"),
                "nix-query.sh preserves spaces and apostrophes in tarball path");

            /* 2. prefetch-store-paths with substituters vs without, and exit code 0 / 1->0 / 137->137 */
            String rewPreSub = rewriteNixQueryToRepo(prePathsCmd);
            for (int[] tc : new int[][]{ { 0, 0 }, { 1, 0 }, { 137, 137 } }) {
                Files.deleteIfExists(log);
                Files.write(rcFile, (tc[0] + "\n").getBytes(StandardCharsets.UTF_8));
                ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", rewPreSub);
                pb.environment().put("PATH", bin + ":" + pb.environment().getOrDefault("PATH", "/usr/bin:/bin"));
                pb.redirectErrorStream(true);
                Process p = pb.start();
                p.getInputStream().readAllBytes();
                int got = p.waitFor();
                String gotLog = Files.readString(log);
                check(got == tc[1]
                    && gotLog.contains("nix-store [-r] [--ignore-unknown] [--option] [max-jobs] [0] [--option] [fallback] [true]"
                        + " [--option] [connect-timeout] [3] [--option] [download-attempts] [1]"
                        + " [--option] [substituters] [https://mirrors.tuna.tsinghua.edu.cn/nix-channels/store?priority=10]"
                        + " [--option] [extra-substituters] [] [/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source]"),
                    "prefetch-store-paths (with sub) nix-store exit " + tc[0] + " -> " + tc[1] + " (got " + got + "): " + gotLog);
            }

            Files.deleteIfExists(log);
            Files.write(rcFile, "0\n".getBytes(StandardCharsets.UTF_8));
            ProcessBuilder pbNoSub = new ProcessBuilder("/bin/sh", "-c", rewriteNixQueryToRepo(prePathsNoSubCmd));
            pbNoSub.environment().put("PATH", bin + ":" + pbNoSub.environment().getOrDefault("PATH", "/usr/bin:/bin"));
            Process pNoSub = pbNoSub.start();
            pNoSub.getInputStream().readAllBytes();
            int rcNoSub = pNoSub.waitFor();
            String logNoSub = Files.readString(log);
            check(rcNoSub == 0
                && logNoSub.contains("nix-store [-r] [--ignore-unknown] [--option] [max-jobs] [0] [--option] [fallback] [true]"
                    + " [--option] [connect-timeout] [3] [--option] [download-attempts] [1]"
                    + " [/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source]")
                && !logNoSub.contains("[substituters]") && !logNoSub.contains("[extra-substituters]"),
                "prefetch-store-paths (empty sub) relies on nix.conf substituters: " + logNoSub);

            /* 3. NixCommonLogic.buildFlakeMetadataCmd (refresh, no_write_lock=0) */
            Files.deleteIfExists(log);
            String fmCmd = NixCommonLogic.buildFlakeMetadataCmd("github:qrzbing/nur-packages");
            ProcessBuilder pbFm = new ProcessBuilder("/bin/sh", "-c", rewriteNixQueryToRepo(fmCmd));
            pbFm.environment().put("PATH", bin + ":" + pbFm.environment().getOrDefault("PATH", "/usr/bin:/bin"));
            Process pFm = pbFm.start();
            pFm.getInputStream().readAllBytes();
            int rcFm = pFm.waitFor();
            String logFm = Files.readString(log);
            check(rcFm == 0
                && logFm.contains("nix [flake] [metadata] [--refresh] [--json] [--option] [flake-registry] []"
                    + " [--option] [connect-timeout] [15] [--option] [stalled-download-timeout] [30]"
                    + " [github:qrzbing/nur-packages]")
                && !logFm.contains("[--no-write-lock-file]"),
                "nix-query.sh flake-metadata (refresh, no_write_lock=0): " + logFm);

            /* 4. Unknown subcommand exits 2 */
            String localQuery = new File("app/assets/scripts/bin/nix-query.sh").getAbsolutePath();
            Process pBad = new ProcessBuilder("/bin/sh", localQuery, "bogus-op").start();
            pBad.getInputStream().readAllBytes();
            pBad.getErrorStream().readAllBytes();
            check(pBad.waitFor() == 2, "nix-query.sh exits 2 on unknown subcommand");
        } finally {
            Files.deleteIfExists(tmp.resolve("cmd.log"));
            Files.deleteIfExists(tmp.resolve("store.rc"));
            File[] kids = tmp.resolve("bin").toFile().listFiles();
            if (kids != null) for (File k : kids) k.delete();
            tmp.resolve("bin").toFile().delete();
            tmp.toFile().delete();
        }
    }

    private static void testGithubFlakeRefParsing() {
        String sha = "1234567890abcdef1234567890abcdef12345678";
        String sriHash = "sha256-HdEanAha7Eka0V3X9gimwgH+rRwNQfgO/2MKego1Xoc=";

        NixCommonLogic.GithubFlakeRef r1 = NixCommonLogic.parseGithubFlakeRef("github:qrzbing/oronix-packages");
        check(r1 != null && "qrzbing".equals(r1.owner) && "oronix-packages".equals(r1.repo)
            && r1.ref.isEmpty() && r1.narHash.isEmpty()
            && "https://github.com/qrzbing/oronix-packages/archive/HEAD.tar.gz".equals(r1.archiveUrl())
            && ("github:qrzbing/oronix-packages/" + sha).equals(r1.lockedFlakeUrl(sha))
            && ("github:qrzbing/oronix-packages/" + sha
                + "?narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2BrRwNQfgO/2MKego1Xoc%3D").equals(r1.lockedFlakeUrl(sha, sriHash))
            && ("github:qrzbing/oronix-packages/" + sha).equals(r1.lockedFlakeUrl(sha, "invalid-hash"))
            && r1.lockedFlakeUrl("bad-rev", sriHash).isEmpty(),
            "bare github:owner/repo parses, builds HEAD archive URL, and formats lockedFlakeUrl with optional narHash");

        NixCommonLogic.GithubFlakeRef r2 = NixCommonLogic.parseGithubFlakeRef("  github:qrzbing/nur-packages  ");
        check(r2 != null && "qrzbing".equals(r2.owner) && "nur-packages".equals(r2.repo)
            && "https://github.com/qrzbing/nur-packages/archive/HEAD.tar.gz".equals(r2.archiveUrl()),
            "trimmed github:owner/repo");

        NixCommonLogic.GithubFlakeRef rBranch = NixCommonLogic.parseGithubFlakeRef("github:owner_1/repo.nix/v1.2-RC1");
        check(rBranch != null && "owner_1".equals(rBranch.owner) && "repo.nix".equals(rBranch.repo)
            && "v1.2-RC1".equals(rBranch.ref)
            && "https://github.com/owner_1/repo.nix/archive/v1.2-RC1.tar.gz".equals(rBranch.archiveUrl()),
            "github:owner/repo/branch preserves case and repo dot");

        NixCommonLogic.GithubFlakeRef rLocked = NixCommonLogic.parseGithubFlakeRef(
            "github:qrzbing/nur-packages/" + sha
            + "?narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2BrRwNQfgO/2MKego1Xoc%3D");
        check(rLocked != null && sha.equals(rLocked.ref) && sriHash.equals(rLocked.narHash)
            && ("https://github.com/qrzbing/nur-packages/archive/" + sha + ".tar.gz").equals(rLocked.archiveUrl()),
            "github:owner/repo/sha?narHash=... decodes uppercase %2B/%3D");

        NixCommonLogic.GithubFlakeRef rLockedLowerPct = NixCommonLogic.parseGithubFlakeRef(
            "github:qrzbing/nur-packages/" + sha
            + "?narHash=sha256-HdEanAha7Eka0V3X9gimwgH%2brRwNQfgO%2f2MKego1Xoc%3d");
        check(rLockedLowerPct != null && sriHash.equals(rLockedLowerPct.narHash),
            "decodes lowercase %2b/%2f/%3d in ?narHash=");

        NixCommonLogic.GithubFlakeRef rLockedRawB64 = NixCommonLogic.parseGithubFlakeRef(
            "github:qrzbing/nur-packages/" + sha + "?narHash=" + sriHash);
        check(rLockedRawB64 != null && sriHash.equals(rLockedRawB64.narHash),
            "accepts raw +/=/ in ?narHash=");

        NixCommonLogic.GithubFlakeRef rQRef = NixCommonLogic.parseGithubFlakeRef("github:owner/repo?ref=release/25.05");
        check(rQRef != null && "release/25.05".equals(rQRef.ref)
            && "https://github.com/owner/repo/archive/release/25.05.tar.gz".equals(rQRef.archiveUrl()),
            "github:owner/repo?ref=release/25.05");

        NixCommonLogic.GithubFlakeRef rQRefEnc = NixCommonLogic.parseGithubFlakeRef("github:owner/repo?ref=release%2F25.05");
        check(rQRefEnc != null && "release/25.05".equals(rQRefEnc.ref), "decodes %2F in ?ref=");

        NixCommonLogic.GithubFlakeRef rQRev = NixCommonLogic.parseGithubFlakeRef(
            "github:owner/repo?rev=" + sha.toUpperCase(java.util.Locale.ROOT));
        check(rQRev != null && sha.equals(rQRev.ref)
            && ("https://github.com/owner/repo/archive/" + sha + ".tar.gz").equals(rQRev.archiveUrl()),
            "github:owner/repo?rev=... normalizes hex lowercase");

        /* Rejections: unsupported params, simultaneous ref+rev, duplicate narHash, traversal, injection, non-github */
        String[] badUrls = {
            null, "", "gitlab:owner/repo", "path:/etc/oronix/flake", "https://github.com/owner/repo",
            "github:owner", "github:owner/repo/", "github:owner/repo/a/b",
            "github:owner/repo?dir=subdir",
            "github:owner/repo?host=git.example.com",
            "github:owner/repo?submodules=1",
            "github:owner/repo?foo=bar",
            "github:owner/repo?",
            "github:owner/repo?ref=",
            "github:owner/repo?rev=not-a-sha",
            "github:owner/repo?narHash=bad",
            "github:owner/repo?narHash=" + sriHash + "&narHash=" + sriHash,
            "github:owner/repo?ref=main&rev=" + sha,
            "github:owner/repo?rev=" + sha + "&ref=main",
            "github:owner/repo/main?ref=dev",
            "github:owner/repo/main?rev=" + sha,
            "github:owner/repo?ref=a&ref=b",
            "github:../evil/repo", "github:owner/..", "github:owner/.", "github:owner/a..b",
            "github:-bad/repo", "github:bad-/repo", "github:owner/-repo", "github:owner/.hidden",
            "github:owner/repo/..", "github:owner/repo/.hidden", "github:owner/repo/-flag",
            "github:owner/repo?ref=a/../b", "github:owner/repo?ref=%2e%2e",
            "github:owner/repo?ref=/leading", "github:owner/repo?ref=trailing/",
            "github:owner/repo?ref=a//b", "github:owner/repo?ref=branch.lock",
            "github:owner/repo;id", "github:owner/repo#attr", "github:owner/repo?ref=a%20b"
        };
        for (String bad : badUrls) {
            check(NixCommonLogic.parseGithubFlakeRef(bad) == null, "rejects unsupported/invalid github flake: " + bad);
        }
        check(NixCommonLogic.buildGithubArchiveUrl("../bad", "repo", "").isEmpty(), "buildGithubArchiveUrl validates owner");
        check(NixCommonLogic.buildGithubArchiveUrl("owner", "..", "").isEmpty(), "buildGithubArchiveUrl validates repo");
        check(NixCommonLogic.buildGithubArchiveUrl("owner", "repo", "a/../b").isEmpty(), "buildGithubArchiveUrl validates ref");
    }

    private static void testGithubArchiveRevExtraction() throws Exception {
        String sha1 = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";
        String sha2 = "fedcba9876543210fedcba9876543210fedcba98";

        /* 1. PAX global header comment=<40-hex-sha> takes priority even when dir has branch name */
        ByteArrayOutputStream tar1 = new ByteArrayOutputStream();
        byte[] pax1 = paxRecord("comment", sha1).getBytes(StandardCharsets.UTF_8);
        writeTarEntry(tar1, "pax_global_header", (byte) 'g', pax1);
        writeTarEntry(tar1, "oronix-packages-master/", (byte) '5', null);
        writeTarEntry(tar1, "oronix-packages-master/flake.nix", (byte) '0', "{}".getBytes(StandardCharsets.UTF_8));
        tar1.write(new byte[1024]);
        check(sha1.equals(NixCommonLogic.extractGithubArchiveRev(gzip(tar1.toByteArray()))),
            "extracts 40-hex SHA from PAX pax_global_header comment=");

        /* 2. PAX global header with preceding UTF-8 multibyte key + uppercase SHA */
        ByteArrayOutputStream tar2 = new ByteArrayOutputStream();
        byte[] pax2 = (paxRecord("SCHILY.note", "中文注释") + paxRecord("comment", sha2.toUpperCase(java.util.Locale.ROOT)))
            .getBytes(StandardCharsets.UTF_8);
        writeTarEntry(tar2, "pax_global_header", (byte) 'g', pax2);
        writeTarEntry(tar2, "repo-main/", (byte) '5', null);
        tar2.write(new byte[1024]);
        check(sha2.equals(NixCommonLogic.extractGithubArchiveRev(gzip(tar2.toByteArray()))),
            "PAX byte-length framing handles multibyte UTF-8 records and lowercases SHA");

        /* 3. Fallback to first top-level directory <repo>-<40-hex-sha>/ without PAX header */
        ByteArrayOutputStream tar3 = new ByteArrayOutputStream();
        writeTarEntry(tar3, "oronix-packages-" + sha1 + "/", (byte) '5', null);
        writeTarEntry(tar3, "oronix-packages-" + sha1 + "/flake.nix", (byte) '0', "{}".getBytes(StandardCharsets.UTF_8));
        tar3.write(new byte[1024]);
        check(sha1.equals(NixCommonLogic.extractGithubArchiveRev(gzip(tar3.toByteArray()))),
            "extracts 40-hex SHA from top-level directory when PAX header absent");

        /* 4. Leading "./" dir skipped; file entry <repo>-<sha>/flake.nix works */
        ByteArrayOutputStream tar4 = new ByteArrayOutputStream();
        writeTarEntry(tar4, "./", (byte) '5', null);
        writeTarEntry(tar4, "./nur-packages-" + sha2 + "/flake.nix", (byte) '0', "{}".getBytes(StandardCharsets.UTF_8));
        tar4.write(new byte[1024]);
        check(sha2.equals(NixCommonLogic.extractGithubArchiveRev(gzip(tar4.toByteArray()))),
            "skips leading ./ and extracts SHA from first file entry top-level dir");

        /* 5. Invalid PAX comment falls back to top-level dir; GNU LongName 'L' supported */
        ByteArrayOutputStream tar5 = new ByteArrayOutputStream();
        writeTarEntry(tar5, "pax_global_header", (byte) 'g', paxRecord("comment", "not-a-sha").getBytes(StandardCharsets.UTF_8));
        String longDir = "very-long-repository-name-exceeding-standard-tar-field-width-prefix-" + sha1 + "/flake.nix";
        writeTarEntry(tar5, "././@LongLink", (byte) 'L', (longDir + "\0").getBytes(StandardCharsets.UTF_8));
        writeTarEntry(tar5, "truncated", (byte) '0', "{}".getBytes(StandardCharsets.UTF_8));
        tar5.write(new byte[1024]);
        check(sha1.equals(NixCommonLogic.extractGithubArchiveRev(gzip(tar5.toByteArray()))),
            "invalid PAX comment falls back to GNU LongName top-level dir");

        /* 6. PAX per-file 'x' path= supported */
        ByteArrayOutputStream tar6 = new ByteArrayOutputStream();
        writeTarEntry(tar6, "PaxHeader/x", (byte) 'x',
            paxRecord("path", "long-repo-pax-" + sha2 + "/flake.nix").getBytes(StandardCharsets.UTF_8));
        writeTarEntry(tar6, "placeholder", (byte) '0', "{}".getBytes(StandardCharsets.UTF_8));
        tar6.write(new byte[1024]);
        check(sha2.equals(NixCommonLogic.extractGithubArchiveRev(gzip(tar6.toByteArray()))),
            "extracts SHA from PAX per-file path=");

        /* 7. Absent / bare SHA / corrupt / truncated / oversized metadata return "" cleanly */
        ByteArrayOutputStream tarNoSha = new ByteArrayOutputStream();
        writeTarEntry(tarNoSha, "oronix-packages-master/", (byte) '5', null);
        tarNoSha.write(new byte[1024]);
        check(NixCommonLogic.extractGithubArchiveRev(gzip(tarNoSha.toByteArray())).isEmpty(),
            "branch-only tarball without PAX comment returns empty");

        ByteArrayOutputStream tarBareSha = new ByteArrayOutputStream();
        writeTarEntry(tarBareSha, sha1 + "/flake.nix", (byte) '0', "{}".getBytes(StandardCharsets.UTF_8));
        tarBareSha.write(new byte[1024]);
        check(NixCommonLogic.extractGithubArchiveRev(gzip(tarBareSha.toByteArray())).isEmpty(),
            "bare 40-hex dir without <repo>- prefix returns empty");

        check(NixCommonLogic.extractGithubArchiveRev((byte[]) null).isEmpty(), "null bytes -> empty");
        check(NixCommonLogic.extractGithubArchiveRev((java.io.InputStream) null).isEmpty(), "null stream -> empty");
        check(NixCommonLogic.extractGithubArchiveRev("<html>502 Bad Gateway</html>".getBytes(StandardCharsets.UTF_8)).isEmpty(),
            "HTML error page -> empty");

        byte[] validGz = gzip(tar1.toByteArray());
        byte[] truncatedGz = Arrays.copyOf(validGz, Math.min(validGz.length, 24));
        check(NixCommonLogic.extractGithubArchiveRev(truncatedGz).isEmpty(), "truncated gzip -> empty");

        /* Oversized PAX metadata (> MAX_REV_PROBE_META_BYTES) bails cleanly without reading payload */
        ByteArrayOutputStream tarHugePax = new ByteArrayOutputStream();
        byte[] hugePax = new byte[TarGzLogic.MAX_REV_PROBE_META_BYTES + 1024];
        System.arraycopy(pax1, 0, hugePax, 0, pax1.length);
        writeTarEntry(tarHugePax, "pax_global_header", (byte) 'g', hugePax);
        writeTarEntry(tarHugePax, "oronix-packages-" + sha1 + "/", (byte) '5', null);
        tarHugePax.write(new byte[1024]);
        check(NixCommonLogic.extractGithubArchiveRev(gzip(tarHugePax.toByteArray())).isEmpty(),
            "oversized PAX header fails closed cleanly");

        /* Adversarial PAX records: 0 length, negative length, >8-digit length, missing '=', truncated record */
        String[] badPaxPayloads = {
            "0 comment=" + sha1 + "\n",
            "-5 comment=" + sha1 + "\n",
            "123456789 comment=" + sha1 + "\n",
            "12 noequals\n",
            "99 comment=" + sha1
        };
        for (String bp : badPaxPayloads) {
            ByteArrayOutputStream tBad = new ByteArrayOutputStream();
            writeTarEntry(tBad, "pax_global_header", (byte) 'g', bp.getBytes(StandardCharsets.UTF_8));
            writeTarEntry(tBad, "oronix-packages-master/", (byte) '5', null);
            tBad.write(new byte[1024]);
            check(NixCommonLogic.extractGithubArchiveRev(gzip(tBad.toByteArray())).isEmpty(),
                "adversarial PAX record fails closed: " + bp.trim());
        }

        /* >256 KiB decompressed stream stops at MAX_REV_PROBE_BYTES without scanning unbounded data */
        ByteArrayOutputStream tarBeyondCap = new ByteArrayOutputStream();
        byte[] chunk50k = new byte[50 * 1024];
        for (int k = 0; k < 6; k++) {
            writeTarEntry(tarBeyondCap, "./", (byte) '0', chunk50k);
        }
        writeTarEntry(tarBeyondCap, "oronix-packages-" + sha1 + "/", (byte) '5', null);
        tarBeyondCap.write(new byte[1024]);
        check(NixCommonLogic.extractGithubArchiveRev(gzip(tarBeyondCap.toByteArray())).isEmpty(),
            "decompressed stream >256 KiB stops cleanly at bounded cap");
    }

    private static void testJsonStream() throws Exception {
        String doc = " { \"k\": \"hi\\n\\u2014\\ud83d\\ude80\", \"b\": true, \"f\": false, "
            + "\"n\": -42, \"skip\": [1, {\"a\": null}, \"x\\\"y\"], \"end\": 7 } ";
        JsonStream js = stream(doc);
        js.expect('{');
        check(js.readStringBytes() == 1 && js.bufEquals("k".getBytes(StandardCharsets.UTF_8)), "bufEquals key");
        js.expect(':');
        check("hi\n\u2014\uD83D\uDE80".equals(js.readString()), "escapes and surrogate pair");
        check(js.tryConsume(','), "comma 1");
        check("b".equals(js.readString()), "key b");
        js.expect(':');
        check(js.readBooleanOrSkip(), "read true");
        check(js.tryConsume(','), "comma 2");
        check("f".equals(js.readString()), "key f");
        js.expect(':');
        check(!js.readBooleanOrSkip(), "read false");
        check(js.tryConsume(','), "comma 3");
        check("n".equals(js.readString()), "key n");
        js.expect(':');
        check(js.readLongOrSkip() == -42L, "read negative long");
        check(js.tryConsume(','), "comma 4");
        check("skip".equals(js.readString()), "key skip");
        js.expect(':');
        js.skipValue(0);
        check(js.tryConsume(','), "comma 5");
        check("end".equals(js.readString()), "key end");
        js.expect(':');
        check(js.readLongOrSkip() == 7L, "read trailing long");
        js.expect('}');

        boolean eofErr = false;
        try { stream("\"unterminated").readString(); } catch (IOException e) { eofErr = true; }
        check(eofErr, "rejects unterminated string");

        StringBuilder deep = new StringBuilder();
        for (int i = 0; i < 70; i++) deep.append('[');
        for (int i = 0; i < 70; i++) deep.append(']');
        boolean depthErr = false;
        try { stream(deep.toString()).skipValue(0); } catch (IOException e) { depthErr = true; }
        check(depthErr, "rejects excessive nesting");

        /* JsonStream.quoteJson escaping & round-trip */
        check("\"\"".equals(JsonStream.quoteJson(null)) && "\"\"".equals(JsonStream.quoteJson("")),
            "quoteJson handles null and empty");
        String tricky = "quote\"slash\\bs\bff\fnl\ncr\rtab\tctrl\u0001\u001f中文🚀";
        String quoted = JsonStream.quoteJson(tricky);
        check(quoted.contains("\\\"") && quoted.contains("\\\\") && quoted.contains("\\b")
            && quoted.contains("\\f") && quoted.contains("\\n") && quoted.contains("\\r")
            && quoted.contains("\\t") && quoted.contains("\\u0001") && quoted.contains("\\u001f"),
            "quoteJson escapes all RFC 8259 control/special chars: " + quoted);
        check(tricky.equals(stream(quoted).readString()),
            "quoteJson round-trips identically through JsonStream.readString()");

        /* parseFlakeLockGithubInputs, buildFlakeMetadataCmd, parseFlakeMetadataStorePath */
        String sampleLock = "{\n"
            + "  \"nodes\": {\n"
            + "    \"nixpkgs\": {\n"
            + "      \"locked\": {\n"
            + "        \"owner\": \"NixOS\",\n"
            + "        \"repo\": \"nixpkgs\",\n"
            + "        \"rev\": \"39b5f66b5e5b20ccd09f8bb68dfb44126068fe94\",\n"
            + "        \"narHash\": \"sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=\",\n"
            + "        \"type\": \"github\"\n"
            + "      }\n"
            + "    },\n"
            + "    \"localPath\": {\n"
            + "      \"locked\": {\n"
            + "        \"path\": \"/tmp/local\",\n"
            + "        \"narHash\": \"sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=\",\n"
            + "        \"type\": \"path\"\n"
            + "      }\n"
            + "    }\n"
            + "  }\n"
            + "}\n";
        List<NixCommonLogic.LockedGithubInput> ghInputs = NixCommonLogic.parseFlakeLockGithubInputs(sampleLock);
        check(ghInputs.size() == 1
            && "nixpkgs".equals(ghInputs.get(0).nodeName)
            && "NixOS".equals(ghInputs.get(0).owner)
            && "nixpkgs".equals(ghInputs.get(0).repo)
            && "39b5f66b5e5b20ccd09f8bb68dfb44126068fe94".equals(ghInputs.get(0).rev)
            && "/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source".equals(ghInputs.get(0).storePath)
            && ghInputs.get(0).lockedFlakeUrl().equals(
                "github:NixOS/nixpkgs/39b5f66b5e5b20ccd09f8bb68dfb44126068fe94?narHash=sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A%3D"),
            "parseFlakeLockGithubInputs extracts locked github input and skips non-github nodes");

        String fmCmd = NixCommonLogic.buildFlakeMetadataCmd("github:qrzbing/nur-packages");
        check(("exec /bin/sh '/etc/oronix/scripts/nix-query.sh' 'flake-metadata' 'refresh' '0' '15' '30'"
                + " 'github:qrzbing/nur-packages'\n").equals(fmCmd),
            "NixCommonLogic.buildFlakeMetadataCmd delegates to nix-query.sh with refresh + relaxed timeouts: " + fmCmd);
        boolean badFm = false;
        try { NixCommonLogic.buildFlakeMetadataCmd("file:///etc/passwd"); }
        catch (IllegalArgumentException e) { badFm = true; }
        check(badFm, "buildFlakeMetadataCmd rejects invalid flakeUrl");
        String parsedPath = NixCommonLogic.parseFlakeMetadataStorePath(
            "warning: ignoring untrusted\n{\"path\":\"/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source\",\"locked\":{}}\n");
        check("/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source".equals(parsedPath),
            "parseFlakeMetadataStorePath extracts valid store path ignoring stderr preamble");
        check(NixCommonLogic.parseFlakeMetadataStorePath("{\"path\":\"/etc/passwd\"}").isEmpty(),
            "parseFlakeMetadataStorePath rejects non-store paths");

        String rev1 = "a1b2c3d4e5f60718293a4b5c6d7e8f9012345678";
        String rev2 = "fedcba9876543210fedcba9876543210fedcba98";
        check(rev1.equals(NixCommonLogic.parseFlakeMetadataRev(
            "warning: preamble\n{\"path\":\"/nix/store/vgmdc5mrvn9byp027m0pyj4rixgciw5r-source\","
            + "\"revision\":\"" + rev1.toUpperCase(java.util.Locale.ROOT) + "\","
            + "\"locked\":{\"rev\":\"" + rev2 + "\"}}\n")),
            "parseFlakeMetadataRev prefers top-level revision and normalizes lowercase");
        check(rev2.equals(NixCommonLogic.parseFlakeMetadataRev(
            "{\"locked\":{\"type\":\"github\",\"rev\":\"" + rev2 + "\"}}")),
            "parseFlakeMetadataRev falls back to locked.rev when revision omitted");
        check(NixCommonLogic.parseFlakeMetadataRev("{\"revision\":\"short\",\"locked\":{\"rev\":\"bad\"}}").isEmpty(),
            "parseFlakeMetadataRev rejects non-40-hex revs");
        check(NixCommonLogic.parseFlakeMetadataRev("not json").isEmpty(),
            "parseFlakeMetadataRev returns empty on malformed input");
    }

    public static void main(String[] args) throws Exception {
        testNixCommonLogic();
        testGithubFlakeRefParsing();
        testGithubArchiveRevExtraction();
        testJsonStream();
        System.out.println("NixCommonLogicTest: " + passed + " checks passed");
    }
}
