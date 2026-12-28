package today.honkai.oronix.gpu;

import android.content.Context;
import android.os.Build;
import android.system.Os;
import android.system.OsConstants;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.GuestScriptAssets;
import today.honkai.oronix.core.HttpClient;
import today.honkai.oronix.core.MirrorLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.InstanceStore;
import today.honkai.oronix.distro.PackagesRootStore;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.GuestCommandRunner;

/**
 * GPU drivers in shared {@code /nix}. A driver is a store path; the GC root that points at it is the only
 * install state. The host driver is {@code gcroots/oronix/gpu/host} ({@code lib/<name>.so}, which the
 * compositor loads), the global default guest driver {@code gcroots/oronix/gpu/guest} and an instance's pinned
 * guest driver {@code gcroots/oronix/<id>/gpu-guest} ({@code share/vulkan/icd.d/<name>.json}). Channel drivers
 * are substituted from the packages channel cache; local imports are added with {@code nix-store --add}.
 */
public final class GpuDriverStore {
    static final String HOST_ROOT = MirrorLogic.NIX_GCROOTS_ROOT + "/gpu/host";
    static final String GUEST_ROOT = MirrorLogic.NIX_GCROOTS_ROOT + "/gpu/guest";
    private static final String INSTANCE_GUEST_ROOT_NAME = "gpu-guest";
    private static final String ICD_DIR = "share/vulkan/icd.d";
    private static final String LOCAL_HOST_NAME = "oronix-gpu-host-local";
    private static final String LOCAL_GUEST_NAME = "oronix-gpu-guest-local";
    static final long MAX_DRIVER_BYTES = 256L * 1024 * 1024;
    private static final String LOCAL_ICD_API_VERSION = "1.4.0";

    private GpuDriverStore() {}

    /** A driver file chosen for the wrong side: the UI offers to import it on the other side. */
    public static final class WrongAbiException extends IOException {
        public final Elf64InspectLogic.AbiKind detected;

        WrongAbiException(Elf64InspectLogic.AbiKind detected, String message) {
            super(message);
            this.detected = detected;
        }
    }

    /** An installed driver: its store path, its driver file, its kind, and the driver id and version it is. */
    public static final class Installed {
        public final String out;
        public final File file;
        /** {@code turnip} or {@code panvk}, from the library name. */
        public final String kind;
        public final GpuCatalogLogic.Installed state;

        Installed(String out, File file, GpuCatalogLogic.Installed state) {
            this.out = out;
            this.file = file;
            this.kind = TurnipLogic.inferKindFromFileName(file.getName());
            this.state = state;
        }

        public boolean isLocal() {
            return state.local;
        }

        public String driverId() {
            return state.driverId;
        }

        /** "Driver · version" for a channel driver, "Kind · local" for an import. */
        public String displayName(GpuCatalogLogic.GpuCatalog catalog) {
            if (!state.driverId.isEmpty()) {
                return GpuCatalogLogic.driverName(catalog, state.driverId) + " · " + state.version;
            }
            String base = out.substring(out.lastIndexOf('/') + 1);
            String tail = state.local ? I18n.t(S.turnip_pill_local) : base.substring(base.indexOf('-') + 1);
            return TurnipLogic.kindShortName(kind) + " · " + tail;
        }

        /** Guest path of the driver file. */
        public String guestPath() {
            return out + "/" + (file.getName().endsWith(".json") ? ICD_DIR : "lib") + "/" + file.getName();
        }
    }

    public static GpuCatalogLogic.GpuCatalog catalog() {
        return PackagesRootStore.gpuCatalog();
    }

    /* ======================== READING ======================== */

    public static Installed host(Context ctx) {
        return read(ctx, HOST_ROOT, GpuCatalogLogic.Side.HOST);
    }

    public static Installed globalGuest(Context ctx) {
        return read(ctx, GUEST_ROOT, GpuCatalogLogic.Side.GUEST);
    }

    public static Installed pinnedGuest(Context ctx, Instance inst) {
        return read(ctx, instanceGuestRoot(inst), GpuCatalogLogic.Side.GUEST);
    }

    /** What is installed at {@code driver}, for planning; {@link GpuCatalogLogic.Installed#NONE} when nothing. */
    public static GpuCatalogLogic.Installed state(Installed driver) {
        return driver != null ? driver.state : GpuCatalogLogic.Installed.NONE;
    }

    /** The guest driver {@code inst} loads by its guest GPU mode, or {@code null} for stock Mesa. */
    public static Installed instanceGuest(Context ctx, Instance inst) {
        String mode = inst.effectiveGuestGpuMode();
        if (GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) return pinnedGuest(ctx, inst);
        if (GuestConfigLogic.GUEST_GPU_MODE_DEFAULT.equals(mode)) return globalGuest(ctx);
        return null;
    }

    /** Guest environment for {@code driver} on this device's GPU: the env of its match entry. */
    public static Map<String, String> guestEnv(Installed driver) {
        if (driver == null) return Collections.emptyMap();
        return GpuCatalogLogic.guestEnv(catalog(), driver.driverId(), driver.kind, GpuDeviceProbe.cachedGpuId());
    }

    static String instanceGuestRoot(Instance inst) {
        return MirrorLogic.nixInstanceGcRootPath(SharedNixStore.safeNixId(inst.id), INSTANCE_GUEST_ROOT_NAME);
    }

    private static Installed read(Context ctx, String root, GpuCatalogLogic.Side side) {
        String out = SharedNixStore.readGcRoot(ctx, root);
        if (out.isEmpty()) return null;
        boolean host = side == GpuCatalogLogic.Side.HOST;
        File dir = new File(SharedNixStore.sharedNixDir(ctx), MirrorLogic.mapGuestNixSubpath(out) + "/"
            + (host ? "lib" : ICD_DIR));
        String[] names = dir.list();
        if (names == null) return null;
        Arrays.sort(names);
        for (String n : names) {
            if (n.endsWith(host ? ".so" : ".json")) {
                boolean local = out.endsWith("-" + (host ? LOCAL_HOST_NAME : LOCAL_GUEST_NAME));
                GpuCatalogLogic.GpuCatalog cat = catalog();
                GpuCatalogLogic.Installed state = cat != null ? cat.identify(out, side, local)
                    : new GpuCatalogLogic.GpuCatalog(Collections.emptyList()).identify(out, side, local);
                return new Installed(out, new File(dir, n), state);
            }
        }
        return null;
    }

    /**
     * Points each GC root at the store path the channel now lists for the same driver version, after the channel
     * moved to another nixpkgs. Versions the channel dropped stay installed until the user updates.
     */
    public static void followChannel(Context ctx, HttpClient.CancelToken cancel) throws IOException {
        Map<String, String> roots = new LinkedHashMap<>();
        addMoved(roots, HOST_ROOT, host(ctx), GpuCatalogLogic.Side.HOST);
        addMoved(roots, GUEST_ROOT, globalGuest(ctx), GpuCatalogLogic.Side.GUEST);
        for (Instance inst : InstanceStore.list(ctx)) {
            addMoved(roots, instanceGuestRoot(inst), pinnedGuest(ctx, inst), GpuCatalogLogic.Side.GUEST);
        }
        if (roots.isEmpty()) return;
        SharedNixStore.linkGcRoots(ctx, roots, cancel);
        if (roots.containsKey(HOST_ROOT)) hostChanged(ctx, "Moved host GPU driver to " + roots.get(HOST_ROOT));
        GuestFsSync.syncAllInstalled(ctx);
    }

    private static void addMoved(Map<String, String> roots, String root, Installed driver, GpuCatalogLogic.Side side) {
        if (driver == null) return;
        String moved = driver.state.movedTo(side);
        if (!moved.isEmpty()) roots.put(root, moved);
    }

    /* ======================== INSTALLING ======================== */

    public static void installHost(Context ctx, String out, HttpClient.CancelToken cancel) throws IOException {
        SharedNixStore.linkGcRoots(ctx, Collections.singletonMap(HOST_ROOT, out), cancel);
        hostChanged(ctx, "Installed host GPU driver " + out);
    }

    public static void removeHost(Context ctx) {
        SharedNixStore.removeGcRoot(ctx, HOST_ROOT);
        hostChanged(ctx, "Removed host GPU driver");
    }

    public static void installGlobalGuest(Context ctx, String out, HttpClient.CancelToken cancel) throws IOException {
        SharedNixStore.linkGcRoots(ctx, Collections.singletonMap(GUEST_ROOT, out), cancel);
        globalGuestChanged(ctx, "Installed global guest GPU driver " + out);
    }

    public static void clearGlobalGuest(Context ctx) {
        SharedNixStore.removeGcRoot(ctx, GUEST_ROOT);
        globalGuestChanged(ctx, "Cleared global guest GPU driver");
    }

    /** Pins {@code out} as the guest driver of {@code inst}. */
    public static void pinGuest(Context ctx, Instance inst, String out, HttpClient.CancelToken cancel)
            throws IOException {
        SharedNixStore.linkGcRoots(ctx, Collections.singletonMap(instanceGuestRoot(inst), out), cancel);
        pinned(ctx, inst, out);
    }

    /** Sets the guest GPU mode of {@code inst}; leaving {@code pinned} drops its pinned driver. */
    public static void setGuestMode(Context ctx, Instance inst, String mode) {
        inst.guestGpuMode = mode;
        InstanceStore.save(ctx, inst);
        if (!GuestConfigLogic.GUEST_GPU_MODE_PINNED.equals(mode)) dropPinnedGuest(ctx, inst);
        GuestFsSync.syncRuntimeConfig(ctx, inst);
    }

    /** Removes the GC root of the guest driver pinned to {@code inst}. */
    public static void dropPinnedGuest(Context ctx, Instance inst) {
        SharedNixStore.removeGcRoot(ctx, instanceGuestRoot(inst));
    }

    private static void pinned(Context ctx, Instance inst, String out) {
        inst.guestGpuMode = GuestConfigLogic.GUEST_GPU_MODE_PINNED;
        InstanceStore.save(ctx, inst);
        GuestFsSync.syncRuntimeConfig(ctx, inst);
        AppLogStore.append(inst.id, AppLogStore.CAT_EVENT, "gpu", "Pinned guest GPU driver " + out);
    }

    private static void hostChanged(Context ctx, String event) {
        TurnipStore.clearHostCrashedOnLoad(ctx);
        WaylandServer.clearCachedGpuFlags();
        AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", event);
    }

    private static void globalGuestChanged(Context ctx, String event) {
        GuestFsSync.syncAllInstalled(ctx);
        AppLogStore.append("", AppLogStore.CAT_EVENT, "gpu", event);
    }

    /* ======================== LOCAL IMPORT ======================== */

    /**
     * Imports an Android Vulkan driver ({@code .so}, or a ZIP holding one) as the host driver. A Linux driver
     * fails with {@link WrongAbiException}.
     */
    public static void importHost(Context ctx, InputStream in, String name, HttpClient.CancelToken cancel)
            throws IOException {
        requireArm64();
        File work = workDir(ctx);
        try {
            File so = new File(work, "driver.so");
            String entryName = copyDriverSo(in, name, so);
            Elf64InspectLogic.Report report = Elf64InspectLogic.inspect(so);
            validateHost(report);
            String kind = TurnipLogic.inferKindFromFileName(report.soname + " " + entryName);
            File pkg = new File(work, LOCAL_HOST_NAME);
            File lib = new File(pkg, "lib/" + TurnipLogic.libName(kind));
            moveInto(so, lib);
            String out = SharedNixStore.addToStore(ctx, pkg, HOST_ROOT, cancel);
            hostChanged(ctx, "Imported host GPU driver " + out);
        } finally {
            PosixFs.deleteRecursive(work);
        }
    }

    /**
     * Imports a Linux Vulkan driver ({@code .so}, or a ZIP holding one) as a guest driver: the global default,
     * or pinned to {@code pinTo}. Its RUNPATH is pointed at the nix-ld libraries. An Android driver fails with
     * {@link WrongAbiException}.
     */
    public static void importGuest(Context ctx, InputStream in, String name, Instance pinTo,
                                   HttpClient.CancelToken cancel) throws IOException {
        requireArm64();
        File work = workDir(ctx);
        try {
            File pkg = new File(work, LOCAL_GUEST_NAME);
            File so = new File(work, "driver.so");
            String entryName = copyDriverSo(in, name, so);
            Elf64InspectLogic.Report report = Elf64InspectLogic.inspect(so);
            if (report.validElf64 && report.abiKind == Elf64InspectLogic.AbiKind.HOST_BIONIC) {
                throw new WrongAbiException(Elf64InspectLogic.AbiKind.HOST_BIONIC, I18n.t(S.turnip_elf_guest_got_android));
            }
            Elf64InspectLogic.ValidationResult pre = Elf64InspectLogic.validateLocalGuestBeforePatchelf(report);
            if (!pre.ok) throw new IOException(I18n.t(S.turnip_elf_guest_invalid, pre.summary()));
            if (pre.needsPatchelf) {
                patchelf(ctx, work, so.getName(), pre.needsSpirvToolsReplace, cancel);
                report = Elf64InspectLogic.inspect(so);
            }
            Elf64InspectLogic.ValidationResult post = Elf64InspectLogic.validateStrictGuest(report);
            if (!post.ok) throw new IOException(I18n.t(S.turnip_elf_guest_invalid, post.summary()));
            String kind = TurnipLogic.inferKindFromFileName(report.soname + " " + entryName);
            String libName = TurnipLogic.libName(kind);
            moveInto(so, new File(pkg, "lib/" + libName));
            File icd = new File(pkg, ICD_DIR + "/" + TurnipLogic.icdFileName(kind));
            writeFile(icd, "{\"file_format_version\":\"1.0.1\",\"ICD\":{\"library_path\":\"../../../lib/" + libName
                + "\",\"api_version\":\"" + LOCAL_ICD_API_VERSION + "\"}}\n");
            if (pinTo != null) {
                String out = SharedNixStore.addToStore(ctx, pkg, instanceGuestRoot(pinTo), cancel);
                pinned(ctx, pinTo, out);
            } else {
                String out = SharedNixStore.addToStore(ctx, pkg, GUEST_ROOT, cancel);
                globalGuestChanged(ctx, "Imported global guest GPU driver " + out);
            }
        } finally {
            PosixFs.deleteRecursive(work);
        }
    }

    private static void validateHost(Elf64InspectLogic.Report report) throws IOException {
        if (report.validElf64 && report.abiKind == Elf64InspectLogic.AbiKind.GUEST_GLIBC) {
            throw new WrongAbiException(Elf64InspectLogic.AbiKind.GUEST_GLIBC, I18n.t(S.turnip_elf_host_got_linux));
        }
        Elf64InspectLogic.ValidationResult vr = Elf64InspectLogic.validateStrictHost(report, Build.VERSION.SDK_INT);
        if (!vr.ok) throw new IOException(vr.summary());
        long pageSize = Os.sysconf(OsConstants._SC_PAGESIZE);
        if (pageSize > Elf64InspectLogic.MIN_PT_LOAD_ALIGN) {
            for (Elf64InspectLogic.PtLoadSegment seg : report.ptLoads) {
                if (!seg.isAligned(pageSize)) {
                    throw new IOException(I18n.t(S.turnip_elf_page_align, seg.align / 1024L, pageSize / 1024L));
                }
            }
        }
    }

    /** Runs {@code patchelf-driver.sh} on {@code work/<so>} in the Nix runner. */
    private static void patchelf(Context ctx, File work, String so, boolean replaceSpirvTools,
                                 HttpClient.CancelToken cancel) throws IOException {
        Instance runner = SharedNixStore.nixRunner(ctx);
        File rootfs = runner.rootfsDir();
        String rootPrefix = rootfs.getCanonicalPath() + File.separator;
        String mount = "/tmp/.oronix-patchelf-" + Os.getpid() + "-" + PosixFs.TMP_SEQ.incrementAndGet();
        File mountPoint = new File(rootfs, mount.substring(1));
        if (!PosixFs.ensureSafeSubdir(new File(rootfs, "tmp"), rootPrefix, 01777)
                || !PosixFs.ensureSafeSubdir(mountPoint, rootPrefix, 0700)) {
            throw new IOException("Cannot prepare " + mount);
        }
        try {
            List<String> args = new ArrayList<>(4);
            args.add(mount + "/" + so);
            args.add(Elf64InspectLogic.CANONICAL_GUEST_RUNPATH);
            if (replaceSpirvTools) {
                args.add(Elf64InspectLogic.RAW_SPIRV_TOOLS_NEEDED);
                args.add(Elf64InspectLogic.SHARED_SPIRV_TOOLS_NEEDED);
            }
            GuestCommandRunner.runGuestCmdChecked(ctx, rootfs, "", GuestScriptAssets.buildExecCmd("patchelf-driver.sh", args),
                new String[] { work.getAbsolutePath() + ":" + mount }, cancel, null);
        } finally {
            mountPoint.delete();
        }
    }

    /**
     * Copies the driver library from {@code in} (a {@code .so}, or a ZIP holding one) to {@code dst} and returns
     * the name it had.
     */
    private static String copyDriverSo(InputStream in, String name, File dst) throws IOException {
        PushbackInputStream pb = new PushbackInputStream(in, 4);
        byte[] magic = new byte[4];
        int got = 0;
        while (got < 4) {
            int r = pb.read(magic, got, 4 - got);
            if (r <= 0) break;
            got += r;
        }
        if (got == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
        pb.unread(magic, 0, got);
        if (!MirrorLogic.isZipHeader(magic, got)) {
            copyBounded(pb, dst);
            return name != null ? name : "";
        }
        File zip = new File(dst.getParentFile(), "driver.zip");
        copyBounded(pb, zip);
        try (ZipFile zf = new ZipFile(zip)) {
            List<String> names = new ArrayList<>();
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) names.add(en.nextElement().getName());
            String chosen = TurnipLogic.chooseTurnipZipEntry(names, "");
            ZipEntry entry = chosen != null ? zf.getEntry(chosen) : null;
            if (entry == null || entry.isDirectory()) throw new IOException(I18n.t(S.distro_err_zip_no_so));
            try (InputStream ein = zf.getInputStream(entry)) {
                copyBounded(ein, dst);
            }
            return chosen;
        } catch (ZipException e) {
            throw new IOException(I18n.t(S.distro_err_zip_invalid), e);
        } finally {
            zip.delete();
        }
    }

    private static void copyBounded(InputStream in, File dst) throws IOException {
        long total = 0;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(dst), 65536)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_DRIVER_BYTES) throw new IOException(I18n.t(S.distro_err_gpu_driver_too_large));
                out.write(buf, 0, n);
            }
        }
        if (total == 0) throw new IOException(I18n.t(S.distro_err_file_empty));
    }

    private static void moveInto(File src, File dst) throws IOException {
        File parent = dst.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException(I18n.t(S.distro_err_create_dir, parent));
        if (!src.renameTo(dst)) throw new IOException(I18n.t(S.distro_err_write_driver, dst.getName()));
    }

    private static void writeFile(File dst, String content) throws IOException {
        File parent = dst.getParentFile();
        if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException(I18n.t(S.distro_err_create_dir, parent));
        try (FileOutputStream out = new FileOutputStream(dst)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static File workDir(Context ctx) throws IOException {
        File dir = new File(ctx.getApplicationContext().getCacheDir(),
            "gpu-import-" + System.nanoTime() + "-" + PosixFs.TMP_SEQ.incrementAndGet());
        if (!PosixFs.ensurePrivateDirNoFollow(dir, 0700)) throw new IOException(I18n.t(S.distro_err_create_dir, dir));
        return dir;
    }

    private static void requireArm64() throws IOException {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) {
            throw new IOException(I18n.t(S.distro_err_host_turnip_abi, InstanceProvisioner.deviceAbi()));
        }
    }
}
