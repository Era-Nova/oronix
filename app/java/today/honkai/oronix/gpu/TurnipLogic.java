package today.honkai.oronix.gpu;

import java.util.List;
import java.util.Locale;
import today.honkai.oronix.I18n;
import today.honkai.oronix.S;
import today.honkai.oronix.core.MirrorLogic;

/**
 * GPU state and badge classification, host backend decoding, and driver file naming. The channel's
 * {@code gpu.json} lives in {@link GpuCatalogLogic}; ELF64 validation in {@link Elf64InspectLogic}.
 */
public final class TurnipLogic {
    private TurnipLogic() {}

    public static final String KIND_TURNIP = "turnip";
    public static final String KIND_PANVK = "panvk";
    public static final int WLGPU_MODE_NONE    = 0;
    public static final int WLGPU_MODE_TURNIP  = 1;
    public static final int WLGPU_MODE_PANVK   = 2;
    public static final int WLGPU_MODE_SYSVK   = 3;
    public static final int WLGPU_MODE_EXT_AHB = 4;
    public static final int WLGPU_MODE_ICD_EXT = 5;

    /* ======================== 1. GPU STATE & BADGES ======================== */

    public enum HostGpuState { MISSING, BLOCKED, READY_IDLE, ACTIVE_DMABUF, RUNTIME_FAILED }
    enum GuestTurnipSource { NONE, DRIVER, CUSTOM_ICD }
    public enum GpuState { TURNIP_ZINK, TURNIP_VULKAN, MISSING_HOST, MISSING_GUEST, HOST_FAILED, SW_SHM }
    public enum GpuBadgeTarget { HOST_DRIVER, GUEST_DRIVER }

    /** Decodes 3-bit {@code WLGPU_MODE_*} from {@code nativeGpuStatus()} bits 4..6 (compat: avail&&mode==0 -> Turnip). */
    public static String hostGpuBackendName(int gpuStatusFlags) {
        if ((gpuStatusFlags & 1) == 0) return "";
        int mode = (gpuStatusFlags >>> 4) & 7;
        switch (mode) {
            case WLGPU_MODE_PANVK: return "PanVK";
            case WLGPU_MODE_SYSVK: return "Vulkan";
            case WLGPU_MODE_EXT_AHB: return "Venus";
            case WLGPU_MODE_ICD_EXT: return "ICD";
            case WLGPU_MODE_TURNIP:
            case WLGPU_MODE_NONE:
            default:
                return "Turnip";
        }
    }

    static GpuState classifyInstanceGpu(HostGpuState host, GuestTurnipSource guest, boolean zinkEnabled) {
        HostGpuState h = host != null ? host : HostGpuState.MISSING;
        GuestTurnipSource g = guest != null ? guest : GuestTurnipSource.NONE;
        if (h == HostGpuState.BLOCKED || h == HostGpuState.RUNTIME_FAILED) return GpuState.HOST_FAILED;
        boolean hasGuest = g != GuestTurnipSource.NONE;
        if (h == HostGpuState.MISSING) return hasGuest ? GpuState.MISSING_HOST : GpuState.SW_SHM;
        if (!hasGuest) return GpuState.MISSING_GUEST;
        return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
    }

    static GpuState classifyGlobalGpu(HostGpuState host, boolean hasGlobalCustomIcd,
                                      boolean anyInstanceTurnipReady, boolean zinkEnabled) {
        HostGpuState h = host != null ? host : HostGpuState.MISSING;
        if (h == HostGpuState.BLOCKED || h == HostGpuState.RUNTIME_FAILED) return GpuState.HOST_FAILED;
        boolean hasAnyGuest = hasGlobalCustomIcd || anyInstanceTurnipReady;
        if (h == HostGpuState.MISSING) return hasAnyGuest ? GpuState.MISSING_HOST : GpuState.SW_SHM;
        if (!hasAnyGuest) return GpuState.MISSING_GUEST;
        return zinkEnabled ? GpuState.TURNIP_ZINK : GpuState.TURNIP_VULKAN;
    }

    public static String kindShortName(String kind) {
        if (KIND_PANVK.equalsIgnoreCase(nn(kind))) return "PanVK";
        if ("vulkan".equalsIgnoreCase(nn(kind))) return "Vulkan";
        return "Turnip";
    }

    public static String gpuBadgeLabel(GpuState state, String kind) {
        if (state == null) return "wl_shm";
        String drv = kindShortName(kind);
        switch (state) {
            case TURNIP_ZINK: return drv + " + Zink";
            case TURNIP_VULKAN: return drv;
            case MISSING_HOST: return I18n.t(S.gpu_badge_missing_host);
            case MISSING_GUEST: return I18n.t(S.gpu_badge_missing_guest);
            case HOST_FAILED: return I18n.t(S.gpu_badge_host_failed);
            case SW_SHM:
            default: return "wl_shm";
        }
    }

    public static String globalGpuBannerLabel(GpuState state, boolean hostActiveDmabuf,
                                              String activeHostShortLabel, String kind) {
        if (hostActiveDmabuf && (state == GpuState.TURNIP_ZINK || state == GpuState.TURNIP_VULKAN)
                && activeHostShortLabel != null && !activeHostShortLabel.isEmpty()
                && !"wl_shm".equals(activeHostShortLabel)) {
            return activeHostShortLabel;
        }
        return gpuBadgeLabel(state, kind);
    }

    public static GpuBadgeTarget gpuBadgeClickTarget(GpuState state) {
        if (state == null) return GpuBadgeTarget.HOST_DRIVER;
        switch (state) {
            case MISSING_GUEST:
            case TURNIP_ZINK:
            case TURNIP_VULKAN:
                return GpuBadgeTarget.GUEST_DRIVER;
            case MISSING_HOST:
            case HOST_FAILED:
            case SW_SHM:
            default:
                return GpuBadgeTarget.HOST_DRIVER;
        }
    }

    public static boolean isGpuStateActionNeeded(GpuState state) {
        if (state == null) return false;
        switch (state) {
            case MISSING_GUEST:
            case MISSING_HOST:
            case HOST_FAILED:
            case SW_SHM:
                return true;
            case TURNIP_ZINK:
            case TURNIP_VULKAN:
            default:
                return false;
        }
    }

    /* ======================== 2. DRIVER FILE NAMES & RAW ZIP HELPERS ======================== */

    /** File name of a kind's Vulkan library, host and guest alike. */
    static String libName(String kind) {
        return KIND_PANVK.equals(kind) ? "libvulkan_panfrost.so" : "libvulkan_freedreno.so";
    }

    /** File name of a kind's guest Vulkan ICD manifest. */
    static String icdFileName(String kind) {
        return KIND_PANVK.equals(kind) ? "panfrost_icd.aarch64.json" : "freedreno_icd.aarch64.json";
    }

    static String inferKindFromFileName(String name) {
        String l = nn(name).toLowerCase(Locale.US);
        return (l.contains("panfrost") || l.contains("panvk")) ? KIND_PANVK : KIND_TURNIP;
    }

    /** Picks the Vulkan driver .so entry from a raw upstream/AdrenoTools zip archive, rejecting unsafe paths. */
    static String chooseTurnipZipEntry(List<String> entries, String metaLibraryName) {
        if (entries == null || entries.isEmpty()) return null;
        String wantBase = (metaLibraryName != null && metaLibraryName.toLowerCase(Locale.US).endsWith(".so"))
            ? MirrorLogic.baseName(metaLibraryName.replace('\\', '/')) : "";
        String byMeta = null, byExact = null, byHint = null, onlySo = null;
        int soCount = 0;
        for (String raw : entries) {
            if (raw == null || raw.isEmpty() || raw.endsWith("/") || raw.indexOf('\0') >= 0) continue;
            String norm = raw.replace('\\', '/');
            if (norm.startsWith("/") || norm.equals("..") || norm.startsWith("../")
                || norm.endsWith("/..") || norm.contains("/../")) continue;
            String base = MirrorLogic.baseName(norm);
            String bl = base.toLowerCase(Locale.US);
            if (!bl.endsWith(".so")) continue;
            soCount++;
            if (onlySo == null) onlySo = raw;
            if (!wantBase.isEmpty() && base.equals(wantBase) && byMeta == null) byMeta = raw;
            if (("libvulkan_freedreno.so".equals(bl) || "libvulkan_panfrost.so".equals(bl)) && byExact == null) {
                byExact = raw;
            }
            if ((bl.contains("freedreno") || bl.contains("panfrost") || bl.contains("turnip")
                    || bl.contains("panvk") || bl.contains("vulkan")) && byHint == null) {
                byHint = raw;
            }
        }
        if (byMeta != null) return byMeta;
        if (byExact != null) return byExact;
        if (byHint != null) return byHint;
        return soCount == 1 ? onlySo : null;
    }

    private static String nn(String s) {
        return s != null ? s : "";
    }
}
