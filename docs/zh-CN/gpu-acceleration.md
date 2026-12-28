[← README](../../README_zh.md) | [English](../gpu-acceleration.md) | 简体中文

# GPU 硬件加速（高通 Adreno 与实验性 Mali）

Oronix 在约 1.4 MB 的主 APK 内不打包任何第三方 GPU 驱动二进制，按需为不同 GPU 提供可选的 **Vulkan** 与 **OpenGL 4.6 / GLES 3.2（Zink）** 硬件加速：

- **高通 Adreno 6xx / 7xx / 8xx（稳定）**：双侧 Mesa **Turnip**（`/dev/kgsl-3d0`），支持 UBWC 压缩与异步 `sync_fd` 同步栅栏。
- **ARM Mali v6–v14 与华为麒麟 990（实验性）**：客体侧 **`PanVK-kbase`**（`/dev/mali0` + `/dev/dma_heap/system`），宿主侧默认优先 Android **系统 Vulkan Mode 2A**（自动模式），也支持备选宿主 **PanVK-kbase**。
- **其他 GPU（自动 `wl_shm` 软渲染）**：没有驱动列出的 GPU 不安装驱动；「GPU 驱动」页会显示应用读到的 GPU 标识。

> 驱动、各驱动支持的 GPU 及其版本列在 [`Era-Nova/oronix-channel-packages`](https://github.com/Era-Nova/oronix-channel-packages) 的 `gpu.nix` 中，以 packages 通道里的 `gpu.json` 送达 Oronix。

---

## 双侧 Vulkan + Zink 的工作原理

在未 Root 的 Android 上，普通应用无法打开 `/dev/dri/renderD128`，Oronix 通过协调 Android 宿主 Vulkan 呈现器与容器内 Linux glibc Vulkan ICD 实现零拷贝硬件呈现：

| 层级 | 驱动 | 职责 |
| :--- | :--- | :--- |
| **Android 宿主侧** | **宿主 Turnip / PanVK（Android Bionic）** 或 **系统 Vulkan（Mode 2A）** | 导入客体传来的 `dmabuf` 缓冲并直接提交给 Android `ASurfaceControl`（Turnip 支持 UBWC 与异步 `sync_fd`；在 Android 10 / API 29 上，`libhardware.so` 还会以 `RTLD_GLOBAL` 导出无版本 `call_once` → `pthread_once` 垫片，使按 NDK API `>= 30` 编译的宿主 ICD 可顺利加载；系统 Vulkan Mode 2A 优先探测纯 GPU AFBC AHB 并在需要时自动回退 `CPU_READ_OFTEN`，支持硬件异步 `sync_fd`；宿主 PanVK 采用 `DRM_FORMAT_MOD_LINEAR` 并内置锁外 `sync_file` 等待防护以规避上游 `panvk-kbase` 宿主 FD 泄漏；全后端启动期执行 1×1 AHB 导入自检、`EXPORT_SYNC_FILE` 与 64×64 线性 `dma_heap` 导入探测以及动态 `sysconf(_SC_PAGESIZE)` 4 KB / 16 KB ELF 页对齐预检）。 |
| **Linux 客体侧（共享 `/nix`，全局默认或按实例固定）** | **客体 Turnip**（`libvulkan_freedreno.so`）或 **客体 PanVK-kbase**（`libvulkan_panfrost.so`）+ **`libzinkkopper.so`** / 可选 **`libvgbm.so`** | 为 Nix 实例提供硬件 Vulkan，并通过 **Zink** 驱动 **OpenGL / GLES**（`libzinkkopper.so` 负责 Zink/Kopper EGL、过滤 `VK_KHR_display`，并通过 `/run/user/0/wl-dmabuf-nosync` 为 Linux `< 6.0` 提供呈现同步；可选 `libvgbm.so` 在 `/run/user/0/wl-dmabuf-heap` 存在时为 Chromium/Electron 提供隔离的 `dmabuf` 合成）。客体驱动是共享 `/nix` 中的 store 路径，由 GC root 保持，从 packages 通道的二进制缓存获取。驱动环境变量只放行安全白名单前缀。Zink、`PANVK_KBASE_DRI3=1` 与 Oronix 管理的客体 Vulkan ICD 固定均以 `/run/user/0/wl-dmabuf` 为前提，宿主后端不可用时实例回退到 `wl_shm`（`llvmpipe`/`lavapipe`），用户显式设置的自定义 `vkIcd` 仍会导出。 |
| **软渲染回退** | **`wl_shm` CPU 软渲染** | 暂不支持的 GPU 或未配置驱动的实例无需任何设置即可自动静默运行在 `wl_shm` 软件渲染模式下。 |

---

## 分步配置指南

1. **打开统一的「GPU 驱动」页并一键安装 / 同步**
   - 打开 **设置 → GPU 驱动**（位于**组件、驱动与扩展**分组下，也可直接点击主页实例卡片或实例详情页顶部的可点击 GPU 状态徽标，如 `wl_shm · 缺 Host` / `wl_shm · 缺 Guest` / `wl_shm · 驱动异常`，或从**扩展与组件**进入）。
   - **顶部「一键配置 / 一键同步更新」卡片**：在一个确认清单里安装默认宿主驱动（宿主模式选了系统 Vulkan 时除外）与供所有「跟随全局默认」实例共用的**全局默认客体驱动**。本地导入的驱动保持不动；自定义 `vkIcd`、`CLI` 与「原版 Mesa」实例不受影响。
   - **驱动如何匹配**：Oronix 把 GPU 读成 `{gpu, model, vendor}`（如 `adreno 740 samsung`、`mali g76 huawei`）。驱动的某条匹配项的所有字段都成立即为匹配。默认宿主驱动是第一个带宿主构建的匹配驱动（该匹配项声明宿主构建不作默认时改用系统 Vulkan）；默认客体驱动是第一个带客体构建的匹配驱动。你可以安装任何已列出的驱动；未列出本机 GPU 的驱动安装前会先确认。

2. **宿主侧驱动区块（Android Bionic / 系统 Vulkan）**
   - **宿主 GPU 模式**：`自动`（默认：加载已安装的宿主驱动，否则使用 Android **系统 Vulkan Mode 2A**）、`系统 Vulkan`、`自定义 ICD` 与 `关闭 (wl_shm)`。
   - 可浏览匹配本机 GPU 的驱动（或全部驱动）及任一已列出版本，也可点**导入自定义驱动**导入本地 Android Bionic `.so` / AdrenoTools `.zip`（`Elf64InspectLogic` 校验 ARM64 Bionic ELF 头与 `PT_LOAD` 页对齐；若选中的是 Linux glibc 二进制，会提示改用客体导入）。

3. **客体侧驱动区块（Linux glibc · 共享 `/nix`）**
   - **按实例模式**：所有「桌面」实例默认**跟随全局默认客体驱动**（`CLI` 实例默认**原版 Mesa**，可随时切换）。点实例行（或 **实例设置（`⚙`）→ GPU 驱动**）可在**跟随全局默认**、**独立固定**（实例专用的驱动版本或本地导入）与**原版 Mesa**（上游 `nixpkgs` Mesa）之间切换。
   - **驱动版本随通道迁移**：已安装的驱动按驱动 id 与版本识别。packages 通道换到新的 nixpkgs 后，Oronix 会把每个已安装驱动指向通道为同一版本列出的新 store 路径；通道不再列出该版本时，提示安装最新版本。
   - **glibc**：驱动会被加载进实例里的每个程序，因此已安装的软件包需要达到底座 opengl-driver 与所选客体驱动二者中较新的 glibc；安装后若不满足，Oronix 会给出提示。
   - **本地 `.so`/`.zip` 导入**：点**导入本地客体驱动**导入本地 Linux glibc `.so` 或 `.zip`（`Elf64InspectLogic` 校验 ABI，若选中 Android Bionic `.so` 会提示改用宿主导入；需要时用 `patchelf --page-size 65536` 规范 RUNPATH 与页对齐），结果经 `nix-store --add` 加入 `/nix`。

4. **使用性能浮窗验证（可选）**
   - 开启 **设置 → 性能浮窗 (GPU / FPS)**（位于**组件、驱动与扩展**分组下，默认关闭，关闭时零运行时开销），即可在 Linux 窗口角落显示完全穿透触摸的悬浮胶囊，实时确认 `Turnip` / `PanVK` / `Vulkan`（`dmabuf`）呈现路径与帧率。

5. **加载崩溃记录**
   - 自定义宿主驱动与 Android 系统 Vulkan 各自记录加载结果。某一路加载时崩溃或加载失败后，之后的启动会停止加载它并回退，避免反复闪退。可在 **设置 → GPU 驱动** 中换用其他驱动，或点**重新尝试加载**。

---

## Zink 与常见问题排查

- **默认启用 Zink**：只要容器内检测到可用的 Vulkan ICD，Zink 就会自动通过 Vulkan 硬件加速 OpenGL 与 OpenGL ES 应用。如果某个特定应用出现渲染异常需要切回软件 OpenGL，可以在 **设置 → 渲染与兼容选项 → 启用 Zink (OpenGL / GLES)** 全局关闭，或在对应 **实例设置（`⚙`）** 中单独关闭。
- **Linux `< 6.0` 内核 Vulkan 呈现同步**：在缺少 `DMA_BUF_IOCTL_EXPORT_SYNC_FILE` 的旧内核（如 Android 10–13 / Linux 4.19–5.15）上，宿主合成器在启动期单次探测并写入 `/run/user/0/wl-dmabuf-nosync`，由 `libzinkkopper.so` 在 `vkQueuePresentKHR` 前自动执行 `vkQueueWaitIdle` 消除重负载帧倒退（Linux `>= 6.0` 上每帧严格零开销；支持 `ORONIX_DISABLE_PRESENT_SYNC=1` / `ORONIX_FORCE_PRESENT_SYNC=1` 覆盖）。
- **IDE / 调试器子进程自动恢复 `libzinkkopper.so`（`janux`）**：VS Code Extension Host（`removeDangerousEnvVariables()`）等父运行时会在保留 `WAYLAND_DISPLAY`、`MESA_LOADER_DRIVER_OVERRIDE=zink` 与 `VK_DRIVER_FILES` 的同时剥离 `LD_PRELOAD`，导致 F5 调试启动的 Flutter / OpenGL / Vulkan 应用脱离 Kopper `dmabuf` 退化为 `wl_shm`（或在 Impeller 下全黑）。当 `janux` 执行 glibc 动态 ELF（`ld-linux*`）且同时存在 Wayland + Zink 或硬件 Vulkan ICD 环境变量（自动忽略纯软件 Lavapipe / `swrast` ICD）且 `/run/user/0/libzinkkopper.so` 可读时，会自动补回 `LD_PRELOAD` 中的 `/run/user/0/libzinkkopper.so`（已包含时走零系统调用快路径；支持 `ORONIX_DISABLE_ZINK_SHIM=1` 显式关闭；绝不注入 `libvgbm.so`，亦不触碰 musl 或静态二进制）。
- **实验性 Chromium / Electron 硬件合成（独立 `libvgbm.so`，默认关闭）**：可在 **设置 → 渲染与兼容选项 → Chromium / Electron 硬件合成（实验性）** 开启，仅在宿主通过线性 `dma_heap` dmabuf 导入自检（`/run/user/0/wl-dmabuf-heap`）且 GPU 就绪时，按需向 Electron / Chromium Wayland 应用注入独立虚拟 DRM/GBM 垫片 `libvgbm.so`（终端也可通过 `oronix-vgbm <应用>` 手动调用），在不污染非 Electron 进程与集成终端的前提下解锁 `ANGLE Vulkan + zwp_linux_dmabuf_v1` 零拷贝合成（单应用支持 `ORONIX_DISABLE_VGBM=1` / `ORONIX_ENABLE_VGBM=1`）。
- **一致的 Vulkan ICD 环境**：当宿主 `dmabuf` 就绪（`/run/user/0/wl-dmabuf` 存在）时，Oronix 会在登录 Shell 与图形应用启动间保持 `VK_DRIVER_FILES` 与 `VK_ICD_FILENAMES` 同步，且**仅**在用户显式设置自定义 `vkIcd` 时才写入无门控的 `/etc/vulkan/icd.d/00-oronix-*.json`、`/etc/environment` 与 `/etc/ssh/sshd_config.d/90-oronix.conf`（对托管驱动会自动清理残留，杜绝无宿主 GPU 时硬件 ICD 泄漏导致软渲染异常）。当实例未安装硬件客体驱动或处于**「默认 Mesa」**模式时，Oronix 会自动钉死 `lvp_icd.aarch64.json`（即使无 `wl-dmabuf` 也可绕过原厂 Mesa 中 `powervr_mesa` 等不可用 DRM-only ICD），同时严格禁止软件 Lavapipe 触发 Zink、`libzinkkopper.so`、Electron ANGLE Vulkan 或 `vGBM`；X11 启动路径同样自动追加 `lvp_icd.aarch64.json` 兜底（兼容无 DRI3 的 `xwayland-satellite -glamor none`）。如需强制指定本地自定义 ICD JSON（含无 `wl-dmabuf` 下的无头 Vulkan 计算），可在 **设置 → 渲染与兼容选项 → Vulkan ICD JSON**（或对应 **实例设置（`⚙`）**）中配置。
- **硬件加速未生效时的快速排查**：
  - **性能浮窗显示 `wl_shm`**：检查宿主后端（Turnip / PanVK / 系统 Vulkan）与客体驱动是否均已生效、是否因加载时崩溃而已停止加载，并确认未设置 `ORONIX_DISABLE_ZINK_SHIM=1`（在具备 `janux` 自动恢复前的旧版本中，VS Code 需在 `settings.json` 添加 `"dart.env": { "LD_PRELOAD": "/run/user/0/libzinkkopper.so" }` 才能覆盖 CodeLens / F5 启动）。在 Mali 设备上需确保应用沙盒可打开 `/dev/mali0` 与 `/dev/dma_heap/system`。
  - **应用在 Vulkan / Zink 下渲染异常或闪退**：在 **设置 → GPU 驱动** 中换用另一个匹配本机 GPU 的驱动，或在该实例内临时关闭 Zink 排查。
  - **没有驱动的 GPU**：保持 `wl_shm` 软渲染；「GPU 驱动」页会显示可用于反馈的 GPU 标识。

---

## GPU 快速冒烟测试与一键诊断上报

在已安装 `gpu-tools`（或 **GPU 性能基准演示** 预设）的实例终端中，可直接执行带超时保护的 7 步冒烟脚本：

```bash
oronix-gpu-smoke --report
```

或在任意 Nix 实例终端手动验证 Wayland EGL / OpenGL 呈现：

```bash
nix shell nixpkgs#vulkan-tools nixpkgs#mesa-demos nixpkgs#glmark2 -c \
  sh -c 'eglinfo -p wayland -B && glmark2-wayland --size 1920x1080'
```

在天玑 / 玄戒等新机型实测反馈时，可进入 **日志与诊断 → 一键上报**（仅上传经脱敏的设备/节点/系统 Vulkan 探针与近期日志文本至 `https://oronix-doctor.honkai.today/diag`，返回短编号 `OX-XXXXXX`），或点**导出**保存本地 `.txt` 报告。关于 Adreno 830（`SM8750P`）的实测数据，请参阅 [性能实测](./benchmarks.md)。

---

## 向社区贡献新 GPU 驱动

驱动列在 [`Era-Nova/oronix-channel-packages`](https://github.com/Era-Nova/oronix-channel-packages) 的 `gpu.nix` 中：

- **条目**：`id`、`kind`（`turnip` 或 `panvk`）、名称与 `match` 表（`gpu`、`models`、`from`/`to`、`vendors`、`env`、`defaultHost`）。条目顺序即探测顺序。
- **构建**：每个版本的宿主构建（Android Bionic `lib/libvulkan_*.so`）与客体构建（Linux glibc `lib/libvulkan_*.so` + `share/vulkan/icd.d/*.json`）都是 Nix derivation，随通道缓存并签名，Oronix 直接替换获取，不再下载压缩包。

---

## 实验性 ARM64 Windows 应用（Box64 + Wine + DXVK）

在已配置 Turnip 与 Zink 的 `arm64-v8a` 高通 Adreno 设备上，你可以通过软件包频道 [`Era-Nova/oronix-channel-packages`](https://github.com/Era-Nova/oronix-channel-packages) 提供的 **Windows 应用 (Box64 + Wine · 实验性)** 一键预设来体验 Windows 程序。

- **工作原理**：结合 `janux` 的异构架构 ELF `binfmt` 路由、Box64、x86_64 Wine WoW64（原生 Wayland 驱动）与 DXVK（Direct3D 转 Vulkan）。首次启动会初始化 Wine 前缀与 DXVK，通常需要 1–2 分钟。
- **运行要求**：高通 Adreno GPU，且已启用宿主与客体 Turnip 以及 Zink。
- **已知注意事项**：
  - Box64 0.4.4 缺少 Wayland `data_control` / `wl_data_source` 包装，因此 Box64 客户端暂不支持高级 Wayland 剪贴板扩展。
  - 依赖内核级反作弊的程序以及部分 x86_64 Windows 软件暂不可用。
  - 完整的运行时限制请参阅 [安全与已知限制](./security-and-limitations.md)。
