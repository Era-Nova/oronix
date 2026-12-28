package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Oronix channels: a channel is an input-addressed store path (the root) signed by the channel's own
 * key and announced by an unsigned pointer file. The root lists what the channel publishes as store
 * paths, so clients install without evaluating anything.
 */
public final class ChannelLogic {
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_POINTER_BYTES = 1024;
    public static final long MAX_JSON_BYTES = 8L * 1024L * 1024L;
    public static final String PROFILES_DIR = MirrorLogic.NIX_PROFILES_ROOT + "/channels";
    public static final String CHANNEL_JSON = "channel.json";
    public static final String OUTPUTS_JSON = "outputs.json";
    public static final String STORE_JSON = "store.json";
    public static final String TEMPLATES_JSON = "templates.json";
    public static final String COMPAT_JSON = "compat.json";
    public static final String NIX_ENV = "NIX_REMOTE= NIX_SSL_CERT_FILE=/etc/ssl/certs/ca-certificates.crt ";

    public static final class Spec {
        public final String name;
        public final String repo;
        public final String cacheUrl;
        public final String publicKey;
        /** Oldest root seq this APK accepts, so a stale pointer cannot roll a fresh install back. */
        public final long minSeq;

        Spec(String name, String repo, String cacheUrl, String publicKey, long minSeq) {
            this.name = name;
            this.repo = repo;
            this.cacheUrl = cacheUrl;
            this.publicKey = publicKey;
            this.minSeq = minSeq;
        }

        /** URL of {@code file} on the pointer branch: the system for most channels, {@code <system>/<rev>} for the index. */
        public String pointerUrl(String file) {
            return "https://raw.githubusercontent.com/" + repo + "/pointer/" + file;
        }

        public String profilePath() {
            return PROFILES_DIR + "/" + name;
        }

        /** Source id of packages installed from this channel; the colon keeps it apart from flake source ids. */
        public String sourceId() {
            return "channel:" + name;
        }
    }

    public static final Spec PACKAGES = new Spec("packages", "Era-Nova/oronix-channel-packages",
        "https://oronix-channel-packages.cachix.org",
        "oronix-channel-packages.cachix.org-1:Kh+eXrNUup8YnJEG3eH+rZvBWPdVfy2NkOmmUH67UWM=",
        1798427511L);

    /** Not in {@link #OFFICIAL}: its cache serves only index roots, which {@link #buildFetchRootCmd} adds itself. */
    public static final Spec NIXPKGS_INDEX = new Spec("nixpkgs-index", "Era-Nova/oronix-channel-nixpkgs-index",
        "https://oronix-channel-nixpkgs-index.cachix.org",
        "oronix-channel-nixpkgs-index.cachix.org-1:RBZoWmFH4bEEuK/cUKSMI2imLAUHt/PUETgbBF4IhF8=",
        0L);

    public static final List<Spec> OFFICIAL = Collections.singletonList(PACKAGES);

    private ChannelLogic() {}

    /** The store path a pointer file announces. */
    public static String parsePointer(String body) throws IOException {
        String p = body != null ? body.trim() : "";
        if (!NixCommonLogic.isValidStorePath(p)) throw new IOException("Invalid channel pointer");
        return p;
    }

    /** What a root's {@link #CHANNEL_JSON} declares. */
    public static final class Root {
        public final long seq;
        /** The glibc version of the nixpkgs the root's packages are built from, or {@code ""} if not declared. */
        public final String glibc;

        Root(long seq, String glibc) {
            this.seq = seq;
            this.glibc = glibc;
        }
    }

    /** Reads a root's {@link #CHANNEL_JSON} after checking it belongs to {@code spec} on {@code system}. */
    public static Root parseChannelJson(String json, Spec spec, String system) throws IOException {
        JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(json)));
        long schemaVersion = -1;
        long seq = -1;
        String channel = "";
        String sys = "";
        String glibc = "";
        js.expect('{');
        boolean first = true;
        while (!js.tryConsume('}')) {
            if (!first) js.expect(',');
            first = false;
            String key = js.readString();
            js.expect(':');
            if ("schemaVersion".equals(key)) schemaVersion = js.readStrictLong();
            else if ("seq".equals(key)) seq = js.readStrictLong();
            else if ("channel".equals(key)) channel = js.readString();
            else if ("system".equals(key)) sys = js.readString();
            else if ("glibc".equals(key)) glibc = js.readString();
            else js.skipValue(0);
        }
        if (schemaVersion != SCHEMA_VERSION) throw new IOException("Unsupported channel schemaVersion: " + schemaVersion);
        if (!spec.name.equals(channel)) throw new IOException("Root belongs to channel " + channel);
        if (system == null || !system.equals(sys)) throw new IOException("Root is for " + sys);
        if (seq < 0) throw new IOException("Root lacks seq");
        if (!glibc.isEmpty() && !GlibcLogic.isValidVersion(glibc)) throw new IOException("Invalid glibc: " + glibc);
        return new Root(seq, glibc);
    }

    /** The UTC date of a root's seq (the commit time it was built from). */
    public static String seqDate(long seq) {
        return java.time.LocalDate.ofEpochDay(Math.floorDiv(seq, 86400L)).toString();
    }

    /** A root replaces the current one only if it is not older than it or than the APK floor. */
    public static boolean acceptsSeq(Spec spec, long candidate, long current) {
        return candidate >= spec.minSeq && candidate >= current;
    }

    /**
     * Whether {@code nix path-info --json --json-format 1} reports the path as input-addressed.
     * Content-addressed paths are trusted without signatures, so a root must never be one.
     */
    public static boolean isInputAddressed(String pathInfoJson) throws IOException {
        JsonStream js = new JsonStream(new ByteArrayInputStream(utf8(pathInfoJson)));
        js.expect('{');
        js.readString();
        js.expect(':');
        js.expect('{');
        boolean first = true;
        while (!js.tryConsume('}')) {
            if (!first) js.expect(',');
            first = false;
            String key = js.readString();
            js.expect(':');
            if ("ca".equals(key)) {
                if (js.peekNonWs() == 'n') {
                    js.skipValue(0);
                    return true;
                }
                return false;
            }
            js.skipValue(0);
        }
        throw new IOException("path-info lacks ca");
    }

    /** The last non-empty line of a command's combined output. */
    public static String lastLine(String output) {
        String t = output != null ? output.trim() : "";
        int nl = t.lastIndexOf('\n');
        return nl >= 0 ? t.substring(nl + 1).trim() : t;
    }

    /** Flattens {@code outputs.json} into dotted attribute → store path. */
    public static Map<String, String> parseOutputs(InputStream in) throws IOException {
        JsonStream js = new JsonStream(in);
        Map<String, String> out = new LinkedHashMap<>();
        readOutputs(js, "", out);
        return out;
    }

    private static void readOutputs(JsonStream js, String prefix, Map<String, String> out) throws IOException {
        js.expect('{');
        boolean first = true;
        while (!js.tryConsume('}')) {
            if (!first) js.expect(',');
            first = false;
            String key = js.readString();
            js.expect(':');
            String attr = prefix.isEmpty() ? key : prefix + "." + key;
            if (js.peekNonWs() == '{') {
                readOutputs(js, attr, out);
            } else {
                String path = js.readString();
                if (!NixCommonLogic.isValidStorePath(path)) throw new IOException("Invalid store path for " + attr);
                out.put(attr, path);
            }
        }
    }

    /** One package a channel serves: its store path, built on the device from {@code drv} when that is set. */
    public static final class Package {
        public final String attr;
        public final String out;
        public final String drv;
        public final String version;

        Package(String attr, String out, String drv, String version) {
            this.attr = attr;
            this.out = out;
            this.drv = drv;
            this.version = version;
        }
    }

    /** The retired flake source whose packages the packages channel serves under the same attribute names. */
    public static final String RETIRED_FLAKE_SOURCE_ID = "oronix-packages";

    /**
     * What an installed package becomes in the current root: the same package again, the template packages that
     * replace a bundled preset, or the channel package that replaces an install from {@link #RETIRED_FLAKE_SOURCE_ID}.
     */
    public static final class Target {
        public enum Kind { UPDATE, SPLIT, MOVE }

        public final List<Package> packages;
        public final Kind kind;

        private Target(List<Package> packages, Kind kind) {
            this.packages = Collections.unmodifiableList(new ArrayList<>(packages));
            this.kind = kind;
        }

        public static Target of(Package pkg) {
            return new Target(Collections.singletonList(pkg), Kind.UPDATE);
        }

        public static Target split(List<Package> packages) {
            return new Target(packages, Kind.SPLIT);
        }

        public static Target move(Package pkg) {
            return new Target(Collections.singletonList(pkg), Kind.MOVE);
        }

        /** Whether the packages replace the installed element instead of updating it in place. */
        public boolean replacesInstall() {
            return kind != Kind.UPDATE;
        }
    }

    /** The package a Store catalog item installs. */
    public static Package packageOf(StoreCatalogLogic.Item item) {
        return new Package(item.attr, item.out, item.drv, item.version);
    }

    /**
     * The package named {@code attr}: the store catalog's item when it lists one, else {@code packages.<attr>}
     * of the root's outputs; {@code null} when the channel serves neither.
     */
    public static Package resolvePackage(Map<String, String> outputs, StoreCatalogLogic.Catalog store, String attr) {
        StoreCatalogLogic.Item it = store.item(attr);
        if (it != null) return packageOf(it);
        String out = outputs.get("packages." + attr);
        return out != null ? new Package(attr, out, "", "") : null;
    }

    /** Template id → the package attributes it installs, read from the root's {@link #TEMPLATES_JSON}. */
    public static Map<String, List<String>> parseTemplatePackages(InputStream in) throws IOException {
        JsonStream js = new JsonStream(in);
        Map<String, List<String>> out = new LinkedHashMap<>();
        js.expect('{');
        while (!js.tryConsume('}')) {
            String id = js.readString();
            js.expect(':');
            List<String> attrs = new ArrayList<>();
            js.expect('{');
            while (!js.tryConsume('}')) {
                String k = js.readString();
                js.expect(':');
                if ("packages".equals(k)) {
                    js.expect('[');
                    while (!js.tryConsume(']')) {
                        attrs.add(js.readString());
                        if (!js.tryConsume(',')) { js.expect(']'); break; }
                    }
                } else {
                    js.skipValue(0);
                }
                if (!js.tryConsume(',')) { js.expect('}'); break; }
            }
            out.put(id, Collections.unmodifiableList(attrs));
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
        return out;
    }

    /** Template listing the packages of each preset the channel once served as one bundled package. */
    private static final Map<String, String> BUNDLED_PRESETS = Map.of(
        "preset-starter", "starter-desktop",
        "preset-niri", "niri-desktop",
        "preset-kde", "kde-desktop",
        "preset-gpu-benchmark", "gpu-benchmark",
        "preset-creative", "creative-suite",
        "preset-dev", "dev-workspace",
        "preset-vulkan-ai", "local-vulkan-ai",
        "preset-box64-wine", "box64-wine",
        "preset-cli", "cli-workspace");

    /**
     * The template whose packages replace an installed {@code oronix-preset-*} bundle at {@code storePath},
     * or {@code null} when the path is no such bundle.
     */
    public static String bundledPresetTemplate(String storePath) {
        if (!NixCommonLogic.isValidStorePath(storePath)) return null;
        String name = storePath.substring(storePath.indexOf('-') + 1);
        return name.startsWith("oronix-") ? BUNDLED_PRESETS.get(name.substring("oronix-".length())) : null;
    }

    /** GC root name → channel attribute of the base for {@code profile}. */
    public static Map<String, String> baseAttrs(String profile) {
        String p = GuestConfigLogic.normalizeBaseProfile(profile);
        Map<String, String> m = new LinkedHashMap<>();
        m.put("runtime", "bases." + p + ".runtime");
        m.put("config", "bases." + p + ".config");
        if (GuestConfigLogic.BASE_PROFILE_DESKTOP.equals(p)) {
            m.put("fonts-conf", "bases." + p + ".fonts-conf");
            m.put("opengl-driver", "bases." + p + ".opengl-driver");
        }
        return m;
    }

    /** {@code nix.conf} lines adding the official channel caches and keys. */
    public static String nixConfLines() {
        StringBuilder subs = new StringBuilder();
        StringBuilder keys = new StringBuilder();
        for (Spec s : OFFICIAL) {
            if (subs.length() > 0) subs.append(' ');
            subs.append(s.cacheUrl);
            if (keys.length() > 0) keys.append(' ');
            keys.append(s.publicKey);
        }
        return "extra-substituters = " + subs + "\n"
            + "extra-trusted-public-keys = " + keys + "\n";
    }

    /** Fetches the root trusting only the channel key, then prints its path info. */
    public static String buildFetchRootCmd(Spec spec, String root, int connectTimeoutSec, int stalledTimeoutSec) {
        String r = GuestConfigLogic.shQuote(requireStorePath(root));
        return NIX_ENV + "nix-store -r" + fetchOptions(connectTimeoutSec, stalledTimeoutSec)
            + " --option extra-substituters " + GuestConfigLogic.shQuote(spec.cacheUrl)
            + " --option trusted-public-keys " + GuestConfigLogic.shQuote(spec.publicKey)
            + " " + r + " >/dev/null && " + NIX_ENV + "nix path-info --json --json-format 1 " + r + " 2>/dev/null";
    }

    public static String buildSetProfileCmd(Spec spec, String root) {
        return NIX_ENV + "mkdir -p " + GuestConfigLogic.shQuote(PROFILES_DIR) + " && " + NIX_ENV
            + "nix-env -p " + GuestConfigLogic.shQuote(spec.profilePath())
            + " --set " + GuestConfigLogic.shQuote(requireStorePath(root));
    }

    /** Substitutes {@code links} (GC root path → store path) and points each GC root at its path. */
    public static String buildLinkCmd(Map<String, String> links, List<String> removed,
                                      int connectTimeoutSec, int stalledTimeoutSec) {
        List<String> paths = new ArrayList<>(links.values());
        StringBuilder sb = new StringBuilder(NIX_ENV).append("nix-store -r")
            .append(fetchOptions(connectTimeoutSec, stalledTimeoutSec));
        for (String p : paths) sb.append(' ').append(GuestConfigLogic.shQuote(requireStorePath(p)));
        sb.append(" >/dev/null");
        for (Map.Entry<String, String> e : links.entrySet()) {
            String link = GuestConfigLogic.shQuote(e.getKey());
            sb.append(" && mkdir -p \"$(dirname ").append(link).append(")\" && ln -sfn ")
                .append(GuestConfigLogic.shQuote(e.getValue())).append(' ').append(link);
        }
        if (removed != null) {
            for (String r : removed) sb.append(" && rm -f ").append(GuestConfigLogic.shQuote(r));
        }
        return sb.toString();
    }

    private static String fetchOptions(int connectTimeoutSec, int stalledTimeoutSec) {
        return " --option max-jobs 0 --option always-allow-substitutes true"
            + " --option connect-timeout " + connectTimeoutSec
            + " --option stalled-download-timeout " + stalledTimeoutSec;
    }

    private static String requireStorePath(String p) {
        if (!NixCommonLogic.isValidStorePath(p)) throw new IllegalArgumentException("invalid store path: " + p);
        return p;
    }

    private static byte[] utf8(String s) throws IOException {
        if (s == null || s.isEmpty()) throw new IOException("Empty JSON");
        return s.getBytes(StandardCharsets.UTF_8);
    }
}
