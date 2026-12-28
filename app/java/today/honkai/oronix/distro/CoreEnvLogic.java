package today.honkai.oronix.distro;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import today.honkai.oronix.core.JsonStream;
import today.honkai.oronix.core.MirrorLogic;

/**
 * Two-stage system environment: a static seed (Nix + BusyBox from {@code Era-Nova/oronix-seed})
 * installs the packages channel's {@code core} environment into shared {@code /nix}, then is deleted.
 * Guest system paths link to core, or to the same file in the seed while core is absent.
 */
public final class CoreEnvLogic {
    public static final String CORE_ATTR = "core";
    public static final String GCROOT_NAME = "core";
    public static final String CORE_GUEST_PATH = MirrorLogic.NIX_GCROOTS_ROOT + "/" + GCROOT_NAME;
    public static final String SEED_GUEST_PATH = "/nix/var/oronix/seed";
    /** Path of the seed directory relative to the shared {@code /nix} root. */
    public static final String SEED_NIX_SUBPATH = "var/oronix/seed";
    public static final String SEED_MANIFEST_NAME = "oronix-seed.json";
    public static final int SEED_SCHEMA_VERSION = 1;
    public static final long MAX_SEED_MANIFEST_BYTES = 64L * 1024L;

    /** Rootfs-relative entries of an Alpine-based rootfs; deleted so the instance re-bootstraps cleanly. */
    public static final String[] ALPINE_ROOTFS_ENTRIES = {
        "bin", "sbin", "lib", "lib64", "usr",
        "etc/apk", "etc/alpine-release", "etc/profile.d/20locale.sh", "var/cache/apk"
    };

    /** Links outside /usr/bin: guest path → path inside the environment (core and seed share the layout). */
    private static final String[][] EXTRA_LINKS = {
        {"/bin/bash", "bin/bash"},
        {"/etc/ssl/certs/ca-certificates.crt", "etc/ssl/certs/ca-bundle.crt"},
    };

    /** Owned by {@code GuestFsSync.syncGlibcToolsLinks}, which prefers the instance runtime. */
    private static final String[] USR_BIN_EXCLUDED = {"sh", "ldd"};

    private CoreEnvLogic() {}

    /** Guest path → path inside the environment, relative to its root, for links outside /usr/bin. */
    public static Map<String, String> extraLinks() {
        Map<String, String> out = new LinkedHashMap<>();
        for (String[] l : EXTRA_LINKS) out.put(l[0], l[1]);
        return out;
    }

    /** Whether {@code bin/<name>} of the environment gets a /usr/bin/<name> link. */
    public static boolean isUsrBinLinkName(String name) {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name) || name.indexOf('/') >= 0) {
            return false;
        }
        for (String ex : USR_BIN_EXCLUDED) if (ex.equals(name)) return false;
        return true;
    }

    /** Whether a symlink target was written by the core link sync (so it may be pruned). */
    public static boolean isManagedLinkTarget(String target) {
        return target != null
            && (target.startsWith(CORE_GUEST_PATH + "/") || target.startsWith(SEED_GUEST_PATH + "/"));
    }

    public static String coreGuestPath(String rel) {
        return CORE_GUEST_PATH + "/" + rel;
    }

    public static String seedGuestPath(String rel) {
        return SEED_GUEST_PATH + "/" + rel;
    }

    /** Rejects seeds built for another architecture or with an unknown layout version. */
    public static void validateSeedManifest(String json, String expectedArch) throws IOException {
        if (json == null || json.isEmpty()) throw new IOException("Empty seed manifest");
        JsonStream js = new JsonStream(new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
        js.expect('{');
        long schemaVersion = -1;
        String arch = "";
        boolean first = true;
        while (!js.tryConsume('}')) {
            if (!first) js.expect(',');
            first = false;
            String key = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(key)) schemaVersion = js.readStrictLong();
            else if ("arch".equals(key)) arch = js.readString();
            else js.skipValue(0);
        }
        if (schemaVersion != SEED_SCHEMA_VERSION) {
            throw new IOException("Unsupported seed schemaVersion: " + schemaVersion);
        }
        if (expectedArch == null || expectedArch.isEmpty() || !expectedArch.equals(arch)) {
            throw new IOException("Seed arch " + arch + " does not match device " + expectedArch);
        }
    }

    public static String defaultPasswdContent() {
        return "root:x:0:0:root:/root:/bin/bash\n"
            + "nobody:x:65534:65534:nobody:/nonexistent:/bin/sh\n";
    }

    public static String defaultGroupContent() {
        return "root:x:0:\n"
            + "nobody:x:65534:\n";
    }

    public static String defaultNsswitchContent() {
        return "passwd: files\n"
            + "group: files\n"
            + "hosts: files dns\n"
            + "networks: files\n"
            + "protocols: files\n"
            + "services: files\n";
    }
}
