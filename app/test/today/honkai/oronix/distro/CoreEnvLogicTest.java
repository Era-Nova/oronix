package today.honkai.oronix.distro;

import java.io.IOException;
import java.util.Map;

public final class CoreEnvLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    private static void checkRejected(String json, String arch, String msg) {
        try {
            CoreEnvLogic.validateSeedManifest(json, arch);
        } catch (IOException expected) {
            passed++;
            return;
        }
        throw new AssertionError("FAIL (expected IOException): " + msg);
    }

    public static void main(String[] args) throws IOException {
        CoreEnvLogic.validateSeedManifest(
            "{\"arch\":\"aarch64-linux\",\"nixVersion\":\"2.35.6\",\"schemaVersion\":1,\"extra\":[1,{}]}",
            "aarch64-linux");
        passed++;
        checkRejected("", "aarch64-linux", "empty manifest");
        checkRejected("{\"schemaVersion\":2,\"arch\":\"aarch64-linux\"}", "aarch64-linux", "unknown schemaVersion");
        checkRejected("{\"schemaVersion\":1,\"arch\":\"x86_64-linux\"}", "aarch64-linux", "seed for another arch");
        checkRejected("{\"schemaVersion\":1,\"arch\":\"aarch64-linux\"}", "", "unsupported device");

        Map<String, String> links = CoreEnvLogic.extraLinks();
        check("bin/bash".equals(links.get("/bin/bash")), "/bin/bash");
        check("etc/ssl/certs/ca-bundle.crt".equals(links.get("/etc/ssl/certs/ca-certificates.crt")), "CA bundle");
        check(CoreEnvLogic.isUsrBinLinkName("nix") && CoreEnvLogic.isUsrBinLinkName("timeout")
            && CoreEnvLogic.isUsrBinLinkName("[") && CoreEnvLogic.isUsrBinLinkName("nix-store"),
            "every environment command is linked into /usr/bin");
        check(!CoreEnvLogic.isUsrBinLinkName("sh") && !CoreEnvLogic.isUsrBinLinkName("ldd"),
            "/usr/bin/sh and /usr/bin/ldd are left to the runtime tool sync");
        check(!CoreEnvLogic.isUsrBinLinkName("") && !CoreEnvLogic.isUsrBinLinkName("..")
            && !CoreEnvLogic.isUsrBinLinkName("a/b") && !CoreEnvLogic.isUsrBinLinkName(null), "unsafe names");
        check(CoreEnvLogic.isManagedLinkTarget("/nix/var/nix/gcroots/oronix/core/bin/git")
            && CoreEnvLogic.isManagedLinkTarget("/nix/var/oronix/seed/bin/busybox"), "core and seed links are managed");
        check(!CoreEnvLogic.isManagedLinkTarget("/root/.local/state/oronix/runtime/bin/git")
            && !CoreEnvLogic.isManagedLinkTarget("/nix/var/nix/gcroots/oronix/core-other/bin/git")
            && !CoreEnvLogic.isManagedLinkTarget(null), "foreign links are never pruned");
        check("/nix/var/nix/gcroots/oronix/core/bin/nix".equals(CoreEnvLogic.coreGuestPath("bin/nix")), "core path");
        check("/nix/var/oronix/seed/bin/nix".equals(CoreEnvLogic.seedGuestPath("bin/nix")), "seed path");
        check(("/nix/" + CoreEnvLogic.SEED_NIX_SUBPATH).equals(CoreEnvLogic.SEED_GUEST_PATH),
            "host seed dir maps to the guest seed path");


        System.out.println("CoreEnvLogicTest passed (" + passed + " checks)");
    }
}
