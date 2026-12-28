package today.honkai.oronix.platform;

import static today.honkai.oronix.platform.SessionResourceStack.hasBindGuest;
import static today.honkai.oronix.platform.SessionResourceStack.hasRuntimeBind;

import android.content.Context;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import today.honkai.oronix.GamepadServer;
import today.honkai.oronix.I18n;
import today.honkai.oronix.PtyBridge;
import today.honkai.oronix.PulseServer;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.api.ApiBridgeLogic;
import today.honkai.oronix.api.ApiHostPolicy;
import today.honkai.oronix.api.ApiServer;
import today.honkai.oronix.api.ApiToolsLogic;
import today.honkai.oronix.core.AppLogStore;
import today.honkai.oronix.core.CompanionToolsExtractor;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PosixFs;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.GuestFsSync;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;
import today.honkai.oronix.distro.SharedNixStore;
import today.honkai.oronix.platform.SessionResourceStack.Resource;
import today.honkai.oronix.portal.PortalBridge;
import today.honkai.oronix.usb.UsbServer;
import today.honkai.oronix.usb.UsbStorageLogic;
import today.honkai.oronix.usb.UsbStorageManager;
import today.honkai.oronix.usb.UsbToolsLogic;

/** Host projections, process cleanup and guest supervisors owned by one instance session. */
final class SessionSubsystems {
    static final String TAG = "Oronix";
    private static final CompanionToolsExtractor USB_TOOLS_EXTRACTOR =
        new CompanionToolsExtractor(UsbToolsLogic.EXTRACTOR_SPEC);
    private static final CompanionToolsExtractor API_TOOLS_EXTRACTOR =
        new CompanionToolsExtractor(ApiToolsLogic.EXTRACTOR_SPEC);

    private SessionSubsystems() {}

    private static final class PrivacyHostPolicy implements ApiHostPolicy {
        @Override public boolean isHostForeground() { return PrivacyController.isHostForeground(); }
        @Override public boolean isPrivacyLocked() { return PrivacyController.isLocked(); }
        @Override public void beginExternalIntentGrace() { PrivacyController.beginExternalIntentGrace(); }
    }

    static final class RuntimePaths {
        private final File base;

        RuntimePaths(Context ctx) {
            Context app = ctx.getApplicationContext();
            File root = app.getNoBackupFilesDir();
            base = root != null ? root : app.getFilesDir();
        }

        File waylandDir() { return new File(base, "wl"); }
        File waylandSocketFile() { return new File(waylandDir(), "wayland-0"); }
        File rtRootDir() { return new File(base, "rt"); }
        File vinputRootDir() { return new File(base, "in"); }
        File vusbRootDir() { return new File(base, "vusb"); }
        File vttyRootDir() { return new File(base, "vtty"); }
        File usbStorageRootDir() { return new File(base, "usb-storage"); }
        File vapiRootDir() { return new File(base, "vapi"); }

        File[] instanceRoots() {
            return new File[]{rtRootDir(), vinputRootDir(), vusbRootDir(), vttyRootDir(),
                usbStorageRootDir(), vapiRootDir()};
        }
    }

    private static boolean ensureSafeRunOronixSubdir(File rootfs, String leafName) {
        if (rootfs == null || !rootfs.isDirectory() || leafName == null || leafName.isEmpty()) return false;
        try {
            String rootPrefix = rootfs.getCanonicalPath() + File.separator;
            File runDir = new File(rootfs, "run");
            File oronixDir = new File(runDir, "oronix");
            File leafDir = new File(oronixDir, leafName);
            return PosixFs.ensureSafeSubdir(runDir, rootPrefix, 0755)
                && PosixFs.ensureSafeSubdir(oronixDir, rootPrefix, 0755)
                && PosixFs.ensureSafeSubdir(leafDir, rootPrefix, 0755);
        } catch (Throwable t) {
            Log.w(TAG, "Failed preparing /run/oronix/" + leafName + " mountpoint", t);
            return false;
        }
    }

    private static void removeEmptyRunOronixSubdir(File rootfs, String leafName) {
        if (rootfs == null || leafName == null || leafName.isEmpty()) return;
        try {
            File runDir = new File(rootfs, "run");
            if (PosixFs.isSymlink(runDir) || !runDir.isDirectory()) return;
            File oronixDir = new File(runDir, "oronix");
            if (PosixFs.isSymlink(oronixDir) || !oronixDir.isDirectory()) return;
            File leafDir = new File(oronixDir, leafName);
            if (!PosixFs.isSymlink(leafDir) && leafDir.isDirectory() && PosixFs.isDirEmpty(leafDir)) {
                leafDir.delete();
            }
        } catch (Throwable ignored) {}
    }

    private static boolean isUnixSocketPresent(File f) {
        if (f == null) return false;
        try {
            return OsConstants.S_ISSOCK(Os.lstat(f.getPath()).st_mode);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensurePrivateRuntimeDir(File dir) {
        if (dir == null || PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return;
        if (PosixFs.existsLstat(dir)) {
            PosixFs.deleteRecursive(dir);
            if (PosixFs.ensurePrivateDirNoFollow(dir, 0700)) return;
        }
        dir.mkdirs();
        try { Os.chmod(dir.getPath(), 0700); } catch (Throwable ignored) {}
    }

    static boolean canPruneWaylandDir() {
        return !WaylandServer.isRunning() && !PulseServer.isRunning();
    }

    static boolean isWaylandSocketPresent(Context ctx) {
        String path = WaylandServer.socketPath();
        return isUnixSocketPresent(path == null || path.isEmpty()
            ? new RuntimePaths(ctx).waylandSocketFile() : new File(path));
    }

    static boolean wantUsbSdlHid(Context ctx) {
        return ctx != null && PrefsStore.isUsbBridgeEnabled(ctx)
            && PrefsStore.isUsbSdlHidLibusbEnabled(ctx) && UsbServer.isRunning();
    }

    static final class WaylandRestartSnapshot {
        final long generation;
        final boolean gpu;
        final boolean sync;
        final boolean heap;

        WaylandRestartSnapshot() {
            generation = WaylandServer.startGeneration();
            gpu = WaylandServer.isGpuAvailable();
            sync = gpu && WaylandServer.needsGuestPresentSync();
            heap = gpu && WaylandServer.hasDmaheapImport();
        }
    }

    private static void syncRuntimeFlagFile(File rtDir, String name, boolean active) {
        File f = new File(rtDir, name);
        if (active) {
            try {
                PosixFs.writeTextIfChanged(f, "1\n");
            } catch (Throwable e) {
                Log.w(TAG, "Failed to write " + name + " marker in " + rtDir, e);
                AppLogStore.append("", AppLogStore.CAT_EVENT, "instance",
                    "Failed to write " + name + " marker: " + e.getMessage());
            }
        } else if (f.exists()) {
            f.delete();
        }
    }

    private static void syncDmabufMarker(File rtDir, boolean gpuAvailable,
                                         boolean needsGuestSync, boolean hasDmaheapImport) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_MARKER, gpuAvailable);
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_NOSYNC_MARKER, gpuAvailable && needsGuestSync);
        syncRuntimeFlagFile(rtDir, GuestConfigLogic.WL_DMABUF_HEAP_MARKER, gpuAvailable && hasDmaheapImport);
    }

    private static void syncVgbmWrapper(File rtDir, boolean active) {
        if (rtDir == null || !rtDir.isDirectory()) return;
        File binDir = new File(rtDir, "bin");
        File wrapper = new File(binDir, GuestConfigLogic.VGBM_WRAPPER_NAME);
        if (active) {
            try {
                binDir.mkdirs();
                PosixFs.writeTextIfChanged(wrapper, GuestConfigLogic.buildVgbmWrapperScript());
                Os.chmod(wrapper.getPath(), 0755);
            } catch (Throwable e) {
                Log.w(TAG, "Failed to write " + GuestConfigLogic.VGBM_WRAPPER_NAME + " wrapper in " + binDir, e);
            }
        } else if (wrapper.exists()) {
            wrapper.delete();
        }
    }

    /** Startup owns the stack until commit. Only the matching stopper can drain it afterwards. */
    static final class SessionResources implements AutoCloseable {
        private final SessionResourceStack stack = new SessionResourceStack();
        private final String id;
        private final File root;
        private final String runtimeId;
        private RuntimeDirSubsystem runtime;
        private WaylandSubsystem wayland;
        private PulseSubsystem pulse;
        private GamepadSubsystem gamepad;
        private UsbSubsystem usb;
        private UsbStorageSubsystem storage;
        private ApiSubsystem api;
        private String[] binds;
        private PortalBridge.Session portal;
        private XwaylandSupervisor xwayland;
        private VttySupervisor vtty;

        SessionResources(Instance inst, String runtimeId, AutoCloseable runtimeIdLease) {
            id = inst.id;
            root = inst.rootfsDir();
            this.runtimeId = runtimeId;
            stack.push(runtimeIdLease);
        }

        String runtimeId() { return runtimeId; }
        File rtDir() { return runtime == null ? null : runtime.dir; }
        String[] binds() { return binds; }
        boolean isUsbActive() { return usb != null; }
        boolean isApiActive() { return api != null; }
        String usbToolsDirName() { return usb == null || usb.tools == null ? null : usb.tools.getName(); }
        String apiToolsDirName() { return api == null || api.tools == null ? null : api.tools.getName(); }
        XwaylandSupervisor xwayland() { return xwayland; }
        VttySupervisor vtty() { return vtty; }
        @Override public void close() { stack.close(); }

        void open(Context ctx, Instance inst,
                  Supplier<Set<String>> activeUsbToolsDirs,
                  Supplier<Set<String>> activeApiToolsDirs) {
            if (!root.isDirectory()) throw new IllegalStateException(I18n.t(S.svc_err_root_missing));
            GuestFsSync.syncRuntimeConfig(ctx, inst);
            String[] userBinds = inst.effectiveBinds(ctx);
            RuntimePaths paths = new RuntimePaths(ctx);
            if (!hasRuntimeBind(userBinds)) {
                runtime = stack.push(new RuntimeDirSubsystem(paths.rtRootDir()));
                runtime.prepare();
            }
            wayland = stack.openOptional(() -> new WaylandSubsystem().open(ctx, paths));
            if (wayland != null) pulse = stack.openOptional(() -> new PulseSubsystem(paths.waylandDir()).open());
            gamepad = stack.openOptional(() -> new GamepadSubsystem().open(ctx, paths));
            // USB borrows Gamepad's udev-data and sys-dev-char. Unregister USB before deleting either.
            stack.pushCleanup(() -> removeEmptyRunOronixSubdir(root, "usb-tools"));
            stack.pushCleanup(() -> removeEmptyRunOronixSubdir(root, "vtty"));
            boolean effectiveUsb = UsbToolsLogic.isUsbEffectivelyEnabled(
                PrefsStore.isUsbBridgeEnabled(ctx), inst.usbBridgeEnabled);
            if (effectiveUsb) {
                usb = stack.openOptional(() -> new UsbSubsystem().open(ctx, paths));
                if (usb != null) usb.prepareTools(ctx, paths, activeUsbToolsDirs);
            }
            if (UsbStorageLogic.shouldBindUsbStorage(effectiveUsb, PrefsStore.isUsbStorageMountEnabled(ctx),
                    UsbStorageManager.hasStoragePermission(ctx)) && UsbStorageLogic.canAutoBindUsbStorage(userBinds)) {
                storage = stack.openOptional(() -> new UsbStorageSubsystem().open(ctx, paths));
            }
            stack.pushCleanup(() -> removeEmptyRunOronixSubdir(root, "api-tools"));
            if (ApiToolsLogic.isApiEffectivelyEnabled(PrefsStore.isApiBridgeEnabled(ctx), inst.apiBridgeEnabled)) {
                api = stack.openOptional(() -> new ApiSubsystem().open(ctx, paths));
                if (api != null) api.prepareTools(ctx, activeApiToolsDirs);
            }
            if (runtime != null) runtime.syncMarkers(ctx);
            if (usbToolsDirName() == null) removeEmptyRunOronixSubdir(root, "usb-tools");
            if (usb == null || !usb.hasVtty()) removeEmptyRunOronixSubdir(root, "vtty");
            if (apiToolsDirName() == null) removeEmptyRunOronixSubdir(root, "api-tools");

            List<String> sysBinds = new ArrayList<>();
            sysBinds.add(SharedNixStore.sharedNixBindSpec(ctx, root));
            sysBinds.add(InstanceProvisioner.sharedSshBindSpec(ctx, inst));
            stack.collectBinds(sysBinds);
            binds = GuestConfigLogic.mergeBinds(sysBinds, userBinds);
            stack.pushCleanup(this::killRemainingProcesses);
            if (runtime != null && hasRuntimeBind(binds)) openDaemons(ctx, inst);
        }

        private void openDaemons(Context ctx, Instance inst) {
            String janux = ctx.getApplicationInfo().nativeLibraryDir + "/libjanux.so";
            portal = PortalBridge.start(ctx, inst, janux, rtDir(), binds);
            if (portal != null) stack.pushCleanup(portal::close);
            if (wayland != null) {
                xwayland = new XwaylandSupervisor(ctx, id, root, inst.shell, inst.fakeRoot,
                    inst.effectiveUsername(), janux, rtDir(), binds);
                stack.pushCleanup(xwayland::close);
            }
            if (usb != null && usb.hasVtty() && hasBindGuest(binds, UsbToolsLogic.GUEST_TOOLS_DIR)
                    && hasBindGuest(binds, UsbToolsLogic.GUEST_VTTY_DIR)) {
                vtty = new VttySupervisor(ctx, id, root, inst.shell, janux, usb.vttyDir, binds);
                stack.pushCleanup(vtty::close);
            }
        }

        private void killRemainingProcesses() {
            int orphans = PtyBridge.killInstanceProcesses(
                root.getPath(), runtime == null ? null : rtDir().getAbsolutePath());
            if (orphans > 0) {
                Log.i(TAG, "Killed " + orphans + " orphan process(es) for " + id);
                AppLogStore.append(id, AppLogStore.CAT_EVENT, "instance",
                    "Cleaned up " + orphans + " orphan process(es)");
            }
        }

        private File freshDir(File parent) {
            File dir = new File(parent, runtimeId());
            stack.pushCleanup(() -> PosixFs.deleteRecursive(dir));
            resetDir(dir);
            return dir;
        }

        private void resetDir(File dir) {
            ensurePrivateRuntimeDir(dir.getParentFile());
            PosixFs.deleteRecursive(dir);
            ensurePrivateRuntimeDir(dir);
        }

        private void addMount(List<String> out, String name, String spec) {
            if (spec != null && ensureSafeRunOronixSubdir(root, name)) out.add(spec);
        }

        private final class RuntimeDirSubsystem implements Resource {
            final File dir;

            RuntimeDirSubsystem(File parent) { dir = new File(parent, runtimeId()); }

            void prepare() {
                ensurePrivateRuntimeDir(dir.getParentFile());
                ensurePrivateRuntimeDir(dir);
                XwaylandSupervisor.cleanRuntimeFiles(dir);
                new File(dir, "oronix-wm.sock").delete();
                PosixFs.deleteRecursive(new File(dir, ".sysv"));
                PosixFs.deleteRecursive(new File(dir, "dnd"));
            }

            void syncMarkers(Context ctx) {
                if (wayland != null) wayland.syncGpuMarkers(dir);
                else syncDmabufMarker(dir, false, false, false);
                syncVgbmWrapper(dir, wayland != null);
                syncUsbSdlHidMarker(usb != null && wantUsbSdlHid(ctx));
            }

            @Override public void contributeBinds(List<String> out) {
                new File(root, "run/user/0").mkdirs();
                out.add(dir + ":/run/user/0");
            }

            // This private tree owns every marker and socket. Never descend into a replaced symlink.
            @Override public void close() { PosixFs.deleteRecursive(dir); }
        }

        private final class WaylandSubsystem implements Resource {
            private File socket;
            private String nativeLibDir;

            WaylandSubsystem open(Context ctx, RuntimePaths paths) {
                socket = paths.waylandSocketFile();
                nativeLibDir = ctx.getApplicationInfo().nativeLibraryDir;
                ensurePrivateRuntimeDir(socket.getParentFile());
                return WaylandServer.acquire(id, ctx, socket.getAbsolutePath()) ? this : null;
            }

            @Override public void contributeBinds(List<String> out) {
                if (runtime != null) out.add(socket + ":/run/user/0/wayland-0");
                File zink = new File(nativeLibDir, "libzinkkopper.so");
                File vgbm = new File(nativeLibDir, "libvgbm.so");
                if (zink.isFile()) out.add(zink.getAbsolutePath() + ":" + GuestConfigLogic.ZINK_SHIM_GUEST);
                if (vgbm.isFile()) out.add(vgbm.getAbsolutePath() + ":" + GuestConfigLogic.VGBM_SHIM_GUEST);
            }

            void syncGpuMarkers(File dir) {
                boolean gpu = WaylandServer.isGpuAvailable();
                syncDmabufMarker(dir, gpu, gpu && WaylandServer.needsGuestPresentSync(),
                    gpu && WaylandServer.hasDmaheapImport());
            }

            void ensureHealthy(Context ctx, String instanceId, File dir) {
                boolean restarted = (!WaylandServer.isRunning() || !isWaylandSocketPresent(ctx))
                    && WaylandServer.restartIfUnhealthy(ctx, instanceId);
                if (dir == null) return;
                boolean missing = WaylandServer.isGpuAvailable()
                    && (!new File(dir, GuestConfigLogic.WL_DMABUF_MARKER).isFile()
                        || (WaylandServer.needsGuestPresentSync()
                            && !new File(dir, GuestConfigLogic.WL_DMABUF_NOSYNC_MARKER).isFile())
                        || (WaylandServer.hasDmaheapImport()
                            && !new File(dir, GuestConfigLogic.WL_DMABUF_HEAP_MARKER).isFile()));
                if (restarted || missing) syncGpuMarkers(dir);
                if (!new File(new File(dir, "bin"), GuestConfigLogic.VGBM_WRAPPER_NAME).isFile()) {
                    syncVgbmWrapper(dir, true);
                }
            }

            @Override public void close() { WaylandServer.release(id); }
        }

        private final class PulseSubsystem implements Resource {
            private final File wlDir;
            PulseSubsystem(File wlDir) { this.wlDir = wlDir; }
            PulseSubsystem open() { return PulseServer.acquire(id, wlDir) > 0 ? this : null; }
            @Override public void contributeBinds(List<String> out) {
                if (runtime != null) out.add(new File(wlDir, PulseServer.COOKIE_NAME)
                    + ":/run/user/0/" + PulseServer.COOKIE_NAME);
            }
            @Override public void close() { PulseServer.release(id); }
        }

        private final class GamepadSubsystem implements Resource {
            private File dir;

            GamepadSubsystem open(Context ctx, RuntimePaths paths) {
                if (!GamepadServer.acquire(id, ctx)) return null;
                stack.pushCleanup(() -> GamepadServer.release(id));
                dir = freshDir(paths.vinputRootDir());
                new File(root, "run/udev/data").mkdirs();
                return GamepadServer.registerInstance(ctx, id, dir) ? this : null;
            }

            File udevDataDir() { return new File(dir, "udev-data"); }
            File sysDevCharDir() { return new File(dir, "sys-dev-char"); }

            @Override public void contributeBinds(List<String> out) {
                out.add(new File(dir, "dev") + ":/dev/input");
                out.add(new File(dir, "sys-class-input") + ":/sys/class/input");
                out.add(new File(dir, "sys-dev-input") + ":/sys/devices/virtual/input");
                out.add(sysDevCharDir() + ":/sys/dev/char");
                out.add(udevDataDir() + ":/run/udev/data");
            }

            @Override public void close() { GamepadServer.unregisterInstance(id); }
        }

        private final class UsbSubsystem implements Resource {
            private File dir;
            private File tools;
            private File vttyDir;

            UsbSubsystem open(Context ctx, RuntimePaths paths) {
                stack.pushCleanup(() -> PosixFs.deleteRecursive(vttyDir));
                dir = freshDir(paths.vusbRootDir());
                File udev = gamepad != null ? gamepad.udevDataDir() : new File(dir, "udev-data");
                File chars = gamepad != null ? gamepad.sysDevCharDir() : new File(dir, "sys-dev-char");
                return UsbServer.registerInstance(ctx, id, dir, udev, chars) ? this : null;
            }

            void prepareTools(Context ctx, RuntimePaths paths, Supplier<Set<String>> activeUsbToolsDirs) {
                tools = USB_TOOLS_EXTRACTOR.extractOrReuse(ctx, "", UsbToolsLogic.APPLET_LINK_LIST,
                    activeUsbToolsDirs.get());
                if (UsbToolsLogic.shouldStartVtty(true, tools != null, runtime != null)) {
                    vttyDir = new File(paths.vttyRootDir(), runtimeId());
                    resetDir(vttyDir);
                }
            }

            boolean hasVtty() { return vttyDir != null; }

            @Override public void contributeBinds(List<String> out) {
                new File(root, "dev/bus/usb").mkdirs();
                new File(root, "sys/bus/usb/devices").mkdirs();
                out.add(new File(dir, "dev") + ":/dev/bus/usb");
                out.add(new File(dir, "sys-dev-usb") + ":/sys/devices/virtual/usb");
                out.add(new File(dir, "sys-usb-devices") + ":/sys/bus/usb/devices");
                if (runtime != null) out.add(new File(dir, "ctl") + ":/run/user/0/usb.sock");
                if (gamepad == null) {
                    new File(root, "run/udev/data").mkdirs();
                    out.add(new File(dir, "sys-dev-char") + ":/sys/dev/char");
                    out.add(new File(dir, "udev-data") + ":/run/udev/data");
                }
                if (tools != null) addMount(out, "usb-tools", UsbToolsLogic.buildUsbToolsBindSpec(tools.getPath()));
                if (hasVtty()) addMount(out, "vtty", UsbToolsLogic.buildVttyBindSpec(vttyDir.getPath()));
            }

            @Override public void close() { UsbServer.unregisterInstance(id); }
        }

        private final class UsbStorageSubsystem implements Resource {
            private File dir;

            UsbStorageSubsystem open(Context ctx, RuntimePaths paths) {
                dir = freshDir(paths.usbStorageRootDir());
                return UsbStorageManager.registerInstance(ctx, id, dir) ? this : null;
            }

            @Override public void contributeBinds(List<String> out) {
                new File(root, "mnt/usb").mkdirs();
                new File(root, "mnt/.android-storage").mkdirs();
                out.add(UsbStorageLogic.HOST_STORAGE_ROOT + ":" + UsbStorageLogic.GUEST_STORAGE_BACKING_DIR);
                out.add(dir + ":" + UsbStorageLogic.GUEST_MOUNT_DIR);
            }

            @Override public void close() { UsbStorageManager.unregisterInstance(id); }
        }

        private final class ApiSubsystem implements Resource {
            private File dir;
            private File tools;

            ApiSubsystem open(Context ctx, RuntimePaths paths) {
                dir = freshDir(paths.vapiRootDir());
                return ApiServer.registerInstance(ctx, id, dir, new PrivacyHostPolicy()) ? this : null;
            }

            void prepareTools(Context ctx, Supplier<Set<String>> activeApiToolsDirs) {
                boolean compat = PrefsStore.isApiTermuxCompatEnabled(ctx);
                tools = API_TOOLS_EXTRACTOR.extractOrReuse(ctx, ApiToolsLogic.cacheSuffix(compat),
                    ApiToolsLogic.plannedSymlinks(compat),
                    activeApiToolsDirs.get());
            }

            @Override public void contributeBinds(List<String> out) {
                if (runtime != null) out.add(new File(dir, "ctl") + ":" + ApiBridgeLogic.DEFAULT_GUEST_SOCK);
                if (tools != null) addMount(out, "api-tools", ApiToolsLogic.buildApiToolsBindSpec(tools.getPath()));
            }

            @Override public void close() { ApiServer.unregisterInstance(id); }
        }

        void syncUsbSdlHidMarker(boolean enabled) {
            if (runtime != null && rtDir().isDirectory()) {
                syncRuntimeFlagFile(rtDir(), GuestConfigLogic.USB_SDL_HID_MARKER, enabled && usb != null);
            }
        }

        void ensureRuntimeHealthy(Context ctx, long xwlTimeoutMs) {
            File dir = rtDir();
            if (dir != null) {
                if (!dir.isDirectory() || PosixFs.isSymlink(dir)) {
                    Log.w(TAG, "Runtime dir missing on host for " + id + " (" + dir + "); recreating");
                    AppLogStore.append(id, AppLogStore.CAT_EVENT, "instance",
                        "Runtime dir missing on host; recreating");
                    ensurePrivateRuntimeDir(dir);
                    runtime.syncMarkers(ctx);
                } else {
                    try { Os.chmod(dir.getPath(), 0700); } catch (Throwable ignored) {}
                    boolean want = usb != null && wantUsbSdlHid(ctx);
                    if (want != new File(dir, GuestConfigLogic.USB_SDL_HID_MARKER).isFile()) syncUsbSdlHidMarker(want);
                }
            }
            if (wayland != null) wayland.ensureHealthy(ctx, id, dir);
            if (xwlTimeoutMs >= 0L && xwayland != null) xwayland.ensureReady(xwlTimeoutMs);
        }

        DiagnosticsLogic.RuntimeProbe probeRuntime() {
            File dir = rtDir();
            if (dir == null) {
                return new DiagnosticsLogic.RuntimeProbe(false, false, false, false, false, false, false, false);
            }
            boolean exists = dir.isDirectory() && !PosixFs.isSymlink(dir);
            return new DiagnosticsLogic.RuntimeProbe(true, exists,
                xwayland != null && xwayland.display() != null,
                exists && new File(dir, XwaylandSupervisor.XWL_DISPLAY_FILE).isFile(),
                portal != null && portal.isReady(), exists && isUnixSocketPresent(new File(dir, "bus")),
                wayland != null && WaylandServer.isGpuAvailable(),
                exists && new File(dir, GuestConfigLogic.WL_DMABUF_MARKER).isFile());
        }

        void onBeforeWaylandRestart() {
            if (xwayland != null) xwayland.markUserStoppedBeforeWaylandRestart();
        }

        boolean prepareWaylandRestart(WaylandRestartSnapshot snap) {
            if (runtime != null) {
                ensurePrivateRuntimeDir(rtDir());
                syncDmabufMarker(rtDir(), wayland != null && snap.gpu, snap.sync, snap.heap);
                syncVgbmWrapper(rtDir(), wayland != null);
            }
            if (xwayland == null) return false;
            xwayland.markUserStoppedForRestart(snap.generation);
            return true;
        }

        boolean startAndCommit(Context ctx, String label, Object commitLock, BooleanSupplier commitUnderLock) {
            boolean vttyOk = vtty != null && vtty.startAndAwait(1000L);
            boolean xwlOk = xwayland != null && xwayland.startAndAwait(1500);
            boolean portalOk = portal != null && portal.awaitReady(1000);
            long vttyStopGen;
            boolean usbDisabledDuringStart, apiDisabledDuringStart;
            synchronized (commitLock) {
                usbDisabledDuringStart = (usb != null || storage != null) && !PrefsStore.isUsbBridgeEnabled(ctx);
                apiDisabledDuringStart = api != null && !PrefsStore.isApiBridgeEnabled(ctx);
                vttyStopGen = usbDisabledDuringStart && vtty != null ? vtty.markStopping() : 0L;
                if (!commitUnderLock.getAsBoolean()) return false;
            }
            // Ownership has transferred. Follow-up policy or logging errors cannot roll it back.
            try {
                if (usbDisabledDuringStart) {
                    if (storage != null && !PrefsStore.isUsbBridgeEnabled(ctx)) {
                        UsbStorageManager.disconnectAllSessions();
                    }
                    if (vtty != null) {
                        vtty.stopIfGeneration(vttyStopGen);
                        vttyOk = false;
                    }
                    syncUsbSdlHidMarker(false);
                }
                if (apiDisabledDuringStart && !PrefsStore.isApiBridgeEnabled(ctx)) {
                    ApiServer.disconnectAllSessions();
                }
                String xwlDisp = xwayland != null ? xwayland.display() : null;
                Log.i(TAG, "Started instance " + id + " wl=" + (wayland != null) + " pa=" + (pulse != null)
                    + " gp=" + (gamepad != null) + " usb=" + (usb != null)
                    + " usbTools=" + (usbToolsDirName() != null) + " vtty=" + vttyOk
                    + " usbStor=" + (storage != null)
                    + " api=" + (api != null) + " apiTools=" + (apiToolsDirName() != null)
                    + " portal=" + portalOk + " xwl=" + xwlOk
                    + (xwlOk && xwlDisp != null ? "(" + xwlDisp + ")" : ""));
                AppLogStore.append(id, AppLogStore.CAT_EVENT, "instance",
                    "Instance started · " + label + " (" + (wayland != null ? "Wayland ready" : "no Wayland")
                    + (pulse != null ? " · Audio ready" : "") + (gamepad != null ? " · Gamepad ready" : "")
                    + (usb != null ? " · USB ready" : "")
                    + (vttyOk ? " · vTTY ready" : "")
                    + (storage != null ? " · USB-Storage ready" : "")
                    + (api != null ? " · API ready" : "")
                    + (portalOk ? " · Portal ready" : "")
                    + (xwlOk && xwlDisp != null ? " · Xwayland " + xwlDisp : "") + ")");
            } catch (Throwable t) {
                Log.e(TAG, "Failed to finalize instance " + id, t);
            }
            return true;
        }
    }
}
