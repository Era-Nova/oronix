package today.honkai.oronix.gpu;

import java.io.File;
import java.util.Arrays;
import java.util.Locale;
import today.honkai.oronix.I18n;

/** Pure-JVM unit tests for TurnipLogic: GPU state badges, host backend names, driver file names and ZIP entries. */
public final class TurnipLogicTest {
    private static int passed = 0;

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
        passed++;
    }

    public static void main(String[] args) {
        File i18nDir = new File("build/i18n-assets/i18n");
        if (i18nDir.isDirectory()) {
            I18n.initFromDirectory(i18nDir, I18n.TAG_EN, Locale.US);
        }

        testGpuBadgeClassifierMatrix();
        testGlobalGpuClassifierAndLabels();
        testGpuBadgeRoutingAndActionNeeded();
        testDriverFileNamesAndZip();

        System.out.println("TurnipLogicTest: " + passed + " checks passed");
    }

    private static void testGpuBadgeClassifierMatrix() {
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.NONE, true)
            == TurnipLogic.GpuState.SW_SHM, "no host, no guest -> SW_SHM");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.DRIVER, true)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + guest -> MISSING_HOST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.MISSING, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, true)
            == TurnipLogic.GpuState.MISSING_HOST, "missing host + custom icd -> MISSING_HOST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.BLOCKED, TurnipLogic.GuestTurnipSource.DRIVER, true)
            == TurnipLogic.GpuState.HOST_FAILED, "blocked host -> HOST_FAILED");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.RUNTIME_FAILED, TurnipLogic.GuestTurnipSource.DRIVER, true)
            == TurnipLogic.GpuState.HOST_FAILED, "runtime failed host -> HOST_FAILED");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.NONE, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "ready host + no guest -> MISSING_GUEST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.NONE, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "active host + no guest -> MISSING_GUEST");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.READY_IDLE, TurnipLogic.GuestTurnipSource.DRIVER, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "ready host + guest + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.CUSTOM_ICD, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "active host + custom icd + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyInstanceGpu(
            TurnipLogic.HostGpuState.ACTIVE_DMABUF, TurnipLogic.GuestTurnipSource.DRIVER, false)
            == TurnipLogic.GpuState.TURNIP_VULKAN, "active host + guest + no zink -> TURNIP_VULKAN");
    }

    private static void testGlobalGpuClassifierAndLabels() {
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.MISSING, false, false, true)
            == TurnipLogic.GpuState.SW_SHM, "global: neither installed -> SW_SHM");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.MISSING, false, true, true)
            == TurnipLogic.GpuState.MISSING_HOST, "global: guest only -> MISSING_HOST");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, false, false, true)
            == TurnipLogic.GpuState.MISSING_GUEST, "global: host only -> MISSING_GUEST");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, false, true, true)
            == TurnipLogic.GpuState.TURNIP_ZINK, "global: host + instance guest + zink -> TURNIP_ZINK");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.READY_IDLE, true, false, false)
            == TurnipLogic.GpuState.TURNIP_VULKAN, "global: host + global custom icd + no zink -> TURNIP_VULKAN");
        check(TurnipLogic.classifyGlobalGpu(TurnipLogic.HostGpuState.BLOCKED, false, true, true)
            == TurnipLogic.GpuState.HOST_FAILED, "global: blocked host -> HOST_FAILED");

        I18n.setLanguage("en", Locale.US);
        check("Turnip + Zink".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_ZINK, TurnipLogic.KIND_TURNIP)), "en TURNIP_ZINK");
        check("Turnip".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_VULKAN, TurnipLogic.KIND_TURNIP)), "en TURNIP_VULKAN");
        check("wl_shm".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.SW_SHM, TurnipLogic.KIND_TURNIP)), "en SW_SHM");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST, TurnipLogic.KIND_TURNIP).contains("wl_shm"), "en missing host");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST, TurnipLogic.KIND_TURNIP).contains("wl_shm"), "en missing guest");
        check(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED, TurnipLogic.KIND_TURNIP).contains("wl_shm"), "en host failed");
        check("Turnip UBWC".equals(TurnipLogic.globalGpuBannerLabel(
            TurnipLogic.GpuState.TURNIP_ZINK, true, "Turnip UBWC", TurnipLogic.KIND_TURNIP)),
            "active dmabuf banner uses UBWC detail");
        check("PanVK + Zink".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_ZINK, TurnipLogic.KIND_PANVK)),
            "PanVK + Zink badge");
        check("PanVK".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.TURNIP_VULKAN, TurnipLogic.KIND_PANVK)),
            "PanVK Vulkan-only badge");
        check("Vulkan".equals(TurnipLogic.globalGpuBannerLabel(
            TurnipLogic.GpuState.TURNIP_ZINK, true, "Vulkan", TurnipLogic.KIND_PANVK)),
            "active System Vulkan banner uses short label");
        check(TurnipLogic.globalGpuBannerLabel(
            TurnipLogic.GpuState.MISSING_GUEST, true, "Turnip UBWC", TurnipLogic.KIND_TURNIP).contains("wl_shm"),
            "active dmabuf without guest still shows missing guest");

        check("".equals(TurnipLogic.hostGpuBackendName(0)), "unavailable -> empty backend");
        check("Turnip".equals(TurnipLogic.hostGpuBackendName(1)), "legacy avail&&mode=0 -> Turnip");
        check("Turnip".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_TURNIP << 4))), "mode=1 -> Turnip");
        check("PanVK".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_PANVK << 4))), "mode=2 -> PanVK");
        check("Vulkan".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_SYSVK << 4) | 128)), "mode=3 -> Vulkan");
        check("Venus".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_EXT_AHB << 4))), "mode=4 -> Venus");
        check("ICD".equals(TurnipLogic.hostGpuBackendName(1 | (TurnipLogic.WLGPU_MODE_ICD_EXT << 4))), "mode=5 -> ICD");

        I18n.setLanguage("zh-CN", Locale.SIMPLIFIED_CHINESE);
        check("wl_shm \u00b7 \u7f3a Host".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_HOST, TurnipLogic.KIND_TURNIP)), "zh missing host");
        check("wl_shm \u00b7 \u7f3a Guest".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.MISSING_GUEST, TurnipLogic.KIND_TURNIP)), "zh missing guest");
        check("wl_shm \u00b7 \u9a71\u52a8\u5f02\u5e38".equals(TurnipLogic.gpuBadgeLabel(TurnipLogic.GpuState.HOST_FAILED, TurnipLogic.KIND_TURNIP)), "zh host failed");
        I18n.setLanguage("en", Locale.US);
    }

    private static void testGpuBadgeRoutingAndActionNeeded() {
        check(TurnipLogic.GpuState.values().length == 6, "GpuState enum has 6 states");
        check(TurnipLogic.gpuBadgeClickTarget(null) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER, "null -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.MISSING_HOST) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER,
            "MISSING_HOST -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.HOST_FAILED) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER,
            "HOST_FAILED -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.SW_SHM) == TurnipLogic.GpuBadgeTarget.HOST_DRIVER,
            "SW_SHM -> HOST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.MISSING_GUEST) == TurnipLogic.GpuBadgeTarget.GUEST_DRIVER,
            "MISSING_GUEST -> GUEST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.TURNIP_ZINK) == TurnipLogic.GpuBadgeTarget.GUEST_DRIVER,
            "TURNIP_ZINK -> GUEST_DRIVER");
        check(TurnipLogic.gpuBadgeClickTarget(TurnipLogic.GpuState.TURNIP_VULKAN) == TurnipLogic.GpuBadgeTarget.GUEST_DRIVER,
            "TURNIP_VULKAN -> GUEST_DRIVER");

        check(!TurnipLogic.isGpuStateActionNeeded(null), "null -> action not needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.MISSING_GUEST), "MISSING_GUEST -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.MISSING_HOST), "MISSING_HOST -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.HOST_FAILED), "HOST_FAILED -> action needed");
        check(TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.SW_SHM), "SW_SHM -> action needed");
        check(!TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.TURNIP_ZINK), "TURNIP_ZINK -> action not needed");
        check(!TurnipLogic.isGpuStateActionNeeded(TurnipLogic.GpuState.TURNIP_VULKAN), "TURNIP_VULKAN -> action not needed");
    }

    private static void testDriverFileNamesAndZip() {
        check("libvulkan_freedreno.so".equals(TurnipLogic.libName(TurnipLogic.KIND_TURNIP)), "turnip library name");
        check("libvulkan_panfrost.so".equals(TurnipLogic.libName(TurnipLogic.KIND_PANVK)), "panvk library name");
        check("freedreno_icd.aarch64.json".equals(TurnipLogic.icdFileName(TurnipLogic.KIND_TURNIP)), "turnip ICD name");
        check("panfrost_icd.aarch64.json".equals(TurnipLogic.icdFileName(TurnipLogic.KIND_PANVK)), "panvk ICD name");
        check(TurnipLogic.KIND_PANVK.equals(TurnipLogic.inferKindFromFileName("libvulkan_panfrost.so")),
            "infers panvk from file name");
        check(TurnipLogic.KIND_TURNIP.equals(TurnipLogic.inferKindFromFileName("libvulkan_freedreno.so")),
            "infers turnip from file name");

        check("vulkan.ad07xx.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "vulkan.ad07xx.so", "other.so"), "vulkan.ad07xx.so")),
            "prefers meta.json libraryName");
        check("libvulkan_freedreno.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "freedreno_icd.aarch64.json", "libvulkan_freedreno.so"), "")),
            "picks freedreno so");
        check("libvulkan_panfrost.so".equals(TurnipLogic.chooseTurnipZipEntry(
            Arrays.asList("meta.json", "panfrost_icd.aarch64.json", "libvulkan_panfrost.so"), "")),
            "picks panfrost so");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("../libvulkan_freedreno.so", "meta.json"), "") == null,
            "rejects zip traversal");
        check(TurnipLogic.chooseTurnipZipEntry(Arrays.asList("a.so", "b.so"), "") == null,
            "rejects ambiguous non-vulkan so pair");
    }

}
