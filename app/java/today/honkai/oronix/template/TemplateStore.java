package today.honkai.oronix.template;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.display.ViewportLayoutLogic;
import today.honkai.oronix.distro.DesktopEntryLogic;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.input.ImePolicyLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.distro.NixStoreRepo;

/**
 * Official presets catalog cache (<filesDir>/presets-index.json) and isolated custom third-party
 * template sources (<filesDir>/template-sources/<sourceId>.json + PrefsStore custom_template_sources).
 */
public final class TemplateStore {
    private static final Object LOCK = new Object();
    private static final String CATALOG_ASSET = "presets-index.json";
    private static final String CATALOG_FILE = "presets-index.json";
    private static final String ETAG_FILE = "presets-index.etag";
    private static final String PREF_CUSTOM_SOURCES = "custom_template_sources";
    private static final String CUSTOM_SOURCES_DIR = "template-sources";

    private TemplateStore() {}

    public static final class RefreshResult {
        public final boolean notModified;
        public final int count;
        public final long updatedAtMs;

        RefreshResult(boolean notModified, int count, long updatedAtMs) {
            this.notModified = notModified;
            this.count = count;
            this.updatedAtMs = updatedAtMs;
        }
    }

    static final class AddedSourceResult {
        final TemplateSourceLogic.TemplateSourceSpec source;
        final RefreshResult refresh;

        AddedSourceResult(TemplateSourceLogic.TemplateSourceSpec source, RefreshResult refresh) {
            this.source = source;
            this.refresh = refresh;
        }
    }

    static final class SourceRefreshOutcome {
        final TemplateSourceLogic.TemplateSourceSpec source;
        final boolean success;
        final boolean notModified;
        final int count;
        final String error;

        SourceRefreshOutcome(TemplateSourceLogic.TemplateSourceSpec source, boolean success,
                             boolean notModified, int count, String error) {
            this.source = source;
            this.success = success;
            this.notModified = notModified;
            this.count = count;
            this.error = error != null ? error : "";
        }
    }

    static final class AllRefreshResult {
        final List<SourceRefreshOutcome> outcomes;
        final int updatedSources;
        final int upToDateSources;
        final int failedSources;
        final int totalUpdatedPresets;

        AllRefreshResult(List<SourceRefreshOutcome> outcomes, int updatedSources,
                         int upToDateSources, int failedSources, int totalUpdatedPresets) {
            this.outcomes = Collections.unmodifiableList(new ArrayList<>(outcomes));
            this.updatedSources = updatedSources;
            this.upToDateSources = upToDateSources;
            this.failedSources = failedSources;
            this.totalUpdatedPresets = totalUpdatedPresets;
        }
    }

    private static File catalogFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CATALOG_FILE);
    }

    private static File etagFile(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), ETAG_FILE);
    }

    private static File customSourcesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), CUSTOM_SOURCES_DIR);
    }

    private static File customCatalogFile(Context ctx, String sourceId) {
        if (!TemplateSourceLogic.isValidCustomSourceId(sourceId)) return null;
        return new File(customSourcesDir(ctx), sourceId + ".json");
    }

    private static File customEtagFile(Context ctx, String sourceId) {
        if (!TemplateSourceLogic.isValidCustomSourceId(sourceId)) return null;
        return new File(customSourcesDir(ctx), sourceId + ".etag");
    }

    private static Set<String> knownPackageSourceIds(Context ctx) {
        Set<String> ids = new HashSet<>();
        for (NixStoreLogic.SourceSpec s : NixStoreRepo.allSources(ctx)) {
            if (s != null && !s.id.isEmpty()) ids.add(s.id);
        }
        return ids;
    }

    /* ======================== SOURCE MANAGEMENT (CRUD) ======================== */

    public static List<TemplateSourceLogic.TemplateSourceSpec> listSources(Context ctx) {
        List<TemplateSourceLogic.TemplateSourceSpec> out = new ArrayList<>();
        out.add(TemplateSourceLogic.officialSource());
        out.addAll(listCustomSources(ctx));
        return out;
    }

    public static List<TemplateSourceLogic.TemplateSourceSpec> listCustomSources(Context ctx) {
        if (ctx == null) return new ArrayList<>();
        synchronized (LOCK) {
            String raw = PrefsStore.prefs(ctx).getString(PREF_CUSTOM_SOURCES, "");
            return TemplateSourceLogic.parseCustomSourcesJson(raw);
        }
    }

    private static void saveCustomSourcesLocked(Context ctx, List<TemplateSourceLogic.TemplateSourceSpec> list) {
        String encoded = TemplateSourceLogic.serializeCustomSourcesJson(list);
        PrefsStore.prefs(ctx).edit().putString(PREF_CUSTOM_SOURCES, encoded).apply();
    }

    static void mergeCustomSources(Context ctx, List<TemplateSourceLogic.TemplateSourceSpec> incoming) {
        if (ctx == null || incoming == null || incoming.isEmpty()) return;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> cur = TemplateSourceLogic.parseCustomSourcesJson(
                PrefsStore.prefs(app).getString(PREF_CUSTOM_SOURCES, ""));
            List<TemplateSourceLogic.TemplateSourceSpec> merged = new ArrayList<>(cur);
            java.util.Set<String> seenIds = new HashSet<>();
            java.util.Set<String> seenUrls = new HashSet<>();
            for (TemplateSourceLogic.TemplateSourceSpec s : cur) {
                if (s != null) {
                    seenIds.add(s.id);
                    seenUrls.add(s.url);
                }
            }
            boolean changed = false;
            for (TemplateSourceLogic.TemplateSourceSpec s : incoming) {
                if (merged.size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) break;
                if (s == null || !s.isValidCustom() || TemplateLogic.CATALOG_URL.equals(s.url)) continue;
                if (seenUrls.contains(s.url)) continue;
                String id = seenIds.contains(s.id)
                    ? TemplateSourceLogic.allocateCustomSourceId(s.name, s.url, merged)
                    : s.id;
                TemplateSourceLogic.TemplateSourceSpec next = new TemplateSourceLogic.TemplateSourceSpec(
                    id, s.name, s.url, false);
                if (next.isValidCustom() && seenIds.add(next.id) && seenUrls.add(next.url)) {
                    merged.add(next);
                    changed = true;
                }
            }
            if (changed) saveCustomSourcesLocked(app, merged);
        }
    }

    private static TemplateSourceLogic.TemplateSourceSpec prepareNewCustomSourceLocked(
            Context app, String rawName, String rawUrl, List<TemplateSourceLogic.TemplateSourceSpec> existing)
            throws IOException {
        String normUrl = TemplateSourceLogic.normalizeCatalogUrl(rawUrl);
        if (normUrl.isEmpty()) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }
        if (existing.size() >= TemplateSourceLogic.MAX_CUSTOM_SOURCES) {
            throw new IOException(I18n.t(S.tpl_src_err_max_sources, TemplateSourceLogic.MAX_CUSTOM_SOURCES));
        }
        if (TemplateLogic.CATALOG_URL.equals(normUrl)) {
            throw new IOException(I18n.t(S.tpl_src_err_duplicate_url));
        }
        for (TemplateSourceLogic.TemplateSourceSpec s : existing) {
            if (normUrl.equals(s.url)) {
                throw new IOException(I18n.t(S.tpl_src_err_duplicate_url));
            }
        }
        String effName = TemplateSourceLogic.sanitizeSourceName(rawName, "");
        if (effName.isEmpty()) effName = TemplateSourceLogic.deriveSourceName(normUrl);
        String id = TemplateSourceLogic.allocateCustomSourceId(effName, normUrl, existing);
        TemplateSourceLogic.TemplateSourceSpec spec = new TemplateSourceLogic.TemplateSourceSpec(id, effName, normUrl, false);
        if (!spec.isValidCustom()) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }
        return spec;
    }

    /** Validates and persists a new custom template source without fetching remote content. */
    static TemplateSourceLogic.TemplateSourceSpec addCustomSource(Context ctx, String name, String rawUrl)
            throws IOException {
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> list = listCustomSources(app);
            TemplateSourceLogic.TemplateSourceSpec spec = prepareNewCustomSourceLocked(app, name, rawUrl, list);
            list.add(spec);
            saveCustomSourcesLocked(app, list);
            return spec;
        }
    }

    /**
     * Validates a custom source URL, immediately fetches and validates the remote catalog JSON,
     * and only persists the source + cached catalog if remote validation succeeds.
     */
    static AddedSourceResult fetchAndAddCustomSource(Context ctx, String name, String rawUrl,
                                                     HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        TemplateSourceLogic.TemplateSourceSpec previewSpec;
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> cur = listCustomSources(app);
            previewSpec = prepareNewCustomSourceLocked(app, name, rawUrl, cur);
        }

        VerifiedFetch.FetchResult payload = fetchRemoteJson(app, previewSpec.url, "", cancel);
        Set<String> knownPkgSources = knownPackageSourceIds(app);
        List<TemplateLogic.TemplateSpec> parsed = TemplateLogic.parseCustomCatalogJson(
            payload.utf8(), I18n.isChinese(), previewSpec, knownPkgSources);

        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> cur = listCustomSources(app);
            TemplateSourceLogic.TemplateSourceSpec finalSpec = prepareNewCustomSourceLocked(app, name, rawUrl, cur);
            File catFile = customCatalogFile(app, finalSpec.id);
            File ef = customEtagFile(app, finalSpec.id);
            if (catFile == null || ef == null) {
                throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
            }
            PosixFs.writePrivateBytesAtomic(catFile, payload.bytes, 0600);
            writeOrDeleteEtagLocked(ef, payload.etag);
            cur.add(finalSpec);
            saveCustomSourcesLocked(app, cur);
            long updatedAt = catFile.lastModified();
            if (updatedAt <= 0L) updatedAt = System.currentTimeMillis();
            return new AddedSourceResult(finalSpec, new RefreshResult(false, parsed.size(), updatedAt));
        }
    }

    /** Removes a custom template source and cleans up its cached catalog and ETag files. */
    static boolean removeCustomSource(Context ctx, String sourceId) {
        if (ctx == null || !TemplateSourceLogic.isValidCustomSourceId(sourceId)) return false;
        Context app = ctx.getApplicationContext();
        synchronized (LOCK) {
            List<TemplateSourceLogic.TemplateSourceSpec> list = listCustomSources(app);
            boolean removed = list.removeIf(s -> sourceId.equals(s.id));
            if (removed) saveCustomSourcesLocked(app, list);
            PosixFs.removeIfFileOrSymlink(customCatalogFile(app, sourceId));
            PosixFs.removeIfFileOrSymlink(customEtagFile(app, sourceId));
            return removed;
        }
    }

    static long sourceLastUpdatedAtMs(Context ctx, String sourceId) {
        if (ctx == null || sourceId == null || sourceId.isEmpty()) return 0L;
        if (TemplateSourceLogic.OFFICIAL_SOURCE_ID.equals(sourceId)) return lastUpdatedAtMs(ctx);
        if (!TemplateSourceLogic.isValidCustomSourceId(sourceId)) return 0L;
        synchronized (LOCK) {
            File f = customCatalogFile(ctx, sourceId);
            if (PosixFs.isValidRegularFile(f, TemplateLogic.MAX_CATALOG_JSON_BYTES)) {
                return Math.max(0L, f.lastModified());
            }
            return 0L;
        }
    }

    /* ======================== PRESET QUERIES ======================== */

    public static List<TemplateLogic.TemplateSpec> listOfficialPresets(Context ctx) {
        return loadOfficialPresets(ctx, I18n.isChinese());
    }

    static List<TemplateLogic.TemplateSpec> listCustomSourcePresets(
            Context ctx, TemplateSourceLogic.TemplateSourceSpec source) {
        if (ctx == null || source == null || !source.isValidCustom()) return Collections.emptyList();
        return loadCustomSourcePresets(ctx, source, I18n.isChinese(), knownPackageSourceIds(ctx));
    }

    public static List<TemplateLogic.TemplateSpec> listAll(Context ctx) {
        boolean zh = I18n.isChinese();
        List<TemplateLogic.TemplateSpec> out = new ArrayList<>();
        out.addAll(loadOfficialPresets(ctx, zh));
        List<TemplateSourceLogic.TemplateSourceSpec> customSources = listCustomSources(ctx);
        if (!customSources.isEmpty()) {
            Set<String> knownPkgSources = knownPackageSourceIds(ctx);
            for (TemplateSourceLogic.TemplateSourceSpec src : customSources) {
                out.addAll(loadCustomSourcePresets(ctx, src, zh, knownPkgSources));
            }
        }
        out.add(BuiltinTemplates.buildMinimal());
        return out;
    }

    /** Official-only default preset selector (third-party catalogs can never hijack the default preset). */
    public static String defaultPresetId(Context ctx) {
        return TemplateLogic.selectDefaultPresetId(
            loadOfficialPresets(ctx, I18n.isChinese()), NixStoreRepo.currentSystem());
    }

    /** Official-only quick-start preset selector for Home screen cards. */
    public static List<TemplateLogic.TemplateSpec> listQuickStartPresets(Context ctx, int limit) {
        return TemplateLogic.selectQuickStartPresets(
            loadOfficialPresets(ctx, I18n.isChinese()), NixStoreRepo.currentSystem(), limit);
    }

    public static TemplateLogic.TemplateSpec find(Context ctx, String id) {
        if (id == null || id.isEmpty()) return null;
        if (BuiltinTemplates.isMinimalId(id)) return BuiltinTemplates.buildMinimal();
        if (TemplateSourceLogic.isScopedPresetId(id)) {
            String srcId = TemplateSourceLogic.extractSourceIdFromPresetId(id);
            for (TemplateSourceLogic.TemplateSourceSpec src : listCustomSources(ctx)) {
                if (srcId.equals(src.id)) {
                    for (TemplateLogic.TemplateSpec spec : listCustomSourcePresets(ctx, src)) {
                        if (id.equals(spec.id)) return spec;
                    }
                    break;
                }
            }
            return null;
        }
        for (TemplateLogic.TemplateSpec spec : loadOfficialPresets(ctx, I18n.isChinese())) {
            if (id.equals(spec.id)) return spec;
        }
        return null;
    }

    static long lastUpdatedAtMs(Context ctx) {
        synchronized (LOCK) {
            File f = catalogFile(ctx);
            if (PosixFs.isValidRegularFile(f, TemplateLogic.MAX_CATALOG_JSON_BYTES)) {
                return Math.max(0L, f.lastModified());
            }
            return 0L;
        }
    }

    private static List<TemplateLogic.TemplateSpec> loadOfficialPresets(Context ctx, boolean preferChinese) {
        String cachedJson = readCachedFileUtf8(catalogFile(ctx));
        if (cachedJson != null) {
            try {
                return TemplateLogic.parseCatalogJson(cachedJson, preferChinese);
            } catch (Throwable ignored) {}
        }
        try (InputStream in = ctx.getApplicationContext().getAssets().open(CATALOG_ASSET)) {
            String bundled = PosixFs.readCappedUtf8(in, TemplateLogic.MAX_CATALOG_JSON_BYTES, null,
                I18n.t(S.tplstore_err_file_mb_limit, TemplateLogic.MAX_CATALOG_JSON_BYTES / 1048576));
            return TemplateLogic.parseCatalogJson(bundled, preferChinese);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static List<TemplateLogic.TemplateSpec> loadCustomSourcePresets(
            Context ctx, TemplateSourceLogic.TemplateSourceSpec source,
            boolean preferChinese, Set<String> knownPkgSources) {
        if (source == null || !source.isValidCustom()) return Collections.emptyList();
        String cachedJson = readCachedFileUtf8(customCatalogFile(ctx, source.id));
        if (cachedJson == null) return Collections.emptyList();
        try {
            return TemplateLogic.parseCustomCatalogJson(cachedJson, preferChinese, source, knownPkgSources);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private static String readCachedFileUtf8(File f) {
        synchronized (LOCK) {
            return PosixFs.readPrivateTextNoFollow(f, TemplateLogic.MAX_CATALOG_JSON_BYTES);
        }
    }

    /* ======================== CATALOG REFRESH ======================== */

    /** Refreshes <filesDir>/presets-index.json from official oronix-packages with ETag & GitHub mirror failover. */
    public static RefreshResult refreshCatalog(Context ctx, HttpClient.CancelToken cancel) throws IOException {
        Context app = ctx.getApplicationContext();
        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedFileUtf8(catalogFile(app));
            if (cached != null) {
                try {
                    TemplateLogic.parseCatalogJson(cached, false);
                    ifNoneMatch = readEtagLocked(etagFile(app));
                } catch (Throwable ignored) {}
            }
        }

        VerifiedFetch.FetchResult payload = fetchRemoteJson(app, TemplateLogic.CATALOG_URL, ifNoneMatch, cancel);
        if (payload.notModified) {
            int count = loadOfficialPresets(app, I18n.isChinese()).size();
            return new RefreshResult(true, count, lastUpdatedAtMs(app));
        }

        List<TemplateLogic.TemplateSpec> parsed = TemplateLogic.parseCatalogJson(payload.utf8(), I18n.isChinese());
        long updatedAt;
        synchronized (LOCK) {
            File catFile = catalogFile(app);
            PosixFs.writePrivateBytesAtomic(catFile, payload.bytes, 0600);
            writeOrDeleteEtagLocked(etagFile(app), payload.etag);
            updatedAt = catFile.lastModified();
            if (updatedAt <= 0L) updatedAt = System.currentTimeMillis();
        }
        return new RefreshResult(false, parsed.size(), updatedAt);
    }

    /** Refreshes either the official catalog or a custom third-party template source with ETag & mirror failover. */
    static RefreshResult refreshSource(Context ctx, TemplateSourceLogic.TemplateSourceSpec source,
                                       HttpClient.CancelToken cancel) throws IOException {
        if (source == null) throw new IOException(I18n.t(S.tpl_err_custom_catalog_invalid));
        if (source.isOfficial()) return refreshCatalog(ctx, cancel);
        if (!source.isValidCustom()) throw new IOException(I18n.t(S.tpl_src_err_url_invalid));

        Context app = ctx.getApplicationContext();
        Set<String> knownPkgSources = knownPackageSourceIds(app);
        File catFile = customCatalogFile(app, source.id);
        File ef = customEtagFile(app, source.id);
        if (catFile == null || ef == null) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }

        String ifNoneMatch = "";
        synchronized (LOCK) {
            String cached = readCachedFileUtf8(catFile);
            if (cached != null) {
                try {
                    TemplateLogic.parseCustomCatalogJson(cached, false, source, knownPkgSources);
                    ifNoneMatch = readEtagLocked(ef);
                } catch (Throwable ignored) {}
            }
        }

        VerifiedFetch.FetchResult payload = fetchRemoteJson(app, source.url, ifNoneMatch, cancel);
        if (payload.notModified) {
            int count = loadCustomSourcePresets(app, source, I18n.isChinese(), knownPkgSources).size();
            return new RefreshResult(true, count, sourceLastUpdatedAtMs(app, source.id));
        }

        List<TemplateLogic.TemplateSpec> parsed = TemplateLogic.parseCustomCatalogJson(
            payload.utf8(), I18n.isChinese(), source, knownPkgSources);
        long updatedAt;
        synchronized (LOCK) {
            /* Guard against race where the user deleted this source while refresh was in flight. */
            boolean stillPresent = false;
            for (TemplateSourceLogic.TemplateSourceSpec s : listCustomSources(app)) {
                if (source.id.equals(s.id) && source.url.equals(s.url)) {
                    stillPresent = true;
                    break;
                }
            }
            if (!stillPresent) {
                return new RefreshResult(false, parsed.size(), System.currentTimeMillis());
            }
            PosixFs.writePrivateBytesAtomic(catFile, payload.bytes, 0600);
            writeOrDeleteEtagLocked(ef, payload.etag);
            updatedAt = catFile.lastModified();
            if (updatedAt <= 0L) updatedAt = System.currentTimeMillis();
        }
        return new RefreshResult(false, parsed.size(), updatedAt);
    }

    /** Refreshes official + all custom template sources sequentially, collecting per-source outcomes. */
    static AllRefreshResult refreshAllSources(Context ctx, HttpClient.CancelToken cancel,
                                              Consumer<String> onSourceStart) throws IOException {
        Context app = ctx.getApplicationContext();
        List<TemplateSourceLogic.TemplateSourceSpec> all = listSources(app);
        List<SourceRefreshOutcome> outcomes = new ArrayList<>(all.size());
        int updatedSources = 0;
        int upToDateSources = 0;
        int failedSources = 0;
        int totalUpdatedPresets = 0;

        for (TemplateSourceLogic.TemplateSourceSpec src : all) {
            if (cancel != null) cancel.check();
            if (onSourceStart != null) onSourceStart.accept(src.name);
            try {
                RefreshResult r = refreshSource(app, src, cancel);
                outcomes.add(new SourceRefreshOutcome(src, true, r.notModified, r.count, ""));
                if (r.notModified) {
                    upToDateSources++;
                } else {
                    updatedSources++;
                    totalUpdatedPresets += r.count;
                }
            } catch (HttpClient.CancelledException ce) {
                throw ce;
            } catch (IOException e) {
                if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                failedSources++;
                String err = e.getMessage() != null ? e.getMessage() : e.toString();
                outcomes.add(new SourceRefreshOutcome(src, false, false, 0, err));
            }
        }
        return new AllRefreshResult(outcomes, updatedSources, upToDateSources, failedSources, totalUpdatedPresets);
    }

    private static VerifiedFetch.FetchResult fetchRemoteJson(Context app, String targetUrl, String ifNoneMatch,
                                                             HttpClient.CancelToken cancel) throws IOException {
        String normUrl = TemplateSourceLogic.normalizeCatalogUrl(targetUrl);
        if (normUrl.isEmpty()) {
            throw new IOException(I18n.t(S.tpl_src_err_url_invalid));
        }
        return VerifiedFetch.fetchConditionalBytesWithMirrors(
            app,
            normUrl,
            new VerifiedFetch.MirrorOptions()
                .emptyCandidatesMessage(I18n.t(S.tpl_err_catalog_refresh))
                .allFailedMessage(I18n.t(S.tpl_err_catalog_refresh)),
            new VerifiedFetch.FetchOptions(TemplateLogic.MAX_CATALOG_JSON_BYTES)
                .ifNoneMatch(ifNoneMatch != null && !ifNoneMatch.isEmpty() ? ifNoneMatch : null)
                .tooLargeMessage(I18n.t(S.tplstore_err_file_mb_limit, TemplateLogic.MAX_CATALOG_JSON_BYTES / 1048576))
                .payloadValidator(r -> {
                    if (!r.notModified && r.utf8().trim().isEmpty()) {
                        throw new IOException(I18n.t(S.tplstore_err_remote_empty));
                    }
                }),
            cancel);
    }

    private static String readEtagLocked(File ef) {
        String raw = PosixFs.readPrivateTextNoFollow(ef, 4096);
        return raw != null ? MirrorLogic.sanitizeHeaderValue(raw) : "";
    }

    private static void writeOrDeleteEtagLocked(File ef, String etag) throws IOException {
        if (ef == null) return;
        if (etag != null && !etag.isEmpty()) {
            PosixFs.writePrivateBytesAtomic(ef, (etag + "\n").getBytes(StandardCharsets.UTF_8), 0600);
        } else {
            PosixFs.removeIfFileOrSymlink(ef);
        }
    }

    /* ======================== MODEL CONVERSIONS ======================== */

    static Instance.AppOverride toInstanceOverride(TemplateLogic.TemplateAppOverride src) {
        Instance.AppOverride dst = new Instance.AppOverride();
        dst.extraArgs = src.extraArgs != null ? src.extraArgs : "";
        dst.extraEnv = src.extraEnv != null ? src.extraEnv : "";
        dst.compatGlycin = src.compatGlycin;
        dst.compatSandbox = src.compatSandbox;
        dst.scale120 = ViewportLayoutLogic.clampScale120(src.scale120);
        dst.orientation = ViewportLayoutLogic.normalizeOrientation(src.orientation);
        dst.imeMode = ImePolicyLogic.normalizeImeModeOverride(src.imeMode);
        dst.disableAutoIme = src.disableAutoIme;
        dst.backMode = ViewportLayoutLogic.normalizeBackModeOverride(src.backMode);
        dst.windowSize = ViewportLayoutLogic.normalizeWindowSize(src.windowSize);
        dst.recipe = DesktopEntryLogic.normalizeRecipeOverride(src.recipe);
        dst.hidden = src.hidden;
        return dst;
    }

    static Instance.CustomApp toInstanceCustomApp(TemplateLogic.TemplateCustomApp src) {
        Instance.CustomApp dst = new Instance.CustomApp();
        dst.key = src.key;
        dst.name = src.name;
        dst.exec = src.exec;
        dst.terminal = src.terminal;
        dst.workDir = src.workDir;
        return dst;
    }
}
