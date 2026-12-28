[← README](../README.md) | English | [简体中文](zh-CN/gpu-acceleration.md)

# GPU Acceleration (Qualcomm Adreno & Experimental Mali)

Oronix provides optional hardware-accelerated **Vulkan** and **OpenGL 4.6 / GLES 3.2 (Zink)** rendering without bundling any third-party GPU driver binaries inside the ~1.4 MB APK:

- **Qualcomm Adreno 6xx / 7xx / 8xx (Stable)**: Dual-side Mesa **Turnip** (`/dev/kgsl-3d0`) with UBWC compression and async `sync_fd` fences.
- **ARM Mali v6–v14 & Huawei Kirin 990 (Experimental)**: Guest **`PanVK-kbase`** (`/dev/mali0` + `/dev/dma_heap/system`) paired with Android **System Vulkan Mode 2A** (`Auto` default) or optional Host **PanVK-kbase**.
- **Other GPUs (Automatic `wl_shm` CPU Fallback)**: A GPU that no driver lists gets no driver; the GPU Drivers page shows the GPU id the app read.

> The drivers, the GPUs each one supports and their versions are listed in `gpu.nix` of [`Era-Nova/oronix-channel-packages`](https://github.com/Era-Nova/oronix-channel-packages) and reach Oronix as `gpu.json` in the packages channel.

---

## How Dual-Side Vulkan + Zink Works

On non-rooted Android, unprivileged apps cannot open `/dev/dri/renderD128`, so Oronix coordinates an Android host Vulkan presenter with an isolated Linux glibc Vulkan ICD:

| Layer | Driver | Role |
| :--- | :--- | :--- |
| **Android Host** | **Host Turnip / PanVK (Android Bionic)** or **System Vulkan (Mode 2A)** | Imports guest `dmabuf` buffers and presents them directly to Android `ASurfaceControl` (Turnip uses UBWC + async `sync_fd`; on Android 10 / API 29, `libhardware.so` also exports an unversioned `call_once` → `pthread_once` shim preloaded via `RTLD_GLOBAL` so Host ICDs built against NDK API `>= 30` can load cleanly; System Vulkan Mode 2A probes pure-GPU AFBC AHBs with automatic `CPU_READ_OFTEN` fallback + async `sync_fd`; Host PanVK uses `DRM_FORMAT_MOD_LINEAR` with lock-free `sync_file` wait shielding to avoid upstream `panvk-kbase` host FD leaks; all backends run 1×1 AHB self-tests, startup `EXPORT_SYNC_FILE` & 64×64 linear `dma_heap` import probes, and dynamic `sysconf(_SC_PAGESIZE)` 4 KB / 16 KB ELF alignment pre-checks). |
| **Linux Guest (shared `/nix`, Global Default or per-instance)** | **Guest Turnip** (`libvulkan_freedreno.so`) or **Guest PanVK-kbase** (`libvulkan_panfrost.so`) + **`libzinkkopper.so`** / opt-in **`libvgbm.so`** | Provides hardware Vulkan inside Nix instances and drives **OpenGL / GLES** through **Zink** (`libzinkkopper.so` handles Zink/Kopper EGL, `VK_KHR_display` filtering, and Linux `< 6.0` present sync via `/run/user/0/wl-dmabuf-nosync`; opt-in `libvgbm.so` adds isolated Chromium/Electron `dmabuf` compositing when `/run/user/0/wl-dmabuf-heap` is present). Guest drivers are store paths in shared `/nix`, kept by GC roots and substituted from the packages channel's binary cache. Driver env vars pass through a closed safe allowlist. Zink, `PANVK_KBASE_DRI3=1`, and Oronix-managed Guest Vulkan ICD pinning are gated on `/run/user/0/wl-dmabuf` so instances with an unavailable Host backend degrade cleanly to `wl_shm` (`llvmpipe`/`lavapipe`), while explicit user custom `vkIcd` overrides stay exported. |
| **Fallback** | **`wl_shm` CPU rendering** | Unsupported GPUs or instances without drivers configured run silently in `wl_shm` software mode with no setup required. |

---

## Step-by-Step Setup

1. **Open Unified GPU Drivers & One-Tap Setup**
   - Open **Settings → GPU Drivers** (under **Components, Drivers & Extensions** — or jump directly in one tap via the clickable GPU status badges such as `wl_shm · No Host` / `wl_shm · No Guest` / `wl_shm · Driver error` on Home cards and the Instance Detail hero, or from **Components & Extensions**).
   - **One-Tap Setup / Sync Update** (top card): Installs the default Host driver (unless `Host GPU Mode` picks System Vulkan) and the shared **Global Default Guest** driver used by every `Follow Global Default` instance, in one confirmation checklist. Local imports stay in place; custom `vkIcd`, `CLI` and `Stock Mesa` instances are not touched.
   - **How drivers are matched**: Oronix reads the GPU as `{gpu, model, vendor}` (for example `adreno 740 samsung` or `mali g76 huawei`). A driver matches when every field of one of its match entries holds. The default Host driver is the first match with a host build, unless its entry says the host build is not a default (System Vulkan is used then); the default Guest driver is the first match with a guest build. You may install any listed driver; one that does not list your GPU asks for confirmation first.

2. **Host GPU Driver Section (Android Bionic / System Vulkan)**
   - **Host GPU Mode**: `Auto` (default — loads the installed Host driver, else Android **System Vulkan Mode 2A**), `System Vulkan`, `Custom ICD`, or `Off (wl_shm)`.
   - Browse the drivers matching this GPU (or all drivers) and any listed version, or tap **Import Custom Driver** for a local Android Bionic `.so` / AdrenoTools `.zip` file (`Elf64InspectLogic` validates ARM64 Bionic ELF headers and `PT_LOAD` page alignment, and offers to redirect a Linux glibc binary to the Guest importer).

3. **Guest GPU Drivers Section (Linux glibc · shared `/nix`)**
   - **Per-instance mode**: Every `Desktop` instance follows the **Global Default Guest** driver (`CLI` instances default to **`Stock Mesa`** and can opt in anytime). Open an instance row (or **Instance Settings (`⚙`) → GPU Driver**) to switch between **`Follow Global Default`**, **`Pinned`** (an instance-specific driver version or local import), or **`Stock Mesa`** (upstream `nixpkgs` Mesa).
   - **Driver versions follow the channel**: An installed driver is known by its driver id and version. When the packages channel moves to a newer nixpkgs, Oronix points each installed driver at the store path the channel now lists for the same version. When the channel no longer lists that version, Oronix offers the newest one.
   - **glibc**: A driver is loaded into every program of the instance, so installed packages must reach the newer glibc of the base's opengl-driver and the selected guest driver; Oronix warns after installs that fall short.
   - **Local `.so`/`.zip` import**: Tap **Import Local Guest Driver** for a local Linux glibc `.so` or `.zip` (`Elf64InspectLogic` verifies the ABI — offering a redirect to Host import for an Android Bionic `.so` — and `patchelf --page-size 65536` normalizes RUNPATH and page alignment when needed); the result is added to `/nix` with `nix-store --add`.

4. **Verify with the Performance HUD (Optional)**
   - Enable **Settings → Performance HUD** (under **Components, Drivers & Extensions**, off by default, zero runtime overhead when disabled) to show a touch-passthrough capsule displaying live `Turnip` / `PanVK` / `Vulkan` (`dmabuf`) presentation and frame rate inside Linux windows.

5. **Crash-on-Load Records**
   - The custom Host driver and Android System Vulkan each keep their own record. When one crashes or fails to load, Oronix stops loading it on later starts and falls back without a crash loop. Pick another driver or tap **Retry Loading** in **Settings → GPU Drivers**.

---

## Zink & Troubleshooting

- **Zink enabled by default**: Whenever a Vulkan ICD is present, Zink accelerates OpenGL and OpenGL ES applications over Vulkan automatically. You can toggle Zink globally (**Settings → Rendering & Compatibility → Enable Zink (OpenGL / GLES)**) or per instance in **Instance Settings (`⚙`)** if a specific app has rendering glitches and needs software OpenGL.
- **Linux `< 6.0` Vulkan present sync**: On kernels lacking `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` (such as Android 10–13 / Linux 4.19–5.15), the host probes support once at compositor startup and writes `/run/user/0/wl-dmabuf-nosync` so `libzinkkopper.so` synchronizes `vkQueueWaitIdle` before `vkQueuePresentKHR` to prevent out-of-order/rolled-back frames under heavy GPU load (zero per-frame overhead on Linux `>= 6.0`; override via `ORONIX_DISABLE_PRESENT_SYNC=1` / `ORONIX_FORCE_PRESENT_SYNC=1`).
- **Automatic `libzinkkopper.so` restoration for IDE / debugger child processes (`janux`)**: Runtimes such as VS Code's Extension Host (`removeDangerousEnvVariables()`) strip `LD_PRELOAD` while preserving `WAYLAND_DISPLAY`, `MESA_LOADER_DRIVER_OVERRIDE=zink`, and `VK_DRIVER_FILES`, which otherwise causes debug-launched Flutter/OpenGL/Vulkan apps to drop out of Kopper `dmabuf` into `wl_shm` (or black-screen under Impeller). When executing a glibc dynamic ELF (`ld-linux*`) with Wayland + Zink or hardware Vulkan ICD environment variables active (ignoring software-only Lavapipe/`swrast` ICDs) and `/run/user/0/libzinkkopper.so` readable in the guest VFS, `janux` automatically restores `/run/user/0/libzinkkopper.so` in `LD_PRELOAD` (zero-syscall fast path when already present; opt out via `ORONIX_DISABLE_ZINK_SHIM=1`; never injects `libvgbm.so` or touches musl/static binaries).
- **Experimental Chromium / Electron HW Compositing (vGBM, off by default)**: Enable **Settings → Rendering & Compatibility → Chromium / Electron HW Compositing (Experimental)** to inject the isolated `libvgbm.so` virtual DRM/GBM (`dma_heap`) shim exclusively into Electron/Chromium Wayland apps (also available manually in terminals via `oronix-vgbm <app>`) when the host's linear `dma_heap` dmabuf import self-test (`/run/user/0/wl-dmabuf-heap`) passes, unlocking zero-copy `ANGLE Vulkan + zwp_linux_dmabuf_v1` compositing without polluting non-Electron processes (per-app override via `ORONIX_DISABLE_VGBM=1` / `ORONIX_ENABLE_VGBM=1`).
- **Consistent Vulkan ICD environment**: Oronix keeps `VK_DRIVER_FILES` and `VK_ICD_FILENAMES` aligned across login shells and GUI app launches when Host `dmabuf` is active (`/run/user/0/wl-dmabuf`), writing ungated `/etc/vulkan/icd.d/00-oronix-*.json`, `/etc/environment`, and `/etc/ssh/sshd_config.d/90-oronix.conf` entries **only** for explicit user custom `vkIcd` overrides (and cleaning stale managed entries so devices without an active Host backend never leak hardware ICDs into software fallback). When no hardware Guest driver is installed or an instance uses **Stock Mesa**, Oronix pins `lvp_icd.aarch64.json` automatically (bypassing broken DRM-only Mesa ICDs such as `powervr_mesa` even when `wl-dmabuf` is absent) while keeping software Lavapipe strictly isolated from Zink, `libzinkkopper.so`, Electron ANGLE-Vulkan, and `vGBM`; X11 launch paths also append `lvp_icd.aarch64.json` (`xwayland-satellite -glamor none` lacks DRI3). To force a custom local ICD JSON (including headless Vulkan compute without `wl-dmabuf`), configure **Settings → Rendering & Compatibility → Vulkan ICD JSON** (or **Instance Settings (`⚙`)**).
- **Quick checks when GPU acceleration isn't active**:
  - **HUD shows `wl_shm`**: Verify the Host backend (Turnip / PanVK / System Vulkan) and Guest driver are active, confirm neither stopped loading after a crash, and make sure `ORONIX_DISABLE_ZINK_SHIM=1` is not set (on older Oronix releases before `janux` auto-restoration, VS Code `settings.json` needed `"dart.env": { "LD_PRELOAD": "/run/user/0/libzinkkopper.so" }` for Flutter CodeLens/F5 launches). On Mali devices, `/dev/mali0` and `/dev/dma_heap/system` must be accessible by the app sandbox.
  - **App fails to render or crashes under Vulkan / Zink**: Try another driver matching your GPU in **Settings → GPU Drivers**, or temporarily disable Zink on that instance.
  - **GPU without a driver**: Stays on `wl_shm` software rendering; the GPU Drivers page shows the GPU id to report.

---

## Quick GPU Smoke Test & One-Click Diagnostics

Inside an instance with `gpu-tools` (or the **GPU Benchmark Demo** preset), run the 7-step timeout-guarded smoke test:

```bash
oronix-gpu-smoke --report
```

Or run a manual Wayland EGL/OpenGL check in any Nix instance terminal:

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

To share hardware/probe telemetry (including read-only `/dev/*` node checks and System Vulkan capabilities) when testing new Mali/SoC devices, open **Logs & Diagnostics → Upload** (one-click redacted upload to `https://oronix-doctor.honkai.today/diag`, returning a short `OX-XXXXXX` code) or **Export** a local `.txt` report. For measured Adreno 830 (`SM8750P`) results across `vkcube` and `glmark2`, see [Benchmarks](./benchmarks.md).

---

## Contributing New GPU Drivers

Drivers are listed in `gpu.nix` of [`Era-Nova/oronix-channel-packages`](https://github.com/Era-Nova/oronix-channel-packages):

- **Entry**: An `id`, a `kind` (`turnip` or `panvk`), names and a `match` table (`gpu`, `models`, `from`/`to`, `vendors`, `env`, `defaultHost`). The order of entries is the probe order.
- **Builds**: Each version's host build (Android Bionic `lib/libvulkan_*.so`) and guest build (Linux glibc `lib/libvulkan_*.so` + `share/vulkan/icd.d/*.json`) are Nix derivations, cached and signed with the channel, so Oronix substitutes them instead of downloading archives.

---

## Experimental ARM64 Windows Apps (Box64 + Wine + DXVK)

On `arm64-v8a` Qualcomm Adreno devices with Turnip and Zink configured, you can test Windows applications via the one-click **Windows Apps (Box64 + Wine · Experimental)** preset from the packages channel [`Era-Nova/oronix-channel-packages`](https://github.com/Era-Nova/oronix-channel-packages).

- **How it works**: Combines `janux`'s foreign-architecture ELF `binfmt` routing with Box64, x86_64 Wine WoW64 (native Wayland driver), and DXVK (Direct3D over Vulkan). The first launch initializes the Wine prefix and DXVK, which may take 1–2 minutes.
- **Requirements**: Qualcomm Adreno GPU with Host & Guest Turnip and Zink enabled.
- **Known caveats**:
  - Box64 0.4.4 lacks Wayland `data_control` / `wl_data_source` wrappers, so advanced Wayland clipboard extensions are unavailable for Box64 clients.
  - Kernel-level anti-cheat systems and certain x86_64 Windows titles are unsupported.
  - See [Security & Limitations](./security-and-limitations.md) for full runtime boundaries.
