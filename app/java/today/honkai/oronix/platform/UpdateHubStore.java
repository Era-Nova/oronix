package today.honkai.oronix.platform;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.CompanionPackageVerifier;
import today.honkai.oronix.core.ComponentHubLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.UpdateManifestLogic;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.distro.ChannelStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.gpu.GpuCatalogLogic;
import today.honkai.oronix.gpu.GpuDeviceProbe;
import today.honkai.oronix.gpu.GpuDriverStore;
import today.honkai.oronix.gpu.TurnipStore;

/**
 * Unified Components & Updates Hub storage, local snapshot aggregator, passive throttled
 * background checker, and manual "Check All Now" coordinator.
 *
 * <p>Strictly isolated from {@code today.honkai.oronix.store.*} (Nix Package Store stays
 * Tier 3 manual-only).
 */
public final class UpdateHubStore {
    private static final String DIRECT_MANIFEST_PREFIX = "release-meta-";
    private static final String[] DIRECT_PACKAGE_IDS = {
        UpdateManifestLogic.ID_ORONIX,
        UpdateManifestLogic.ID_KEYBRIDGE,
        UpdateManifestLogic.ID_USBBRIDGE,
        UpdateManifestLogic.ID_API
    };

    public static final String STAGE_MANIFEST = "manifest";
    public static final String STAGE_CHANNEL = "channel";

    private static final Object MANIFEST_LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final CopyOnWriteArrayList<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static final AtomicBoolean PASSIVE_RUNNING = new AtomicBoolean(false);
    private static final AtomicBoolean SNAPSHOT_REFRESHING = new AtomicBoolean(false);
    private static final AtomicBoolean SNAPSHOT_DIRTY = new AtomicBoolean(false);
    private static final AtomicLong SNAPSHOT_SEQ = new AtomicLong(0L);
    private static final AtomicLong CACHED_SEQ = new AtomicLong(0L);
    private static volatile HubSnapshot CACHED_SNAPSHOT;

    private UpdateHubStore() {}

    /* ======================== MODELS ======================== */

    public enum ManifestFetchStatus {
        UPDATED,
        NOT_MODIFIED,
        NOT_PUBLISHED_404,
        FAILED
    }

    public static final class PackageFetchResult {
        public final ManifestFetchStatus status;
        public final UpdateManifestLogic.PackageRelease pkg;
        public final String error;

        public PackageFetchResult(ManifestFetchStatus status,
                                  UpdateManifestLogic.PackageRelease pkg,
                                  String error) {
            this.status = status != null ? status : ManifestFetchStatus.FAILED;
            this.pkg = pkg;
            this.error = error != null ? error : "";
        }
    }

    public static final class GpuSummaryInfo {
        public final String hostGpuMode;
        public final boolean hasHostFile;
        /** The installed host driver failed to load and is not loaded until the user retries. */
        public final boolean hostLoadStopped;
        public final boolean hasSystemVulkan;
        public final boolean sysVkLoadStopped;
        public final int guestDriverCount;
        public final int totalInstanceCount;
        /** Display name of the global default guest driver, or {@code ""} when none is set. */
        public final String globalGuestName;

        public GpuSummaryInfo(String hostGpuMode, boolean hasHostFile, boolean hostLoadStopped,
                              boolean hasSystemVulkan, boolean sysVkLoadStopped,
                              int guestDriverCount, int totalInstanceCount, String globalGuestName) {
            this.hostGpuMode = hostGpuMode;
            this.hasHostFile = hasHostFile;
            this.hostLoadStopped = hostLoadStopped;
            this.hasSystemVulkan = hasSystemVulkan;
            this.sysVkLoadStopped = sysVkLoadStopped;
            this.guestDriverCount = guestDriverCount;
            this.totalInstanceCount = totalInstanceCount;
            this.globalGuestName = globalGuestName;
        }
    }

    public static final class BaseInstanceEntry {
        public final String id;
        public final String name;
        public final String baseProfile;
        public final boolean outdated;

        public BaseInstanceEntry(String id, String name, String baseProfile, boolean outdated) {
            this.id = id != null ? id : "";
            this.name = name != null ? name : "";
            this.baseProfile = baseProfile != null ? baseProfile : GuestConfigLogic.BASE_PROFILE_DESKTOP;
            this.outdated = outdated;
        }
    }

    public static final class HubSnapshot {
        public final List<ComponentHubLogic.ComponentStatus> components;
        public final ComponentHubLogic.HubSummary summary;
        public final long lastCheckMs;
        public final int nixInstanceCount;
        public final List<String> outdatedBaseInstanceIds;
        public final boolean manifestPublished;
        public final GpuSummaryInfo gpuSummary;
        public final List<BaseInstanceEntry> nixBaseInstances;
        private final Map<String, ComponentHubLogic.ComponentStatus> byIdMap;

        public HubSnapshot(List<ComponentHubLogic.ComponentStatus> components,
                           ComponentHubLogic.HubSummary summary,
                           long lastCheckMs,
                           int nixInstanceCount,
                           List<String> outdatedBaseInstanceIds,
                           boolean manifestPublished,
                           GpuSummaryInfo gpuSummary,
                           List<BaseInstanceEntry> nixBaseInstances) {
            List<ComponentHubLogic.ComponentStatus> list = components != null
                ? new ArrayList<>(components) : Collections.emptyList();
            this.components = Collections.unmodifiableList(list);
            Map<String, ComponentHubLogic.ComponentStatus> map = new LinkedHashMap<>(list.size());
            for (ComponentHubLogic.ComponentStatus st : list) {
                if (st != null && !st.id.isEmpty()) map.put(st.id, st);
            }
            this.byIdMap = Collections.unmodifiableMap(map);
            this.summary = summary != null
                ? summary
                : ComponentHubLogic.summarize(this.components, "");
            this.lastCheckMs = Math.max(0L, lastCheckMs);
            this.nixInstanceCount = Math.max(0, nixInstanceCount);
            this.outdatedBaseInstanceIds = outdatedBaseInstanceIds != null
                ? Collections.unmodifiableList(new ArrayList<>(outdatedBaseInstanceIds))
                : Collections.emptyList();
            this.manifestPublished = manifestPublished;
            this.gpuSummary = gpuSummary;
            this.nixBaseInstances = nixBaseInstances != null
                ? Collections.unmodifiableList(new ArrayList<>(nixBaseInstances))
                : Collections.emptyList();
        }

        public ComponentHubLogic.ComponentStatus byId(String id) {
            if (id == null || id.isEmpty()) return null;
            return byIdMap.get(id);
        }
    }

    public static final class ManualCheckReport {
        public final HubSnapshot snapshot;
        public final List<String> failureSummaries;
        public final Map<String, String> errors;
        public final boolean anyUpdated;
        public final boolean cancelled;

        public ManualCheckReport(HubSnapshot snapshot,
                                 List<String> failureSummaries,
                                 Map<String, String> errors,
                                 boolean anyUpdated,
                                 boolean cancelled) {
            this.snapshot = snapshot;
            this.failureSummaries = failureSummaries != null
                ? Collections.unmodifiableList(new ArrayList<>(failureSummaries))
                : Collections.emptyList();
            this.errors = errors != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(errors))
                : Collections.emptyMap();
            this.anyUpdated = anyUpdated;
            this.cancelled = cancelled;
        }
    }

    /* ======================== LISTENER REGISTRY & CACHE ======================== */

    public static void addListener(Runnable listener) {
        if (listener != null) LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Runnable listener) {
        if (listener != null) LISTENERS.remove(listener);
    }

    public static void notifyListeners() {
        for (Runnable r : LISTENERS) {
            MAIN.post(() -> {
                try { r.run(); } catch (Throwable ignored) {}
            });
        }
    }

    /** Returns the last computed snapshot without blocking or doing disk/IPC I/O (nullable before first build). */
    public static HubSnapshot getCachedSnapshot() {
        return CACHED_SNAPSHOT;
    }

    /**
     * Asynchronously rebuilds {@link #CACHED_SNAPSHOT} off the UI thread and notifies listeners.
     * Coalesces concurrent invalidations via {@link #SNAPSHOT_DIRTY} so post-mutation refreshes
     * are never silently dropped while an earlier snapshot build is in flight.
     */
    public static void refreshSnapshotAsync(Context ctx) {
        if (ctx == null) return;
        SNAPSHOT_DIRTY.set(true);
        if (!SNAPSHOT_REFRESHING.compareAndSet(false, true)) return;
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            try {
                while (true) {
                    while (SNAPSHOT_DIRTY.getAndSet(false)) {
                        try {
                            buildSnapshot(app);
                            notifyListeners();
                        } catch (Throwable ignored) {}
                    }
                    SNAPSHOT_REFRESHING.set(false);
                    if (!SNAPSHOT_DIRTY.get() || !SNAPSHOT_REFRESHING.compareAndSet(false, true)) {
                        return;
                    }
                }
            } catch (Throwable ignored) {
                SNAPSHOT_REFRESHING.set(false);
            }
        }, "OronixHubSnapshot");
        t.setDaemon(true);
        t.start();
    }

    /* ======================== MANIFEST STORAGE & FETCH ======================== */

    private interface ManifestParser<T> {
        T parse(String json);
    }

    private static final class FetchedManifestEntry<T> {
        final ManifestFetchStatus status;
        final T parsed;
        final String body;
        final String etag;
        final String error;

        FetchedManifestEntry(ManifestFetchStatus status, T parsed, String body, String etag, String error) {
            this.status = status;
            this.parsed = parsed;
            this.body = body;
            this.etag = etag != null ? etag : "";
            this.error = error != null ? error : "";
        }
    }

    private static String readCachedEtagFile(File ef) {
        String raw;
        synchronized (MANIFEST_LOCK) {
            raw = PosixFs.readPrivateTextNoFollow(ef, 4096);
        }
        return raw != null ? MirrorLogic.sanitizeHeaderValue(raw.trim()) : "";
    }

    private static void saveJsonAndEtagAtomic(File mf, File ef, String body, String etag) throws IOException {
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(etag);
        synchronized (MANIFEST_LOCK) {
            PosixFs.writePrivateTextIfChanged(mf, body, 0600);
            if (!cleanEtag.isEmpty()) {
                PosixFs.writePrivateTextIfChanged(ef, cleanEtag + "\n", 0600);
            } else {
                PosixFs.removeIfFileOrSymlink(ef);
            }
        }
    }

    private static void saveEtagOnlyBestEffort(File ef, String etag) {
        String cleanEtag = MirrorLogic.sanitizeHeaderValue(etag);
        if (cleanEtag.isEmpty()) return;
        synchronized (MANIFEST_LOCK) {
            try {
                PosixFs.writePrivateTextIfChanged(ef, cleanEtag + "\n", 0600);
            } catch (Throwable ignored) {}
        }
    }

    private static <T> FetchedManifestEntry<T> fetchManifestEntryOnline(
            Context app,
            String url,
            int maxBytes,
            File dataFile,
            File etagFile,
            T cached,
            String defaultErrorMsg,
            ManifestParser<T> parser,
            HttpClient.CancelToken cancel) {
        if (cancel != null && cancel.isCancelled()) {
            return new FetchedManifestEntry<>(ManifestFetchStatus.FAILED, cached, null, "", I18n.t(S.distro_err_cancelled));
        }
        String savedEtag = cached != null ? readCachedEtagFile(etagFile) : "";
        boolean[] sawMirror404 = { false };
        FetchedManifestEntry<T> entry;
        try {
            entry = VerifiedFetch.runWithMirrors(
                app,
                url,
                new VerifiedFetch.MirrorOptions()
                    .requireHttpsCandidate(true)
                    .skipCooldownOnError(e -> e instanceof HttpClient.HttpStatusException
                        && ((HttpClient.HttpStatusException) e).statusCode == 404)
                    .emptyCandidatesMessage("No candidate URL")
                    .allFailedMessage(defaultErrorMsg),
                cancel,
                (cand, proxy, timeout) -> {
                    try {
                        VerifiedFetch.FetchResult res = VerifiedFetch.fetchConditionalBytes(
                            app, cand.url, proxy,
                            new VerifiedFetch.FetchOptions(maxBytes)
                                .accept("application/json, */*;q=0.8")
                                .ifNoneMatch(savedEtag.isEmpty() ? null : savedEtag)
                                .connectTimeoutMs(timeout)
                                .requirePublicDns(cand.isMirrored() && proxy == null),
                            cancel);
                        if (res.notModified && cached != null) {
                            return new FetchedManifestEntry<>(ManifestFetchStatus.NOT_MODIFIED, cached, null, res.etag, "");
                        }
                        String body = res.utf8();
                        T parsed;
                        try {
                            parsed = parser.parse(body);
                        } catch (IllegalArgumentException iae) {
                            throw new IOException(safeErr(iae), iae);
                        }
                        return new FetchedManifestEntry<>(ManifestFetchStatus.UPDATED, parsed, body, res.etag, "");
                    } catch (HttpClient.HttpStatusException hse) {
                        if (hse.statusCode == 404) {
                            if (!cand.isMirrored()) {
                                return new FetchedManifestEntry<>(ManifestFetchStatus.NOT_PUBLISHED_404, cached, null, "", "");
                            }
                            sawMirror404[0] = true;
                        }
                        throw hse;
                    }
                });
        } catch (HttpClient.CancelledException ce) {
            return new FetchedManifestEntry<>(ManifestFetchStatus.FAILED, cached, null, "", I18n.t(S.distro_err_cancelled));
        } catch (Throwable t) {
            if (cancel != null && cancel.isCancelled()) {
                return new FetchedManifestEntry<>(ManifestFetchStatus.FAILED, cached, null, "", I18n.t(S.distro_err_cancelled));
            }
            if (sawMirror404[0]) {
                return new FetchedManifestEntry<>(ManifestFetchStatus.NOT_PUBLISHED_404, cached, null, "", "");
            }
            String msg = safeErr(t);
            return new FetchedManifestEntry<>(ManifestFetchStatus.FAILED, cached, null, "",
                msg.isEmpty() ? defaultErrorMsg : msg);
        }
        if (entry.status == ManifestFetchStatus.NOT_MODIFIED) {
            saveEtagOnlyBestEffort(etagFile, entry.etag);
            return entry;
        }
        if (entry.status == ManifestFetchStatus.NOT_PUBLISHED_404) {
            return entry;
        }
        try {
            saveJsonAndEtagAtomic(dataFile, etagFile, entry.body, entry.etag);
            return entry;
        } catch (Throwable t) {
            String msg = safeErr(t);
            return new FetchedManifestEntry<>(ManifestFetchStatus.FAILED, cached, null, "",
                msg.isEmpty() ? defaultErrorMsg : msg);
        }
    }


    private static File directManifestFile(Context app, String id) {
        return new File(app.getFilesDir(), DIRECT_MANIFEST_PREFIX + id + ".json");
    }

    private static File directEtagFile(Context app, String id) {
        return new File(app.getFilesDir(), DIRECT_MANIFEST_PREFIX + id + ".etag");
    }

    /**
     * Reads and validates the cached per-component {@code <filesDir>/release-meta-<id>.json}
     * manifest via {@code O_NOFOLLOW}, or {@code null} if absent, unsupported, or invalid.
     */
    public static UpdateManifestLogic.PackageRelease readCachedDirectPackage(Context ctx, String id) {
        if (ctx == null || id == null) return null;
        String url = UpdateManifestLogic.releaseMetaUrlForId(id);
        String expectedPkg = UpdateManifestLogic.expectedPackageNameForId(id);
        if (url.isEmpty() || expectedPkg.isEmpty()) return null;
        File f = directManifestFile(ctx.getApplicationContext(), id);
        String raw;
        synchronized (MANIFEST_LOCK) {
            raw = PosixFs.readPrivateTextNoFollow(f, UpdateManifestLogic.MAX_SINGLE_MANIFEST_BYTES);
        }
        if (raw == null) return null;
        try {
            return UpdateManifestLogic.parseSinglePackageManifest(raw, id, expectedPkg);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Fetches a single component's per-repository {@code release-meta/release-manifest.json}
     * with proxy, GitHub mirror failover, PAT, conditional {@code If-None-Match} ETag, and strict
     * size/schema/id/packageName validation. HTTP 404 is treated gracefully as
     * {@link ManifestFetchStatus#NOT_PUBLISHED_404}.
     */
    public static PackageFetchResult fetchDirectPackageOnline(Context ctx, String id,
                                                              HttpClient.CancelToken cancel) {
        if (ctx == null) {
            return new PackageFetchResult(ManifestFetchStatus.FAILED, null, "Context is null");
        }
        String url = UpdateManifestLogic.releaseMetaUrlForId(id);
        String expectedPkg = UpdateManifestLogic.expectedPackageNameForId(id);
        if (url.isEmpty() || expectedPkg.isEmpty()) {
            return new PackageFetchResult(ManifestFetchStatus.FAILED, null, "Unsupported component id: " + id);
        }
        Context app = ctx.getApplicationContext();
        UpdateManifestLogic.PackageRelease cached = readCachedDirectPackage(app, id);
        FetchedManifestEntry<UpdateManifestLogic.PackageRelease> res = fetchManifestEntryOnline(
            app,
            url,
            UpdateManifestLogic.MAX_SINGLE_MANIFEST_BYTES,
            directManifestFile(app, id),
            directEtagFile(app, id),
            cached,
            "Failed to fetch release-meta for " + id,
            body -> UpdateManifestLogic.parseSinglePackageManifest(body, id, expectedPkg),
            cancel);
        return new PackageFetchResult(res.status, res.parsed, res.error);
    }

    /* ======================== LOCAL SNAPSHOT BUILDER ======================== */

    /**
     * Builds a fresh immutable {@link HubSnapshot} purely from local disk state and
     * {@link PackageManager} (zero network I/O). Safe to call off the UI thread; updates
     * {@link #CACHED_SNAPSHOT}.
     */
    public static HubSnapshot buildSnapshot(Context ctx) {
        if (ctx == null) {
            return new HubSnapshot(Collections.emptyList(), null, 0L, 0,
                Collections.emptyList(), false, null, Collections.emptyList());
        }
        final long mySeq = SNAPSHOT_SEQ.incrementAndGet();
        Context app = ctx.getApplicationContext();
        PackageManager pm = app.getPackageManager();
        boolean zh = I18n.isChinese();
        Map<String, String> skipped = PrefsStore.getSkippedUpdateVersions(app);
        String dismissedFp = PrefsStore.getDismissedHomeUpdateFingerprint(app);
        UpdateManifestLogic.PackageRelease effOronix = readCachedDirectPackage(app, UpdateManifestLogic.ID_ORONIX);
        UpdateManifestLogic.PackageRelease effKb = readCachedDirectPackage(app, UpdateManifestLogic.ID_KEYBRIDGE);
        UpdateManifestLogic.PackageRelease effUsb = readCachedDirectPackage(app, UpdateManifestLogic.ID_USBBRIDGE);
        UpdateManifestLogic.PackageRelease effApi = readCachedDirectPackage(app, UpdateManifestLogic.ID_API);
        boolean manifestPublished = effOronix != null || effKb != null || effUsb != null || effApi != null;
        long lastCheckMs = PrefsStore.getLastUpdateCheckMs(app);

        /* 1. Oronix Host App */
        PackageInfo selfPi = CompanionPackageVerifier.getPackageInfoCompat(pm, app.getPackageName(), 0);
        int hostVersionCode = safeVersionCode(selfPi);
        String hostVersionName = (selfPi != null && selfPi.versionName != null) ? selfPi.versionName : "";
        ComponentHubLogic.ComponentStatus selfStatus = ComponentHubLogic.evaluateSelfApp(
            hostVersionCode, hostVersionName,
            effOronix,
            skipped, zh);

        /* 2. Oronix KeyBridge Companion */
        CompanionPackageVerifier.VerifiedPackage kbVp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                app, UpdateManifestLogic.KEYBRIDGE_PACKAGE, PackageManager.GET_META_DATA, false);
        ComponentHubLogic.LocalPackageStatus kbLoc = mapCompanionStatus(pm, kbVp);
        int kbCode = safeVersionCode(kbVp.packageInfo);
        String kbName = (kbVp.packageInfo != null && kbVp.packageInfo.versionName != null)
            ? kbVp.packageInfo.versionName : "";
        int kbProtoVer = readMetaPositiveInt(
            kbVp.packageInfo, "today.honkai.oronix.keybridge.PROTOCOL_VERSION");
        ComponentHubLogic.ComponentStatus kbStatus = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_KEYBRIDGE, kbLoc,
            kbCode, kbName,
            kbProtoVer,
            hostVersionCode,
            UpdateManifestLogic.HOST_KEYBRIDGE_PROTOCOL_VERSION,
            effKb,
            skipped, zh);

        /* 2b. Oronix UsbBridge Companion */
        CompanionPackageVerifier.VerifiedPackage usbVp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                app, UpdateManifestLogic.USBBRIDGE_PACKAGE, PackageManager.GET_META_DATA, false);
        ComponentHubLogic.LocalPackageStatus usbLoc = mapCompanionStatus(pm, usbVp);
        int usbCode = safeVersionCode(usbVp.packageInfo);
        String usbName = (usbVp.packageInfo != null && usbVp.packageInfo.versionName != null)
            ? usbVp.packageInfo.versionName : "";
        int usbProtoVer = readMetaPositiveInt(
            usbVp.packageInfo, "today.honkai.oronix.usbbridge.PROTOCOL_VERSION");
        ComponentHubLogic.ComponentStatus usbStatus = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_USBBRIDGE, usbLoc,
            usbCode, usbName,
            usbProtoVer,
            hostVersionCode,
            UpdateManifestLogic.HOST_USBBRIDGE_PROTOCOL_VERSION,
            effUsb,
            skipped, zh);

        /* 2c. Oronix API Companion */
        CompanionPackageVerifier.VerifiedPackage apiVp =
            CompanionPackageVerifier.verifySameSignaturePackage(
                app, UpdateManifestLogic.API_PACKAGE, PackageManager.GET_META_DATA, false);
        ComponentHubLogic.LocalPackageStatus apiLoc = mapCompanionStatus(pm, apiVp);
        int apiCode = safeVersionCode(apiVp.packageInfo);
        String apiName = (apiVp.packageInfo != null && apiVp.packageInfo.versionName != null)
            ? apiVp.packageInfo.versionName : "";
        int apiProtoVer = readMetaPositiveInt(
            apiVp.packageInfo, "today.honkai.oronix.api.PROTOCOL_VERSION");
        ComponentHubLogic.ComponentStatus apiStatus = ComponentHubLogic.evaluateCompanionApk(
            UpdateManifestLogic.ID_API, apiLoc,
            apiCode, apiName,
            apiProtoVer,
            hostVersionCode,
            UpdateManifestLogic.HOST_API_PROTOCOL_VERSION,
            effApi,
            skipped, zh);

        /* Collect Nix instances once for GPU drivers + Managed Base evaluations. */
        List<Instance> allInstances = InstanceStore.list(app);
        List<Instance> nixInstances = new ArrayList<>();
        for (Instance inst : allInstances) {
            if (inst != null && SharedNixStore.hasNix(app, inst.rootfsDir())) {
                nixInstances.add(inst);
            }
        }

        /* 5. GPU Drivers (the packages channel's gpu.json and the driver GC roots) */
        GpuCatalogLogic.GpuCatalog gpuCatalog = GpuDriverStore.catalog();
        GpuCatalogLogic.GpuId gpuId = GpuDeviceProbe.cachedGpuId();
        int sdkInt = Build.VERSION.SDK_INT;
        String hostGpuMode = PrefsStore.getHostGpuMode(app);
        GpuDriverStore.Installed host = GpuDriverStore.host(app);
        boolean hostLoadStopped = host != null && !TurnipStore.hostTurnipBlockedError(app).isEmpty();
        boolean hostCustomMode = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(hostGpuMode)
            || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(hostGpuMode);
        boolean hasSystemVulkan = TurnipStore.hasSystemVulkanFeature(app);
        boolean sysVkLoadStopped = !TurnipStore.hostSysVkBlockedError(app).isEmpty();

        boolean hostNeedsUpdate = false;
        String hostAvailableTag = "";
        if (hostCustomMode && host != null) {
            GpuCatalogLogic.Version upd = GpuCatalogLogic.update(gpuCatalog, host.state,
                GpuCatalogLogic.Side.HOST, sdkInt);
            if (upd != null) {
                hostNeedsUpdate = true;
                hostAvailableTag = upd.version;
            }
        }

        GpuDriverStore.Installed globalGuest = GpuDriverStore.globalGuest(app);
        int guestInstalledCount = 0;
        int guestOutdatedCount = 0;
        boolean hasAnyGuestConsumer = false;
        String guestAvailableTag = "";
        Set<String> checkedGuestOuts = new HashSet<>();
        List<GpuDriverStore.Installed> guests = new ArrayList<>();
        if (globalGuest != null) guests.add(globalGuest);

        String globalVkIcd = PrefsStore.getVkIcd(app);
        for (Instance inst : nixInstances) {
            String customIcd = (inst.vkIcd != null ? inst.vkIcd : globalVkIcd).trim();
            if (!customIcd.isEmpty()) continue;
            String mode = inst.effectiveGuestGpuMode();
            if (GuestConfigLogic.GUEST_GPU_MODE_MESA.equals(mode)) continue;
            GpuDriverStore.Installed guest;
            if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) {
                guest = GpuDriverStore.pinnedGuest(app, inst);
                if (guest != null) guests.add(guest);
            } else {
                hasAnyGuestConsumer = true;
                guest = globalGuest;
            }
            if (guest != null) guestInstalledCount++;
        }
        for (GpuDriverStore.Installed guest : guests) {
            if (!checkedGuestOuts.add(guest.out)) continue;
            GpuCatalogLogic.Version upd = GpuCatalogLogic.update(gpuCatalog, guest.state,
                GpuCatalogLogic.Side.GUEST, sdkInt);
            if (upd != null) {
                guestOutdatedCount++;
                if (guestAvailableTag.isEmpty()) guestAvailableTag = upd.version;
            }
        }

        GpuSummaryInfo gpuSummary = new GpuSummaryInfo(
            hostGpuMode, host != null, hostLoadStopped, hasSystemVulkan, sysVkLoadStopped,
            guestInstalledCount, allInstances.size(), globalGuest != null ? globalGuest.displayName(gpuCatalog) : "");

        GpuCatalogLogic.OneTapGpuPlan gpuPlan = GpuCatalogLogic.planOneTapGpu(
            gpuCatalog,
            new GpuCatalogLogic.OneTapGpuInput(
                gpuId, hostGpuMode, sdkInt, hostLoadStopped,
                GpuDriverStore.state(host), GpuDriverStore.state(globalGuest), hasAnyGuestConsumer));

        if (hostAvailableTag.isEmpty() && gpuPlan.host != null) hostAvailableTag = gpuPlan.host.version.version;
        if (guestAvailableTag.isEmpty() && gpuPlan.guest != null) guestAvailableTag = gpuPlan.guest.version.version;
        String hostInstalledTag;
        if (host != null) {
            hostInstalledTag = !host.state.version.isEmpty() ? host.state.version : "custom";
        } else if (gpuPlan.hostUsesSystem) {
            hostInstalledTag = "System Vulkan";
        } else {
            hostInstalledTag = "";
        }
        boolean hasMissingHost = gpuPlan.needsHostAction && host == null;
        boolean hasMissingGuest = gpuPlan.needsGuestAction && globalGuest == null;
        boolean hasNoCatalogGap = gpuPlan.actionType == GpuCatalogLogic.OneTapActionType.NO_CATALOG
            && !GuestConfigLogic.HOST_GPU_MODE_OFF.equals(hostGpuMode)
            && (host == null || (hasAnyGuestConsumer && globalGuest == null));
        boolean hasSetupGap = hasMissingHost || hasMissingGuest || hasNoCatalogGap;
        ComponentHubLogic.ComponentStatus gpuStatus = ComponentHubLogic.evaluateGpuDriverSummary(
            hostNeedsUpdate, hostInstalledTag, hostAvailableTag,
            guestOutdatedCount, guestAvailableTag, hasSetupGap, skipped);

        /* 6. Managed Base */
        ChannelStore packages = SharedNixStore.channel(app, ChannelLogic.PACKAGES);
        String availableRoot = packages.cachedPointer();
        ChannelStore.Channel channel = null;
        try {
            channel = packages.current();
        } catch (IOException ignored) {}
        boolean channelBehind = channel == null || (!availableRoot.isEmpty() && !availableRoot.equals(channel.root));
        if (availableRoot.isEmpty() && channel != null) availableRoot = channel.root;
        List<String> outdatedBaseIds = new ArrayList<>();
        List<BaseInstanceEntry> baseEntries = new ArrayList<>(nixInstances.size());
        for (Instance inst : nixInstances) {
            boolean outdated = channelBehind || InstanceProvisioner.isBaseOutdated(app, inst, channel);
            baseEntries.add(new BaseInstanceEntry(inst.id, inst.name, inst.effectiveBaseProfile(), outdated));
            if (outdated) outdatedBaseIds.add(inst.id);
        }
        String installedTag = channel != null ? ChannelLogic.seqDate(channel.seq) : "";
        ComponentHubLogic.ComponentStatus baseStatus = ComponentHubLogic.evaluateManagedBase(
            nixInstances.size(), outdatedBaseIds.size(), installedTag, availableRoot, skipped);

        List<ComponentHubLogic.ComponentStatus> components = Arrays.asList(
            selfStatus, kbStatus, usbStatus, apiStatus, gpuStatus, baseStatus);
        ComponentHubLogic.HubSummary summary = ComponentHubLogic.summarize(components, dismissedFp);

        HubSnapshot snap = new HubSnapshot(
            components, summary, lastCheckMs, nixInstances.size(),
            outdatedBaseIds, manifestPublished, gpuSummary, baseEntries);
        /* Prevent an older concurrent buildSnapshot() from clobbering a newer cached snapshot. */
        while (true) {
            long prevSeq = CACHED_SEQ.get();
            if (mySeq < prevSeq) break;
            if (CACHED_SEQ.compareAndSet(prevSeq, mySeq)) {
                CACHED_SNAPSHOT = snap;
                break;
            }
        }
        return snap;
    }

    /* ======================== PASSIVE & MANUAL REFRESH ======================== */

    /**
     * Passive throttled background check honoring auto-check preference, Wi-Fi/unmetered toggle,
     * and 12h cooldown. Serialized against overlapping runs; 100% silent on any failure.
     */
    public static void maybeRunPassiveRefreshAsync(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();

        /* Cheap in-memory preference & cooldown pre-filter avoids spawning a thread or querying ConnectivityManager on every resume. */
        long now = System.currentTimeMillis();
        ComponentHubLogic.PassiveCheckDecision preCheck = ComponentHubLogic.evaluatePassiveCheckEligibility(
            PrefsStore.isAutoCheckUpdatesEnabled(app),
            false,
            true,
            true,
            PrefsStore.getLastUpdateCheckMs(app),
            now,
            ComponentHubLogic.DEFAULT_PASSIVE_COOLDOWN_MS);
        if (!preCheck.shouldRun) {
            if (CACHED_SNAPSHOT == null) {
                refreshSnapshotAsync(app);
            }
            return;
        }
        if (!PASSIVE_RUNNING.compareAndSet(false, true)) return;

        Thread t = new Thread(() -> {
            try {
                boolean isConnected = false;
                boolean isUnmeteredOrWifi = false;
                try {
                    ConnectivityManager cm = (ConnectivityManager) app.getSystemService(Context.CONNECTIVITY_SERVICE);
                    if (cm != null) {
                        Network active = cm.getActiveNetwork();
                        NetworkCapabilities caps = active != null ? cm.getNetworkCapabilities(active) : null;
                        if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                            isConnected = true;
                            isUnmeteredOrWifi = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                        }
                    }
                } catch (Throwable ignored) {}

                ComponentHubLogic.PassiveCheckDecision decision = ComponentHubLogic.evaluatePassiveCheckEligibility(
                    PrefsStore.isAutoCheckUpdatesEnabled(app),
                    PrefsStore.isUpdatesWifiOnly(app),
                    isConnected,
                    isUnmeteredOrWifi,
                    PrefsStore.getLastUpdateCheckMs(app),
                    System.currentTimeMillis(),
                    ComponentHubLogic.DEFAULT_PASSIVE_COOLDOWN_MS);
                if (!decision.shouldRun) {
                    if (CACHED_SNAPSHOT == null) {
                        buildSnapshot(app);
                        notifyListeners();
                    }
                    return;
                }

                /* Tier 1 silent data refreshes (official ETag-validated only). */
                try {
                    SharedNixStore.channel(app, ChannelLogic.PACKAGES).refreshPointer(null);
                } catch (Throwable ignored) {}

                /* Tier 2 update metadata refreshes (zero binary downloads). */
                fetchDirectPackageOnline(app, UpdateManifestLogic.ID_ORONIX, null);
                PackageManager pm = app.getPackageManager();
                if (CompanionPackageVerifier.getPackageInfoCompat(pm, UpdateManifestLogic.KEYBRIDGE_PACKAGE, 0) != null) {
                    fetchDirectPackageOnline(app, UpdateManifestLogic.ID_KEYBRIDGE, null);
                }
                if (CompanionPackageVerifier.getPackageInfoCompat(pm, UpdateManifestLogic.USBBRIDGE_PACKAGE, 0) != null) {
                    fetchDirectPackageOnline(app, UpdateManifestLogic.ID_USBBRIDGE, null);
                }
                if (CompanionPackageVerifier.getPackageInfoCompat(pm, UpdateManifestLogic.API_PACKAGE, 0) != null) {
                    fetchDirectPackageOnline(app, UpdateManifestLogic.ID_API, null);
                }

                PrefsStore.setLastUpdateCheckMs(app, System.currentTimeMillis());
                buildSnapshot(app);
                notifyListeners();
            } catch (Throwable ignored) {
            } finally {
                PASSIVE_RUNNING.set(false);
            }
        }, "OronixPassiveUpdateCheck");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Manual "Check All Now" runner covering all Tier 1 & Tier 2 sources.
     * Collects per-source errors without aborting remaining checks.
     */
    public static ManualCheckReport checkAllNow(Context ctx, HttpClient.CancelToken cancel,
                                                Consumer<String> onStage) {
        if (ctx == null) {
            return new ManualCheckReport(buildSnapshot(null),
                Collections.singletonList("Context is null"),
                Collections.singletonMap("hub", "Context is null"), false, false);
        }
        Context app = ctx.getApplicationContext();
        Map<String, String> errors = new LinkedHashMap<>();
        List<String> failureSummaries = new ArrayList<>();
        boolean anyUpdated = false;
        boolean cancelled = false;

        /* 1. Per-component single-hop release-meta. */
        if (!cancelled) {
            if (isCancelled(cancel)) {
                cancelled = true;
            } else {
                notifyStage(onStage, STAGE_MANIFEST);
                Map<String, PackageFetchResult> directResults = new LinkedHashMap<>();
                for (String id : DIRECT_PACKAGE_IDS) {
                    if (isCancelled(cancel)) {
                        cancelled = true;
                        break;
                    }
                    PackageFetchResult pr = fetchDirectPackageOnline(app, id, cancel);
                    if (isCancelled(cancel)) {
                        cancelled = true;
                        break;
                    }
                    directResults.put(id, pr);
                    if (pr.status == ManifestFetchStatus.UPDATED) anyUpdated = true;
                }
                if (!cancelled) {
                    for (Map.Entry<String, PackageFetchResult> e : directResults.entrySet()) {
                        PackageFetchResult pr = e.getValue();
                        if (pr.status != ManifestFetchStatus.FAILED) continue;
                        String msg = !pr.error.isEmpty() ? pr.error : "release-meta fetch failed";
                        errors.put(STAGE_MANIFEST + ":" + e.getKey(), msg);
                        failureSummaries.add(e.getKey() + " release-meta: " + msg);
                    }
                }
            }
        }

        /* 2. Packages channel pointer (base updates) */
        if (!cancelled) {
            if (isCancelled(cancel)) {
                cancelled = true;
            } else {
                notifyStage(onStage, STAGE_CHANNEL);
                ChannelStore packages = SharedNixStore.channel(app, ChannelLogic.PACKAGES);
                String before = packages.cachedPointer();
                try {
                    String root = packages.refreshPointer(cancel);
                    if (!root.equals(before)) anyUpdated = true;
                } catch (HttpClient.CancelledException ce) {
                    cancelled = true;
                } catch (IOException e) {
                    String msg = e.getMessage() != null ? e.getMessage() : "pointer fetch failed";
                    errors.put(STAGE_CHANNEL, msg);
                    failureSummaries.add("packages channel: " + msg);
                }
            }
        }

        if (!cancelled) {
            PrefsStore.setLastUpdateCheckMs(app, System.currentTimeMillis());
        }
        HubSnapshot snap = buildSnapshot(app);
        notifyListeners();
        return new ManualCheckReport(snap, failureSummaries, errors, anyUpdated, cancelled);
    }

    /* ======================== HELPERS ======================== */

    private static ComponentHubLogic.LocalPackageStatus mapCompanionStatus(
            PackageManager pm, CompanionPackageVerifier.VerifiedPackage vp) {
        if (vp == null) return ComponentHubLogic.LocalPackageStatus.NOT_INSTALLED;
        switch (vp.status) {
            case OK:
                if (pm != null && !CompanionPackageVerifier.isPackageEnabled(pm, vp.packageName, vp.applicationInfo)) {
                    return ComponentHubLogic.LocalPackageStatus.DISABLED;
                }
                return ComponentHubLogic.LocalPackageStatus.OK;
            case DISABLED:
                return ComponentHubLogic.LocalPackageStatus.DISABLED;
            case SIGNATURE_MISMATCH:
                return ComponentHubLogic.LocalPackageStatus.SIGNATURE_MISMATCH;
            case UID_INVALID:
                return ComponentHubLogic.LocalPackageStatus.UID_INVALID;
            case NOT_INSTALLED:
            case INVALID_ARGS:
            default:
                return ComponentHubLogic.LocalPackageStatus.NOT_INSTALLED;
        }
    }

    private static int safeVersionCode(PackageInfo pi) {
        if (pi == null) return 0;
        long vc = pi.getLongVersionCode();
        if (vc <= 0L) return 0;
        return vc > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) vc;
    }

    private static int readMetaPositiveInt(PackageInfo pi, String key) {
        if (pi == null || pi.applicationInfo == null || key == null || key.isEmpty()) return 0;
        Bundle meta = pi.applicationInfo.metaData;
        if (meta == null || !meta.containsKey(key)) return 0;
        try {
            int val = meta.getInt(key, 0);
            if (val > 0) return val;
            String raw = meta.getString(key);
            if (raw != null && !raw.trim().isEmpty()) {
                int parsed = Integer.parseInt(raw.trim());
                return parsed > 0 ? parsed : 0;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static boolean isCancelled(HttpClient.CancelToken cancel) {
        return cancel != null && cancel.isCancelled();
    }

    private static void notifyStage(Consumer<String> onStage, String stage) {
        if (onStage != null && stage != null) {
            try { onStage.accept(stage); } catch (Throwable ignored) {}
        }
    }

    private static String safeErr(Throwable t) {
        if (t == null) return "";
        String m = t.getMessage();
        return (m != null && !m.trim().isEmpty()) ? m.trim() : t.getClass().getSimpleName();
    }
}
