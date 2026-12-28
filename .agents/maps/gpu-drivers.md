<!-- owns: app/jni/gpu/, app/java/today/honkai/oronix/gpu/ -->
<!-- tests: make test-jni && make test-java -->

# GPU Drivers, Vulkan Host Presenter & Guest Shims

## Driver boundaries

`app/java/today/honkai/oronix/gpu/` owns the device GPU id, driver matching, GC-root installs and driver UI. Keep it independent of `store/`. `app/jni/gpu/wlgpu.h` is the native presenter boundary. Trace guest launch through Janux, dmabuf capability publication and `app/jni/gpu/` presentation to AHardwareBuffer and ASurfaceControl.

- Native init attempts one target (`WLGPU_TARGET_CUSTOM_ICD` or `WLGPU_TARGET_SYSVK`). In Auto the installed host driver loads first, then System Vulkan. Each target keeps its own crash-on-load record; a driver that crashed on load stops loading until the user retries or reinstalls.
- The app provides mechanism only. `GpuCatalogLogic.GpuId.parse` turns `GL_RENDERER` and `Build.MANUFACTURER` into `{gpu, model, vendor}`. A driver matches when every field of one of its `match` entries holds.
- The default host driver is the first match with a host build whose entry lacks `defaultHost: false`, else System Vulkan. The default guest driver is the first match with a guest build. Guest env comes from the matched entry. The user may pick any listed driver. A GPU nothing matches gets no driver and the page shows its id.

## Probe isolation

- `TurnipStore.probeSystemVulkanGuarded()` uses the non-exported `GpuProbeService` in `:gpu_probe`. Keep the read-only SysVk query off the UI thread, outside `g_lock` and independent of `g_vk`. `GpuProbeClient` serializes requests. The probe process exits after 1.5 seconds idle without bindings.
- Run first-load preflight in `:gpu_probe`. Cache success by custom ICD SHA-256 or SysVk fingerprint. If required IPC is unavailable, skip that driver attempt without recording a crash or probing locally.
- The main process persists `PENDING` only for the actual presenter load, including after a cached preflight. A matching leftover marker records a crash on load for the next start.

## Catalog and installation

- Never bundle third-party GPU drivers. The packages channel root carries `gpu.json`: drivers in probe order with `id`, `kind` (`turnip` | `panvk`), `match` and versions whose host and guest builds are store paths named `oronix-gpu-<side>-<id>-<version>`.
- `GpuDriverStore` installs by substituting the store path and pointing a GC root at it: `gcroots/oronix/gpu/host`, `gcroots/oronix/gpu/guest` and per-instance `gcroots/oronix/<id>/gpu-guest`. An installed driver is known by driver id and version parsed from its store name. When the channel moves, `SharedNixStore.refreshChannel` re-roots each driver to the path listed for the same id and version; a version the channel dropped stays until the user takes the newest.
- Local imports check ELF64 ABI, normalize RUNPATH and 64 KB alignment via `patchelf --page-size 65536`, and join the same GC roots through `nix-store --add`.
- Preserve `guestGpuMode` values `default` (desktop default), `pinned` and `mesa` (CLI default). The newer glibc of the base opengl-driver closure and the selected guest driver closure is the glibc every installed package must reach.
- Restrict driver `env` to `TU_`, `FD_`, `IR3_`, `PAN_`, `PANVK_`, `PANFROST_`, `RADV_`, `MESA_VK_`, `MESA_SHADER_`, `ZINK_`, `DRI_` prefixes or `VK_LOADER_DEBUG`. Reject `LD_PRELOAD`, `PATH` and `ORONIX_*`. Only explicit user `customIcd` permits ungated Vulkan JSON, environment and sshd entries. Remove stale managed values.

## Guest fallback and shim ABI

- With missing, failed or disabled host acceleration fall back to `wl_shm`, llvmpipe and Lavapipe. Without hardware use `lvp_icd.aarch64.json` to avoid broken DRM-only Mesa ICDs such as powervr. Append Lavapipe for X11 because `-glamor none` lacks DRI3.
- Software-only `lvp_*`, `lvp.*` and `swrast*` ICDs cannot enable Zink, its preload shim, Electron ANGLE-Vulkan or vGBM. Keep this true across launch scripts, PTY and Janux exec.
- Both preload shims require 16 KB alignment, empty .data, no DT_NEEDED and no Android/RELR relocations.
- `libzinkkopper.so` exports only `dlsym` and `getenv`, filters `VK_KHR_display` and chains dual preloads by tail-calling RTLD_NEXT. Preserve host-probed `vkQueuePresentKHR` synchronization on Linux before 6.0.
- `libvgbm.so` is opt-in Chromium/Electron virtual DRM/GBM. Never restore it globally. Keep Node mode (`ELECTRON_RUN_AS_NODE=1`) and sibling resources inert. Use explicit virtual FD tracking, `-Wl,-Bsymbolic-functions` and zero internal JUMP_SLOT/GLOB_DAT.

## Host driver pitfalls

- Avoid PanVK semaphore import. Wait and close SurfaceFlinger release and source sync FDs outside `g_vk_lock` to avoid panvk-kbase leaks and submit stalls.
- On SysVk probe GPU-only AFBC buffers without `AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN` and retain fallback. Use `VK_ACCESS_TRANSFER_READ_BIT` as destination access on external queue acquire.
- `libhardware.so` must be 16 KB aligned with unversioned global FUNC exports `hw_get_module` and `call_once`, no VERDEF. Forward to pthread_once without threads.h to avoid NDK 30 renaming.
- For custom host ICDs importing `call_once@LIBC_R` below API 30, preload `RTLD_NOW | RTLD_GLOBAL` and pin after load. Use RTLD_LOCAL from API 30 onward. Never preload for SysVk.

## Known Debt (Do Not Imitate)

- Until global locks are replaced, keep `GUEST_GPU_LOCK`, `HOST_TURNIP_LOCK` and `HOST_SYSVK_LOCK` outside `NIX_LOCK`. Never reverse `WaylandServer.class` → `HOST_SYSVK_LOCK`. Record sanitized events outside locks without local paths.
- Markers under `/run/user/0/` currently couple host capabilities to guest launch. `wl-dmabuf` gates Zink, `PANVK_KBASE_DRI3` and managed hardware ICD pinning. `wl-dmabuf-nosync` controls present sync. `wl-dmabuf-heap` reflects `WLGPU_CAP_DMAHEAP_IMPORT` for vGBM. Coordinate publishers and readers before changing these.
- Extract policy and state ownership before growing `TurnipActivity` with more update and rollback paths.

## Verification

```bash
# Native GPU C tests (slot pool, Vulkan modes + hwstub, zinkkopper, vgbm)
make test-jni
make build/wlgpu_vk_mode_test && ./build/wlgpu_vk_mode_test
make build/zinkkopper_test && ./build/zinkkopper_test
make build/vgbm_test && ./build/vgbm_test

# Pure-JVM GPU tests + architecture boundary gate
make test-java

# Android .so binary checks (0 DT_NEEDED, 0 RELR, 0 internal JUMP_SLOT, 0 VERDEF, 16KB)
make android-bins
```

See `docs/gpu-acceleration.md`.
