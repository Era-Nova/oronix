package today.honkai.oronix.distro;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.system.StructUtsname;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.ChannelLogic;
import today.honkai.oronix.core.GlibcLogic;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.NixCommonLogic;
import today.honkai.oronix.core.NixStoreLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.StorePrefs;
import today.honkai.oronix.core.TarGzExtractor;
import today.honkai.oronix.core.VerifiedFetch;
import today.honkai.oronix.gpu.TurnipLogic;
import today.honkai.oronix.platform.DiagnosticsLogic;
import today.honkai.oronix.platform.GuestCommandRunner;

/**
 * Instance lifecycle provisioning: ABI checks, seed and core environment, shared {@code ~/.ssh}
 * mountpoints, instance creation, reinstall, runtime base installation, and opengl-driver provisioning.
 */
public final class InstanceProvisioner {
    static final String ID_NIX = "nix";

    static final String OPENGL_DRIVER_LINK = "/run/opengl-driver";
    static final String OPENGL_DRIVER_STATE = "/root/.local/state/oronix/opengl-driver";
    public static final String RUNTIME_STATE = "/root/.local/state/oronix/runtime";
    public static final String CONFIG_STATE = "/root/.local/state/oronix/config";
    static final String NIX_LD_BIN = RUNTIME_STATE + "/libexec/nix-ld";
    static final String NIX_LD_DIR = RUNTIME_STATE + "/share/nix-ld";
    static final String NIX_LD_LINK = "/run/current-system/sw/share/nix-ld";
    public static final String DEFAULT_VK_ICD_DIR = OPENGL_DRIVER_LINK + "/share/vulkan/icd.d";
    public static final String DEFAULT_VK_ICD = DEFAULT_VK_ICD_DIR + "/freedreno_icd.aarch64.json";
    public static final String DEFAULT_VK_ICD_MARKER = DEFAULT_VK_ICD_DIR + "/" + TurnipLogic.ORONIX_TURNIP_MARKER_NAME;
    public static final String DEFAULT_VK_GPU_MARKER = DEFAULT_VK_ICD_DIR + "/" + TurnipLogic.ORONIX_GPU_MARKER_NAME;
    public static final String FALLBACK_VK_ICD = "/opt/turnip/freedreno_icd.aarch64.json";
    public static final String FALLBACK_PANVK_ICD = "/opt/panvk/panfrost_icd.aarch64.json";
    static final String EGL_MESA_VENDOR = OPENGL_DRIVER_LINK + "/share/glvnd/egl_vendor.d/50_mesa.json";
    static final String DRI_DRIVERS_DIR = OPENGL_DRIVER_LINK + "/lib/dri";
    static final String DEFAULT_FONTS_CONF = "/etc/fonts/oronix-fonts.conf";
    static final String STATE_FONTS_CONF = "/root/.local/state/oronix/fonts.conf";

    public interface InstallListener {
        void onStage(String text, int percent);
    }

    private static volatile MirrorLogic.RuntimeAbiStatus cachedRuntimeAbi;

    private InstanceProvisioner() {}

    private static String hostKernelMachine() {
        try {
            StructUtsname uts = Os.uname();
            return (uts != null && uts.machine != null) ? uts.machine : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int readPackagedJanuxElfMachine(Context ctx) {
        if (ctx == null) return MirrorLogic.ELF_MACHINE_UNCHECKED;
        try {
            String libDir = ctx.getApplicationContext().getApplicationInfo().nativeLibraryDir;
            if (libDir == null || libDir.isEmpty()) return MirrorLogic.ELF_MACHINE_INVALID;
            File f = new File(libDir, "libjanux.so");
            if (!f.isFile()) return MirrorLogic.ELF_MACHINE_INVALID;
            byte[] head = new byte[24];
            int got = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                while (got < head.length) {
                    int r = in.read(head, got, head.length - got);
                    if (r <= 0) break;
                    got += r;
                }
            }
            return MirrorLogic.readElf64Machine(head, got);
        } catch (Throwable ignored) {
            return MirrorLogic.ELF_MACHINE_INVALID;
        }
    }

    /**
     * Evaluates host kernel architecture, 64-bit userland support, and packaged libjanux.so ELF
     * architecture. Pass a non-null {@code ctx} whenever available to detect ARM-translated x86_64
     * emulators and missing libjanux.so installs.
     */
    public static MirrorLogic.RuntimeAbiStatus runtimeAbiStatus(Context ctx) {
        MirrorLogic.RuntimeAbiStatus cached = cachedRuntimeAbi;
        if (cached != null) return cached;
        String kMach = hostKernelMachine();
        if (ctx == null) {
            return MirrorLogic.evaluateRuntimeAbi(kMach, MirrorLogic.ELF_MACHINE_UNCHECKED,
                Build.SUPPORTED_64_BIT_ABIS, Build.SUPPORTED_ABIS);
        }
        int elfMachine = readPackagedJanuxElfMachine(ctx);
        MirrorLogic.RuntimeAbiStatus st = MirrorLogic.evaluateRuntimeAbi(kMach, elfMachine,
            Build.SUPPORTED_64_BIT_ABIS, Build.SUPPORTED_ABIS);
        cachedRuntimeAbi = st;
        return st;
    }

    public static String deviceAbi() {
        return runtimeAbiStatus(null).effectiveAbi;
    }

    public static boolean isSupportedAbi() {
        return runtimeAbiStatus(null).isSupported();
    }

    public static boolean isSupportedAbi(Context ctx) {
        return runtimeAbiStatus(ctx).isSupported();
    }

    public static String unsupportedAbiMessage(Context ctx) {
        MirrorLogic.RuntimeAbiStatus st = runtimeAbiStatus(ctx);
        if (st.status == MirrorLogic.ABI_TRANSLATED_MISMATCH) {
            String host = !st.kernelAbi.isEmpty() ? st.kernelAbi : st.effectiveAbi;
            return I18n.t(S.distro_err_abi_translated_mismatch, host, st.packagedJanuxAbi);
        }
        if (st.status == MirrorLogic.ABI_MISSING_JANUX) {
            return I18n.t(S.distro_err_abi_missing_janux, st.effectiveAbi);
        }
        return I18n.t(S.distro_err_unsupported_abi, st.effectiveAbi);
    }

    public static void logDistroEvent(String instId, String msg) {
        if (msg == null || msg.trim().isEmpty()) return;
        String safe = DiagnosticsLogic.redact(msg).trim();
        if (safe.isEmpty()) return;
        android.util.Log.w("Oronix.Distro", safe);
        AppLogStore.append(instId != null ? instId : "", AppLogStore.CAT_EVENT, "distro", safe);
    }

    private static void ensureSupportedRuntimeAbi(Context ctx) throws IOException {
        MirrorLogic.RuntimeAbiStatus st = runtimeAbiStatus(ctx);
        if (!st.isSupported()) {
            logDistroEvent("", "Blocked operation on unsupported runtime ABI: " + st.diagnosticWarning());
            throw new IOException(unsupportedAbiMessage(ctx));
        }
    }

    static File imagesDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "images");
    }

    private static File seedTar(Context ctx) {
        return new File(imagesDir(ctx), "oronix-seed.tar.gz");
    }

    static File sharedSshDir(Context ctx) {
        return new File(ctx.getApplicationContext().getFilesDir(), "shared_ssh");
    }

    static boolean ensureGuestSshMountpoint(File rootfs, String effHome) {
        if (rootfs == null || !rootfs.isDirectory()) return false;
        if (effHome == null || !effHome.startsWith("/") || "/".equals(effHome)
                || effHome.endsWith("/") || effHome.contains("..") || effHome.indexOf(':') >= 0) {
            return false;
        }
        String[] segs = effHome.substring(1).split("/");
        if (segs.length == 0) return false;
        for (String seg : segs) {
            if (seg.isEmpty() || ".".equals(seg) || "..".equals(seg)) return false;
        }
        try {
            String canonRoot = rootfs.getCanonicalPath();
            String rootPrefix = "/".equals(canonRoot) ? "/" : (canonRoot + "/");
            File cur = rootfs;
            for (String seg : segs) {
                cur = new File(cur, seg);
                if (!PosixFs.ensureSafeSubdir(cur, rootPrefix, 0755)) return false;
            }
            File sshDir = new File(cur, ".ssh");
            if (!PosixFs.ensureSafeSubdir(sshDir, rootPrefix, 0700)) return false;
            Os.chmod(sshDir.getPath(), 0700);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String sharedSshBindSpec(Context ctx, Instance inst) {
        if (ctx == null || inst == null || !inst.sharedSsh) return null;
        String effHome = inst.effectiveHome();
        if (effHome == null || !effHome.startsWith("/") || "/".equals(effHome)
                || effHome.endsWith("/") || effHome.contains("..") || effHome.indexOf(':') >= 0) {
            return null;
        }
        File dir = sharedSshDir(ctx);
        if (!PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return null;
        if (!ensureGuestSshMountpoint(inst.rootfsDir(), effHome)) return null;
        return dir.getAbsolutePath() + ":" + effHome + "/.ssh";
    }

    /** Guest GC root path → store path of the instance base in {@code channel}. */
    private static Map<String, String> baseLinks(Instance inst, ChannelStore.Channel channel) throws IOException {
        String safeId = SharedNixStore.safeNixId(inst.id);
        Map<String, String> links = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : ChannelLogic.baseAttrs(inst.effectiveBaseProfile()).entrySet()) {
            links.put(MirrorLogic.nixInstanceGcRootPath(safeId, e.getKey()), channel.output(e.getValue()));
        }
        return links;
    }

    /** Whether the instance base differs from the base {@code channel} publishes. */
    public static boolean isBaseOutdated(Context ctx, Instance inst, ChannelStore.Channel channel) {
        try {
            for (Map.Entry<String, String> e : baseLinks(inst, channel).entrySet()) {
                String target = PosixFs.readlinkOrNull(
                    new File(SharedNixStore.sharedNixDir(ctx), MirrorLogic.mapGuestNixSubpath(e.getKey())));
                if (!e.getValue().equals(target)) return true;
            }
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    /** Installs the instance base from the current packages channel, fetching the channel if absent. */
    public static void installRuntimeBase(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                          InstallListener listener) throws IOException {
        installRuntimeBase(ctx, inst, cancel, listener, false);
    }

    private static void installRuntimeBase(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                           InstallListener listener, boolean refreshChannel) throws IOException {
        if (inst == null) throw new IOException(I18n.t(S.common_instance_not_found));
        if (cancel != null) cancel.check();
        SharedNixStore.ensureSharedNix(ctx);
        ensureCoreEnv(ctx, inst, cancel, listener);
        FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        ChannelStore.Channel channel = refreshChannel
            ? SharedNixStore.refreshChannel(ctx, inst, ChannelLogic.PACKAGES, cancel, listener)
            : SharedNixStore.ensureChannel(ctx, inst, ChannelLogic.PACKAGES, cancel, listener);
        Map<String, String> links = baseLinks(inst, channel);
        List<String> removed = new ArrayList<>();
        String safeId = SharedNixStore.safeNixId(inst.id);
        for (String name : ChannelLogic.baseAttrs(GuestConfigLogic.BASE_PROFILE_DESKTOP).keySet()) {
            String link = MirrorLogic.nixInstanceGcRootPath(safeId, name);
            if (!links.containsKey(link)) removed.add(link);
        }
        synchronized (SharedNixStore.NIX_LOCK) {
            SharedNixStore.enterNixLock();
            try {
                if (cancel != null) cancel.check();
                if (isBaseOutdated(ctx, inst, channel)) requireGlibcCompatible(ctx, inst, channel, cancel);
                if (listener != null) listener.onStage(I18n.t(S.distro_stage_install_runtime), 96);
                runStageCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx),
                    ChannelLogic.buildLinkCmd(links, removed,
                        NixCommonLogic.FLAKE_FETCH_CONNECT_TIMEOUT_SEC, NixCommonLogic.FLAKE_FETCH_STALLED_TIMEOUT_SEC),
                    cancel, listener, 96);
                FlakeAssetSync.syncRuntimeConfig(ctx, inst);
            } finally {
                SharedNixStore.exitNixLock();
            }
        }
    }

    /**
     * Refuses a base whose glibc is newer than one an installed package runs on: the base's graphics driver,
     * loaded into that package's programs, would not find its glibc symbols.
     */
    private static void requireGlibcCompatible(Context ctx, Instance inst, ChannelStore.Channel channel,
                                               HttpClient.CancelToken cancel) throws IOException {
        Map<String, String> names = new LinkedHashMap<>();
        for (NixStoreLogic.InstalledPkg p : NixStoreRepo.listInstalled(ctx, inst)) {
            if (NixCommonLogic.isValidStorePath(p.storePath)) {
                names.put(p.storePath, !p.attr.isEmpty() ? p.attr : p.profileKey);
            }
        }
        if (names.isEmpty()) return;
        if (!GlibcLogic.isValidVersion(channel.glibc)) throw new IOException("Channel root lacks glibc");
        GuestCommandRunner.CmdResult r = GuestCommandRunner.runGuestCmdFull(ctx, inst.rootfsDir(), "",
            GlibcLogic.buildClosureGlibcCmd(new ArrayList<>(names.keySet())), 1024 * 1024, cancel, null);
        if (r.exitCode != 0) {
            throw GuestCommandRunner.guestCommandFailed(ctx, "nix-store", inst.id, r,
                NixStoreLogic.extractError(r.exitCode, r.output));
        }
        List<String> older = new ArrayList<>();
        for (String path : GlibcLogic.olderThan(GlibcLogic.parseClosureGlibc(r.output), channel.glibc)) {
            older.add(names.get(path));
        }
        if (!older.isEmpty()) {
            throw new IOException(I18n.t(S.distro_err_base_glibc, channel.glibc, String.join(", ", older)));
        }
    }

    /** Moves the packages channel to its latest root, installs the instance base from it, and loads its compat rules. */
    public static void updateManagedBase(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                         InstallListener listener) throws IOException {
        installRuntimeBase(ctx, inst, cancel, listener, true);
        AppCompatStore.ensureLoaded(ctx);
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro",
            "Managed base updated (profile=" + inst.effectiveBaseProfile() + ")");
    }

    /** Returns the verified seed tarball, downloading it through the GitHub mirrors when needed. */
    private static File ensureSeedTar(Context ctx, String abi, HttpClient.CancelToken cancel,
                                      InstallListener listener) throws IOException {
        String sha = MirrorLogic.seedSha256(abi);
        String url = MirrorLogic.seedUrl(abi);
        if (sha.isEmpty() || url.isEmpty()) throw new IOException(unsupportedAbiMessage(ctx));
        File dest = seedTar(ctx);
        if (PosixFs.isValidRegularFile(dest, MirrorLogic.MAX_SEED_TAR_BYTES)
                && PosixFs.constantTimeEqualsAscii(sha, PosixFs.fileSha256(dest))) {
            return dest;
        }
        PosixFs.removeIfFileOrSymlink(dest);
        if (!PosixFs.ensurePrivateDirNoFollow(imagesDir(ctx), 0700)) {
            throw new IOException(I18n.t(S.distro_err_save_cache));
        }
        listener.onStage(I18n.t(S.distro_stage_dl_seed), 0);
        VerifiedFetch.downloadVerifiedFileWithMirrors(ctx, url, dest,
            new VerifiedFetch.MirrorOptions()
                .requireHttpsCandidate(true)
                .allFailedMessage(I18n.t(S.distro_err_seed_download)),
            new VerifiedFetch.DownloadOptions(MirrorLogic.MAX_SEED_TAR_BYTES)
                .expectedSha256(sha)
                .progress((done, total) -> listener.onStage(total > 0
                    ? I18n.t(S.distro_stage_dl_progress, done / 1048576.0, total / 1048576.0)
                    : I18n.t(S.distro_stage_dl_progress_unknown, done / 1048576.0),
                    total > 0 ? (int) Math.min(30L, (done * 30L) / total) : 15)),
            cancel);
        return dest;
    }

    /**
     * Installs the shared core environment when it is absent: unpacks the seed into shared
     * {@code /nix}, lets the seed's Nix build the registry's {@code core}, then deletes the seed.
     */
    public static void ensureCoreEnv(Context ctx, Instance inst, HttpClient.CancelToken cancel,
                                     InstallListener listener) throws IOException {
        if (SharedNixStore.isCoreInstalled(ctx)) return;
        ensureSupportedRuntimeAbi(ctx);
        String abi = runtimeAbiStatus(ctx).effectiveAbi;
        File tar = ensureSeedTar(ctx, abi, cancel, listener);
        File seed = SharedNixStore.seedDir(ctx);
        try {
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    SharedNixStore.ensureSharedNix(ctx);
                    PosixFs.deleteRecursive(seed);
                    if (!seed.mkdirs()) throw new IOException(I18n.t(S.distro_err_save_cache));
                    listener.onStage(I18n.t(S.distro_stage_extracting_name, "seed"), 30);
                    TarGzExtractor.extract(tar, seed, (done, total, files) ->
                        listener.onStage(I18n.t(S.distro_stage_extracting_files, files), 35));
                    File manifest = new File(seed, CoreEnvLogic.SEED_MANIFEST_NAME);
                    if (!PosixFs.isValidRegularFile(manifest, CoreEnvLogic.MAX_SEED_MANIFEST_BYTES)) {
                        throw new IOException("Seed lacks " + CoreEnvLogic.SEED_MANIFEST_NAME);
                    }
                    CoreEnvLogic.validateSeedManifest(PosixFs.readTrimmed(manifest), MirrorLogic.nixSystemForAbi(abi));
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            FlakeAssetSync.syncRuntimeConfig(ctx, inst);
            ChannelStore.Channel channel = SharedNixStore.refreshChannel(ctx, inst, ChannelLogic.PACKAGES, cancel, listener);
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    listener.onStage(I18n.t(S.distro_stage_install_core), 60);
                    runStageCmd(ctx, inst.rootfsDir(), inst.effectiveProxy(ctx),
                        ChannelLogic.buildLinkCmd(
                            Collections.singletonMap(CoreEnvLogic.CORE_GUEST_PATH, channel.output(CoreEnvLogic.CORE_ATTR)),
                            null, NixCommonLogic.FLAKE_FETCH_CONNECT_TIMEOUT_SEC,
                            NixCommonLogic.FLAKE_FETCH_STALLED_TIMEOUT_SEC),
                        cancel, listener, 60);
                    if (!SharedNixStore.isCoreInstalled(ctx)) throw new IOException("Core environment missing after install");
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            PosixFs.removeIfFileOrSymlink(tar);
        } finally {
            PosixFs.deleteRecursive(seed);
            FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        }
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro", "Core environment installed");
    }

    /** Creates the directories and account files every rootfs needs before core is linked in. */
    private static void provisionRootfs(File rootfs) throws IOException {
        try { Os.chmod(rootfs.getPath(), 0755); } catch (Throwable ignored) {}
        new File(rootfs, "dev/shm").mkdirs();
        new File(rootfs, "tmp").mkdirs();
        new File(rootfs, "nix").mkdirs();
        File rootDir = new File(rootfs, "root");
        rootDir.mkdirs();
        try { Os.chmod(rootDir.getPath(), 0755); } catch (Throwable ignored) {}
        File etc = new File(rootfs, "etc");
        etc.mkdirs();
        PosixFs.writeTextIfChanged(new File(etc, "passwd"), CoreEnvLogic.defaultPasswdContent());
        PosixFs.writeTextIfChanged(new File(etc, "group"), CoreEnvLogic.defaultGroupContent());
        PosixFs.writeTextIfChanged(new File(etc, "nsswitch.conf"), CoreEnvLogic.defaultNsswitchContent());
    }

    static Instance createInstance(Context ctx, String customName, String customUsername, InstallListener listener) throws IOException {
        return createInstance(ctx, customName, customUsername, false, GuestConfigLogic.BASE_PROFILE_DESKTOP, listener);
    }

    public static Instance createInstance(Context ctx, String customName, String customUsername,
                                          boolean sharedSsh, InstallListener listener) throws IOException {
        return createInstance(ctx, customName, customUsername, sharedSsh, GuestConfigLogic.BASE_PROFILE_DESKTOP, listener);
    }

    public static Instance createInstance(Context ctx, String customName, String customUsername,
                                          boolean sharedSsh, String baseProfile,
                                          InstallListener listener) throws IOException {
        ensureSupportedRuntimeAbi(ctx);
        SharedNixStore.ensureSharedNix(ctx);
        String name = (customName != null && !customName.trim().isEmpty()) ? customName.trim() : "Nix";
        String user = GuestConfigLogic.sanitizeUsername(customUsername);
        String id = InstanceStore.uniqueId(ctx, name);
        File rootfs = new File(InstanceStore.instancesRoot(ctx), id);
        if (rootfs.exists()) PosixFs.deleteRecursive(rootfs);
        rootfs.mkdirs();

        Instance inst = new Instance();
        inst.id = id;
        inst.name = name;
        inst.distroId = ID_NIX;
        inst.imageId = ID_NIX;
        inst.rootfsPath = rootfs.getAbsolutePath();
        inst.shell = "/bin/bash";
        inst.username = user;
        inst.fakeRoot = user.isEmpty();
        inst.sharedSsh = sharedSsh;
        inst.baseProfile = GuestConfigLogic.normalizeBaseProfile(baseProfile);
        inst.guestGpuMode = GuestConfigLogic.normalizeGuestGpuMode("", inst.baseProfile);

        try {
            provisionRootfs(rootfs);
            FlakeAssetSync.syncRuntimeConfig(ctx, inst);
        } catch (IOException e) {
            if (!(e instanceof GuestCommandRunner.GuestCommandException)) {
                logDistroEvent(inst.id, "Instance rootfs setup failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
            SharedNixStore.removeInstanceNixRoots(ctx, inst.id);
            PosixFs.deleteRecursive(rootfs);
            throw e;
        }
        if (!inst.username.isEmpty() && !FlakeAssetSync.syncGuestUser(rootfs, inst.username, inst.shell, false)) {
            android.util.Log.w("Oronix.Distro", "Username conflicts with system account, falling back to root: " + inst.username);
            inst.username = "";
            inst.fakeRoot = true;
        }
        InstanceStore.upsert(ctx, inst);
        try {
            installRuntimeBase(ctx, inst, null, listener);
        } catch (IOException e) {
            if (!(e instanceof GuestCommandRunner.GuestCommandException)) {
                logDistroEvent(inst.id, "Runtime base install failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
            throw new IOException(I18n.t(S.distro_err_runtime_after_create, e.getMessage()), e);
        }
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro",
            "Instance created (abi=" + runtimeAbiStatus(ctx).effectiveAbi
                + ", base=" + inst.effectiveBaseProfile() + ")");
        listener.onStage(I18n.t(S.distro_stage_create_done), 100);
        return inst;
    }

    public static void reinstallInstance(Context ctx, Instance inst, InstallListener listener) throws IOException {
        ensureSupportedRuntimeAbi(ctx);
        SharedNixStore.ensureSharedNix(ctx);
        try {
            synchronized (SharedNixStore.NIX_LOCK) {
                SharedNixStore.enterNixLock();
                try {
                    SharedNixStore.ensureSharedNix(ctx);
                    File rootfs = inst.rootfsDir();
                    listener.onStage(I18n.t(S.distro_stage_clean_old), 60);
                    SharedNixStore.removeInstanceNixRoots(ctx, inst.id);
                    if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(
                            GuestConfigLogic.normalizeExplicitGuestGpuMode(inst.guestGpuMode))) {
                        inst.guestGpuMode = GuestConfigLogic.normalizeGuestGpuMode("", inst.effectiveBaseProfile());
                    }
                    PosixFs.deleteRecursive(rootfs);
                    rootfs.mkdirs();
                    provisionRootfs(rootfs);
                    inst.shell = "/bin/bash";
                    inst.cachedAppCount = -1;
                    inst.cachedSizeBytes = -1;
                    InstanceStore.upsert(ctx, inst);
                } finally {
                    SharedNixStore.exitNixLock();
                }
            }
            installRuntimeBase(ctx, inst, null, listener);
            AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "distro", "Instance reset complete");
            listener.onStage(I18n.t(S.distro_stage_reset_done), 100);
        } catch (IOException e) {
            if (!(e instanceof GuestCommandRunner.GuestCommandException)) {
                logDistroEvent(inst != null ? inst.id : "", "Instance reset failed: "
                    + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
            }
            throw e;
        }
    }

    /** Removes what the Alpine bootstrap and the flake-built base left behind. */
    public static void purgeLegacyBootstrapAsync(Context ctx) {
        Context app = ctx.getApplicationContext();
        Thread t = new Thread(() -> {
            new File(SharedNixStore.sharedNixDir(app), "var/nix/gcroots/oronix/base-oronix-packages").delete();
            new File(SharedNixStore.sharedNixDir(app), "var/nix/gcroots/oronix/gpu-oronix-packages").delete();
            new File(app.getFilesDir(), "base-flake-rev.txt").delete();
            new File(app.getFilesDir(), "app-recipes.json").delete();
            new File(app.getFilesDir(), "app-recipes.etag").delete();
            new File(app.getFilesDir(), "presets-index.json").delete();
            new File(app.getFilesDir(), "presets-index.etag").delete();
            new File(app.getFilesDir(), "store-featured.json").delete();
            new File(app.getFilesDir(), "store-featured.etag").delete();
            List<NixStoreLogic.SourceSpec> custom = StorePrefs.getCustomSources(app);
            for (String sid : new String[] {"oronix-packages", "qrzbing-nur-packages"}) {
                boolean kept = false;
                for (NixStoreLogic.SourceSpec spec : custom) kept |= spec.id.equals(sid);
                if (!kept) NixStoreRepo.deleteCustomSourceState(app, sid);
            }
            File[] instances = InstanceStore.instancesRoot(app).listFiles();
            if (instances != null) {
                for (File rootfs : instances) new File(rootfs, "etc/oronix/base-rev").delete();
            }
            File marker = new File(imagesDir(app), ".alpine-purged");
            if (marker.isFile()) return;
            new File(imagesDir(app), "alpine.tar.gz").delete();
            File[] dirs = InstanceStore.instancesRoot(app).listFiles();
            if (dirs != null) {
                for (File rootfs : dirs) {
                    if (!PosixFs.existsLstat(new File(rootfs, "etc/apk"))
                            && !PosixFs.existsLstat(new File(rootfs, "etc/alpine-release"))) {
                        continue;
                    }
                    for (String rel : CoreEnvLogic.ALPINE_ROOTFS_ENTRIES) {
                        File f = new File(rootfs, rel);
                        if (PosixFs.isSymlink(f) || f.isFile()) PosixFs.removeIfFileOrSymlink(f);
                        else PosixFs.deleteRecursive(f);
                    }
                    AppLogStore.append(rootfs.getName(), AppLogStore.CAT_EVENT, "distro", "Removed Alpine bootstrap");
                }
            }
            try {
                imagesDir(app).mkdirs();
                marker.createNewFile();
            } catch (IOException ignored) {}
        }, "oronix-purge-legacy");
        t.setDaemon(true);
        t.start();
    }

    private static GuestCommandRunner.CmdResult runStageCmd(Context ctx, File rootfs, String proxy, String cmd,
                                                            HttpClient.CancelToken cancel,
                                                            InstallListener listener, int pct) throws IOException {
        Consumer<String> onLine = listener != null ? (line -> listener.onStage(line, pct)) : null;
        return GuestCommandRunner.runGuestCmdChecked(ctx, rootfs, proxy, cmd, cancel, onLine);
    }
}
