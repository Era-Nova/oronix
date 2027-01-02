[← README](../../README_zh.md) | [English](../architecture.md) | 简体中文

# 系统架构

Oronix（包名 `today.honkai.oronix`，`arm64-v8a`，`minSdk=29`，`targetSdk=35`）使用纯 Java 11 与 C 编写并采用**免 Gradle** 构建（正式版 APK 约 1.4 MB，零 AndroidX 依赖，不内置任何第三方 GPU 驱动）。它将进程内 Linux 系统调用运行时引擎（`janux`）与面向 Wayland/X11、GPU 硬件加速、音频、输入及桌面 Portal 的 Android 原生桥接层有机结合。

---

## 整体架构概览

```text
Android UI（实例管理 / 软件商店 / 扩展与组件 / 源管理 / 镜像缓存 / GPU 驱动 / 配置编辑 / 日志 / 离线 xterm.js）
        │  127.0.0.1 HTTP + WebSocket（随机端口、128-bit Token 与 Origin 校验）
        ▼
LinuxService（foregroundServiceType="specialUse|microphone"）
        ├─► TermServer            （本地 HTTP/WS 终端桥）
        ├─► PulseServer           （libpabridge.so：PulseAudio TCP v21 ↔ AAudio 播放 + 可选麦克风采集）
        ├─► GamepadServer         （libgpbridge.so：虚拟 /dev/input + uevent + FF_RUMBLE）
        ├─► UsbServer             （按实例可选 SOCK_SEQPACKET + SCM_RIGHTS 代理与实时 uevent 推送 ↔ 零网络 UsbBridge 伴侣 → /dev/bus/usb + /run/oronix/usb-tools:ro + VttySupervisor /dev/ttyACM*/ttyUSB*，配套 UsbStorageManager /mnt/usb 与一键断开 USB 熔断）
        ├─► ApiServer             （按实例可选 SOCK_SEQPACKET + SCM_RIGHTS 代理 /run/user/0/api.sock ↔ 零网络 Oronix API 伴侣 → /run/oronix/api-tools:ro 提供 oronix-api 与可选 termux-* 软链 + 一键断开 API 熔断）
        ├─► PortalBridge          （按实例 dbus-daemon + xdg-desktop-portal：OpenURI、FileChooser、Settings 与 FDO/Portal 原生桌面通知）
        ├─► XwaylandSupervisor    （xwayland-satellite + Xwayland -glamor none -nolisten tcp）
        ├─► WaylandServer         （libwlbridge.so：多实例共享 Wayland 合成器）
        │       ├─ wl_shm         → ANativeWindow / ASurfaceControl
        │       └─ linux-dmabuf   → 宿主 Vulkan Blit（Turnip / PanVK-kbase / 系统 Vulkan Mode 2A）→ AHardwareBuffer → ASurfaceControl
        └─► GuestProcessLauncher  （每次启动 PTY 或管道时传入 GuestLaunchSpec）
                ├─ JanuxArgvBuilder → argv
                ├─ GuestEnvProbe → GuestEnvBuilder.build → envp（会话内 Shell）
                ├─ GuestEnvBuilder.buildMinimalEnv → envp（独立维护命令与直接执行的守护进程）
                └─► PtyBridge     （libptybridge.so 复制 argv 和 envp，创建 PTY/管道 → fork → execve libjanux.so）
                ▼
        libjanux.so（freestanding static-pie，零 libc）
                ├─ 进程内 ELF64 / #! 加载器（透传宿主 AT_HWCAP/AT_HWCAP2/AT_CLKTCK）
                ├─ 选择性 seccomp-bpf（引擎 .text 与热路径 syscall 直通）
                ├─ 虚拟根、分层路径快路径、静态 (-b) 与动态挂载表（bwrap/buildFHSEnv）、虚拟凭据、用户态 SysV IPC 模拟
                └─ 客体 Linux 用户态：种子 → core Nix 环境 + 共享 /nix + 按实例 glibc 运行时
```

`LinuxService` 处理前台服务命令和运行时策略。调用方直接向 `platform/` 中的会话、进程和终端管理器查询状态。X11 通过主进程启动时注册的只读接口 `X11SessionAccess` 查询会话，`api/` 则通过按端点注入的 `ApiHostPolicy`（缺省时 fail-closed）读取宿主前后台状态，保持零 `platform/` 依赖。`make apk` 分层编译，每层只能看到下面的层：先 `core/`（带 `I18n` 和 `S`），再 `widget/` 界面工具（带 `R`），最后其余代码，所以向上引用会直接编译失败。客体命令由 `platform/` 中的 `GuestCommandRunner` 执行。

---

## 核心子系统

### 进程内 Linux 运行时（`janux`）

`janux` 通过单翻译单元 Unity Build（`janux/janux.c`）编译为零 `libc` 依赖的 freestanding `static-pie` 可执行文件（Android 端为 `libjanux.so`，Linux 宿主机为 `janux`），构建门禁严格校验其包含 **0 条 `PT_INTERP`** 与 **0 条 `R_AARCH64_*` / `R_X86_64_*` 重定位**。

核心机制：

- **进程内 ELF64 与 `#!` 加载器**：在当前进程内直接映射客体二进制文件与动态链接器，同时透传宿主机的 `AT_HWCAP`、`AT_HWCAP2` 与 `AT_CLKTCK` 辅助向量。
- **选择性 `seccomp-bpf`（`SECCOMP_RET_TRAP` / `SIGSYS`）**：BPF 过滤器直接放行来自 `janux` 自身 `.text` 区间（`[__executable_start, _etext)`）的原始系统调用以及客体高频热路径系统调用（`read`、`write`、`mmap`、`futex`、`pipe`、`epoll`、`fork`、`pthread_create` 等），使其直接进入宿主机 Linux 内核执行（并受益于 Linux 5.11+ 常量动作位图缓存）。仅路径虚拟化、`exec`、凭据模拟以及 Android 沙盒兼容类系统调用会陷入 `sigsys_handler`。
- **挂载、虚拟命名空间与用户态 OverlayFS**：
  - 支持最多 128 条静态命令行绑定挂载（`-b host[:guest[:ro|:rw]]`，对 `/run/oronix/usb-tools:ro` 等 `:ro` 挂载施加不可通过 `--ro-root`/`-w` 或客体 `MS_REMOUNT`/`mount_setattr` 撤销的 `DMNT_LOCK_RDONLY` 锁，并覆盖 `fchmod`/`fchown`/`fsetxattr`/`fremovexattr`/`fstatfs` 及 `/proc` 魔法符号链接隔离）、`--ro-root` / `-w` 非 Root 写保护与惰性初始化的进程内动态挂载表（最多 512 条，`src/jx_mount.c`），涵盖 `mount`、`umount2`、两阶段 `pivot_root`、`mount_setattr`、`unshare` 与 `clone(CLONE_NEW*)`。
  - 用户态 OverlayFS 引擎（`src/jx_overlay.c`）实现多层 lower 读写/只读 `overlay`、原子 workdir copy-up、无冲突 `<workdir>/.jx_wh/` whiteout 与零 `lseek` 拦截的合并 `getdents64`，并配合零 `recvfrom` 拦截的虚拟 `CLONE_NEWNET` Netlink 环回 ACK 与 Android `SIOCGIFINDEX` 回退，无需内核 user namespace 或 Root 即可运行真实 `bubblewrap`（`bwrap --overlay` / `--tmp-overlay` / `--ro-overlay` / `--unshare-all --seccomp`）与 Nix `buildFHSEnv`。
- **三层路径解析快路径**：结合叶子节点 `NOFOLLOW` 乐观直执（`RP_DEFER_LEAF`）、无隐藏文件描述符的临时 `O_PATH` + `d_path` 校验，以及跨进程一致的根目录缓存（`src/jx_dir_cache.c`），并辅以无锁 `/nix/store` 缓存（`src/jx_nix_cache.c`）。
- **进程身份、IPC、`binfmt` 与 Android 兼容性**：
  - Janux 默认使用调用者的真实 UID 和 GID。传入 `--fake-root` 后，客体以虚拟 UID 0 和 GID 0 启动。Janux 在用户态模拟 SysV `shm*`/`sem*`。
  - Janux 按命令行顺序从可重复传入的 `--binfmt <arch>=<interp>` 选项中选择异构 ELF 解释器。本机架构的 ELF 始终直接执行。原有的 `ORONIX_BINFMT_*` 环境变量覆盖机制已移除。
  - 仓库根目录的 Makefile 仍将 [`oronix_exec_policy.c`](../../app/jni/janux/oronix_exec_policy.c) 编译进 `libjanux.so` 和 `build/janux`，用于恢复 Zink 预加载，并在 `ORONIX_NO_SANDBOX=1` 时为符合条件的 Chromium/Electron 进程添加 `--no-sandbox`。独立版 Janux 使用空钩子。
  - Oronix 默认设置 `APPIMAGE_EXTRACT_AND_RUN=1`，支持在没有 FUSE 的环境中运行 AppImage。
  - 虚拟输入设备桥接（`/dev/input/event*`、`/dev/hidraw*`、`NETLINK_KOBJECT_UEVENT`）、虚拟 USB 设备桥接（`src/jx_vusb.c` 与 `include/jx_vusb_proto.h`：将 `/dev/bus/usb/BBB/DDD` 零字节占位文件补丁为 `S_IFCHR | 0660` 主设备号 `189` 节点，经 `SOCK_SEQPACKET` + `SCM_RIGHTS` 向 `UsbServer` 代理 `openat`，并将 `NETLINK_KOBJECT_UEVENT` 套接字升级为实时 `VUSB_OP_SUBSCRIBE_UEVENT` 流，在 `recvmsg` 上补丁 `msg_name` 与 `{0,0,0}` `SCM_CREDENTIALS` 且在断连 EOF 时平滑回退为空闲套接字，原生兼容 `libudev` 与 `libusb_hotplug`）、虚拟 USB 串口 TTY 桥接（`src/jx_vtty.c` 与 `include/jx_vtty_proto.h`：在挂载 `/run/oronix/vtty` 时激活，暴露主设备号 `166` 的 `/dev/ttyACM<0..15>` 与主设备号 `188` 的 `/dev/ttyUSB<0..15>` 及 sysfs/udev 元数据，经 `oxtt:` 抽象 `AF_UNIX` `SOCK_STREAM` 数据通道与 `SOCK_SEQPACKET` 控制 RPC 代理 `termios`/`termios2`、调制解调线、break、`flock` 与 `TIOCEXCL`），并对 `DMA_HEAP_IOCTL_ALLOC`（`'H'` 且 `nr=0`）直接走 `SECCOMP_RET_ALLOW` 放行，使 `/dev/dma_heap/*` GPU 缓冲分配零 `SIGSYS` 陷入。
  - 跨 `execve` 更新内核进程名（`PR_SET_NAME` + `/proc/self/task/<pid>/comm`）与原地更新 `/proc/<pid>/cmdline`，使 `fastfetch`、`ps`、`htop`、`pgrep` 显示真实的客体进程名与命令行。
  - Android SELinux / Zygote 兼容回退：`mprotect(PROT_EXEC)` 原子 `mremap` 回退、被动 `set_robust_list` / `get_robust_list` 回退、SELinux `-EACCES` 下的跨进程合成 `/proc/net/tcp[6]`（`src/jx_net_tcp.c`，原生支持未修改的 `lsof` 与 Steam IPC 鉴权）、面向 Gecko（`mozilla-ipc*`）的 `/proc/self/fd/<memfd>` 只读重开定向回退（`src/jx_procfs.c`，在 Linux ≥ 5.1 上使 Firefox ≥ 155 全进程保持纯 RAM `memfd` 与内核 `F_SEAL_FUTURE_WRITE`/`VM_MAYWRITE` 保护，并在缺该特性的老 `< 5.1` 内核上自动回退 `-ENOSYS`），以及默认拒绝 `PTRACE_ATTACH` / `PTRACE_SEIZE`（返回 `-EPERM`）的防 Breakpad 死锁保护。

模块级 C 内部实现、内存布局与编译期特性开关（`JANUX_ENABLE_*`）详见 [`janux/README.md`](../../janux/README.md)。

### 两阶段引导与按实例隔离的 Nix glibc 运行时

1. **引导与来自软件包频道的双档位托管底座（`desktop` / `cli`）**：约 17 MB 的静态种子（Nix + BusyBox，[`Era-Nova/oronix-seed`](https://github.com/Era-Nova/oronix-seed)）每台设备只运行一次，把软件包频道中的 `core` 环境（`nix`、`bash`、coreutils、grep/sed/awk、`git`、`openssh`、`brotli`、CA 证书）装进共享 `/nix` 后即删除；两种底座都包含 `core`，共享同一批 store 路径。实例 rootfs 仅以符号链接指向 `core`，随后按频道列出的 store 路径（`outputs.json` 中的 `bases.<profile>.*`，`nix-store -r --option max-jobs 0`）直接下载托管底座并链接为实例 GC root，手机上不求值也不构建。按档位分为：**`desktop`**（完整图形 `runtime`，含 `dbus`、`xwayland`、`xwayland-satellite`、`fontconfig`、Office 兼容字体、`glibcLocales`、`glibc.bin`、`tzdata`、`alsa-pulse-plugin`、`nix-ld` 及位于 `/run/current-system/sw/share/nix-ld/lib` 的 Option A WSI 共享库与 `patchelf`，供零 Nix 客体 GPU 运行时与本地 `.so`/`.zip` 导入使用；原厂 `opengl-driver`；`fonts-conf`；以及 `config-desktop`）或轻量 **`cli`**（含 `unzip`/`patchelf` 的 `runtime-cli` + `config-cli`）。托管 `config-*` 默认导出 `GSETTINGS_BACKEND=keyfile`、`GTK_A11Y=none`、首次幂等 `~/.config/user-dirs.dirs`（并在 `zz-oronix-nix.sh` 中为 v0.5.7 之前的旧实例提供 `set -eu` 安全兜底）、`xdg/menus/applications.menu`，并自动加载 `/etc/oronix/instance-env.sh`（UI 实例环境变量）与零重建 `${XDG_CONFIG_HOME:-$HOME/.config}/oronix/profile.sh`。应用兼容性配方来自软件包频道的 `compat.json`，频道根变化时自动重新加载（`PackagesRootStore` / `AppCompatLogic`），其 `mirrors.json` 中的 Nix 镜像与 GitHub 加速节点（`MirrorsLogic`）亦同。
2. **语言环境与时区同步**：客体默认使用 `en_US.UTF-8`（引导阶段自动回退 `C.UTF-8`），并自动继承 Android 宿主机时区。
3. **原子化 glibc 身份对齐**：将 `/etc/os-release`（写为 `Oronix Linux` 并清理 `/usr/lib/os-release`）、`/usr/bin/ldd` 与 `/bin/sh` 原子对齐到 Nix glibc 运行时，运行时就绪前回退到 `core`。这可确保 VS Code、Zed、`detect-libc`、`rustup`、`uv` 等编辑器与工具链准确识别为 glibc 环境而非 Alpine / musl。
4. **共享 `/nix` 与实例级隔离**：所有实例共享同一套宿主机 `/nix` 存储（`<filesDir>/nix` 绑定挂载为 `:/nix`），而每个实例拥有独立的 rootfs（`<filesDir>/instances/<id>`）、独立 `profile`（`/nix/var/nix/profiles/oronix/<id>/profile`）、独立 GC root（`/nix/var/nix/gcroots/oronix/<id>/{runtime,opengl-driver,fonts-conf,config}`）及三态 `guestGpuMode`（`default` / `pinned` / `mesa`）。GPU 驱动是 packages 通道 `gpu.json` 列出的 store 路径，由 GC root 保持（`gcroots/oronix/gpu/{host,guest}`、`gcroots/oronix/<id>/gpu-guest`）；本地 `.so`/`.zip` 导入通过 `Elf64InspectLogic` 校验 ABI，仅在需要时执行 `patchelf --page-size 65536`，再经 `nix-store --add` 加入同一组 GC root。core、托管底座与 GPU 驱动来自 Nix 签名的 [`Era-Nova/oronix-channel-packages`](https://github.com/Era-Nova/oronix-channel-packages) 频道：`ChannelStore` 读取不签名的指针，只信任频道密钥下载 input-addressed 的频道根目录，拒绝比当前更旧的根，将其保存为 profile `/nix/var/nix/profiles/oronix/channels/packages`，再按根目录列出的 store 路径直接下载（`--max-jobs 0`，手机上不求值）。对于 `github:` Flake 软件源，`GithubFlakeFetcher` 会在 `SharedNixStore.NIX_LOCK` 外通过已配置 GitHub 镜像（`hk.gh-proxy.org`、`gh-proxy.com`）预取 archive 并导入共享 `/nix/store`（原子写入独立的 `nixpkgs-*` GC root），使 `nix` 本地评估并在必要时平滑回退直连。在 **设置 → 代理与 GitHub 加速** 中配置自定义 GitHub 访问令牌后，`GuestFsSync` 会将 `extra-access-tokens = github.com=<token>` 原子写入 `0600` 权限的 `/etc/nix/oronix-access-tokens.conf`（在 `nix.local.conf` 之后经 `!include` 加载），宿主机 HTTP 仅在直连 GitHub HTTPS 跳转时携带 `Authorization: Bearer`（绝不发往镜像或预签名 CDN）。

### 内置 Wayland 合成器与原生桥接层

Oronix 的多个实例共享 `libwlbridge.so`。libwayland-server 管理连接、资源和协议分发，wlroots 管理窗口、表面树和 seat。Java 服务线程持有协议对象，Android UI 和桌面 WM 提交命令。每个根窗口对应一个 Android 宿主，`wlgpu` 通过 ASurfaceControl 呈现图层。

正式 APK 与宿主机测试使用同一套 [wlroots 源码和补丁](../../tools/wayland-deps/)。

顶层窗口只申请一次宿主。提交空缓冲区取消映射后，下一次空提交会复用已有布局，重新发送配置并等待客户端确认。新缓冲区映射后恢复输入和呈现。Android 更换 Surface 时保留 Wayland 映射。帧回调随提交进入同步子表面缓存，生效后按请求顺序完成。

每轮运行由一条 Java 服务线程完成准备、驱动 C 事件循环并在退出时回收资源。首次启动失败仍可使用 CLI。异常退出后保留已有租约，新实例申请、受管图形启动、新建 PTY 或手动重启均可按需恢复。内置桌面要求目标会话具有自己的 Socket 绑定。普通应用仍可使用显式配置的外部显示。

仅服务线程排出原生回调。开窗时记录客户端 PID，窗口事件在 Android 主线程按序生效。停机取消本轮待处理事件，在下一轮开窗前统一清理。桌面 WM 事件还要核对原宿主的所有权令牌。

未导出的 `GpuProbeService` 在 `:gpu_probe` 进程中执行系统 Vulkan 只读探测和驱动首次加载预检。主进程按自定义 ICD 的 SHA-256 或系统 Vulkan 指纹缓存预检成功结果。所需 IPC 不可用时，主进程跳过本次驱动加载。呈现器保留独立的 `PENDING` 崩溃标记。探测进程空闲后自行退出。`ReliabilityLogic` 在判断主进程是否被终止时会排除这些退出记录。

#### Wayland 协议支持

| 类别 | 支持协议与核心能力 |
| :--- | :--- |
| **表面与窗口外壳** | `wl_compositor` v6, `wl_subcompositor`, `xdg_wm_base` v3, `xdg_wm_dialog_v1`, `zxdg_decoration_manager_v1`, `xdg_activation_v1`, `wp_fractional_scale_manager_v1`, `wp_viewporter`, `wp_presentation` v1 |
| **GPU** | 只读 SHM、单平面 `zwp_linux_dmabuf_v1` v3、按驱动能力启用 UBWC、异步 fence 释放和逐表面待提交帧。 |
| **输入** | `wl_keyboard`（基于 `O_RDONLY` 已解链文件的 XKB 键位表，兼容 Linux `< 6.7` 的 `MAP_SHARED` 只读映射）、`wl_touch`、`wl_pointer`（基于 `wl_pointer.set_cursor` 的 `ASurfaceControl` 硬件光标、可选相对触控板模式、触控模拟指针回退、鼠标前进/后退侧键）、`zwp_relative_pointer_manager_v1`、`zwp_pointer_constraints_v1`（锁定或限制指针活动区域）、`zwp_pointer_gestures_v1` v3（捏合 / 滑动）、`zwp_tablet_manager_v2`（手写笔压感 / 倾斜角 / 悬停、`set_cursor`、防误触、笔身侧键 / 橡皮擦）、`zwp_text_input_manager_v3`（按提交传递完整编辑器快照，宿主管理软键盘显隐，无根窗口独立平移视口） |
| **剪贴板与选择** | `wl_data_device_manager` v3（剪贴板通知跟随键盘焦点，延迟复制校验发送端输入序号和剪贴板版本，支持 Android → Linux 拖放）、`zwp_primary_selection_v1`（划词中键选择，与 Android 系统剪贴板隔离并对 Box64 自动隐藏）、可选 `ext_data_control_manager_v1` / `zwlr_data_control_manager_v1`（默认关闭） |

指针锁定时，合成器固定光标位置，继续向有指针焦点的客户端发送相对位移。Android 通过 `requestPointerCapture()` 获取的鼠标增量按 1:1 传递。只有从连续绝对坐标计算位移时才需要换算视口比例。每次移动以 `wl_pointer.frame` 结束，Xwayland 收到它后才分发该次位移。

在无根窗口中，`CapturedMouseController` 独立管理 Android 指针捕获。请求超时后，控制器停止申请捕获，继续转发绝对坐标，保留应用的指针锁定和按键按下状态。用户主动释放指针，或系统在窗口仍有焦点时撤销已生效的捕获，都会触发解锁请求。

每个 Wayland 座席独立管理指针约束。限制光标活动区域时，合成器用同一笔原始位移计算受限位置并发送相对移动，所以光标碰到边界后可以立即反向移动。宿主强制解锁后，只有再次点击或重新获得键盘焦点才允许恢复约束。解锁时，合成器将客户端已提交的有效 `cursor_hint` 从表面坐标换算到宿主视口，复位光标的动作不会产生相对位移。

#### 配套原生与宿主桥接组件

- **`libpabridge.so`（`PulseServer`）**：PulseAudio 原生 TCP v21（256 字节 `0600` Cookie 鉴权）至低延迟 Android AAudio 的播放与可选麦克风采集（`oronix-source`）桥，具备无锁 SPSC 环形缓冲、面向并发录音流的单路共享 AAudio 采集中心、原生采样率抗混叠重采样、增量式 `peak_detect`、路由切换退避自动重开、三态 `AudioFocus` 策略、拔耳机软斜坡静音以及瞬时硬件熔断机制。
- **`libgpbridge.so`（`GamepadServer`）**：免 Root 虚拟手柄桥，可将最多 16 路 Android 实体手柄映射为 `/dev/input/event*` + `/sys/class/input` + `NETLINK_KOBJECT_UEVENT`，并支持 API 31+ `FF_RUMBLE` 震动回传（共享线协议头文件 `janux/include/jx_vinput_proto.h`）。
- 运行中的 `InstanceSession` 通过 `SessionTasks` 持有终端、GUI 启动任务和桌面宿主。服务队列只保留尚未绑定会话的请求。停止实例时先拒绝新任务，再通知全部任务停止，等启动回滚和输出清理完成后释放会话资源。其他实例可能让合成器在本实例重启期间持续运行，因此用启动记录匹配新窗口时，需要同时核对原实例会话和合成器代次。
- **`GuestProcessLauncher`** 每次启动 PTY 或管道进程时接收一份 `GuestLaunchSpec`。会话内 Shell 和门户文件选择器使用所属会话提供的 `forSession` 启动输入。独立维护命令用 `forStandalone` 运行 `/bin/sh -lc`，保留登录脚本和代理设置，跳过会话探针。守护进程通过 `GuestLaunchSpec.forDirect` 和 `spawnDirectPipe` 直接启动，跳过登录 Shell。快照校验用户名、推导家目录，并一次性解析绑定列表的前 128 个槽位，`null` 和空字符串也计入上限。
  - 去掉客体路径末尾的斜杠后，快照选取首条有效的 `/run/user/0` 绑定，并从 `-b` 中剔除后续重复的精确 `/run/user/0` 绑定（会话合并挂载后仅保留首条有效的 `wayland-0` 子绑定，其他子路径不变），确保静态挂载与 `--ro-root` 动态挂载表一致。若首条绑定可写且显式指定了宿主路径，相对路径会先转为绝对路径，再校验 UTF-8 长度不超过 4064 字节并用于探针和 `--state-dir`。若首条匹配仅写单一路径、只读或宿主路径过长，则关闭运行目录探针并省略 `--state-dir`。
- **`GuestProcess`** 持有每次启动的子进程及其管道或 PTY，覆盖维护命令、GUI 启动器、终端、守护进程和原生文件选择器。唯一等待者负责回收，主动停止也保留真实退出状态。输出可能先结束，进程退出后也可能仍有缓冲数据。清理完成要求子进程已回收且描述符已释放。各守护进程仍分别管理就绪条件、套接字清理和重启策略。桌面宿主等串行工作线程关闭 WM 通信并回收受管子进程后，才释放会话任务。
- **`TerminalSessionManager`** 管理共享 Shell 和专用终端会话，`TermServer` 负责传输与滚动历史。Activity 重建后可重新附着运行中的会话。专用命令结束后，原终端可重放退出通知。如果短命令在 WebView 连接前就已成功退出，用户可能看不到输出。
- **`AppProcessRunner`** 在请求排队、准备和创建进程后都接受取消。启动器正常退出时，即使后代进程仍持有日志管道，也会先通知监听器退出结果。会话保留日志读取任务，直到读到 EOF 或任务取消。应用窗口仍可在启动器退出后出现。
- **`JanuxArgvBuilder`** 将保留的每条绑定原样传给 `-b`（精确 `/run/user/0` 仅保留首条），在 rootfs 路径前用 `--` 结束选项解析。`buildDirect` 在 rootfs 之后原样追加客体参数向量。Shell 启动也走这条路径，传入配置的 Shell 和 `-l` 或 `-lc`。Janux 遇到未知选项时以状态码 2 退出。
  - Oronix 默认通过 `--binfmt` 为 `x86_64` ELF 配置五个 Box64 候选解释器。Linux `i386` ELF 没有默认映射，执行时返回 `ENOEXEC`。Janux 先在客体当前 `PATH` 的绝对路径目录中查找 `box64`，再依次尝试 `/usr/local/bin`、`/usr/bin`、`/root/.nix-profile/bin` 和 `/run/current-system/sw/bin`。
  - 模拟 Root 时传入 `--fake-root`。非 Root 实例启用 `--ro-root`，可写路径（`-w`）总计最多 128 条。快照提供 5 条基础路径，并从受保护目录之外的可写绑定中提取最多 123 条不重复的自定义路径。
  - 非 Root 用户有用户名时，`--try-cwd` 指向 `/home/<用户名>`，其余情况指向 `/`。Janux 在挂载完成后按客体符号链接和绑定解析该路径。若无法进入目标目录，进程仍从 `/` 启动，`HOME` 保持不变。
  - 快照提供运行目录时，构造器传入 `--state-dir <runtimeHostDir>/.sysv`，用于存放 SysV IPC 和目录缓存的 `dirgen` 文件等共享状态。否则 Janux 使用 `<rootfs>/dev/shm/.sysv`，缺少 `dev/shm` 目录时回退到 `<rootfs>/tmp/.janux-sysv`。Janux 不从绑定推断状态目录。
- **`SessionResources`** 在获取服务前为用户指定的首条有效 `/run/user/0` 绑定预留位置。会话配置要求显式指定宿主路径，忽略只写单一路径的绑定。自定义整个目录的实例不申请内置 Wayland 和 Pulse 租约，也不自动挂载 GPU 垫片或启动实例守护进程。托管音频环境需要本会话获得的端口及有效的 Cookie 挂载。仅当所属会话处于 `RUNNING`、托管 Portal 已就绪且其套接字仍存在时，才给新建的 Shell 提供总线地址。
- **`GuestEnvProbe`** 为会话内 Shell 检查 Vulkan ICD 文件。运行目录可用时还会检查 `wl-dmabuf`，并通过所属会话的 `XwaylandSupervisor` 查询当前 `DISPLAY`。原生文件选择器使用同样的实时回调以便回退到 X11。
- **`GuestEnvBuilder`** 用纯 Java 构造初始 `envp`。各入口均设置 `TMPDIR=/tmp` 和 `TERM=xterm-256color`，并按 USB、API 的顺序将已绑定的工具目录追加到客体标准 `PATH`。Janux 将该环境原样传给 ELF 加载器。
  - 模拟 Root 时，`HOME=/root`，`USER` 和 `LOGNAME` 均为 `root`。非 Root 用户有用户名时，`HOME=/home/<用户名>`，两个身份变量均为有效用户名。未指定用户名的非 Root 进程使用 `HOME=/root`，省略两个身份变量。
  - 会话内 Shell 会过滤宿主路径、身份、Android 和 Zygote 变量以及 `MESA_LOADER_DRIVER_OVERRIDE` 和 `GALLIUM_DRIVER`。仅当运行目录可用且最终挂载包含有效的 `/run/user/0/wayland-0` 绑定时，才自动设置 `WAYLAND_DISPLAY=wayland-0`。只有目录或仅有只读运行目录时均不自动设置。缺少有效 X11 显示编号时省略 `DISPLAY`。
  - `XDG_RUNTIME_DIR` 需要可用的运行目录。仅当该目录可用且会话请求 SDL HID 时，`SDL_HINT_HIDAPI_LIBUSB` 才默认为 `1`，其他会话 Shell 和原生文件选择器默认为 `0`。
  - 独立维护命令和直接执行的守护进程均使用 `buildMinimalEnv`，不继承宿主环境变量。除上述客体基础环境外，它仅在运行目录绑定可用时设置 `XDG_RUNTIME_DIR`，并按调用方的要求添加路径前缀和环境变量。三个守护进程启动时均不设置 `DISPLAY`、GPU 覆盖变量或预加载项。
- **`libptybridge.so`（`PtyBridge`）** 通过 JNI 复制 `argv` 和 `envp`，创建 PTY 或管道后调用 `fork`。子进程通过 `execve` 启动 `libjanux.so`。该桥还提供 `waitpid` 退出状态、`/proc` 子进程计数、NDK `__system_property_get` 系统属性读取，以及供 `UsbServer` 和 `ApiServer` 使用的 Unix IPC（`AF_UNIX SOCK_SEQPACKET`、`SCM_RIGHTS` 和非阻塞发送）。
- **`libzinkkopper.so`、`libvgbm.so` 与 `libhardware.so`**：两枚零 `DT_NEEDED` 客体侧垫片（`libzinkkopper.so` 负责受 `/run/user/0/wl-dmabuf` 门控的 Zink/Kopper EGL、`VK_KHR_display` 过滤及经 `/run/user/0/wl-dmabuf-nosync` 联动的 Linux `< 6.0` `vkQueuePresentKHR` 同步，并在 VS Code Extension Host 等父运行时剥离 `LD_PRELOAD` 时由 Oronix 的编译期执行策略在 glibc Wayland+GPU `execve` 期间自动补回（自动跳过纯软件 Lavapipe / `swrast` ICD）；`libvgbm.so` 负责默认关闭、按需仅向 Chromium/Electron 注入的独立虚拟 DRM/GBM `dma_heap` 合成桥，受宿主线性 dmabuf 自检 `/run/user/0/wl-dmabuf-heap` 门控）以及宿主侧 `libhardware.so` 桩库（在 Android 10 / API 29 上额外以 `RTLD_GLOBAL` 提供无版本 `call_once` → `pthread_once` 垫片以兼容 NDK API `>= 30` 构建的宿主 ICD，详见 [GPU 硬件加速](./gpu-acceleration.md)）。
- **`PortalBridge`** 仅在实例使用托管运行目录、用户未单独绑定 `/run/user/0/bus` 且已安装 `dbus-daemon` 时直接启动该守护进程，通过 Nix `PATH` 和 `XDG_DATA_DIRS` 发现服务。它提供 `xdg-desktop-portal`（`OpenURI`、Linux 原生优先的 `FileChooser`、`Settings` v2 提供 `org.freedesktop.appearance` 与保守的宿主状态映射 `org.gnome.desktop.interface`/`a11y` 键及动态 `SettingChanged` 信号，以及经 `PortalNotification` 统一承载 `org.freedesktop.Notifications` 1.2 与 `org.freedesktop.portal.Notification` v1 的原生 Linux 桌面通知，支持替换、有界超时、操作按钮、洪泛限流与由 `PortalNotificationReceiver` 校验的 128 位会话 nonce 回调），并配套 `OronixDocumentsProvider`。
  - `SessionSubsystems` 在启动时根据已解析的 GPU 配置、会话端点和实例的结构化 `extraEnv` 构建一次激活环境快照，并始终排除 `LD_PRELOAD`。为便于查找 `xdg-open`，`PATH` 以 `/run/user/0/bin` 开头。直接启动时跳过 `~/.config/oronix/profile.sh`。由于 `UpdateActivationEnvironment` 仅新增或覆盖键，`!KEY` / `unset KEY` 只会从快照中省略对应变量（如 `WAYLAND_DISPLAY`、`VK_*` 或 Zink 覆盖项），不会清除 `dbus-daemon` 自身最小环境已继承的基础变量（`PATH`、`HOME`、`TMPDIR`、`TERM`、`USER`、`LOGNAME`、`XDG_RUNTIME_DIR`、`XDG_DATA_DIRS`）。后续 `DISPLAY` 变化或 Wayland 重启均不刷新快照。
  - 门户在 `Hello` 完成后、首次 `RequestName` 之前发送 `UpdateActivationEnvironment` 并等待回复。若更新被拒绝，门户记录日志后继续启动。被激活的子进程由执行策略按需恢复 GPU 垫片。
  - 仅当用户明确选择 Android SAF 且未向外接显示器投屏时，才会启用 `/run/user/0/portal-use-android-filechooser` 标记，允许客体登录脚本设置 `GTK_USE_PORTAL=1` 和 `GDK_DEBUG=portals`。
- **`XwaylandSupervisor`** 按需直接执行 `xwayland-satellite -glamor none -nolisten tcp` 启动无根 `Xwayland`，配套 `X11ImeBridge`（中文 / Unicode 输入）与 `X11DndBridge`（`XDND` v5 拖放）。启动时设置 `WAYLAND_DISPLAY=wayland-0` 和 `RUST_LOG=info`。若 `Xwayland` 位于 `/usr/bin` 和 `/bin` 之外，还会将其所在目录加到 `PATH` 开头。如果进程退出或 X11 Unix 套接字丢失，下一次就绪检查会重新启动 `xwayland-satellite`。运行时诊断用 `xwayland-socket` 标识缺失的套接字。
- **`Oronix KeyBridge`（`today.honkai.oronix.keybridge`，位于独立仓库 [`Era-Nova/oronix-keyboard`](https://github.com/Era-Nova/oronix-keyboard) 的可选伴生插件 APK）**：独立约 `42 KB`（Release）、零权限（无 `INTERNET`、`canRetrieveWindowContent="false"`）的纯 Java 11 无障碍伴生插件，与主包共享冻结的 4 份契约文件（`CompanionPackageVerifier`、`KeyBridgeLogic`、`KeyBridgeProtocol`、`KeyBridgeVerifier`），经紧凑 60 字节 `FLAG_ONEWAY` Binder 协议（`KeyBridgeClient` ↔ `KeyBridgeIpcService` / `KeyBridgeHub`）在不给主包引入无障碍权限的前提下抢回被 OEM 拦截的桌面快捷键（详见 [键盘、输入法与 KeyBridge](./keyboard-and-ime.md)）。
- **`Oronix UsbBridge`（`today.honkai.oronix.usbbridge`，位于独立仓库 [`Era-Nova/oronix-usbbridge`](https://github.com/Era-Nova/oronix-usbbridge) 的可选伴生插件 APK）、`VttySupervisor` 与 `UsbStorageManager`**：独立零网络权限的纯 Java 11 USB Host（OTG）伴生插件，与主包共享冻结的 4 份契约文件（`CompanionPackageVerifier`、`UsbBridgeLogic`、`UsbBridgeProtocol`、`UsbBridgeVerifier`）并通过双向同签名校验的 Binder v1 通道（`UsbBridgeClient` ↔ `UsbBridgeIpcService` / `UsbBridgeHub`）通信。USB 透传采用「全局总开关（**设置 → USB 设备（UsbBridge）**，默认关闭、零线程且不唤醒伴侣）+ 按实例独立开关（`Instance.usbBridgeEnabled`，新实例默认关闭，旧版存量自动迁移）」双层门控。对已开启实例，`UsbServer` + `UsbVfsManager` 投影 `/dev/bus/usb/BBB/DDD`、`/sys/bus/usb/devices/<bus>-<dev>`、`/run/udev/data/c189:*`、`/sys/dev/char/189:*`（与 `vinput` 共存）及 `/run/user/0/usb.sock`，经 `VUSB_OP_SUBSCRIBE_UEVENT`（单实例上限 16 个订阅者，非阻塞发送）实时推送内核格式 `NETLINK_KOBJECT_UEVENT` 事件，并在 `LinuxService` 前台通知提供活跃状态与一键「断开 USB」熔断开关（经统一 `LinuxService.setUsbBridgeEnabled` 触发）。`CompanionToolsExtractor` 与 `CompanionToolsLogic` / `UsbToolsLogic` 在离线提取伴侣内置 `oronix-usb-tools` 前校验单一签名 SHA-256 与静态 arm64 ELF64 结构（0 `PT_INTERP`、0 `DT_NEEDED`、`<= 4 MiB`），以只读方式挂载至 `/run/oronix/usb-tools:ro` ，登录时也会经 `/etc/profile.d/oronix-usb-tools.sh` 加入 `PATH`（开箱提供 `oronix-usb`、`oronix-usb-serial`、`oronix-usb-flash`）。
  - 每个会话的 `VttySupervisor` 都以模拟 Root 身份和最小环境直接执行 `oronix-usb-serial --vtty-daemon /run/oronix/vtty`，非 Root 实例也一样。它串行处理启停、暂停和恢复，崩溃后按有上限的退避时间重启。`pyserial`、`esptool`、`arduino-cli`、`minicom` 无需修改即可直接使用 `/dev/ttyACM*` 与 `/dev/ttyUSB*`。
  - 每次启动时，会话都会检查本实例的 `UsbServer` 端点和当前设置。仅当端点活跃、全局 USB 总开关已开启且用户打开「允许 SDL 通过 libusb 访问 HID（DualSense / Switch Pro）」（默认关闭）时，会话才会请求启用 SDL HID。配合「自动映射可移动 USB 存储（`/mnt/usb`）」与全部文件访问权限时，`UsbStorageManager` + `UsbStorageLogic` 将宿主机 `/storage` 绑定至隐藏 `/mnt/.android-storage` 并通过纯符号链接原子同步到 `/mnt/usb`，免重启实例即可实时读写 U 盘与移动硬盘。
- **`Oronix API`（`today.honkai.oronix.api`，位于独立仓库 [`Era-Nova/oronix-api`](https://github.com/Era-Nova/oronix-api) 的可选伴生插件 APK）与 `ApiServer`**：独立零网络权限（无 `INTERNET`）的纯 Java 11 Android 设备能力伴生插件，与主包共享双向同签名校验的 Binder v1 契约（`CompanionPackageVerifier`、`ApiBridgeLogic`、`ApiBridgeProtocol`、`ApiBridgeVerifier`，`ApiBridgeClient` ↔ `ApiBridgeIpcService`）。采用「全局总开关（**设置 → Android API**，默认关闭、零线程且不唤醒伴侣）+ 按实例独立开关（`Instance.apiBridgeEnabled`，默认关闭）」双层门控。对已开启实例，`ApiServer` 在 `/run/user/0/api.sock` 上通过 `SOCK_SEQPACKET` + `SCM_RIGHTS`（`ApiServerLogic`）代理客体请求；`CompanionToolsExtractor` 与 `CompanionToolsLogic` / `ApiToolsLogic` 在离线校验伴侣单一签名与内嵌静态 arm64 ELF64 `oronix-api-tools`（0 `PT_INTERP`、0 `DT_NEEDED`、`<= 4 MiB`）后，将其只读挂载至 `/run/oronix/api-tools:ro` 并自动加入 `PATH`（默认提供 `oronix-api`，开启 **Termux API 兼容** 后额外暴露 24 个 `termux-*` 软链）。伴侣独立持有全部 Android 运行时权限与 5 个能力域策略上限（`设备`、`界面与交互`、`位置与网络`、`相机`、`近场硬件`：`关闭` / `询问` / `允许`），`LinuxService` 前台通知同步展示活跃调用并提供一键「断开 API」熔断。

### 统一源管理、扩展与组件中心及三级更新引擎

Oronix 将软件源（`SourcesActivity`）、主镜像与额外二进制缓存（`MirrorsActivity`）、统一宿主与客体 GPU 驱动页（`TurnipActivity` + `GpuCatalogLogic.planOneTapGpu` + `GuestGpuStore`）以及伴生扩展与核心组件更新（`ComponentsActivity` + `UpdateHubStore`）纳入统一的 **三级更新策略**（`ComponentHubLogic`）：

- **第一级（静默数据）**：软件包频道指针在被动节流检查期间通过条件 HTTP `ETag` 静默更新（12 小时冷却、默认仅 Wi-Fi/不计费网络、零界面打扰）。
- **第二级（`NOTIFY_BINARY` 仅检查与提醒）**：主程序（`oronix`）、同签名伴生 APK（`keybridge`、`usbbridge`、`api`，单跳直读各仓 `release-meta/release-manifest.json`）、宿主/客体 GPU 驱动（`gpu_driver`）与 Nix 托管底座（`managed_base`，比对实例底座 GC root 与最新的 packages 频道根目录）仅在后台拉取元数据，绝不自动下载二进制；**仅对已安装且未跳过版本的组件**在首页展示可关闭的弱提示横幅与设置标签小圆点。
- **第三级（`MANUAL_STORE` 纯手动商店）**：Nix 软件包商店保持完全由用户手动触发更新。
- **应用内强校验 APK 安装器（`CompanionApkInstaller` + `CompanionPackageVerifier`）**：伴生插件与应用自更新严格白名单校验 `https://github.com/Era-Nova/` 与 `https://raw.githubusercontent.com/Era-Nova/`（迁移期兼容旧 `qrzbing/`）地址，逐跳校验 HTTPS-only 与非回环重定向，流式常量时间比对 SHA-256 写入 `0700` 目录的 `O_NOFOLLOW` 临时文件（上限 64 MiB），在提交 `PackageInstaller.Session` 之前先通过 `getPackageArchiveInfo(GET_SIGNING_CERTIFICATES)` 拒绝多签名并校验精确 `packageName`、单调递增 `versionCode` 及与当前运行 Oronix 主程序完全一致的单一签名证书，随后以显式包名可变 `PendingIntent` 与 `RECEIVER_NOT_EXPORTED`（API 33+）唤起系统安装确认页。

#### 配套更新清单契约（`release-meta/release-manifest.json`）

每个 APK 仓库（`Era-Nova/oronix`、`oronix-keyboard`、`oronix-usbbridge`、`oronix-api`）发布 `https://raw.githubusercontent.com/Era-Nova/<repo>/release-meta/release-manifest.json`；HTTP 404 表示尚未发布。`id` 与 `packageName` 必须与组件一致。可直接复制使用的 `schemaVersion: 1` 模板如下：

```json
{
  "schemaVersion": 1,
  "id": "usbbridge",
  "packageName": "today.honkai.oronix.usbbridge",
  "versionCode": 1,
  "versionName": "1.0.0",
  "sha256": "<64 hex>",
  "sizeBytes": 45846,
  "apkUrl": "https://github.com/Era-Nova/oronix-usbbridge/releases/download/v1.0.0/oronix-usbbridge-v1.0.0.apk",
  "releaseUrl": "https://github.com/Era-Nova/oronix-usbbridge/releases/tag/v1.0.0",
  "minHostVersionCode": 28,
  "protocolVersion": 1,
  "date": "2026-12-26",
  "summary": { "en": "Oronix UsbBridge v1.0.0", "zh-CN": "Oronix UsbBridge v1.0.0" }
}
```

> [!IMPORTANT]
> **发布顺序**：先上传 Release APK，再更新 `release-manifest.json`，确保客户端永不拿到失效的 `apkUrl`。

### 轻量级多语言（i18n）管线

翻译文本以按业务模块拆分的 JSON 文件存放在 [`app/i18n/`](../../app/i18n/) 下（`<bcp47-tag>/{_meta,<module>}.json`）。构建期间，[`tools/I18nCompiler.java`](../../tools/I18nCompiler.java) 会以 `en/` 为基准校验所有键名与 `printf` 格式占位符，并生成 `S.java` 以及位于 `assets/i18n/` 下的 DEFLATE 压缩行索引资源表（每语种约 20 KB，不增加 `classes.dex` 与 `resources.arsc` 体积）。新增或更新语言翻译请参阅 [`app/i18n/README.md`](../../app/i18n/README.md)。

---

## 仓库目录结构

| 路径 | 说明 |
| :--- | :--- |
| [`janux/`](../../janux/) | 零 Android 依赖的独立 freestanding `static-pie` Linux 运行时（[README](../../janux/README.md)）：Unity Build 入口 `janux.c`、头文件 `include/jx_*.h`（含 `jx_vinput_proto.h`、`jx_vusb_proto.h` 与 `jx_vtty_proto.h`）、模块化子系统 `src/jx_*.c`、共享 `janux.mk` 与独立 `Makefile` |
| [`app/jni/`](../../app/jni/) | 按 5 个子系统组织的 Android 原生桥接：[`wayland/`](../../app/jni/wayland/)（模块化 Wayland 合成器 `upstream/`、`wl_*.c`）、[`gpu/`](../../app/jni/gpu/)（多后端宿主 Vulkan / `ASurfaceControl` 呈现器 `wlgpu_*.c`、`zinkkopper.c` 与 `vgbm.c` 客体垫片、`hwstub.c`）、[`audio/`](../../app/jni/audio/)（PulseAudio → AAudio 桥 `pabridge.c`、`pa_*.c`）、[`pty/`](../../app/jni/pty/)（`ptybridge.c`）与 [`gamepad/`](../../app/jni/gamepad/)（`gpbridge.c`，共享 `janux/include/jx_vinput_proto.h`） |
| [`app/java/today/honkai/oronix/`](../../app/java/today/honkai/oronix/) | 模块化 Android 应用层（纯 Java 11，无 AndroidX / Compose）：根包 Manifest / JNI / i18n 锚点（`OronixApp`、`MainActivity`、`LinuxService`、`WaylandServer`、`PulseServer`、`PtyBridge`、`GamepadServer`、`I18n` 等）以及 14 个业务子包（`core/`、`distro/`、`store/`、`template/`、`gpu/`、`platform/`、`portal/`、`x11/`、`input/`、`display/`、`desktop/`、`usb/`、`api/`、`ui/`） |
| [`wm/oronix-wm-niri/`](../../wm/oronix-wm-niri/) | 参考外部 Linux 桌面窗口管理器（`oronix-wm-niri`），经 `/run/user/0/oronix-wm.sock` 使用 `oronix-wm-v1` 协议，作为标记 `X-Oronix-Desktop-WM=true` 的普通桌面应用按需启动 |
| [`app/i18n/`](../../app/i18n/) | 按语种与业务模块拆分的 JSON 翻译文件（`en/`、`zh-CN/` 各含 `_meta.json` + 10 个模块文件，以及贡献指南 [`app/i18n/README.md`](../../app/i18n/README.md)） |
| [`tools/I18nCompiler.java`](../../tools/I18nCompiler.java) | 零依赖 JDK 11 翻译编译器，校验翻译表并生成 `S.java` 与压缩的 `assets/i18n/` 字符串表 |
| [`tools/check-arch.sh`](../../tools/check-arch.sh) | 校验 6 项约束，涵盖包目录、根包锚点、纯 JVM 边界、AndroidX 与旧版控件禁用规则、Manifest 与无障碍声明、Agent 文档（[`tools/check-agents.py`](../../tools/check-agents.py)） |
| [`app/assets/`](../../app/assets/) | 内置离线数据：[`mirrors/mirrors.json`](../../app/assets/mirrors/mirrors.json)（软件包频道的 Nix 镜像、GitHub 加速节点与按语言的默认镜像，在取得频道之前使用） |
| [`app/assets/term/`](../../app/assets/term/) | 离线 `xterm.js` 5.5.0 终端前端资源 |
| [`app/test/`](../../app/test/) | 在 [`Makefile`](../../Makefile) 中登记的宿主机 C 桥接测试套件（`wl_run`, `wl_callback_order`, `wl_client`, `wl_device`, `wl_data`, `wl_log`, `wl_desktop_sink`, `wl_wm_ipc`, `wlgpu_sc`、`wlgpu_vk_mode`、`zinkkopper`、`vgbm`、`pabridge_latency`、`ptybridge`、`gpbridge`）、Canonical WLCS 合规插件（`app/test/wlcs/`），以及位于 [`app/test/today/honkai/oronix/`](../../app/test/today/honkai/oronix/) 下与应用子包一一对应的纯 JVM Java 单元测试。纯 JVM 生产类仅在 [`tools/pure-jvm-classes.txt`](../../tools/pure-jvm-classes.txt) 中登记。[`PureJvmTestRunner`](../../app/test/today/honkai/oronix/PureJvmTestRunner.java) 自动发现 `*Test` 套件，在同一 JVM 中为每个套件创建独立的类加载器 |
| [`janux/test/`](../../janux/test/) | 面向 `janux` 的模块化 `x86_64` / `aarch64` C 回归测试、微基准套件（`janux/test/run.sh`）与精选上游 LTP 差分合规套件（`janux/test/conformance/`） |
| [`AGENTS.md`](../../AGENTS.md) 与 [`.agents/maps/`](../../.agents/maps/) | 精简贡献者与 AI 工程指南（`<= 16 KiB`，附 [`CLAUDE.md`](../../CLAUDE.md) 入口），按需路由至 12 份子系统领域地图，详述包边界、纯 JVM 类清单、锁顺序、Nix 不变量与原生 `.so` ELF 不变量 |
| [`Makefile`](../../Makefile) | 免 Gradle 构建脚本，统一管理宿主机 `janux`、测试、`arm64-v8a` 原生 `.so` 库及主包（`build/oronix.apk`）打包签名 |

关于包级架构不变量（纯 JVM 类清单、锁顺序规则与原生 ELF 校验项），请参阅 [`AGENTS.md`](../../AGENTS.md) 与 [`.agents/maps/`](../../.agents/maps/) 下的按需领域地图。构建与测试命令请参阅 [从源码构建与测试](./building.md)。
