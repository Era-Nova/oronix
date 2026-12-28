package today.honkai.oronix.core;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pure-JVM official {@code Era-Nova/oronix-mirrors} Catalog v1 model, strict {@link JsonStream}
 * parser, ECDSA P-256 verification facade, anti-rollback sequence guard, and locale profile
 * resolver (zero {@code android.*} or {@code org.json.*} dependencies).
 */
public final class MirrorCatalogLogic {
    private MirrorCatalogLogic() {}

    public static final String FORMAT = "oronix-mirrors";
    public static final int SCHEMA_VERSION = 1;
    public static final String OFFICIAL_CATALOG_ID = "era-nova-official";
    public static final String OFFICIAL_CATALOG_URL =
        "https://raw.githubusercontent.com/Era-Nova/oronix-mirrors/main/catalog/v1/index.json";
    public static final String OFFICIAL_CATALOG_SIG_URL =
        "https://raw.githubusercontent.com/Era-Nova/oronix-mirrors/main/catalog/v1/index.json.sig";

    public static final int MAX_CATALOG_BYTES = 512 * 1024;
    public static final int MAX_SIG_BYTES = 4096;
    public static final int MAX_MIRRORS = 32;
    public static final int MAX_GITHUB_MIRRORS = 16;
    public static final int MAX_EXTRA_CACHES = 16;
    public static final int MAX_PACKAGE_SOURCES = 32;
    public static final int MAX_TEMPLATE_SOURCES = 16;
    public static final int MAX_PROFILES = 16;
    private static final int MAX_LANG_MAP = 32;

    /** Pinned dedicated Era-Nova/oronix-mirrors ECDSA P-256 SPKI Base64 keys (k1 primary + k2 rotation backup). */
    public static final String CATALOG_PUBKEY_K1_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE/EZYx1mFPg5Ixbi01JtqmZorGYgp4AmUutOAasfPpHZk5C4zfUhZVTo4hEztWe19GPgjy8YxDB6dB3MXDgJJ3Q==";
    public static final String CATALOG_PUBKEY_K2_SPKI_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE3NmHwI4hwchsspXXisDQ6S5GRiFyKbs6XNDYbbB4DTOAbFMJprsLWfIbtu/oopg09/rmWdqwrzVoOUOJWVc61Q==";
    public static final List<String> PINNED_CATALOG_PUBKEYS_SPKI_B64 = Collections.unmodifiableList(
        Arrays.asList(CATALOG_PUBKEY_K1_SPKI_B64, CATALOG_PUBKEY_K2_SPKI_B64));

    private static final Pattern ID_RE = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,39}$");
    private static final Pattern PKG_SOURCE_ID_RE = Pattern.compile("^[a-z0-9][a-z0-9_.-]{0,63}$");

    /* ======================== IMMUTABLE MODELS ======================== */

    public static final class ProfileSpec {
        public final String id, name, description, region, defaultMirrorId, githubMirrorMode;
        public final List<String> githubMirrorIds, extraCacheIds, packageSourceIds, templateSourceIds;

        public ProfileSpec(String id, String name, String description, String region,
                           String defaultMirrorId, String githubMirrorMode,
                           List<String> githubMirrorIds, List<String> extraCacheIds,
                           List<String> packageSourceIds, List<String> templateSourceIds) {
            this.id = nn(id); this.name = nn(name); this.description = nn(description);
            this.region = nn(region); this.defaultMirrorId = nn(defaultMirrorId);
            this.githubMirrorMode = nn(githubMirrorMode);
            this.githubMirrorIds = immList(githubMirrorIds); this.extraCacheIds = immList(extraCacheIds);
            this.packageSourceIds = immList(packageSourceIds); this.templateSourceIds = immList(templateSourceIds);
        }
    }

    public static final class MirrorEntry {
        public final String id, name, description, region, baseUrl, alpine, nix, backupId;
        public final boolean healthy;
        public final int priority;

        public MirrorEntry(String id, String name, String description, String region,
                           String baseUrl, String alpine, String nix, String backupId,
                           boolean healthy, int priority) {
            this.id = nn(id); this.name = nn(name); this.description = nn(description);
            this.region = nn(region); this.baseUrl = nn(baseUrl); this.alpine = nn(alpine);
            this.nix = nn(nix); this.backupId = nn(backupId);
            this.healthy = healthy; this.priority = priority;
        }
    }

    public static final class GithubMirrorEntry {
        public final String id, name, description, region, prefix;
        public final boolean healthy;
        public final int priority;

        public GithubMirrorEntry(String id, String name, String description, String region,
                                 String prefix, boolean healthy, int priority) {
            this.id = nn(id); this.name = nn(name); this.description = nn(description);
            this.region = nn(region); this.prefix = nn(prefix);
            this.healthy = healthy; this.priority = priority;
        }
    }

    public static final class ExtraCacheEntry {
        public final String id, name, description, url, publicKey;
        public final int priority;
        public final boolean enabledByDefault;

        public ExtraCacheEntry(String id, String name, String description, String url,
                               String publicKey, int priority, boolean enabledByDefault) {
            this.id = nn(id); this.name = nn(name); this.description = nn(description);
            this.url = nn(url); this.publicKey = nn(publicKey);
            this.priority = priority; this.enabledByDefault = enabledByDefault;
        }
    }

    public static final class PackageSourceEntry {
        public final String id, name, description, type, flakeUrl, indexUrl, attrStripPrefix, cacheId;

        public PackageSourceEntry(String id, String name, String description, String type,
                                  String flakeUrl, String indexUrl, String attrStripPrefix, String cacheId) {
            this.id = nn(id); this.name = nn(name); this.description = nn(description);
            this.type = nn(type); this.flakeUrl = nn(flakeUrl); this.indexUrl = nn(indexUrl);
            this.attrStripPrefix = nn(attrStripPrefix); this.cacheId = nn(cacheId);
        }
    }

    public static final class TemplateSourceEntry {
        public final String id, name, description, url;

        public TemplateSourceEntry(String id, String name, String description, String url) {
            this.id = nn(id); this.name = nn(name); this.description = nn(description); this.url = nn(url);
        }
    }

    public static final class MirrorCatalog {
        public final String catalogId, name, description, homepage, generatedAt;
        public final long catalogSeq;
        public final Map<String, String> defaultProfileByLang;
        public final List<ProfileSpec> profiles;
        public final List<MirrorEntry> mirrors;
        public final List<GithubMirrorEntry> githubMirrors;
        public final List<ExtraCacheEntry> extraCaches;
        public final List<PackageSourceEntry> packageSources;
        public final List<TemplateSourceEntry> templateSources;

        public MirrorCatalog(String catalogId, String name, String description, String homepage,
                             long catalogSeq, String generatedAt, Map<String, String> defaultProfileByLang,
                             List<ProfileSpec> profiles, List<MirrorEntry> mirrors,
                             List<GithubMirrorEntry> githubMirrors, List<ExtraCacheEntry> extraCaches,
                             List<PackageSourceEntry> packageSources, List<TemplateSourceEntry> templateSources) {
            this.catalogId = nn(catalogId); this.name = nn(name); this.description = nn(description);
            this.homepage = nn(homepage); this.catalogSeq = Math.max(0L, catalogSeq);
            this.generatedAt = nn(generatedAt);
            this.defaultProfileByLang = defaultProfileByLang != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(defaultProfileByLang)) : Collections.emptyMap();
            this.profiles = immList(profiles); this.mirrors = immList(mirrors);
            this.githubMirrors = immList(githubMirrors); this.extraCaches = immList(extraCaches);
            this.packageSources = immList(packageSources); this.templateSources = immList(templateSources);
        }

        public ProfileSpec findProfile(String id) {
            if (id == null || id.isEmpty()) return null;
            for (ProfileSpec p : profiles) if (id.equals(p.id)) return p;
            return null;
        }

        public MirrorEntry findMirror(String id) {
            if (id == null || id.isEmpty()) return null;
            for (MirrorEntry m : mirrors) if (id.equals(m.id)) return m;
            return null;
        }

        /** Healthy GitHub proxy prefixes, falling back to ALL official prefixes when all are marked unhealthy. */
        public List<String> activeHealthyGithubMirrorPrefixes() {
            if (githubMirrors.isEmpty()) return Collections.emptyList();
            List<String> healthy = new ArrayList<>(githubMirrors.size());
            List<String> all = new ArrayList<>(githubMirrors.size());
            for (GithubMirrorEntry e : githubMirrors) {
                if (e == null || e.prefix.isEmpty()) continue;
                all.add(e.prefix);
                if (e.healthy) healthy.add(e.prefix);
            }
            return Collections.unmodifiableList(healthy.isEmpty() ? all : healthy);
        }

        public List<String> allGithubMirrorPrefixes() {
            if (githubMirrors.isEmpty()) return Collections.emptyList();
            List<String> all = new ArrayList<>(githubMirrors.size());
            for (GithubMirrorEntry e : githubMirrors) if (e != null && !e.prefix.isEmpty()) all.add(e.prefix);
            return Collections.unmodifiableList(all);
        }
    }

    /* ======================== ACTIVE SNAPSHOT & FALLBACK ======================== */

    /** Minimal official-only last-resort fallback (APK bundles full mirrors-seed.json). */
    public static final MirrorCatalog MINIMAL_FALLBACK = buildMinimalFallback();
    private static volatile MirrorCatalog activeCatalog;
    private static volatile boolean autoHostTried;

    private static MirrorCatalog buildMinimalFallback() {
        ProfileSpec prof = new ProfileSpec("global-official", "Global Official (Direct)",
            "Direct upstream NixOS and GitHub endpoints", "global", MirrorLogic.ID_OFFICIAL,
            GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT, Collections.emptyList(),
            Collections.singletonList(MirrorLogic.EXTRA_CACHE_ID_HONKAI),
            Collections.emptyList(), Collections.singletonList("official"));
        MirrorEntry off = new MirrorEntry(MirrorLogic.ID_OFFICIAL, "Official Upstream",
            "cache.nixos.org", "global", "", "", "", "", true, 100);
        ExtraCacheEntry honkai = new ExtraCacheEntry(MirrorLogic.EXTRA_CACHE_ID_HONKAI, "Honkai Cachix",
            "Oronix prebuilt binary cache", "https://honkai.cachix.org",
            "honkai.cachix.org-1:pl519y6s+PfkAR9Iqwsy5o5e+wjE2AZZrG9qB0SMrm8=", 0, true);
        TemplateSourceEntry tpl = new TemplateSourceEntry("official", "Oronix Official",
            "Official preset catalog", "https://raw.githubusercontent.com/Era-Nova/oronix-packages/main/templates/index.json");
        return new MirrorCatalog(OFFICIAL_CATALOG_ID, "Oronix Official", "Official upstream endpoints",
            "https://github.com/Era-Nova/oronix-mirrors", 0L, "",
            Collections.singletonMap("*", prof.id), Collections.singletonList(prof),
            Collections.singletonList(off), Collections.emptyList(),
            Collections.singletonList(honkai), Collections.emptyList(), Collections.singletonList(tpl));
    }

    static void markAndroidRuntime() { autoHostTried = true; }

    public static void setActiveCatalog(MirrorCatalog catalog) {
        activeCatalog = catalog;
        autoHostTried = true;
    }

    public static MirrorCatalog activeCatalog() {
        MirrorCatalog cur = activeCatalog;
        if (cur != null) return cur;
        if (!autoHostTried) {
            synchronized (MirrorCatalogLogic.class) {
                cur = activeCatalog;
                if (cur != null) return cur;
                if (!autoHostTried) {
                    autoHostTried = true;
                    File hostSeed = new File("app/assets/mirrors/mirrors-seed.json");
                    if (hostSeed.isFile() && hostSeed.length() > 0L && hostSeed.length() <= MAX_CATALOG_BYTES) {
                        try {
                            activeCatalog = parseOfficialCatalog(Files.readAllBytes(hostSeed.toPath()));
                            return activeCatalog;
                        } catch (Throwable ignored) {}
                    }
                }
            }
        }
        return MINIMAL_FALLBACK;
    }

    /* ======================== SIGNATURE, ANTI-ROLLBACK & PROFILE ======================== */

    public static boolean verifyOfficialSignature(byte[] indexUtf8Bytes, String sigBase64) {
        return verifyOfficialSignature(indexUtf8Bytes, sigBase64, PINNED_CATALOG_PUBKEYS_SPKI_B64);
    }

    public static boolean verifyOfficialSignature(byte[] indexUtf8Bytes, String sigBase64, List<String> spkiBase64Keys) {
        return EcdsaP256Logic.verifyDetachedSignature(indexUtf8Bytes, MAX_CATALOG_BYTES, sigBase64, spkiBase64Keys);
    }

    public static boolean isCatalogSeqAllowed(long incomingSeq, long currentSeq, long seedSeq) {
        return incomingSeq >= 0L && incomingSeq >= Math.max(0L, Math.max(currentSeq, seedSeq));
    }

    public static ProfileSpec resolveDefaultProfile(MirrorCatalog catalog, String langTag) {
        MirrorCatalog cat = catalog != null ? catalog : MINIMAL_FALLBACK;
        String norm = langTag != null ? langTag.trim().replace('_', '-').toLowerCase(Locale.ROOT) : "";
        String profId = null;
        if (!norm.isEmpty()) {
            profId = cat.defaultProfileByLang.get(norm);
            if (profId == null) {
                int dash = norm.indexOf('-');
                if (dash > 0) profId = cat.defaultProfileByLang.get(norm.substring(0, dash));
            }
        }
        if (profId == null) profId = cat.defaultProfileByLang.get("*");
        ProfileSpec found = cat.findProfile(profId);
        if (found != null) return found;
        return !cat.profiles.isEmpty() ? cat.profiles.get(0) : MINIMAL_FALLBACK.profiles.get(0);
    }

    /* ======================== URL VALIDATION ======================== */

    /** Strict HTTPS catalog URL check: no userinfo/?query/#fragment/encoded-traversal/dot-segments, public host. */
    public static String validateCatalogHttpsUrl(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 1024 || !s.startsWith("https://")) return "";
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '\\' || c == '"' || c == '\''
                    || c == '@' || c == '?' || c == '#') return "";
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%00")) return "";
        final URI u;
        try { u = URI.create(s); } catch (IllegalArgumentException e) { return ""; }
        if (!"https".equals(u.getScheme()) || u.getRawUserInfo() != null
                || u.getRawQuery() != null || u.getRawFragment() != null) return "";
        int port = u.getPort();
        if (port != -1 && (port < 1 || port > 65535)) return "";
        if (!MirrorLogic.isPublicRemoteHost(u.getHost())) return "";
        String path = u.getRawPath();
        if (path != null && !path.isEmpty()) {
            for (String seg : path.split("/", -1)) if (".".equals(seg) || "..".equals(seg)) return "";
        }
        return MirrorLogic.normalizeUrl(s);
    }

    private static boolean isCanonicalOfficialTemplateUrl(String url) {
        return "https://raw.githubusercontent.com/Era-Nova/oronix-packages/main/templates/index.json".equals(url)
            || "https://raw.githubusercontent.com/Era-Nova/oronix-packages/master/templates/index.json".equals(url)
            || "https://raw.githubusercontent.com/qrzbing/oronix-packages/main/templates/index.json".equals(url)
            || "https://raw.githubusercontent.com/qrzbing/oronix-packages/master/templates/index.json".equals(url);
    }

    private static boolean isForbiddenGithubMirrorHost(String url) {
        String host = MirrorLogic.extractUrlHost(url).toLowerCase(Locale.ROOT);
        return GithubMirrorPolicy.isFirstPartyGithubHost(host)
            || "objects.githubusercontent.com".equals(host)
            || "release-assets.githubusercontent.com".equals(host);
    }

    /* ======================== STRICT OFFICIAL PARSER ======================== */

    @FunctionalInterface private interface FieldConsumer { void accept(String key) throws IOException; }
    @FunctionalInterface private interface ItemConsumer { void accept() throws IOException; }

    private static final class EntryFields {
        final Map<String, String> str = new HashMap<>();
        final Map<String, List<String>> lists = new HashMap<>();
        boolean flag = true;
        int priority;

        EntryFields(int defaultPriority) { this.priority = defaultPriority; }
        String s(String k) { String v = str.get(k); return v != null ? v : ""; }
        String t(String k, int max) { return sanitizeText(s(k), max); }
        List<String> l(String k) { List<String> v = lists.get(k); return v != null ? v : Collections.emptyList(); }
    }

    private static void readObj(JsonStream js, FieldConsumer fn) throws IOException {
        js.expect('{');
        while (!js.tryConsume('}')) {
            String k = js.readString();
            js.expect(':');
            fn.accept(k);
            if (!js.tryConsume(',')) { js.expect('}'); break; }
        }
    }

    private static void readArr(JsonStream js, int max, String label, ItemConsumer fn) throws IOException {
        js.expect('[');
        int count = 0;
        while (!js.tryConsume(']')) {
            if (++count > max) throw new IllegalArgumentException(label + " exceeds cap " + max);
            fn.accept();
            if (!js.tryConsume(',')) { js.expect(']'); break; }
        }
    }

    private static EntryFields readEntry(JsonStream js, int defaultPriority, String flagKey,
                                         Set<String> strKeys, Map<String, Integer> listCaps) throws IOException {
        EntryFields f = new EntryFields(defaultPriority);
        readObj(js, k -> {
            if (strKeys.contains(k)) {
                f.str.put(k, js.readString().trim());
            } else if (flagKey != null && flagKey.equals(k)) {
                int b = js.peekNonWs();
                if (b != 't' && b != 'f') throw new IOException("expected boolean");
                f.flag = js.readBooleanOrSkip();
            } else if ("priority".equals(k)) {
                long raw = js.readStrictLong();
                if (raw < 0L || raw > 1000L) throw new IllegalArgumentException("Priority out of range 0..1000: " + raw);
                f.priority = (int) raw;
            } else if (listCaps != null && listCaps.containsKey(k)) {
                List<String> ids = new ArrayList<>();
                readArr(js, listCaps.get(k), k, () -> {
                    String v = js.readString().trim();
                    if (!PKG_SOURCE_ID_RE.matcher(v).matches()) throw new IllegalArgumentException("Invalid ID: " + v);
                    ids.add(v);
                });
                f.lists.put(k, ids);
            } else {
                js.skipValue(0);
            }
        });
        return f;
    }

    private static Set<String> keys(String... ks) { return new HashSet<>(Arrays.asList(ks)); }

    private static final Set<String> PROFILE_KEYS = keys("id", "name", "description", "region", "defaultMirrorId", "githubMirrorMode");
    private static final Set<String> MIRROR_KEYS = keys("id", "name", "description", "region", "baseUrl", "alpine", "nix", "backupId");
    private static final Set<String> GH_KEYS = keys("id", "name", "description", "region", "prefix");
    private static final Set<String> CACHE_KEYS = keys("id", "name", "description", "url", "publicKey");
    private static final Set<String> PKG_KEYS = keys("id", "name", "description", "type", "flakeUrl", "indexUrl", "attrStripPrefix", "cacheId");
    private static final Set<String> TPL_KEYS = keys("id", "name", "description", "url");
    private static final Map<String, Integer> PROFILE_LIST_CAPS = buildProfileListCaps();

    private static Map<String, Integer> buildProfileListCaps() {
        Map<String, Integer> m = new HashMap<>();
        m.put("githubMirrorIds", MAX_GITHUB_MIRRORS);
        m.put("extraCacheIds", MAX_EXTRA_CACHES);
        m.put("packageSourceIds", MAX_PACKAGE_SOURCES);
        m.put("templateSourceIds", MAX_TEMPLATE_SOURCES);
        return m;
    }

    public static MirrorCatalog parseOfficialCatalog(byte[] utf8Bytes) {
        if (utf8Bytes == null || utf8Bytes.length == 0 || utf8Bytes.length > MAX_CATALOG_BYTES) {
            throw new IllegalArgumentException("Catalog payload empty or exceeds 512 KiB");
        }
        try {
            JsonStream js = new JsonStream(new ByteArrayInputStream(utf8Bytes));
            String[] meta = { "", "", "", "", "", "" };
            long[] nums = { -1L, -1L };
            boolean[] hasSeq = { false };
            Map<String, String> langMap = new LinkedHashMap<>();
            List<ProfileSpec> profiles = new ArrayList<>();
            List<MirrorEntry> mirrors = new ArrayList<>();
            List<GithubMirrorEntry> ghMirrors = new ArrayList<>();
            List<ExtraCacheEntry> extraCaches = new ArrayList<>();
            List<PackageSourceEntry> pkgSources = new ArrayList<>();
            List<TemplateSourceEntry> tplSources = new ArrayList<>();

            readObj(js, k -> {
                switch (k) {
                    case "format": meta[0] = js.readString(); break;
                    case "schemaVersion": nums[0] = js.readStrictLong(); break;
                    case "catalogId": meta[1] = js.readString(); break;
                    case "name": meta[2] = sanitizeText(js.readString(), 80); break;
                    case "description": meta[3] = sanitizeText(js.readString(), 160); break;
                    case "homepage": meta[4] = js.readString(); break;
                    case "catalogSeq": nums[1] = js.readStrictLong(); hasSeq[0] = true; break;
                    case "generatedAt": meta[5] = sanitizeText(js.readString(), 64); break;
                    case "defaultProfileByLang": readObj(js, rawLang -> {
                        String lang = rawLang.trim().replace('_', '-').toLowerCase(Locale.ROOT);
                        String pid = js.readString().trim();
                        if (langMap.size() >= MAX_LANG_MAP || lang.isEmpty() || lang.length() > 16 || !ID_RE.matcher(pid).matches()) {
                            throw new IllegalArgumentException("Invalid defaultProfileByLang entry: " + lang);
                        }
                        langMap.put(lang, pid);
                    }); break;
                    case "profiles": readProfiles(js, profiles); break;
                    case "mirrors": readMirrors(js, mirrors); break;
                    case "githubMirrors": readGithubMirrors(js, ghMirrors); break;
                    case "extraCaches": readExtraCaches(js, extraCaches); break;
                    case "packageSources": readPackageSources(js, pkgSources); break;
                    case "templateSources": readTemplateSources(js, tplSources); break;
                    default: js.skipValue(0); break;
                }
            });
            if (js.peekNonWs() != -1) throw new IllegalArgumentException("Trailing content after catalog JSON");
            if (!FORMAT.equals(meta[0])) throw new IllegalArgumentException("Invalid format: " + meta[0]);
            if (nums[0] != SCHEMA_VERSION) throw new IllegalArgumentException("Unsupported schemaVersion: " + nums[0]);
            if (!OFFICIAL_CATALOG_ID.equals(meta[1])) throw new IllegalArgumentException("Invalid catalogId: " + meta[1]);
            if (!hasSeq[0] || nums[1] < 0L) throw new IllegalArgumentException("Missing or negative catalogSeq");
            String normHome = meta[4].trim().isEmpty() ? "" : requireHttpsUrl(meta[4], "homepage");

            mirrors.sort(Comparator.comparingInt(m -> m.priority));
            ghMirrors.sort(Comparator.comparingInt(g -> g.priority));

            Set<String> mirrorIds = new HashSet<>();
            for (MirrorEntry m : mirrors) mirrorIds.add(m.id);
            if (!mirrorIds.contains(MirrorLogic.ID_OFFICIAL)) {
                throw new IllegalArgumentException("Catalog missing required official mirror");
            }
            for (MirrorEntry m : mirrors) {
                if (!m.backupId.isEmpty() && !mirrorIds.contains(m.backupId)) {
                    throw new IllegalArgumentException("Mirror backupId references unknown mirror: " + m.backupId);
                }
            }
            Set<String> profileIds = new HashSet<>();
            for (ProfileSpec p : profiles) {
                if (!mirrorIds.contains(p.defaultMirrorId)) {
                    throw new IllegalArgumentException("Profile references unknown mirror: " + p.defaultMirrorId);
                }
                profileIds.add(p.id);
            }
            for (String pid : langMap.values()) {
                if (!profileIds.contains(pid)) {
                    throw new IllegalArgumentException("defaultProfileByLang references unknown profile: " + pid);
                }
            }
            return new MirrorCatalog(meta[1], meta[2].isEmpty() ? OFFICIAL_CATALOG_ID : meta[2],
                meta[3], normHome, nums[1], meta[5], langMap, profiles, mirrors, ghMirrors,
                extraCaches, pkgSources, tplSources);
        } catch (IOException e) {
            throw new IllegalArgumentException("Malformed catalog JSON: " + e.getMessage(), e);
        }
    }

    private static void readProfiles(JsonStream js, List<ProfileSpec> out) throws IOException {
        Set<String> seen = new HashSet<>();
        readArr(js, MAX_PROFILES, "profiles", () -> {
            EntryFields f = readEntry(js, 100, null, PROFILE_KEYS, PROFILE_LIST_CAPS);
            String id = f.s("id"), defMirror = f.s("defaultMirrorId"), ghMode = f.s("githubMirrorMode");
            if (!ID_RE.matcher(id).matches() || !seen.add(id) || !ID_RE.matcher(defMirror).matches()) {
                throw new IllegalArgumentException("Invalid profile id/mirror: " + id);
            }
            if (!GithubMirrorPolicy.GH_MIRROR_MODE_AUTO.equals(ghMode)
                    && !GithubMirrorPolicy.GH_MIRROR_MODE_DIRECT.equals(ghMode)) {
                throw new IllegalArgumentException("Invalid profile githubMirrorMode: " + ghMode);
            }
            String name = f.t("name", 80);
            out.add(new ProfileSpec(id, name.isEmpty() ? id : name, f.t("description", 160),
                f.t("region", 16).toLowerCase(Locale.ROOT), defMirror, ghMode,
                f.l("githubMirrorIds"), f.l("extraCacheIds"), f.l("packageSourceIds"), f.l("templateSourceIds")));
        });
    }

    private static void readMirrors(JsonStream js, List<MirrorEntry> out) throws IOException {
        Set<String> seen = new HashSet<>();
        readArr(js, MAX_MIRRORS, "mirrors", () -> {
            EntryFields f = readEntry(js, 100, "healthy", MIRROR_KEYS, null);
            String id = f.s("id"), backupId = f.s("backupId");
            if (!ID_RE.matcher(id).matches() || MirrorLogic.MIRROR_MANUAL.equals(id) || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or duplicate mirror id: " + id);
            }
            String base = f.s("baseUrl").isEmpty() ? "" : requireHttpsUrl(f.s("baseUrl"), "mirrors.baseUrl");
            String alp = f.s("alpine").isEmpty() ? "" : requireHttpsUrl(f.s("alpine"), "mirrors.alpine");
            String nix = f.s("nix").isEmpty() ? "" : requireHttpsUrl(f.s("nix"), "mirrors.nix");
            boolean isOff = MirrorLogic.ID_OFFICIAL.equals(id);
            if (!isOff && base.isEmpty() && alp.isEmpty() && nix.isEmpty()) {
                throw new IllegalArgumentException("Mirror missing URL: " + id);
            }
            if (!backupId.isEmpty() && (isOff || backupId.equals(id) || !ID_RE.matcher(backupId).matches())) {
                throw new IllegalArgumentException("Invalid mirror backupId: " + backupId);
            }
            String name = f.t("name", 80);
            out.add(new MirrorEntry(id, name.isEmpty() ? id : name, f.t("description", 160),
                f.t("region", 16).toLowerCase(Locale.ROOT), base, alp, nix, backupId, f.flag, f.priority));
        });
    }

    private static void readGithubMirrors(JsonStream js, List<GithubMirrorEntry> out) throws IOException {
        Set<String> seen = new HashSet<>();
        readArr(js, MAX_GITHUB_MIRRORS, "githubMirrors", () -> {
            EntryFields f = readEntry(js, 100, "healthy", GH_KEYS, null);
            String id = f.s("id");
            if (!ID_RE.matcher(id).matches() || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or duplicate githubMirror id: " + id);
            }
            String prefix = requireHttpsUrl(f.s("prefix"), "githubMirrors.prefix");
            if (isForbiddenGithubMirrorHost(prefix)) {
                throw new IllegalArgumentException("githubMirrors.prefix targets first-party GitHub host: " + prefix);
            }
            String name = f.t("name", 80);
            out.add(new GithubMirrorEntry(id, name.isEmpty() ? id : name, f.t("description", 160),
                f.t("region", 16).toLowerCase(Locale.ROOT), prefix, f.flag, f.priority));
        });
    }

    private static void readExtraCaches(JsonStream js, List<ExtraCacheEntry> out) throws IOException {
        Set<String> seen = new HashSet<>();
        readArr(js, MAX_EXTRA_CACHES, "extraCaches", () -> {
            EntryFields f = readEntry(js, 0, "enabledByDefault", CACHE_KEYS, null);
            String id = f.s("id"), pubKey = f.s("publicKey");
            if (!ID_RE.matcher(id).matches() || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or duplicate extraCache id: " + id);
            }
            String url = requireHttpsUrl(f.s("url"), "extraCaches.url");
            if (!MirrorLogic.isValidPublicKey(pubKey)) throw new IllegalArgumentException("Invalid extraCache publicKey: " + id);
            String name = f.t("name", 80);
            out.add(new ExtraCacheEntry(id, name.isEmpty() ? id : name, f.t("description", 160),
                url, pubKey, f.priority, f.flag));
        });
    }

    private static void readPackageSources(JsonStream js, List<PackageSourceEntry> out) throws IOException {
        Set<String> seen = new HashSet<>();
        readArr(js, MAX_PACKAGE_SOURCES, "packageSources", () -> {
            EntryFields f = readEntry(js, 0, null, PKG_KEYS, null);
            String id = f.s("id"), type = f.s("type"), cacheId = f.s("cacheId");
            if (!PKG_SOURCE_ID_RE.matcher(id).matches() || MirrorLogic.DEFAULT_SOURCE_ID.equals(id) || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or forbidden packageSource id: " + id);
            }
            if (!"flake".equals(type)) throw new IllegalArgumentException("Unsupported packageSource type: " + type);
            String flake = validateFlakeUrl(f.s("flakeUrl"));
            String idx = f.s("indexUrl").isEmpty() ? "" : requireHttpsUrl(f.s("indexUrl"), "packageSources.indexUrl");
            if (!cacheId.isEmpty() && !ID_RE.matcher(cacheId).matches()) {
                throw new IllegalArgumentException("Invalid packageSource cacheId: " + cacheId);
            }
            String name = f.t("name", 80);
            out.add(new PackageSourceEntry(id, name.isEmpty() ? id : name, f.t("description", 160),
                type, flake, idx, f.t("attrStripPrefix", 128), cacheId));
        });
    }

    private static void readTemplateSources(JsonStream js, List<TemplateSourceEntry> out) throws IOException {
        Set<String> seen = new HashSet<>();
        readArr(js, MAX_TEMPLATE_SOURCES, "templateSources", () -> {
            EntryFields f = readEntry(js, 0, null, TPL_KEYS, null);
            String id = f.s("id");
            if (!ID_RE.matcher(id).matches() || !seen.add(id)) {
                throw new IllegalArgumentException("Invalid or duplicate templateSource id: " + id);
            }
            String url = requireHttpsUrl(f.s("url"), "templateSources.url");
            if ("official".equals(id) && !isCanonicalOfficialTemplateUrl(url)) {
                throw new IllegalArgumentException("Official templateSource must use canonical Era-Nova URL: " + url);
            }
            String name = f.t("name", 80);
            out.add(new TemplateSourceEntry(id, name.isEmpty() ? id : name, f.t("description", 160), url));
        });
    }

    private static String requireHttpsUrl(String raw, String field) {
        String norm = validateCatalogHttpsUrl(raw);
        if (norm.isEmpty()) throw new IllegalArgumentException("Invalid HTTPS URL in " + field + ": " + raw);
        return norm;
    }

    private static String validateFlakeUrl(String raw) {
        String norm = NixCommonLogic.normalizeFlakeUrl(raw);
        if (norm.isEmpty()) throw new IllegalArgumentException("Invalid flakeUrl: " + raw);
        if (norm.startsWith("github:")) {
            if (NixCommonLogic.parseGithubFlakeRef(norm) == null) {
                throw new IllegalArgumentException("Invalid github flakeUrl: " + raw);
            }
            return norm;
        }
        return requireHttpsUrl(norm, "packageSources.flakeUrl");
    }

    private static String sanitizeText(String raw, int maxLen) {
        if (raw == null) return "";
        String t = raw.trim();
        StringBuilder sb = new StringBuilder(Math.min(t.length(), maxLen));
        for (int i = 0; i < t.length() && sb.length() < maxLen; i++) {
            char c = t.charAt(i);
            if (c >= 0x20 && c != 0x7f) sb.append(c);
        }
        return sb.toString().trim();
    }

    private static String nn(String s) { return s != null ? s : ""; }

    private static <T> List<T> immList(List<T> src) {
        return (src == null || src.isEmpty()) ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(src));
    }
}
