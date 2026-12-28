package today.honkai.oronix.distro;

import android.content.Context;
import android.system.Os;
import android.util.Log;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.S;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.GlibcLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestPathResolver;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.core.NixpkgsIndexLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.core.StorePrefs;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.gpu.GpuDriverStore;
import today.honkai.oronix.platform.GuestCommandRunner;

/** Android-side Nix store operations wired over SharedNixStore, GuestCommandRunner, GuestPathResolver, and NixStoreLogic. */
public final class NixStoreRepo {
    public static final int AVAIL_NONE = 0;
    public static final int AVAIL_LOCAL = 1;
    public static final int AVAIL_REMOTE = 2;

    private static final int MAX_CMD_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PROFILE_GENS_SCAN = 30;
    private static final Object STATE_LOCK = new Object();
    private static final String TAG = "OronixNixStore";

    static File storeDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "store");
    }

    private static File sourcesFile(Context ctx) {
        return new File(storeDir(ctx), "sources.json");
    }

    public static File indexFile(Context ctx, String sourceId, String rev, String system) {
        if (rev == null || rev.isEmpty() || system == null || system.isEmpty()) return null;
        return new File(storeDir(ctx), NixStoreLogic.indexFileName(sourceId, rev, system));
    }

    /** The current revision's {@code oronixTemplates.<system>} of a flake source, as JSON. */
    public static File templatesFile(Context ctx, String sourceId) {
        return new File(storeDir(ctx), "templates-" + sourceId + ".json");
    }

    private static File installedFile(Instance inst) {
        return new File(inst.rootfsDir(), "etc/oronix/installed.json");
    }

    public static String currentSystem() {
        return MirrorLogic.nixSystemForAbi(InstanceProvisioner.deviceAbi());
    }

    public static List<NixStoreLogic.SourceSpec> allSources(Context ctx) {
        List<NixStoreLogic.SourceSpec> out = new ArrayList<>();
        out.addAll(NixStoreLogic.builtinSources());
        out.addAll(StorePrefs.getCustomSources(ctx));
        return out;
    }

    public static NixStoreLogic.SourceSpec findSource(Context ctx, String sourceId) {
        if (sourceId != null && !sourceId.isEmpty()) {
            for (NixStoreLogic.SourceSpec s : allSources(ctx)) {
                if (s.id.equals(sourceId)) return s;
            }
        }
        return NixStoreLogic.SourceSpec.nixosUnstable();
    }

    public static String resolveFlakeRef(Context ctx, NixStoreLogic.SourceSpec spec, NixStoreLogic.SourceState st) {
        if (spec == null || spec.isChannel()) {
            return st != null ? st.flakeRef(isSourceStorePresent(ctx, st)) : "";
        }
        if (st != null && isSourceStorePresent(ctx, st) && NixStoreLogic.isValidNarHash(st.narHash)) {
            return st.flakeRef(true);
        }
        return spec.flakeUrl;
    }

    public static void deleteCustomSourceState(Context ctx, String sourceId) {
        if (!NixStoreLogic.isValidSourceId(sourceId) || NixStoreLogic.isBuiltinSourceId(sourceId)) return;
        synchronized (STATE_LOCK) {
            File f = sourcesFile(ctx);
            Map<String, NixStoreLogic.SourceState> map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(f));
            if (map.remove(sourceId) != null) {
                try { PosixFs.writeTextIfChanged(f, NixStoreLogic.serializeSourcesJson(map)); } catch (IOException ignored) {}
            }
        }
        pruneOldIndexes(storeDir(ctx), sourceId, "");
        templatesFile(ctx, sourceId).delete();
        SharedNixStore.unpinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + sourceId);
    }

    public static NixStoreLogic.SourceState loadSource(Context ctx, String sourceId) {
        String sid = NixStoreLogic.isValidSourceId(sourceId) ? sourceId : NixStoreLogic.DEFAULT_SOURCE_ID;
        synchronized (STATE_LOCK) {
            Map<String, NixStoreLogic.SourceState> map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(sourcesFile(ctx)));
            NixStoreLogic.SourceState st = map.get(sid);
            return st != null ? st : NixStoreLogic.SourceState.defaultFor(sid);
        }
    }

    private static void saveSource(Context ctx, NixStoreLogic.SourceState st) throws IOException {
        synchronized (STATE_LOCK) {
            File f = sourcesFile(ctx);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            Map<String, NixStoreLogic.SourceState> map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(f));
            map.put(st.sourceId, st);
            PosixFs.writeTextIfChanged(f, NixStoreLogic.serializeSourcesJson(map));
        }
    }

    public static boolean isSourceStorePresent(Context ctx, NixStoreLogic.SourceState st) {
        if (st == null || !NixStoreLogic.isValidStorePath(st.storePath)) return false;
        return isStorePathDir(ctx, st.storePath);
    }

    private static boolean isStorePathDir(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return false;
        return new File(SharedNixStore.sharedNixDir(ctx), sub).isDirectory();
    }

    public static boolean isLocalStorePathPresent(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return false;
        return new File(SharedNixStore.sharedNixDir(ctx), sub).exists();
    }

    public static int sourceRevAvailability(Context ctx, NixStoreLogic.SourceSpec spec, NixStoreLogic.SourceRev rev) {
        if (spec == null || rev == null || rev.rev.isEmpty()) return AVAIL_NONE;
        /* With the nixpkgs index, a channel revision comes back through its index. */
        if (spec.isChannel() && StorePrefs.usesNixpkgsIndex(ctx)) return AVAIL_REMOTE;
        if (isStorePathDir(ctx, rev.storePath) && NixStoreLogic.isValidNarHash(rev.narHash)) {
            if (spec.isChannel()) {
                File idx = indexFile(ctx, spec.id, rev.rev, currentSystem());
                return (idx != null && idx.isFile() && idx.length() > 0) ? AVAIL_LOCAL : AVAIL_NONE;
            }
            return AVAIL_LOCAL;
        }
        return (spec.isFlake() && rev.isRemoteRefetchable()) ? AVAIL_REMOTE : AVAIL_NONE;
    }

    public static void ensureDefaultSourcePinned(Context ctx, NixStoreLogic.SourceState st) {
        if (st != null && isSourceStorePresent(ctx, st)) {
            SharedNixStore.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + st.sourceId, st.storePath);
        }
    }

    public static int countIndexedPackages(Context ctx, NixStoreLogic.SourceState st) {
        File idx = indexFile(ctx, st.sourceId, st.rev, currentSystem());
        if (idx == null || !idx.isFile() || idx.length() == 0) return -1;
        try (FileInputStream in = new FileInputStream(idx)) {
            return NixStoreLogic.countLines(in);
        } catch (IOException e) {
            return -1;
        }
    }

    public static NixStoreLogic.SearchResult search(Context ctx, NixStoreLogic.SourceState st,
                                             String query, int limit) throws IOException {
        File idx = indexFile(ctx, st.sourceId, st.rev, currentSystem());
        if (idx == null || !idx.isFile()) return new NixStoreLogic.SearchResult(Collections.emptyList(), 0);
        try (FileInputStream in = new FileInputStream(idx)) {
            return NixStoreLogic.searchIndex(in, query, limit);
        }
    }

    public static final class RefreshResult {
        public final NixStoreLogic.SourceState source;
        public final int packageCount;
        final boolean reusedStore;
        public final String previousRev;
        public final boolean revChanged;

        public RefreshResult(NixStoreLogic.SourceState source, int packageCount, boolean reusedStore,
                      String previousRev, boolean revChanged) {
            this.source = source;
            this.packageCount = packageCount;
            this.reusedStore = reusedStore;
            this.previousRev = previousRev != null ? previousRev : "";
            this.revChanged = revChanged;
        }
    }

    /** See {@link NixStoreLogic.UpdateCandidate}: {@code target} is set for channel packages, else spec and state. */
    public static final class UpdateInfo {
        public final NixStoreLogic.SourceSpec spec;
        public final NixStoreLogic.SourceState state;
        public final NixStoreLogic.PkgRow row;
        public final boolean sameVersion;
        public final boolean isForward;
        public final ChannelLogic.Target target;

        UpdateInfo(NixStoreLogic.SourceSpec spec, NixStoreLogic.SourceState state,
                   NixStoreLogic.PkgRow row, boolean sameVersion, boolean isForward, ChannelLogic.Target target) {
            this.spec = spec;
            this.state = state;
            this.row = row;
            this.sameVersion = sameVersion;
            this.isForward = isForward;
            this.target = target;
        }
    }

    /**
     * Fetches git-revision, nixexprs.tar.xz (only when the rev is not already in shared /nix), and streams
     * packages.json.br through guest brotli straight into a trimmed TSV index without writing 400 MB to flash.
     */
    public static RefreshResult refreshSource(Context ctx, Instance inst, String sourceId,
                                       HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceSpec spec = findSource(ctx, sourceId);
        String sid = spec.id;
        String system = currentSystem();
        if (system == null) throw new IOException(I18n.t(S.distro_err_unsupported_abi, InstanceProvisioner.deviceAbi()));
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);

        if (spec.isFlake()) {
            return refreshFlakeSource(ctx, inst, spec, system, cancel, onStatus);
        }
        if (StorePrefs.usesNixpkgsIndex(ctx)) {
            NixpkgsIndexStore.Root index = NixpkgsIndexStore.fetch(ctx, inst, NixpkgsIndexLogic.LATEST, cancel, onStatus);
            if (index == null) throw new IOException(I18n.t(S.repo_err_nixpkgs_index_missing));
            return lockIndexedRev(ctx, loadSource(ctx, sid), index, system);
        }

        MirrorLogic.MirrorSpec mirror = DistroPrefs.effectiveMirror(ctx, inst);
        String chanUrl = MirrorLogic.nixChannelUrl(mirror, sid);
        Proxy proxy = HttpClient.parseProxy(inst.effectiveProxy(ctx));
        String guestProxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();
        File tmpDir = new File(rootfs, "tmp");
        tmpDir.mkdirs();

        status(onStatus, I18n.t(S.repo_stage_fetch_rev, MirrorLogic.displayName(mirror)));
        String revRaw = HttpClient.fetchSmallText(ctx, chanUrl + "/git-revision", proxy, 4096, cancel);
        String newRev = NixStoreLogic.parseGitRevision(revRaw);
        if (newRev.isEmpty()) {
            throw new IOException(I18n.t(S.repo_err_invalid_rev));
        }

        NixStoreLogic.SourceState cur = loadSource(ctx, sid);
        String storePath;
        String narHash;
        boolean reused = false;
        if (newRev.equals(cur.rev) && isSourceStorePresent(ctx, cur) && NixStoreLogic.isValidNarHash(cur.narHash)) {
            storePath = cur.storePath;
            narHash = cur.narHash;
            reused = true;
        } else if (NixStoreLogic.DEFAULT_REV.equals(newRev) && isStorePathDir(ctx, NixStoreLogic.DEFAULT_STORE_PATH)) {
            storePath = NixStoreLogic.DEFAULT_STORE_PATH;
            narHash = NixStoreLogic.DEFAULT_NAR_HASH;
            reused = true;
        } else {
            File tmpTar = new File(tmpDir, "oronix-nixexprs-" + System.nanoTime() + ".tar.xz");
            try {
                status(onStatus, I18n.t(S.repo_stage_dl_nixpkgs, NixStoreLogic.shortRev(newRev)));
                HttpClient.downloadWithRedirects(ctx, chanUrl + "/nixexprs.tar.xz", tmpTar, proxy, cancel,
                    (done, total) -> status(onStatus, formatDl(I18n.t(S.repo_dl_nixpkgs_label), done, total)));
                synchronized (SharedNixStore.NIX_LOCK) {
                    SharedNixStore.enterNixLock();
                    try {
                        if (cancel != null) cancel.check();
                        status(onStatus, I18n.t(S.repo_stage_import_nixpkgs));
                        String cmd = NixStoreLogic.buildPrefetchTarballCmd(
                            "/tmp/" + tmpTar.getName(), "nixpkgs-" + NixStoreLogic.shortRev(newRev));
                        GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, guestProxy, cmd, MAX_CMD_BYTES, cancel, onStatus);
                        if (r.exitCode != 0) {
                            throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                                I18n.t(S.repo_err_import_nixpkgs, NixStoreLogic.extractError(r.exitCode, r.output)));
                        }
                        NixStoreLogic.PrefetchResult pr = NixStoreLogic.parsePrefetchJson(r.output);
                        storePath = pr.storePath;
                        narHash = pr.narHash;
                    } finally {
                        SharedNixStore.exitNixLock();
                    }
                }
            } finally {
                tmpTar.delete();
            }
        }
        SharedNixStore.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + sid, storePath);

        File dir = storeDir(ctx);
        dir.mkdirs();
        File idxFile = indexFile(ctx, sid, newRev, system);
        int count;
        if (idxFile != null && idxFile.isFile() && idxFile.length() > 0) {
            count = countIndexedPackages(ctx, new NixStoreLogic.SourceState(sid, newRev, narHash, storePath, 0L));
        } else {
            File tmpBr = new File(tmpDir, "nixpkgs-packages-" + System.nanoTime() + ".json.br");
            File tmpTsv = new File(dir, idxFile.getName() + ".part");
            try {
                status(onStatus, I18n.t(S.repo_stage_dl_index));
                HttpClient.downloadWithRedirects(ctx, chanUrl + "/packages.json.br", tmpBr, proxy, cancel,
                    (done, total) -> status(onStatus, formatDl(I18n.t(S.repo_dl_index_label), done, total)));
                status(onStatus, I18n.t(S.repo_stage_trim_index));
                String brCmd = "brotli -dc " + GuestConfigLogic.shQuote("/tmp/" + tmpBr.getName()) + " 2>/dev/null";
                int[] written = { 0 };
                long detailed;
                try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                    detailed = GuestCommandRunner.runGuestCmdStreamDetailed(ctx, rootfs, "", brCmd, cancel, in -> {
                        written[0] = NixStoreLogic.trimPackagesJson(in, fos, system,
                            n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n)));
                        /* Drain trailing whitespace/newline so brotli exits 0 instead of SIGPIPE. */
                        byte[] drain = new byte[4096];
                        while (in.read(drain, 0, drain.length) > 0) {}
                    });
                }
                int rc = PtyBridge.exitCodeOf(detailed);
                if (rc != 0 || written[0] <= 0) {
                    throw GuestCommandRunner.guestCommandFailed(ctx, "brotli", inst.id,
                        rc, PtyBridge.wasSignaled(detailed), "", I18n.t(S.repo_err_index_decode, rc));
                }
                idxFile.delete();
                if (!tmpTsv.renameTo(idxFile)) throw new IOException(I18n.t(S.repo_err_save_index));
                count = written[0];
            } finally {
                tmpBr.delete();
                tmpTsv.delete();
            }
        }

        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur,
            new NixStoreLogic.SourceRev(newRev, narHash, storePath, "", System.currentTimeMillis()));
        saveSource(ctx, next);
        NixpkgsIndexStore.unpin(ctx, sid);
        pruneOrphanedIndexesFor(ctx, next);
        return new RefreshResult(next, count, reused, cur.rev, !newRev.equals(cur.rev));
    }

    /**
     * Locks a nixpkgs channel source to the revision {@code index} indexes. Search reads the index and
     * packages install by store path; the nixpkgs source is fetched from GitHub only when something
     * evaluates it.
     */
    private static RefreshResult lockIndexedRev(Context ctx, NixStoreLogic.SourceState cur,
                                                NixpkgsIndexStore.Root index, String system) throws IOException {
        String sid = cur.sourceId;
        String rev = index.meta.rev;
        File idxFile = indexFile(ctx, sid, rev, system);
        storeDir(ctx).mkdirs();
        int count = idxFile.isFile() && idxFile.length() > 0
            ? countIndexedPackages(ctx, new NixStoreLogic.SourceState(sid, rev, "", "", 0L))
            : NixpkgsIndexStore.writeSearchIndex(index, idxFile);
        NixpkgsIndexStore.pin(ctx, sid, index);
        SharedNixStore.unpinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + sid);
        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur,
            new NixStoreLogic.SourceRev(rev, index.meta.narHash, "", "", System.currentTimeMillis()));
        saveSource(ctx, next);
        pruneOrphanedIndexesFor(ctx, next);
        return new RefreshResult(next, count, false, cur.rev, !rev.equals(cur.rev));
    }

    private static RefreshResult refreshFlakeSource(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                    String system, HttpClient.CancelToken cancel,
                                                    Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceState cur = loadSource(ctx, spec.id);
        String gcRootName = NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id;
        NixStoreLogic.FlakeMeta meta = fetchFlakeMeta(ctx, inst, spec.flakeUrl,
            I18n.t(S.repo_stage_fetch_flake_meta, spec.name), gcRootName, cancel, onStatus);
        boolean reused = !meta.storePath.isEmpty() && meta.storePath.equals(cur.storePath);
        if (NixStoreLogic.isValidStorePath(meta.storePath)) {
            SharedNixStore.pinSharedGcRoot(ctx, gcRootName, meta.storePath);
        }
        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur,
            new NixStoreLogic.SourceRev(meta.rev, meta.narHash, meta.storePath, meta.lockedUrl, System.currentTimeMillis()));
        File idxFile = indexFile(ctx, spec.id, meta.rev, system);
        int count;
        if (reused && spec.indexUrl.isEmpty() && idxFile != null && idxFile.isFile() && idxFile.length() > 0) {
            count = countIndexedPackages(ctx, next);
        } else {
            count = buildFlakeIndex(ctx, inst, spec, resolveFlakeRef(ctx, spec, next),
                meta.inputStorePaths, idxFile, system, cancel, onStatus);
        }
        writeFlakeTemplates(ctx, inst, spec, resolveFlakeRef(ctx, spec, next), system, cancel, onStatus);
        saveSource(ctx, next);
        pruneOrphanedIndexesFor(ctx, next);
        return new RefreshResult(next, count, reused, cur.rev, !meta.rev.equals(cur.rev));
    }

    public static RefreshResult switchSourceToRev(Context ctx, Instance inst, String sourceId,
                                           NixStoreLogic.SourceRev target,
                                           HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceSpec spec = findSource(ctx, sourceId);
        String system = currentSystem();
        if (system == null) throw new IOException(I18n.t(S.distro_err_unsupported_abi, InstanceProvisioner.deviceAbi()));
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        NixStoreLogic.SourceState cur = loadSource(ctx, spec.id);
        int avail = sourceRevAvailability(ctx, spec, target);
        if (avail == AVAIL_NONE) throw new IOException(I18n.t(S.repo_err_history_gc));
        if (spec.isChannel() && avail == AVAIL_REMOTE) {
            NixpkgsIndexStore.Root index = NixpkgsIndexStore.fetch(ctx, inst, target.rev, cancel, onStatus);
            if (index == null) throw new IOException(I18n.t(S.repo_err_history_index_missing));
            return lockIndexedRev(ctx, cur, index, system);
        }

        NixStoreLogic.SourceRev resolved;
        List<String> inputStorePaths = Collections.emptyList();
        boolean reused;
        if (avail == AVAIL_LOCAL) {
            resolved = new NixStoreLogic.SourceRev(target.rev, target.narHash, target.storePath, target.lockedUrl,
                target.updatedAtMs > 0 ? target.updatedAtMs : System.currentTimeMillis());
            reused = true;
            status(onStatus, I18n.t(S.repo_stage_switching_rev, resolved.shortRev()));
        } else {
            String gcRootName = (target.narHash.isEmpty() || target.lockedUrl.contains("narHash="))
                ? (NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id) : null;
            NixStoreLogic.FlakeMeta meta = fetchFlakeMeta(ctx, inst, target.lockedUrl,
                I18n.t(S.repo_stage_refetching_rev, spec.name, target.shortRev()), gcRootName, cancel, onStatus);
            if (!NixStoreLogic.isValidStorePath(meta.storePath)) throw new IOException(I18n.t(S.repo_err_history_store_path));
            if (!target.narHash.isEmpty() && !meta.narHash.isEmpty() && !target.narHash.equals(meta.narHash)) {
                throw new IOException("Historical revision narHash mismatch");
            }
            resolved = new NixStoreLogic.SourceRev(
                !meta.rev.isEmpty() ? meta.rev : target.rev,
                !meta.narHash.isEmpty() ? meta.narHash : target.narHash,
                meta.storePath,
                !meta.lockedUrl.isEmpty() ? meta.lockedUrl : target.lockedUrl,
                System.currentTimeMillis());
            inputStorePaths = meta.inputStorePaths;
            reused = false;
        }
        if (NixStoreLogic.isValidStorePath(resolved.storePath)) {
            SharedNixStore.pinSharedGcRoot(ctx, NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id, resolved.storePath);
        }
        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur, resolved);
        File idxFile = indexFile(ctx, spec.id, resolved.rev, system);
        int count;
        if (idxFile != null && idxFile.isFile() && idxFile.length() > 0 && (spec.isChannel() || reused)) {
            count = countIndexedPackages(ctx, next);
        } else if (spec.isFlake()) {
            if (inputStorePaths.isEmpty()) inputStorePaths = readFlakeLockInputStorePaths(ctx, resolved.storePath);
            count = buildFlakeIndex(ctx, inst, spec, resolveFlakeRef(ctx, spec, next),
                inputStorePaths, idxFile, system, cancel, onStatus);
        } else {
            throw new IOException(I18n.t(S.repo_err_history_index_missing));
        }
        if (spec.isFlake()) writeFlakeTemplates(ctx, inst, spec, resolveFlakeRef(ctx, spec, next), system, cancel, onStatus);
        saveSource(ctx, next);
        if (spec.isChannel()) NixpkgsIndexStore.unpin(ctx, spec.id);
        pruneOrphanedIndexesFor(ctx, next);
        return new RefreshResult(next, count, reused, cur.rev, !resolved.rev.equals(cur.rev));
    }

    /** Locks an unfetched flake source into shared /nix + sources.json and prefetches its locked inputs from the primary mirror. */
    public static NixStoreLogic.SourceState ensureFlakeSourceFetched(Context ctx, Instance inst,
                                                              NixStoreLogic.SourceSpec spec,
                                                              HttpClient.CancelToken cancel,
                                                              Consumer<String> onStatus) throws IOException {
        NixStoreLogic.SourceState cur = loadSource(ctx, spec != null ? spec.id : "");
        if (spec == null || !spec.isFlake() || spec.flakeUrl.isEmpty()) return cur;
        if (isSourceStorePresent(ctx, cur) && NixStoreLogic.isValidNarHash(cur.narHash)) return cur;
        SharedNixStore.ensureSharedNix(ctx);
        String gcRootName = NixStoreLogic.NIXPKGS_GCROOT_PREFIX + spec.id;
        NixStoreLogic.FlakeMeta meta = fetchFlakeMeta(
            ctx, inst, spec.flakeUrl, I18n.t(S.repo_stage_fetch_flake_meta, spec.name), gcRootName, cancel, onStatus);
        if (NixStoreLogic.isValidStorePath(meta.storePath)) {
            SharedNixStore.pinSharedGcRoot(ctx, gcRootName, meta.storePath);
        }
        NixStoreLogic.SourceState next = NixStoreLogic.pushSourceRev(cur,
            new NixStoreLogic.SourceRev(meta.rev, meta.narHash, meta.storePath, meta.lockedUrl, System.currentTimeMillis()));
        if (NixStoreLogic.isValidStorePath(next.storePath)) {
            saveSource(ctx, next);
        }
        if (!meta.inputStorePaths.isEmpty()) {
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    if (cancel != null) cancel.check();
                    prefetchFlakeInputsLocked(ctx, inst, meta.inputStorePaths, cancel, onStatus);
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
        }
        return next;
    }

    private static void prefetchFlakeInputsLocked(Context ctx, Instance inst, List<String> inputStorePaths,
                                                  HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        GithubFlakeFetcher.prefetchFlakeInputsLocked(ctx, inst, inputStorePaths, cancel, onStatus);
    }

    private static NixStoreLogic.FlakeMeta fetchFlakeMeta(Context ctx, Instance inst, String flakeUrl, String label,
                                                          String gcRootName,
                                                          HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        if (cancel != null) cancel.check();
        status(onStatus, label);
        if (GithubFlakeFetcher.shouldPreferHostMirror(ctx, inst, flakeUrl)) {
            GithubFlakeFetcher.FetchResult prefetched =
                GithubFlakeFetcher.fetchGithubFlakeToStore(ctx, inst, flakeUrl, gcRootName, cancel, onStatus);
            if (prefetched != null) {
                return new NixStoreLogic.FlakeMeta(
                    prefetched.rev, prefetched.narHash, prefetched.storePath,
                    prefetched.lockedUrl, prefetched.inputStorePaths);
            }
            if (cancel != null) cancel.check();
        }
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                status(onStatus, label);
                GuestCommandRunner.CmdResult mr = GuestCommandRunner.runGuestCmdFull(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx),
                    NixStoreLogic.buildFlakeMetadataCmd(flakeUrl), MAX_CMD_BYTES, cancel, onStatus);
                if (mr.exitCode != 0) {
                    throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, mr,
                        I18n.t(S.repo_err_fetch_flake, NixStoreLogic.extractError(mr.exitCode, mr.output)));
                }
                NixStoreLogic.FlakeMeta meta = NixStoreLogic.parseFlakeMetadataJson(mr.output);
                if (gcRootName != null && !gcRootName.isEmpty() && NixStoreLogic.isValidStorePath(meta.storePath)) {
                    SharedNixStore.pinSharedGcRoot(ctx, gcRootName, meta.storePath);
                }
                return meta;
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    private static List<String> readFlakeLockInputStorePaths(Context ctx, String storePath) {
        String sub = MirrorLogic.mapGuestNixSubpath(storePath);
        if (sub == null || sub.isEmpty()) return Collections.emptyList();
        File lockFile = new File(new File(SharedNixStore.sharedNixDir(ctx), sub), "flake.lock");
        if (!lockFile.isFile()) return Collections.emptyList();
        return NixStoreLogic.parseFlakeLockInputStorePaths(readTextOrEmpty(lockFile));
    }

    private static void writeFlakeTemplates(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                            String flakeRef, String system,
                                            HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        File tmpDir = new File(inst.rootfsDir(), "tmp");
        tmpDir.mkdirs();
        File tmpJson = new File(tmpDir, "oronix-templates-" + System.nanoTime() + ".json");
        try {
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    if (cancel != null) cancel.check();
                    status(onStatus, I18n.t(S.repo_stage_eval_templates, spec.name));
                    GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, inst.rootfsDir(),
                        inst.effectiveProxy(ctx),
                        NixStoreLogic.buildFlakeTemplatesCmd(flakeRef, system, "/tmp/" + tmpJson.getName()),
                        MAX_CMD_BYTES, cancel, onStatus);
                    if (r.exitCode != 0) {
                        throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                            I18n.t(S.repo_err_eval_templates, NixStoreLogic.extractError(r.exitCode, r.output)));
                    }
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            File dst = templatesFile(ctx, spec.id);
            dst.getParentFile().mkdirs();
            PosixFs.writePrivateBytesAtomic(dst, Files.readAllBytes(tmpJson.toPath()), 0600);
        } finally {
            tmpJson.delete();
        }
    }

    private static int buildFlakeIndex(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                       String flakeRef, List<String> inputStorePaths, File idxFile, String system,
                                       HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        String guestProxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();
        File tmpDir = new File(rootfs, "tmp");
        tmpDir.mkdirs();
        File dir = storeDir(ctx);
        dir.mkdirs();
        File tmpTsv = new File(dir, idxFile.getName() + ".part");
        File tmpBr = new File(tmpDir, "oronix-src-" + System.nanoTime() + ".json.br");
        File tmpJson = new File(tmpDir, "oronix-search-" + System.nanoTime() + ".json");
        int[] written = { 0 };
        try {
            boolean fetchedPrebuilt = false;
            if (!spec.indexUrl.isEmpty()) {
                boolean isBrotli = spec.indexUrl.toLowerCase(Locale.ROOT).endsWith(".br");
                try {
                    Integer prebuiltCount = VerifiedFetch.runWithMirrors(
                        ctx,
                        spec.indexUrl,
                        new VerifiedFetch.MirrorOptions()
                            .proxyOverride(guestProxy)
                            .nonRetryableError(e -> e instanceof GuestCommandRunner.GuestCommandException
                                && ((GuestCommandRunner.GuestCommandException) e).exitCode == 137)
                            .onCandidateStart(cand -> {
                                tmpTsv.delete();
                                tmpBr.delete();
                            })
                            .onCandidateError((cand, e) -> {
                                tmpTsv.delete();
                                tmpBr.delete();
                            }),
                        cancel,
                        (cand, proxy, connectTimeout) -> {
                            int count;
                            if (isBrotli) {
                                status(onStatus, I18n.t(S.repo_stage_dl_source_index, spec.name));
                                HttpClient.downloadWithRedirects(ctx, cand.url, tmpBr, proxy, connectTimeout, 0L, cancel,
                                    (done, total) -> status(onStatus, formatDl(I18n.t(S.repo_dl_index_label), done, total)));
                                status(onStatus, I18n.t(S.repo_stage_trim_index));
                                String brCmd = "brotli -dc " + GuestConfigLogic.shQuote("/tmp/" + tmpBr.getName()) + " 2>/dev/null";
                                int[] brWritten = { 0 };
                                long detailed;
                                try (FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                                    detailed = GuestCommandRunner.runGuestCmdStreamDetailed(ctx, rootfs, "", brCmd, cancel, in -> {
                                        brWritten[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                            n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n)));
                                        byte[] drain = new byte[4096];
                                        while (in.read(drain, 0, drain.length) > 0) {}
                                    });
                                }
                                int rc = PtyBridge.exitCodeOf(detailed);
                                if (rc != 0) {
                                    throw GuestCommandRunner.guestCommandFailed(ctx, "brotli", inst.id,
                                        rc, PtyBridge.wasSignaled(detailed), "", I18n.t(S.repo_err_index_decompress, rc));
                                }
                                count = brWritten[0];
                            } else {
                                status(onStatus, I18n.t(S.repo_stage_stream_source_index, spec.name));
                                HttpURLConnection conn = null;
                                try {
                                    conn = HttpClient.openFollowingRedirects(
                                        ctx, cand.url, proxy, MirrorLogic.ACCEPT_ANY, null,
                                        new HttpClient.OpenOptions().connectTimeoutMs(connectTimeout), cancel);
                                    try (InputStream in = new BufferedInputStream(conn.getInputStream(), 65536);
                                         FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                                        if (cancel != null) cancel.check();
                                        count = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                            n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n)));
                                        if (cancel != null) cancel.check();
                                    }
                                } finally {
                                    if (conn != null) {
                                        if (cancel != null) cancel.conn.compareAndSet(conn, null);
                                        conn.disconnect();
                                    }
                                }
                            }
                            if (count <= 0) {
                                throw new IOException("Prebuilt index returned no packages");
                            }
                            return count;
                        });
                    written[0] = prebuiltCount != null ? prebuiltCount : 0;
                    fetchedPrebuilt = written[0] > 0;
                } catch (HttpClient.CancelledException ce) {
                    throw ce;
                } catch (IOException e) {
                    if (cancel != null && cancel.isCancelled()) throw new HttpClient.CancelledException();
                    if (e instanceof GuestCommandRunner.GuestCommandException
                            && ((GuestCommandRunner.GuestCommandException) e).exitCode == 137) {
                        throw e;
                    }
                    written[0] = 0;
                    tmpTsv.delete();
                    tmpBr.delete();
                }
            }
            if (!fetchedPrebuilt) {
                /* Graceful fallback to local `nix search` when prebuilt indexUrl is unset or unavailable (e.g. 404). */
                synchronized (SharedNixStore.NIX_LOCK) {
                    SharedNixStore.enterNixLock();
                    try {
                        if (cancel != null) cancel.check();
                        prefetchFlakeInputsLocked(ctx, inst, inputStorePaths, cancel, onStatus);
                        if (cancel != null) cancel.check();
                        status(onStatus, I18n.t(S.repo_stage_scan_flake, spec.name));
                        GuestCommandRunner.CmdResult sr = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, guestProxy,
                            NixStoreLogic.buildFlakeSearchCmd(flakeRef, "/tmp/" + tmpJson.getName()),
                            256 * 1024, cancel, onStatus);
                        if (sr.exitCode != 0) {
                            throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, sr,
                                I18n.t(S.repo_err_scan_flake, NixStoreLogic.extractError(sr.exitCode, sr.output)));
                        }
                        if (!tmpJson.isFile() || tmpJson.length() == 0) {
                            throw new IOException(I18n.t(S.repo_err_scan_flake_empty));
                        }
                        try (FileInputStream in = new FileInputStream(tmpJson);
                             FileOutputStream fos = new FileOutputStream(tmpTsv)) {
                            written[0] = NixStoreLogic.trimPackagesJson(in, fos, system, spec.attrStripPrefix, true,
                                n -> status(onStatus, I18n.t(S.repo_stage_indexed_count, n)));
                        }
                    } finally {
                        SharedNixStore.exitNixLock();
                    }
                }
            }
            if (written[0] <= 0) {
                throw new IOException(I18n.t(S.repo_err_no_pkgs_for_sys, spec.name, system));
            }
            idxFile.delete();
            if (!tmpTsv.renameTo(idxFile)) throw new IOException(I18n.t(S.repo_err_save_index));
            return written[0];
        } finally {
            tmpBr.delete();
            tmpJson.delete();
            tmpTsv.delete();
        }
    }

    public static void pruneOrphanedIndexes(Context ctx) {
        Map<String, NixStoreLogic.SourceState> map;
        synchronized (STATE_LOCK) {
            map = NixStoreLogic.parseSourcesJson(readTextOrEmpty(sourcesFile(ctx)));
        }
        if (!map.containsKey(NixStoreLogic.DEFAULT_SOURCE_ID)) {
            map.put(NixStoreLogic.DEFAULT_SOURCE_ID, NixStoreLogic.SourceState.defaultFor(NixStoreLogic.DEFAULT_SOURCE_ID));
        }
        for (NixStoreLogic.SourceState st : map.values()) pruneOrphanedIndexesFor(ctx, st);
    }

    public static void deleteAllTsvCaches(Context ctx) {
        File[] files = storeDir(ctx).listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (n.endsWith(".tsv") || n.endsWith(".tsv.part")) f.delete();
        }
    }

    private static void pruneOrphanedIndexesFor(Context ctx, NixStoreLogic.SourceState st) {
        String system = currentSystem();
        if (st == null || system == null) return;
        Set<String> keep = new HashSet<>();
        if (!st.rev.isEmpty()) keep.add(NixStoreLogic.indexFileName(st.sourceId, st.rev, system));
        for (NixStoreLogic.SourceRev h : st.history) {
            if (!h.rev.isEmpty() && isStorePathDir(ctx, h.storePath)) {
                keep.add(NixStoreLogic.indexFileName(st.sourceId, h.rev, system));
            }
        }
        String prefix = NixStoreLogic.indexFilePrefix(st.sourceId);
        File[] files = storeDir(ctx).listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith(prefix) && n.endsWith(".tsv") && !keep.contains(n)) f.delete();
        }
    }

    private static void pruneOldIndexes(File dir, String sourceId, String keepName) {
        String prefix = NixStoreLogic.indexFilePrefix(sourceId);
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith(prefix) && n.endsWith(".tsv") && !n.equals(keepName)) f.delete();
        }
    }

    /**
     * Dry-runs the install of {@code attr}. A package the nixpkgs index lists is checked by store path, which
     * needs no evaluation; when no cache serves that path the flake attribute is dry-run instead, so the plan
     * lists what a local build would need.
     */
    public static NixStoreLogic.DryRunPlan probePackage(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                 NixStoreLogic.SourceState src, String overrideFlakeRef,
                                                 String attr, boolean allowUnfree,
                                                 HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        NixStoreLogic.SourceSpec effSpec = spec != null ? spec : findSource(ctx, src != null ? src.sourceId : "");
        String flakeRef = (overrideFlakeRef != null && !overrideFlakeRef.isEmpty())
            ? overrideFlakeRef : resolveFlakeRef(ctx, effSpec, src);
        if (flakeRef.isEmpty()) throw new IOException(I18n.t(S.repo_err_source_not_imported));
        ChannelLogic.Package indexed = indexedPackage(ctx, effSpec, src, overrideFlakeRef, attr);
        String primary = DistroPrefs.primarySubstituterIfFastPath(ctx, inst, effSpec != null && effSpec.isFlake());
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (indexed != null) {
                    NixStoreLogic.DryRunPlan plan = dryRun(ctx, inst, primary, indexed.out, allowUnfree, cancel, onStatus);
                    if (plan.isCacheHit()) return plan;
                }
                return dryRun(ctx, inst, primary, NixStoreLogic.flakeInstallable(flakeRef, attr), allowUnfree,
                    cancel, onStatus);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    /** Two-stage dry-run: probe only the chosen mirror first to avoid ~15s timeout on unreachable cache.nixos.org. */
    private static NixStoreLogic.DryRunPlan dryRun(Context ctx, Instance inst, String primary, String installable,
                                                   boolean allowUnfree, HttpClient.CancelToken cancel,
                                                   Consumer<String> onStatus) throws IOException {
        String proxy = inst.effectiveProxy(ctx);
        File rootfs = inst.rootfsDir();
        if (cancel != null) cancel.check();
        if (!primary.isEmpty()) {
            status(onStatus, I18n.t(S.repo_stage_check_primary_cache));
            String cmd1 = NixStoreLogic.buildDryRunCmd(installable, primary, allowUnfree);
            GuestCommandRunner.CmdResult r1 = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, proxy, cmd1, MAX_CMD_BYTES, cancel, onStatus);
            if (r1.exitCode == 137) GuestCommandRunner.recordGuestSigkill(ctx, "nix", inst.id, r1);
            NixStoreLogic.DryRunPlan p1 = NixStoreLogic.parseDryRun(r1.exitCode, r1.output, false);
            if (p1.isCacheHit() || p1.unfreeBlocked || NixStoreLogic.isFatalOrEvalProbeError(p1)) {
                return p1;
            }
            if (cancel != null) cancel.check();
            status(onStatus, I18n.t(S.repo_stage_check_fallback_cache));
            String cmd2 = NixStoreLogic.buildDryRunCmd(installable, null, allowUnfree);
            GuestCommandRunner.CmdResult r2 = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, proxy, cmd2, MAX_CMD_BYTES, cancel, onStatus);
            if (r2.exitCode == 137) GuestCommandRunner.recordGuestSigkill(ctx, "nix", inst.id, r2);
            return NixStoreLogic.parseDryRun(r2.exitCode, r2.output, true);
        }
        status(onStatus, I18n.t(S.repo_stage_check_cache));
        String cmd = NixStoreLogic.buildDryRunCmd(installable, null, allowUnfree);
        GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, proxy, cmd, MAX_CMD_BYTES, cancel, onStatus);
        if (r.exitCode == 137) GuestCommandRunner.recordGuestSigkill(ctx, "nix", inst.id, r);
        return NixStoreLogic.parseDryRun(r.exitCode, r.output, false);
    }

    /**
     * The package the nixpkgs index lists for {@code attr} at the revision {@code src} is locked to, or
     * {@code null} when the install goes through the flake: the index is off, another source, a pinned
     * flake ref, or a revision locked from the official channel.
     */
    private static ChannelLogic.Package indexedPackage(Context ctx, NixStoreLogic.SourceSpec spec,
                                                       NixStoreLogic.SourceState src, String overrideFlakeRef,
                                                       String attr) throws IOException {
        if (spec == null || !spec.isChannel() || src == null || !StorePrefs.usesNixpkgsIndex(ctx)) return null;
        if (overrideFlakeRef != null && !overrideFlakeRef.isEmpty()
                && !overrideFlakeRef.equals(resolveFlakeRef(ctx, spec, src))) {
            return null;
        }
        return NixpkgsIndexStore.lookup(ctx, src, Collections.singleton(attr)).get(attr);
    }

    public static final class ProfileConflictException extends GuestCommandRunner.GuestCommandException {
        public final NixCommonLogic.ProfileConflict conflict;
        public final String existingDisplayName;
        public final NixStoreLogic.InstalledPkg existingInstalledPkg;
        public final int preferNewPriority;
        public final int preferExistingPriority;

        ProfileConflictException(int exitCode, String message,
                                 NixCommonLogic.ProfileConflict conflict,
                                 String existingDisplayName,
                                 NixStoreLogic.InstalledPkg existingInstalledPkg,
                                 int preferNewPriority, int preferExistingPriority) {
            super(exitCode, message, null, null);
            this.conflict = conflict;
            this.existingDisplayName = existingDisplayName != null ? existingDisplayName : "";
            this.existingInstalledPkg = existingInstalledPkg;
            this.preferNewPriority = preferNewPriority;
            this.preferExistingPriority = preferExistingPriority;
        }
    }

    public static NixStoreLogic.InstalledPkg installPackage(Context ctx, Instance inst, NixStoreLogic.SourceSpec spec,
                                                     NixStoreLogic.SourceState src, String overrideFlakeRef,
                                                     String attr, String version, boolean allowLocalBuild,
                                                     boolean allowUnfree, boolean allowFallback,
                                                     Integer profilePriority,
                                                     HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        NixStoreLogic.SourceSpec effSpec = spec != null ? spec : findSource(ctx, src != null ? src.sourceId : "");
        String flakeRef = (overrideFlakeRef != null && !overrideFlakeRef.isEmpty())
            ? overrideFlakeRef : resolveFlakeRef(ctx, effSpec, src);
        if (flakeRef.isEmpty()) throw new IOException(I18n.t(S.repo_err_source_not_imported));
        String safeId = SharedNixStore.safeNixId(inst.id);
        /* Never strip fallback substituters during install: rely on nix.conf's priority chain
         * (primary -> backup domestic -> cache.nixos.org + extra caches). */
        File rootfs = inst.rootfsDir();
        String sid = src != null && !src.sourceId.isEmpty() ? src.sourceId : effSpec.id;
        String rev = src != null ? src.rev : "";
        /* A local build needs the derivation, which only evaluating the flake yields. */
        ChannelLogic.Package indexed = allowLocalBuild ? null : indexedPackage(ctx, effSpec, src, overrideFlakeRef, attr);
        if (indexed != null) {
            return installStorePaths(ctx, inst, sid, rev, Collections.singletonList(indexed), null, profilePriority,
                cancel, onStatus).get(0);
        }

        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.syncInstanceNixLinks(ctx, inst);
                Map<String, NixStoreLogic.ProfileElem> before = readManifest(rootfs, safeId);
                List<NixStoreLogic.InstalledPkg> mergedBefore = NixStoreLogic.mergeInstalled(readInstalled(inst), before);
                NixStoreLogic.InstalledPkg prev = findExistingPkg(mergedBefore, sid, attr);
                String replaceKey = prev != null ? prev.profileKey : "";
                String existingSp = prev != null ? prev.storePath : "";
                Integer effPriority = resolveEffectivePriority(profilePriority, before, replaceKey);
                status(onStatus, allowLocalBuild ? I18n.t(S.repo_stage_local_build_install) : I18n.t(S.repo_stage_cache_dl_install));
                String cmd = NixStoreLogic.buildInstallCmd(safeId, flakeRef, attr, allowLocalBuild, allowUnfree,
                    allowFallback || !allowLocalBuild, replaceKey, existingSp, effPriority);
                GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, inst.effectiveProxy(ctx),
                    cmd, MAX_CMD_BYTES, cancel, onStatus);
                if (r.exitCode != 0) {
                    NixCommonLogic.ProfileConflict conflict = NixCommonLogic.parseProfileConflict(r.output);
                    if (conflict != null) {
                        throw buildConflictException(ctx, inst, r, conflict, before, mergedBefore, replaceKey);
                    }
                    throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                        NixStoreLogic.extractError(r.exitCode, r.output));
                }
                List<String> builtPaths = NixStoreLogic.extractStorePathMarkers(r.output);
                if (builtPaths.isEmpty()) throw new IOException(I18n.t(S.repo_err_no_store_path_after_install));
                String storePath = NixStoreLogic.pickPrimaryStorePath(builtPaths);

                Map<String, NixStoreLogic.ProfileElem> after = readManifest(rootfs, safeId);
                String profileKey = findProfileKey(before.keySet(), after, builtPaths, replaceKey);
                NixStoreLogic.ProfileElem elem = after.get(profileKey);
                List<String> allPaths = (elem != null && !elem.storePaths.isEmpty()) ? elem.storePaths : builtPaths;
                List<String> desktopKeys = scanDesktopKeys(rootfs, allPaths);
                String sourceRef = flakeRef.startsWith("path:/nix/store/") ? flakeRef : "";
                String lockedUrl = effSpec.isFlake()
                    ? (!flakeRef.startsWith("path:") ? flakeRef : (src != null ? src.lockedUrl : ""))
                    : "";
                List<NixStoreLogic.PkgVersion> history = NixStoreLogic.pushPkgHistory(prev, storePath, System.currentTimeMillis());
                int livePriority = elem != null ? elem.priority
                    : (effPriority != null ? NixCommonLogic.clampProfilePriority(effPriority) : NixStoreLogic.DEFAULT_PROFILE_PRIORITY);
                NixStoreLogic.InstalledPkg entry = new NixStoreLogic.InstalledPkg(
                    sid, attr, rev, storePath, desktopKeys, profileKey,
                    version != null ? version : "", sourceRef, lockedUrl, allowUnfree, history,
                    elem != null ? NixStoreLogic.stripSystemAttrPrefix(elem.attrPath) : "",
                    elem != null ? elem.url : "",
                    livePriority);

                upsertInstalledEntry(inst, entry, prev != null ? prev.profileKey : "");
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                AppCatalog.invalidate(inst.id);
                return entry;
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    /**
     * Installs a channel package by store path, substituting it from the configured caches (building its
     * {@code drv} on the device first when it has one); an earlier install of the same attribute is replaced in place.
     */
    public static NixStoreLogic.InstalledPkg installStorePath(Context ctx, Instance inst, ChannelLogic.Package pkg,
                                                              Integer profilePriority,
                                                              HttpClient.CancelToken cancel,
                                                              Consumer<String> onStatus) throws IOException {
        return installStorePaths(ctx, inst, ChannelLogic.PACKAGES.sourceId(), "", Collections.singletonList(pkg),
            null, profilePriority, cancel, onStatus).get(0);
    }

    /**
     * Replaces the installed {@code bundle} with the packages of {@code target} in one profile generation,
     * skipping packages the instance already has; a failed install restores {@code bundle}.
     */
    public static List<NixStoreLogic.InstalledPkg> replaceInstall(Context ctx, Instance inst,
                                                                  NixStoreLogic.InstalledPkg bundle,
                                                                  ChannelLogic.Target target,
                                                                  HttpClient.CancelToken cancel,
                                                                  Consumer<String> onStatus) throws IOException {
        Set<String> have = new HashSet<>();
        for (NixStoreLogic.InstalledPkg p : listInstalled(ctx, inst)) {
            if (p.profileKey.equals(bundle.profileKey)) continue;
            if (!p.attr.isEmpty()) have.add(NixStoreLogic.stripSystemAttrPrefix(p.attr));
            if (!p.manifestAttrPath.isEmpty()) have.add(NixStoreLogic.stripSystemAttrPrefix(p.manifestAttrPath));
        }
        List<ChannelLogic.Package> todo = new ArrayList<>();
        for (ChannelLogic.Package q : target.packages) if (!have.contains(q.attr)) todo.add(q);
        if (todo.isEmpty()) {
            removePackage(ctx, inst, bundle, cancel, onStatus);
            return Collections.emptyList();
        }
        return installStorePaths(ctx, inst, ChannelLogic.PACKAGES.sourceId(), "", todo, bundle, null, cancel, onStatus);
    }

    /** Installs {@code pkgs} in one profile generation, replacing {@code bundle} or else each package's earlier install. */
    private static List<NixStoreLogic.InstalledPkg> installStorePaths(Context ctx, Instance inst,
                                                                      String sourceId, String rev,
                                                                      List<ChannelLogic.Package> pkgs,
                                                                      NixStoreLogic.InstalledPkg bundle,
                                                                      Integer profilePriority,
                                                                      HttpClient.CancelToken cancel,
                                                                      Consumer<String> onStatus) throws IOException {
        SharedNixStore.ensureSharedNix(ctx);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        String safeId = SharedNixStore.safeNixId(inst.id);
        File rootfs = inst.rootfsDir();
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.syncInstanceNixLinks(ctx, inst);
                Map<String, NixStoreLogic.ProfileElem> before = readManifest(rootfs, safeId);
                List<NixStoreLogic.InstalledPkg> mergedBefore = NixStoreLogic.mergeInstalled(readInstalled(inst), before);
                NixStoreLogic.InstalledPkg prev = bundle == null && pkgs.size() == 1
                    ? findExistingPkg(mergedBefore, sourceId, pkgs.get(0).attr) : null;
                String replaceKey = bundle != null ? bundle.profileKey : prev != null ? prev.profileKey : "";
                Integer effPriority = resolveEffectivePriority(profilePriority, before, replaceKey);
                List<String> outs = new ArrayList<>();
                List<String> drvs = new ArrayList<>();
                for (ChannelLogic.Package q : pkgs) {
                    outs.add(q.out);
                    if (!q.drv.isEmpty()) drvs.add(q.drv);
                }
                status(onStatus, I18n.t(drvs.isEmpty() ? S.repo_stage_cache_dl_install : S.repo_stage_local_build_install));
                GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, inst.effectiveProxy(ctx),
                    NixStoreLogic.buildInstallStorePathCmd(safeId, outs, drvs, replaceKey, effPriority),
                    MAX_CMD_BYTES, cancel, onStatus);
                if (r.exitCode != 0) {
                    NixCommonLogic.ProfileConflict conflict = NixCommonLogic.parseProfileConflict(r.output);
                    if (conflict != null) {
                        throw buildConflictException(ctx, inst, r, conflict, before, mergedBefore, replaceKey);
                    }
                    throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                        NixStoreLogic.extractError(r.exitCode, r.output));
                }
                Map<String, NixStoreLogic.ProfileElem> after = readManifest(rootfs, safeId);
                List<NixStoreLogic.InstalledPkg> entries = new ArrayList<>();
                for (ChannelLogic.Package q : pkgs) {
                    List<String> paths = Collections.singletonList(q.out);
                    String profileKey = findProfileKey(before.keySet(), after, paths, prev != null ? replaceKey : "");
                    NixStoreLogic.ProfileElem elem = after.get(profileKey);
                    List<String> desktopKeys = scanDesktopKeys(rootfs,
                        elem != null && !elem.storePaths.isEmpty() ? elem.storePaths : paths);
                    int livePriority = elem != null ? elem.priority
                        : (effPriority != null ? NixCommonLogic.clampProfilePriority(effPriority) : NixStoreLogic.DEFAULT_PROFILE_PRIORITY);
                    NixStoreLogic.InstalledPkg entry = new NixStoreLogic.InstalledPkg(
                        sourceId, q.attr, rev, q.out, desktopKeys, profileKey, q.version, "", "", !q.drv.isEmpty(),
                        NixStoreLogic.pushPkgHistory(prev, q.out, System.currentTimeMillis()),
                        "", "", livePriority);
                    upsertInstalledEntry(inst, entry, replaceKey);
                    entries.add(entry);
                }
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                AppCatalog.invalidate(inst.id);
                return entries;
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    public static NixStoreLogic.InstalledPkg restoreLocalPackage(Context ctx, Instance inst,
                                                          NixStoreLogic.InstalledPkg current,
                                                          NixStoreLogic.PkgVersion target,
                                                          HttpClient.CancelToken cancel,
                                                          Consumer<String> onStatus) throws IOException {
        return restoreLocalPackage(ctx, inst, current, target, null, cancel, onStatus);
    }

    public static NixStoreLogic.InstalledPkg restoreLocalPackage(Context ctx, Instance inst,
                                                          NixStoreLogic.InstalledPkg current,
                                                          NixStoreLogic.PkgVersion target,
                                                          Integer profilePriority,
                                                          HttpClient.CancelToken cancel,
                                                          Consumer<String> onStatus) throws IOException {
        SharedNixStore.ensureSharedNix(ctx);
        if (!isLocalStorePathPresent(ctx, target.storePath)) {
            throw new IOException(I18n.t(S.repo_err_pkg_history_gc));
        }
        String safeId = SharedNixStore.safeNixId(inst.id);
        File rootfs = inst.rootfsDir();
        String proxy = inst.effectiveProxy(ctx);
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.syncInstanceNixLinks(ctx, inst);
                Map<String, NixStoreLogic.ProfileElem> before = readManifest(rootfs, safeId);
                List<NixStoreLogic.InstalledPkg> mergedBefore = NixStoreLogic.mergeInstalled(readInstalled(inst), before);
                String replaceKey = current.profileKey;
                if ((replaceKey.isEmpty() || !before.containsKey(replaceKey)) && !current.storePath.isEmpty()) {
                    for (NixStoreLogic.ProfileElem e : before.values()) {
                        if (e.storePaths.contains(current.storePath)) { replaceKey = e.key; break; }
                    }
                }
                Integer effPriority = resolveEffectivePriority(profilePriority, before, replaceKey);
                String sourceRef = target.sourceRef;
                String rev = target.rev;
                String lockedUrl = target.lockedUrl;
                String attr = !target.attr.isEmpty() ? target.attr : current.attr;
                String lookupSid = !target.sourceId.isEmpty() ? target.sourceId : current.sourceId;
                if (!lookupSid.isEmpty()) {
                    NixStoreLogic.SourceState st = loadSource(ctx, lookupSid);
                    NixStoreLogic.SourceRev matched = null;
                    if (!rev.isEmpty()) {
                        matched = rev.equals(st.rev) ? st.toRev() : st.findHistory(rev);
                    } else {
                        String sSp = target.immutableSourceStorePath();
                        if (!sSp.isEmpty()) {
                            if (sSp.equals(st.storePath)) matched = st.toRev();
                            else {
                                for (NixStoreLogic.SourceRev h : st.history) {
                                    if (sSp.equals(h.storePath)) { matched = h; break; }
                                }
                            }
                        }
                    }
                    if (matched != null) {
                        if (rev.isEmpty()) rev = matched.rev;
                        if (lockedUrl.isEmpty()) lockedUrl = matched.lockedUrl;
                        if (sourceRef.isEmpty() && isStorePathDir(ctx, matched.storePath)) sourceRef = matched.localFlakeRef();
                    }
                }
                NixStoreLogic.PkgVersion withRef = new NixStoreLogic.PkgVersion(
                    lookupSid, attr, rev, sourceRef, lockedUrl,
                    target.storePath, target.version, target.unfree, target.installedAtMs);
                status(onStatus, I18n.t(S.repo_stage_offline_switch, target.displayVersion()));

                GuestCommandRunner.CmdResult r = null;
                NixCommonLogic.ProfileConflict conflict = null;
                String srcSp = withRef.immutableSourceStorePath();
                if (!srcSp.isEmpty() && isStorePathDir(ctx, srcSp) && NixStoreLogic.isValidAttr(attr)) {
                    r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, proxy,
                        NixStoreLogic.buildRestoreFlakeCmd(safeId, sourceRef, attr, target.unfree, replaceKey, effPriority),
                        MAX_CMD_BYTES, cancel, onStatus);
                    if (r.exitCode != 0 && !target.unfree && NixStoreLogic.stripAnsi(r.output).contains("unfree license")) {
                        r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, proxy,
                            NixStoreLogic.buildRestoreFlakeCmd(safeId, sourceRef, attr, true, replaceKey, effPriority),
                            MAX_CMD_BYTES, cancel, onStatus);
                    }
                    if (r.exitCode != 0) {
                        conflict = NixCommonLogic.parseProfileConflict(r.output);
                    }
                }
                if (conflict == null && (r == null || r.exitCode != 0)) {
                    r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, proxy,
                        NixStoreLogic.buildInstallStorePathCmd(safeId, Collections.singletonList(target.storePath),
                            Collections.emptyList(), replaceKey, effPriority),
                        MAX_CMD_BYTES, cancel, onStatus);
                    if (r.exitCode != 0) {
                        conflict = NixCommonLogic.parseProfileConflict(r.output);
                    }
                }
                if (r.exitCode != 0) {
                    if (conflict != null) {
                        throw buildConflictException(ctx, inst, r, conflict, before, mergedBefore, replaceKey);
                    }
                    throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                        NixStoreLogic.extractError(r.exitCode, r.output));
                }
                List<String> builtPaths = NixStoreLogic.extractStorePathMarkers(r.output);
                String storePath = !builtPaths.isEmpty() ? NixStoreLogic.pickPrimaryStorePath(builtPaths) : target.storePath;
                Map<String, NixStoreLogic.ProfileElem> after = readManifest(rootfs, safeId);
                String profileKey = findProfileKey(before.keySet(), after,
                    builtPaths.isEmpty() ? Collections.singletonList(storePath) : builtPaths, replaceKey);
                NixStoreLogic.ProfileElem elem = after.get(profileKey);
                List<String> allPaths = (elem != null && !elem.storePaths.isEmpty()) ? elem.storePaths : Collections.singletonList(storePath);
                List<String> desktopKeys = scanDesktopKeys(rootfs, allPaths);
                int livePriority = elem != null ? elem.priority
                    : (effPriority != null ? NixCommonLogic.clampProfilePriority(effPriority) : NixStoreLogic.DEFAULT_PROFILE_PRIORITY);
                String sid = !target.sourceId.isEmpty() ? target.sourceId : current.sourceId;
                if (!sid.isEmpty()) {
                    List<NixStoreLogic.PkgVersion> history = NixStoreLogic.pushPkgHistory(current, storePath, System.currentTimeMillis());
                    NixStoreLogic.InstalledPkg entry = new NixStoreLogic.InstalledPkg(
                        sid, attr, rev, storePath, desktopKeys, profileKey,
                        target.version, sourceRef, lockedUrl, target.unfree, history,
                        elem != null ? NixStoreLogic.stripSystemAttrPrefix(elem.attrPath) : "",
                        elem != null ? elem.url : "",
                        livePriority);
                    upsertInstalledEntry(inst, entry, replaceKey);
                    FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                    AppCatalog.invalidate(inst.id);
                    return entry;
                }
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
                AppCatalog.invalidate(inst.id);
                return new NixStoreLogic.InstalledPkg("", profileKey, "", storePath, desktopKeys, profileKey,
                    "", "", "", false, Collections.emptyList(),
                    elem != null ? NixStoreLogic.stripSystemAttrPrefix(elem.attrPath) : "",
                    elem != null ? elem.url : "",
                    livePriority);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    private static Integer resolveEffectivePriority(Integer overridePriority,
                                                    Map<String, NixStoreLogic.ProfileElem> before,
                                                    String replaceKey) {
        if (overridePriority != null) return NixCommonLogic.clampProfilePriority(overridePriority);
        if (replaceKey != null && !replaceKey.isEmpty() && before != null) {
            NixStoreLogic.ProfileElem prevElem = before.get(replaceKey);
            if (prevElem != null && prevElem.priority != NixStoreLogic.DEFAULT_PROFILE_PRIORITY) {
                return prevElem.priority;
            }
        }
        return null;
    }

    private static ProfileConflictException buildConflictException(Context ctx, Instance inst,
                                                                   GuestCommandRunner.CmdResult r,
                                                                   NixCommonLogic.ProfileConflict conflict,
                                                                   Map<String, NixStoreLogic.ProfileElem> before,
                                                                   List<NixStoreLogic.InstalledPkg> mergedBefore,
                                                                   String excludeProfileKey) {
        String msg = NixStoreLogic.extractError(r.exitCode, r.output);
        GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r, msg);
        NixStoreLogic.ProfileElem matchElem = NixStoreLogic.findConflictingElem(conflict, before);
        NixStoreLogic.InstalledPkg existingPkg = findConflictingInstalledPkg(conflict, matchElem, mergedBefore);
        String existingDisplay;
        if (existingPkg != null && !existingPkg.displayTitle().isEmpty()) {
            existingDisplay = existingPkg.displayTitle();
        } else if (matchElem != null && !matchElem.key.isEmpty()) {
            existingDisplay = matchElem.key;
        } else if (!conflict.existingProfileKey.isEmpty()) {
            existingDisplay = conflict.existingProfileKey;
        } else {
            existingDisplay = !conflict.existingPkgName.isEmpty() ? conflict.existingPkgName : conflict.existingStorePath;
        }
        int[] prios = NixStoreLogic.computeCoexistPriorities(conflict, before, excludeProfileKey);
        return new ProfileConflictException(r.exitCode, msg, conflict, existingDisplay, existingPkg, prios[0], prios[1]);
    }

    private static NixStoreLogic.InstalledPkg findConflictingInstalledPkg(NixCommonLogic.ProfileConflict conflict,
                                                                          NixStoreLogic.ProfileElem matchElem,
                                                                          List<NixStoreLogic.InstalledPkg> installed) {
        if (installed == null || installed.isEmpty()) return null;
        String wantKey = matchElem != null ? matchElem.key
            : (conflict != null ? conflict.existingProfileKey : "");
        if (!wantKey.isEmpty()) {
            for (NixStoreLogic.InstalledPkg p : installed) {
                if (wantKey.equals(p.profileKey)) return p;
            }
        }
        String wantSp = conflict != null ? conflict.existingStorePath : "";
        if (!wantSp.isEmpty()) {
            for (NixStoreLogic.InstalledPkg p : installed) {
                if (wantSp.equals(p.storePath)) return p;
            }
        }
        return null;
    }

    private static NixStoreLogic.InstalledPkg findExistingPkg(List<NixStoreLogic.InstalledPkg> list,
                                                              String sourceId, String attr) {
        if (sourceId != null && !sourceId.isEmpty()) {
            for (NixStoreLogic.InstalledPkg p : list) {
                if (sourceId.equals(p.sourceId) && attr.equals(p.attr)) return p;
            }
        }
        for (NixStoreLogic.InstalledPkg p : list) {
            if (attr.equals(p.attr) || attr.equals(p.profileKey)) return p;
        }
        return null;
    }

    private static void upsertInstalledEntry(Instance inst, NixStoreLogic.InstalledPkg entry,
                                             String prevProfileKey) throws IOException {
        List<NixStoreLogic.InstalledPkg> saved = readInstalled(inst);
        List<NixStoreLogic.InstalledPkg> next = new ArrayList<>();
        for (NixStoreLogic.InstalledPkg p : saved) {
            if ((!entry.sourceId.isEmpty() && entry.sourceId.equals(p.sourceId) && entry.attr.equals(p.attr))
                    || (!entry.profileKey.isEmpty() && entry.profileKey.equals(p.profileKey))
                    || (!prevProfileKey.isEmpty() && prevProfileKey.equals(p.profileKey))
                    || entry.storePath.equals(p.storePath)) continue;
            next.add(p);
        }
        next.add(entry);
        writeInstalled(inst, next);
    }

    public static Map<String, UpdateInfo> loadInstalledUpdates(Context ctx, List<NixStoreLogic.InstalledPkg> installed) {
        Map<String, UpdateInfo> out = new HashMap<>();
        String system = currentSystem();
        if (installed == null || installed.isEmpty() || system == null) return out;
        Map<String, NixStoreLogic.SourceSpec> specs = new HashMap<>();
        for (NixStoreLogic.SourceSpec s : allSources(ctx)) specs.put(s.id, s);
        Map<String, Set<String>> attrsBySrc = new HashMap<>();
        Map<String, NixStoreLogic.SourceState> statesBySrc = new HashMap<>();
        for (NixStoreLogic.InstalledPkg p : installed) {
            if (!p.isManaged() || p.attr.isEmpty() || !specs.containsKey(p.sourceId)) continue;
            NixStoreLogic.SourceState st = statesBySrc.computeIfAbsent(p.sourceId, id -> loadSource(ctx, id));
            if (NixStoreLogic.shouldSkipRevDiffUpdate(p, specs.get(p.sourceId), st)) continue;
            attrsBySrc.computeIfAbsent(p.sourceId, k -> new HashSet<>()).add(p.attr);
        }
        Map<String, Map<String, NixStoreLogic.PkgRow>> rowsBySrc = new HashMap<>();
        for (Map.Entry<String, Set<String>> e : attrsBySrc.entrySet()) {
            NixStoreLogic.SourceState st = statesBySrc.get(e.getKey());
            File idx = indexFile(ctx, st.sourceId, st.rev, system);
            if (idx == null || !idx.isFile()) continue;
            try (FileInputStream in = new FileInputStream(idx)) {
                rowsBySrc.put(e.getKey(), NixStoreLogic.lookupAttrsInIndex(in, e.getValue()));
            } catch (IOException ignored) {}
        }
        for (NixStoreLogic.InstalledPkg p : installed) {
            if (!p.isManaged() || p.profileKey.isEmpty()) continue;
            Map<String, NixStoreLogic.PkgRow> rows = rowsBySrc.get(p.sourceId);
            if (rows == null) continue;
            NixStoreLogic.PkgRow row = rows.get(p.attr);
            if (row == null) continue;
            NixStoreLogic.SourceState st = statesBySrc.get(p.sourceId);
            boolean sameVer = NixStoreLogic.isSameVersion(p, row);
            boolean isForward = st.historyIndexOf(p.rev) >= 0;
            out.put(p.profileKey, new UpdateInfo(specs.get(p.sourceId), st, row, sameVer, isForward, null));
        }
        addChannelUpdates(ctx, installed, out);
        return out;
    }

    /**
     * Channel packages whose store path moved in the current packages channel root, and bundled presets,
     * which split into their template's packages.
     */
    private static void addChannelUpdates(Context ctx, List<NixStoreLogic.InstalledPkg> installed,
                                          Map<String, UpdateInfo> out) {
        String sid = ChannelLogic.PACKAGES.sourceId();
        try {
            ChannelStore.Channel channel = SharedNixStore.channel(ctx, ChannelLogic.PACKAGES).current();
            if (channel == null) return;
            for (NixStoreLogic.InstalledPkg p : installed) {
                if (p.profileKey.isEmpty()) continue;
                String template = ChannelLogic.bundledPresetTemplate(p.storePath);
                if (template != null) {
                    List<String> attrs = channel.templatePackages().get(template);
                    if (attrs == null) continue;
                    List<ChannelLogic.Package> parts = new ArrayList<>();
                    for (String a : attrs) {
                        ChannelLogic.Package q = channel.pkg(a);
                        if (q != null) parts.add(q);
                    }
                    NixStoreLogic.PkgRow row = new NixStoreLogic.PkgRow(p.displayTitle(), p.displayTitle(), "", false, "");
                    out.put(p.profileKey, new UpdateInfo(null, null, row, false, true,
                        ChannelLogic.Target.split(parts)));
                    continue;
                }
                if (ChannelLogic.RETIRED_FLAKE_SOURCE_ID.equals(p.sourceId)) {
                    ChannelLogic.Package q = channel.pkg(NixStoreLogic.stripSystemAttrPrefix(p.attr));
                    if (q == null) continue;
                    NixStoreLogic.PkgRow row = new NixStoreLogic.PkgRow(q.attr, q.attr, q.version, !q.drv.isEmpty(), "");
                    out.put(p.profileKey, new UpdateInfo(null, null, row, false, true, ChannelLogic.Target.move(q)));
                    continue;
                }
                if (!sid.equals(p.sourceId)) continue;
                ChannelLogic.Package target = channel.pkg(p.attr);
                if (target == null || target.out.equals(p.storePath)) continue;
                NixStoreLogic.PkgRow row = new NixStoreLogic.PkgRow(target.attr, target.attr, target.version,
                    !target.drv.isEmpty(), "");
                out.put(p.profileKey, new UpdateInfo(null, null, row, NixStoreLogic.isSameVersion(p, row), true,
                    ChannelLogic.Target.of(target)));
            }
        } catch (IOException e) {
            Log.w(TAG, "packages channel unreadable", e);
        }
    }

    public static NixStoreLogic.UpdateSummary summarizeUpdates(List<NixStoreLogic.InstalledPkg> installed,
                                                        Map<String, UpdateInfo> updates) {
        if (installed == null || installed.isEmpty() || updates == null || updates.isEmpty()) {
            return NixStoreLogic.classifyUpdates(Collections.emptyList());
        }
        List<NixStoreLogic.UpdateCandidate> candidates = new ArrayList<>();
        for (NixStoreLogic.InstalledPkg p : installed) {
            if (p == null || !p.isManaged() || p.profileKey.isEmpty()) continue;
            UpdateInfo info = updates.get(p.profileKey);
            if (info == null) continue;
            candidates.add(new NixStoreLogic.UpdateCandidate(
                p, info.spec, info.state, info.row, info.sameVersion, info.isForward, info.target));
        }
        return NixStoreLogic.classifyUpdates(candidates);
    }

    public static Map<String, List<NixStoreLogic.PkgVersion>> loadProfileHistory(Context ctx, Instance inst,
                                                                          List<NixStoreLogic.InstalledPkg> installed) {
        Map<String, List<NixStoreLogic.PkgVersion>> fromProfiles = new HashMap<>();
        Map<String, List<NixStoreLogic.PkgVersion>> out = new HashMap<>();
        if (installed == null || installed.isEmpty()) return out;
        String safeId = SharedNixStore.safeNixId(inst.id);
        String system = currentSystem();
        File profDir = new File(SharedNixStore.sharedNixDir(ctx), "var/nix/profiles/oronix/" + safeId);
        String curTarget = "";
        try { curTarget = Os.readlink(new File(profDir, "profile").getPath()); } catch (Throwable ignored) {}
        File[] files = profDir.listFiles();
        if (files != null) {
            List<long[]> gens = new ArrayList<>();
            for (File f : files) {
                String n = f.getName();
                if (!n.startsWith("profile-") || !n.endsWith("-link") || n.equals(curTarget)) continue;
                try {
                    long num = Long.parseLong(n.substring(8, n.length() - 5));
                    long mtime = 0L;
                    try { mtime = Os.lstat(f.getPath()).st_mtime * 1000L; } catch (Throwable ignored) {}
                    gens.add(new long[]{ num, mtime });
                } catch (NumberFormatException ignored) {}
            }
            gens.sort((a, b) -> Long.compare(b[0], a[0]));
            int limit = Math.min(gens.size(), MAX_PROFILE_GENS_SCAN);
            for (int i = 0; i < limit; i++) {
                long num = gens.get(i)[0];
                long mtime = gens.get(i)[1];
                String vpath = MirrorLogic.NIX_PROFILES_ROOT + "/" + safeId + "/profile-" + num + "-link/manifest.json";
                File mf = GuestPathResolver.resolveGuestPath(inst.rootfsDir(), vpath);
                if (mf == null || !mf.isFile()) continue;
                Map<String, NixStoreLogic.ProfileElem> elems = NixStoreLogic.parseManifestJson(readTextOrEmpty(mf));
                for (NixStoreLogic.InstalledPkg p : installed) {
                    NixStoreLogic.ProfileElem e = elems.get(p.profileKey);
                    if (e == null) continue;
                    String sp = e.primaryStorePath();
                    if (sp.isEmpty() || sp.equals(p.storePath)) continue;
                    String sref = e.url.startsWith("path:/nix/store/") ? e.url : "";
                    String lurl = (!e.url.isEmpty() && !e.url.startsWith("path:")) ? e.url : "";
                    String attr = !sref.isEmpty() || !lurl.isEmpty()
                        ? NixStoreLogic.stripSystemAttrPrefix(e.attrPath, system) : "";
                    fromProfiles.computeIfAbsent(p.profileKey, k -> new ArrayList<>())
                        .add(new NixStoreLogic.PkgVersion(p.sourceId, attr, "", sref, lurl, sp, "", p.unfree, mtime));
                }
            }
        }
        for (NixStoreLogic.InstalledPkg p : installed) {
            List<NixStoreLogic.PkgVersion> merged = NixStoreLogic.mergePkgHistory(p, fromProfiles.get(p.profileKey), 10);
            if (!merged.isEmpty()) out.put(p.profileKey, merged);
        }
        return out;
    }

    public static void removePackage(Context ctx, Instance inst, NixStoreLogic.InstalledPkg pkg,
                              HttpClient.CancelToken cancel, Consumer<String> onStatus) throws IOException {
        SharedNixStore.ensureSharedNix(ctx);
        String safeId = SharedNixStore.safeNixId(inst.id);
        File rootfs = inst.rootfsDir();
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                SharedNixStore.syncInstanceNixLinks(ctx, inst);
                Map<String, NixStoreLogic.ProfileElem> live = readManifest(rootfs, safeId);
                String key = pkg.profileKey;
                if ((key.isEmpty() || !live.containsKey(key)) && !pkg.storePath.isEmpty()) {
                    for (NixStoreLogic.ProfileElem e : live.values()) {
                        if (e.storePaths.contains(pkg.storePath)) { key = e.key; break; }
                    }
                }
                if (!key.isEmpty() && live.containsKey(key)) {
                    status(onStatus, I18n.t(S.repo_stage_removing_pkg, pkg.displayTitle()));
                    String cmd = NixStoreLogic.buildRemoveCmd(safeId, key);
                    GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, rootfs, "", cmd, MAX_CMD_BYTES, cancel, onStatus);
                    if (r.exitCode != 0) {
                        throw GuestCommandRunner.guestCommandFailed(ctx, "nix", inst.id, r,
                            NixStoreLogic.extractError(r.exitCode, r.output));
                    }
                }
                List<NixStoreLogic.InstalledPkg> saved = readInstalled(inst);
                List<NixStoreLogic.InstalledPkg> next = new ArrayList<>();
                for (NixStoreLogic.InstalledPkg p : saved) {
                    if ((!pkg.attr.isEmpty() && pkg.attr.equals(p.attr))
                            || (!key.isEmpty() && key.equals(p.profileKey))
                            || (!pkg.storePath.isEmpty() && pkg.storePath.equals(p.storePath))) continue;
                    next.add(p);
                }
                writeInstalled(inst, next);
                AppCatalog.invalidate(inst.id);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    /** The packages whose closure holds an older glibc than {@code glibc}, by display title. */
    public static List<String> olderGlibc(Context ctx, Instance inst, List<NixStoreLogic.InstalledPkg> pkgs,
                                          String glibc, HttpClient.CancelToken cancel) throws IOException {
        Map<String, String> titles = storePathTitles(pkgs);
        if (titles.isEmpty()) return Collections.emptyList();
        return titlesOf(GlibcLogic.olderThan(closureGlibc(ctx, inst, new ArrayList<>(titles.keySet()), cancel), glibc),
            titles);
    }

    /**
     * The packages whose closure holds an older glibc than the instance's graphics drivers need, by display title.
     * The drivers are the base's opengl-driver and the guest Vulkan driver the instance loads; the newer glibc of
     * the two closures is the one every package must reach.
     */
    public static List<String> olderGlibcThanDriver(Context ctx, Instance inst, List<NixStoreLogic.InstalledPkg> pkgs,
                                                    HttpClient.CancelToken cancel) throws IOException {
        Map<String, String> titles = storePathTitles(pkgs);
        List<String> drivers = driverStorePaths(ctx, inst);
        if (titles.isEmpty() || drivers.isEmpty()) return Collections.emptyList();
        List<String> paths = new ArrayList<>(titles.keySet());
        paths.addAll(drivers);
        Map<String, GlibcLogic.Range> ranges = closureGlibc(ctx, inst, paths, cancel);
        String driverGlibc = "";
        for (String d : drivers) {
            GlibcLogic.Range r = ranges.remove(d);
            if (r != null && (driverGlibc.isEmpty() || GlibcLogic.compare(r.newest, driverGlibc) > 0)) {
                driverGlibc = r.newest;
            }
        }
        if (driverGlibc.isEmpty()) return Collections.emptyList();
        return titlesOf(GlibcLogic.olderThan(ranges, driverGlibc), titles);
    }

    /** Store paths of the base's opengl-driver and of the guest driver {@code inst} loads, when it has them. */
    private static List<String> driverStorePaths(Context ctx, Instance inst) {
        List<String> out = new ArrayList<>();
        String base = PosixFs.readlinkOrNull(new File(SharedNixStore.sharedNixDir(ctx), MirrorLogic.mapGuestNixSubpath(
            MirrorLogic.nixInstanceGcRootPath(SharedNixStore.safeNixId(inst.id), "opengl-driver"))));
        if (base != null) out.add(base);
        String customIcd = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        GpuDriverStore.Installed guest = customIcd.isEmpty() ? GpuDriverStore.instanceGuest(ctx, inst) : null;
        if (guest != null && !out.contains(guest.out)) out.add(guest.out);
        return out;
    }

    private static Map<String, String> storePathTitles(List<NixStoreLogic.InstalledPkg> pkgs) {
        Map<String, String> titles = new HashMap<>();
        for (NixStoreLogic.InstalledPkg p : pkgs) {
            if (NixCommonLogic.isValidStorePath(p.storePath)) titles.put(p.storePath, p.displayTitle());
        }
        return titles;
    }

    private static List<String> titlesOf(List<String> paths, Map<String, String> titles) {
        List<String> out = new ArrayList<>();
        for (String path : paths) out.add(titles.get(path));
        return out;
    }

    private static Map<String, GlibcLogic.Range> closureGlibc(Context ctx, Instance inst, List<String> paths,
                                                              HttpClient.CancelToken cancel) throws IOException {
        GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, inst.rootfsDir(), "",
            GlibcLogic.buildClosureGlibcCmd(paths), MAX_CMD_BYTES, cancel, null);
        if (r.exitCode != 0) {
            throw GuestCommandRunner.guestCommandFailed(ctx, "nix-store", inst.id, r,
                NixStoreLogic.extractError(r.exitCode, r.output));
        }
        return GlibcLogic.parseClosureGlibc(r.output);
    }

    public static List<NixStoreLogic.InstalledPkg> listInstalled(Context ctx, Instance inst) {
        SharedNixStore.sharedNixDir(ctx);
        String safeId = SharedNixStore.safeNixId(inst.id);
        synchronized (STATE_LOCK) {
            return NixStoreLogic.mergeInstalled(readInstalled(inst), readManifest(inst.rootfsDir(), safeId));
        }
    }

    private static Map<String, NixStoreLogic.ProfileElem> readManifest(File rootfs, String safeId) {
        File mf = GuestPathResolver.resolveGuestPath(rootfs, MirrorLogic.nixInstanceProfilePath(safeId) + "/manifest.json");
        if (mf == null || !mf.isFile()) return Collections.emptyMap();
        return NixStoreLogic.parseManifestJson(readTextOrEmpty(mf));
    }

    private static List<NixStoreLogic.InstalledPkg> readInstalled(Instance inst) {
        return NixStoreLogic.parseInstalledJson(readTextOrEmpty(installedFile(inst)));
    }

    private static void writeInstalled(Instance inst, List<NixStoreLogic.InstalledPkg> list) throws IOException {
        synchronized (STATE_LOCK) {
            File f = installedFile(inst);
            if (f.getParentFile() != null) f.getParentFile().mkdirs();
            PosixFs.writeTextIfChanged(f, NixStoreLogic.serializeInstalledJson(list));
        }
    }

    private static String findProfileKey(Set<String> beforeKeys, Map<String, NixStoreLogic.ProfileElem> after,
                                         List<String> builtPaths, String fallbackKey) {
        for (NixStoreLogic.ProfileElem e : after.values()) {
            if (!beforeKeys.contains(e.key) && sharesAny(e.storePaths, builtPaths)) return e.key;
        }
        for (NixStoreLogic.ProfileElem e : after.values()) {
            if (sharesAny(e.storePaths, builtPaths)) return e.key;
        }
        String primary = NixStoreLogic.pickPrimaryStorePath(builtPaths);
        return (fallbackKey != null && after.containsKey(fallbackKey))
            ? fallbackKey : NixStoreLogic.storePathDisplayName(primary);
    }

    private static boolean sharesAny(List<String> a, List<String> b) {
        for (String s : b) {
            if (a.contains(s)) return true;
        }
        return false;
    }

    private static List<String> scanDesktopKeys(File rootfs, List<String> storePaths) {
        java.util.TreeSet<String> keys = new java.util.TreeSet<>();
        for (String storePath : storePaths) {
            File dir = GuestPathResolver.resolveGuestPath(rootfs, storePath + "/share/applications");
            if (dir == null || !dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            for (File f : files) {
                String n = f.getName();
                if (n.endsWith(".desktop")) keys.add(n);
            }
        }
        return new ArrayList<>(keys);
    }

    private static String readTextOrEmpty(File f) {
        if (f == null || !f.isFile() || f.length() > 8 * 1024 * 1024) return "";
        try {
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    private static void status(Consumer<String> cb, String msg) {
        if (cb != null && msg != null) cb.accept(msg);
    }

    private static String formatDl(String label, long done, long total) {
        if (total > 0) {
            return String.format(Locale.US, "%s %.1f / %.1f MB", label, done / 1048576.0, total / 1048576.0);
        }
        return String.format(Locale.US, "%s %.1f MB", label, done / 1048576.0);
    }
}
