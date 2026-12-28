package today.honkai.oronix.gpu;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Build;
import java.io.File;
import java.util.List;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.WaylandServer;
import today.honkai.oronix.core.GuestConfigLogic;
import today.honkai.oronix.core.PrefsStore;
import today.honkai.oronix.distro.Instance;
import today.honkai.oronix.distro.InstanceProvisioner;

/**
 * Host GPU loading: a host driver or System Vulkan build that crashed the app while loading is not loaded again
 * until the user retries; plus the GPU state the UI badges show.
 */
public final class TurnipStore {
    private static final String HOST_TURNIP_VERIFIED_KEY = "host_turnip_verified_out";
    private static final String HOST_SYSVK_VERIFIED_FP_KEY = "host_sysvk_verified_fp";
    /* Lock invariant: HOST_TURNIP_LOCK lives on TurnipStore and is NEVER nested inside SharedNixStore.NIX_LOCK. */
    private static final Object HOST_TURNIP_LOCK = new Object();
    private static long hostTurnipGeneration;
    /* Serializes System Vulkan probe and load records (WaylandServer.class -> HOST_SYSVK_LOCK). */
    public static final Object HOST_SYSVK_LOCK = new Object();
    private static volatile boolean sysVkOpInFlight;

    /** Only an allowed attempt has a durable main-process pending marker. */
    public static final class HostGpuAttempt {
        public final String key;
        public final String path;
        public final String event;

        private HostGpuAttempt(String key, String path, String event) {
            this.key = key;
            this.path = path;
            this.event = event;
        }

        private static HostGpuAttempt skip(String event) {
            return new HostGpuAttempt(null, null, event);
        }

        private static HostGpuAttempt failed(String operation, GpuProbeLogic.Result result) {
            return skip(operation + " failed (" + result.status + ")"
                + (result.blocksDriver() ? ", not loading it again" : ""));
        }
    }

    private TurnipStore() {}

    /* ======================== 1. HOST DRIVER ======================== */

    /** The host driver library the compositor loads, or {@code null} when none is installed. */
    public static File hostTurnipFile(Context ctx) {
        GpuDriverStore.Installed host = GpuDriverStore.host(ctx);
        return host != null ? host.file : null;
    }

    public static String activeHostDriverKind(Context ctx) {
        GpuDriverStore.Installed host = GpuDriverStore.host(ctx);
        return host != null ? host.kind : "";
    }

    /** The installed host driver when the host GPU mode uses it ({@code auto} or {@code custom}). */
    public static GpuDriverStore.Installed readActiveHostDriver(Context ctx) {
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (!GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
                && !GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode)) {
            return null;
        }
        return GpuDriverStore.host(ctx);
    }

    /** Lets the installed host driver load again after it crashed while loading. */
    public static void clearHostCrashedOnLoad(Context ctx) {
        synchronized (HOST_TURNIP_LOCK) {
            hostTurnipGeneration++;
            PrefsStore.prefs(ctx).edit()
                .remove(HOST_TURNIP_VERIFIED_KEY)
                .remove(PrefsStore.KEY_HOST_TURNIP_PENDING)
                .remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED)
                .remove(PrefsStore.KEY_HOST_TURNIP_ERR)
                .commit();
        }
    }

    private static boolean isHostTurnipVerified(Context ctx, String out) {
        return GpuProbeLogic.isPreflightCached(out, PrefsStore.prefs(ctx).getString(HOST_TURNIP_VERIFIED_KEY, ""));
    }

    private static void markHostTurnipVerified(Context ctx, String out) {
        PrefsStore.prefs(ctx).edit().putString(HOST_TURNIP_VERIFIED_KEY, out).apply();
    }

    /** Why the installed host driver is not loaded, or {@code ""}; keyed on its store path. */
    public static String hostTurnipBlockedError(Context ctx) {
        GpuDriverStore.Installed host = GpuDriverStore.host(ctx);
        if (host == null) return "";
        SharedPreferences sp = PrefsStore.prefs(ctx);
        if (host.out.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, ""))) {
            String raw = sp.getString(PrefsStore.KEY_HOST_TURNIP_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        return host.out.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_PENDING, ""))
            ? I18n.t(S.distro_turnip_blocked_crash) : "";
    }

    public static HostGpuAttempt prepareHostTurnipLoad(Context ctx) {
        SharedPreferences sp = PrefsStore.prefs(ctx);
        GpuDriverStore.Installed host;
        long generation;
        synchronized (HOST_TURNIP_LOCK) {
            host = GpuDriverStore.host(ctx);
            if (host == null) {
                if (sp.contains(PrefsStore.KEY_HOST_TURNIP_PENDING)) {
                    sp.edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING).commit();
                }
                return HostGpuAttempt.skip(null);
            }
            if (host.out.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_PENDING, ""))) {
                finishHostTurnipLoad(ctx, host.out, false, "__CRASH__");
                return HostGpuAttempt.skip("Host GPU driver crashed on last load; not loading it again");
            }
            if (host.out.equals(sp.getString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, ""))) {
                return HostGpuAttempt.skip(null);
            }
            if (isHostTurnipVerified(ctx, host.out)) return beginHostTurnipLoad(sp, host);
            generation = hostTurnipGeneration;
        }

        // Keep host file queries responsive. Discard replies after install, removal or manual reset.
        GpuProbeLogic.Result result = GpuProbeClient.preflightCustomIcd(ctx, host.file.getAbsolutePath());
        synchronized (HOST_TURNIP_LOCK) {
            if (generation != hostTurnipGeneration) {
                return HostGpuAttempt.skip("Host GPU driver changed during preflight");
            }
            if (!result.ok()) {
                if (result.blocksDriver()) finishHostTurnipLoad(ctx, host.out, false, result.error);
                return HostGpuAttempt.failed("Host GPU preflight", result);
            }
            markHostTurnipVerified(ctx, host.out);
            return beginHostTurnipLoad(sp, host);
        }
    }

    private static HostGpuAttempt beginHostTurnipLoad(SharedPreferences sp, GpuDriverStore.Installed host) {
        if (!sp.edit().putString(PrefsStore.KEY_HOST_TURNIP_PENDING, host.out).commit()) {
            sp.edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING).apply();
            return HostGpuAttempt.skip("Could not persist host GPU load marker");
        }
        return new HostGpuAttempt(host.out, host.file.getAbsolutePath(), null);
    }

    public static void finishHostTurnipLoad(Context ctx, String out, boolean loaded, String err) {
        if (out == null || out.isEmpty()) return;
        SharedPreferences.Editor ed = PrefsStore.prefs(ctx).edit().remove(PrefsStore.KEY_HOST_TURNIP_PENDING);
        if (loaded) {
            ed.remove(PrefsStore.KEY_HOST_TURNIP_BLOCKED).remove(PrefsStore.KEY_HOST_TURNIP_ERR);
        } else {
            String msg = GpuProbeLogic.loadError(err);
            ed.remove(HOST_TURNIP_VERIFIED_KEY)
                .putString(PrefsStore.KEY_HOST_TURNIP_BLOCKED, out).putString(PrefsStore.KEY_HOST_TURNIP_ERR, msg);
        }
        ed.commit();
    }

    /* ======================== 1b. SYSTEM VULKAN ======================== */

    private static String sysVkBuildPrefix() {
        String fp = Build.FINGERPRINT != null ? Build.FINGERPRINT.trim() : "unknown";
        return (fp.isEmpty() ? "unknown" : fp) + "|";
    }

    public static String extractProbeDriverVer(String probeSummary) {
        if (probeSummary == null || probeSummary.isEmpty()) return "unknown";
        for (String tok : probeSummary.trim().split("\\s+")) {
            if (tok.startsWith("drv=") && tok.length() > 4) {
                return tok.substring(4);
            }
        }
        return "unknown";
    }

    public static String sysVkFingerprint(String probeSummary) {
        return sysVkBuildPrefix() + extractProbeDriverVer(probeSummary);
    }

    /** Lets System Vulkan load again after it crashed while loading. */
    public static void clearSysVkCrashedOnLoad(Context ctx) {
        synchronized (HOST_SYSVK_LOCK) {
            sysVkOpInFlight = false;
            PrefsStore.prefs(ctx).edit()
                .remove(HOST_SYSVK_VERIFIED_FP_KEY)
                .remove(PrefsStore.KEY_HOST_SYSVK_PENDING)
                .remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP)
                .remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR)
                .commit();
        }
    }

    public static String hostSysVkBlockedError(Context ctx) {
        if (ctx == null) return "";
        SharedPreferences sp = PrefsStore.prefs(ctx);
        String prefix = sysVkBuildPrefix();
        String blockedFp = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, "");
        if (!blockedFp.isEmpty() && blockedFp.startsWith(prefix)) {
            String raw = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR, "");
            if ("__CRASH__".equals(raw)) return I18n.t(S.distro_turnip_blocked_crash);
            if ("__LOAD__".equals(raw)) return I18n.t(S.distro_turnip_load_failed);
            return raw.isEmpty() ? I18n.t(S.distro_turnip_blocked_default) : raw;
        }
        if (!sysVkOpInFlight) {
            String pending = sp.getString(PrefsStore.KEY_HOST_SYSVK_PENDING, "");
            if (!pending.isEmpty() && pending.startsWith(prefix)) {
                return I18n.t(S.distro_turnip_blocked_crash);
            }
        }
        return "";
    }

    private static boolean isHostSysVkVerified(Context ctx, String fp) {
        return GpuProbeLogic.isPreflightCached(fp, PrefsStore.prefs(ctx).getString(HOST_SYSVK_VERIFIED_FP_KEY, ""));
    }

    private static void markHostSysVkVerified(Context ctx, String fp) {
        PrefsStore.prefs(ctx).edit().putString(HOST_SYSVK_VERIFIED_FP_KEY, fp).apply();
    }

    /** Called under HOST_SYSVK_LOCK. No main-process marker is written for remote work. */
    private static GpuProbeLogic.Result probeSysVkLocked(Context ctx) {
        GpuProbeLogic.Result result = GpuProbeClient.probeSystemVulkan(ctx);
        if (result.blocksDriver()) finishHostSysVkLoad(ctx, sysVkBuildPrefix() + "probe", false, result.error);
        return result;
    }

    public static String probeSystemVulkanGuarded(Context ctx) {
        synchronized (HOST_SYSVK_LOCK) {
            boolean blocked = !hostSysVkBlockedError(ctx).isEmpty();
            return GpuProbeLogic.formatDiagnosticSummary(blocked, () -> probeSysVkLocked(ctx));
        }
    }

    /** Caller holds HOST_SYSVK_LOCK through the subsequent native load and finish. */
    public static HostGpuAttempt prepareHostSysVkLoad(Context ctx) {
        SharedPreferences sp = PrefsStore.prefs(ctx);
        String prefix = sysVkBuildPrefix();
        String pending = sp.getString(PrefsStore.KEY_HOST_SYSVK_PENDING, "");
        if (pending.startsWith(prefix)) {
            finishHostSysVkLoad(ctx, pending, false, "__CRASH__");
            return HostGpuAttempt.skip("System Vulkan crashed on last load; not loading it again");
        }
        String blocked = sp.getString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, "");
        if ((prefix + "probe").equals(blocked)) return HostGpuAttempt.skip(null);

        GpuProbeLogic.Result probe = probeSysVkLocked(ctx);
        if (!probe.ok()) return HostGpuAttempt.failed("System Vulkan probe", probe);
        // A failed load blocks that driver version. A new version on the same build can preflight.
        String fp = sysVkFingerprint(probe.summary);
        if (fp.equals(blocked)) return HostGpuAttempt.skip(null);
        if (!isHostSysVkVerified(ctx, fp)) {
            GpuProbeLogic.Result result = GpuProbeClient.preflightSystemVulkan(ctx);
            if (!result.ok()) {
                if (result.blocksDriver()) finishHostSysVkLoad(ctx, fp, false, result.error);
                return HostGpuAttempt.failed("System Vulkan preflight", result);
            }
            markHostSysVkVerified(ctx, fp);
        }
        return beginHostSysVkLoad(ctx, fp);
    }

    private static HostGpuAttempt beginHostSysVkLoad(Context ctx, String fp) {
        SharedPreferences sp = PrefsStore.prefs(ctx);
        sysVkOpInFlight = true;
        if (!sp.edit().putString(PrefsStore.KEY_HOST_SYSVK_PENDING, fp).commit()) {
            sp.edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING).apply();
            sysVkOpInFlight = false;
            return HostGpuAttempt.skip("Could not persist System Vulkan load marker");
        }
        return new HostGpuAttempt(fp, null, null);
    }

    public static void finishHostSysVkLoad(Context ctx, String fp, boolean loaded, String err) {
        synchronized (HOST_SYSVK_LOCK) {
            SharedPreferences.Editor ed = PrefsStore.prefs(ctx).edit().remove(PrefsStore.KEY_HOST_SYSVK_PENDING);
            if (loaded) {
                ed.remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP).remove(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR);
            } else {
                String normFp = (fp != null && !fp.isEmpty()) ? fp : (sysVkBuildPrefix() + "unknown");
                String msg = GpuProbeLogic.loadError(err);
                ed.remove(HOST_SYSVK_VERIFIED_FP_KEY)
                    .putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_FP, normFp)
                    .putString(PrefsStore.KEY_HOST_SYSVK_BLOCKED_ERR, msg);
            }
            ed.commit();
            sysVkOpInFlight = false;
        }
    }

    /** Cold-start safe check (no libwlbridge.so load) for Android system Vulkan availability. */
    public static boolean hasSystemVulkanFeature(Context ctx) {
        if (!"arm64-v8a".equals(InstanceProvisioner.deviceAbi())) return false;
        if (ctx != null) {
            try {
                PackageManager pm = ctx.getApplicationContext().getPackageManager();
                if (pm != null && pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)) {
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return new File("/system/lib64/libvulkan.so").isFile();
    }

    /* ======================== 2. GUEST DRIVER & GPU STATE ======================== */

    public static int countInstancesWithGuestDriver(Context ctx, List<Instance> instances) {
        int n = 0;
        for (Instance inst : instances) if (GpuDriverStore.instanceGuest(ctx, inst) != null) n++;
        return n;
    }

    /** The driver kind an instance uses: its custom ICD's, its guest driver's, else the host driver's. */
    public static String detectInstanceDriverKind(Context ctx, Instance inst) {
        String custom = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.inferKindFromFileName(custom);
        GpuDriverStore.Installed guest = GpuDriverStore.instanceGuest(ctx, inst);
        if (guest != null) return guest.kind;
        String hostKind = activeHostDriverKind(ctx);
        return !hostKind.isEmpty() ? hostKind : TurnipLogic.KIND_TURNIP;
    }

    /** The driver kind of the global default guest driver, else the host driver's, else the device's. */
    public static String detectGlobalDriverKind(Context ctx) {
        GpuDriverStore.Installed guest = GpuDriverStore.globalGuest(ctx);
        if (guest != null) return guest.kind;
        String custom = PrefsStore.getVkIcd(ctx);
        if (!custom.isEmpty()) return TurnipLogic.inferKindFromFileName(custom);
        String hostKind = activeHostDriverKind(ctx);
        if (!hostKind.isEmpty()) return hostKind;
        return GpuCatalogLogic.GpuId.MALI_GPU.equals(GpuDeviceProbe.cachedGpuId().gpu)
            ? TurnipLogic.KIND_PANVK : TurnipLogic.KIND_TURNIP;
    }

    public static TurnipLogic.HostGpuState probeHostGpuState(Context ctx) {
        String mode = PrefsStore.getHostGpuMode(ctx);
        if (GuestConfigLogic.HOST_GPU_MODE_OFF.equals(mode)) {
            return TurnipLogic.HostGpuState.MISSING;
        }
        boolean hasCustom = GpuDriverStore.host(ctx) != null;
        boolean customAllowed = GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode)
            || GuestConfigLogic.HOST_GPU_MODE_CUSTOM.equals(mode);
        boolean sysAllowed = GuestConfigLogic.HOST_GPU_MODE_SYSTEM.equals(mode)
            || GuestConfigLogic.HOST_GPU_MODE_AUTO.equals(mode);
        String customErr = customAllowed && hasCustom ? hostTurnipBlockedError(ctx) : "";
        boolean customReady = customAllowed && hasCustom && customErr.isEmpty();
        boolean customBlocked = customAllowed && hasCustom && !customErr.isEmpty();
        boolean hasSys = sysAllowed && hasSystemVulkanFeature(ctx);
        String sysErr = hasSys ? hostSysVkBlockedError(ctx) : "";
        boolean sysReady = hasSys && sysErr.isEmpty();
        boolean sysBlocked = hasSys && !sysErr.isEmpty();

        if (WaylandServer.isRunning()) {
            if (WaylandServer.isGpuAvailable()) return TurnipLogic.HostGpuState.ACTIVE_DMABUF;
            if (customBlocked || sysBlocked) return TurnipLogic.HostGpuState.BLOCKED;
            if (customReady || sysReady) return TurnipLogic.HostGpuState.RUNTIME_FAILED;
            return TurnipLogic.HostGpuState.MISSING;
        }
        if (customReady || sysReady) return TurnipLogic.HostGpuState.READY_IDLE;
        if (customBlocked || sysBlocked) return TurnipLogic.HostGpuState.BLOCKED;
        return TurnipLogic.HostGpuState.MISSING;
    }

    static TurnipLogic.GuestTurnipSource probeGuestTurnipSource(Context ctx, Instance inst) {
        String custom = (inst.vkIcd != null ? inst.vkIcd : PrefsStore.getVkIcd(ctx)).trim();
        if (!custom.isEmpty()) return TurnipLogic.GuestTurnipSource.CUSTOM_ICD;
        return GpuDriverStore.instanceGuest(ctx, inst) != null
            ? TurnipLogic.GuestTurnipSource.DRIVER : TurnipLogic.GuestTurnipSource.NONE;
    }

    public static TurnipLogic.GpuState classifyInstanceGpu(Context ctx, Instance inst) {
        return TurnipLogic.classifyInstanceGpu(probeHostGpuState(ctx), probeGuestTurnipSource(ctx, inst),
            inst.effectiveZink(ctx));
    }

    public static TurnipLogic.GpuState classifyGlobalGpu(Context ctx, List<Instance> instances) {
        boolean hasGlobalCustom = !PrefsStore.getVkIcd(ctx).isEmpty();
        boolean anyReady = false;
        for (Instance inst : instances) {
            if (probeGuestTurnipSource(ctx, inst) != TurnipLogic.GuestTurnipSource.NONE) {
                anyReady = true;
                break;
            }
        }
        return TurnipLogic.classifyGlobalGpu(probeHostGpuState(ctx), hasGlobalCustom, anyReady, PrefsStore.isZinkEnabled(ctx));
    }
}
