# Changelog

All notable changes to Oronix are documented in this file.
Each release entry is automatically extracted by `.github/workflows/release.yml` when pushing a `v*` tag (publishing only top-level `- ...` summary bullets to GitHub Releases and Telegram while keeping indented `  - ...` details here).
Starting from `v0.3.1`, entries are grouped under both Chinese and English into four categories (omitting empty sections): `新增功能 / Added`, `优化改进 / Improved`, `Bug 修复 / Fixed`, and `破坏性变更 / Breaking Changes`.
For older releases (`v0.3.0` – `v0.5.10`), see [`docs/changelogs/v0.3-v0.5.md`](docs/changelogs/v0.3-v0.5.md).

## Unreleased

### 中文

#### Bug 修复
- 修复无根窗口中部分游戏锁定鼠标后无法转动视角的问题
  - Xwayland 现在可以逐次收到鼠标位移，视口缩放不再改变捕获到的鼠标增量。Android 捕获超时后，合成器继续从绝对坐标计算位移，避免中断拖拽和长按
  - 光标碰到受限区域边缘后可立即反向移动。锁定期间可正常隐藏或更换软光标，解锁时可按应用指定的位置复位
  - 按 `Ctrl+Alt+G` 强制解锁后，移动鼠标不会重新锁定。再次点击窗口或让窗口重新获得键盘焦点后，应用才能恢复锁定
- 修复 USB 授权等待可能提前中断、关闭伴侣后旧请求仍在等待的问题
  - USB 和 Android API 会在关闭时取消等待中的请求。API 断连时由请求线程回复 Linux 应用，避免阻塞界面
  - USB 连接时先读取设备列表，避免设置页短暂显示没有设备
  - KeyBridge 切换窗口时不再重复验包。重新连接及导入键盘设置后同步当前窗口与快捷键规则
- 修复终端和应用启动时可能收到无效显示地址或其他实例音频端口的问题
  - 自定义整个 `/run/user/0` 时不再启动内置图形和音频服务或挂载 GPU 垫片。仅当运行目录可用且明确绑定了 `wayland-0` 时才自动设置显示地址
  - 自定义运行目录或单独绑定 `/run/user/0/bus` 时，由用户配置会话总线。内置文件选择器沿用所属会话的显示设置

### English

#### Fixed
- Fixed mouse look in games that lock the pointer in a rootless window
  - Xwayland now receives each movement as it happens. Viewport scaling preserves captured mouse deltas. If Android capture times out, the compositor derives motion from absolute positions without interrupting drags or long presses
  - A confined cursor can reverse immediately at an edge. Apps can hide or change the soft cursor while locked and restore its position on unlock
  - After `Ctrl+Alt+G`, moving the mouse alone no longer reactivates a lock. Click the window or return keyboard focus to it to allow the app to lock the pointer again
- Fixed USB permission prompts ending early and requests lingering after a bridge was disabled
  - Disabling USB or Android API cancels pending requests. API workers reply to Linux apps on disconnect without blocking the UI
  - USB reads the device list before reporting a connection so Settings no longer briefly shows an empty list
  - KeyBridge avoids repeated package checks on window changes and syncs the current window and shortcut rules after reconnecting or importing keyboard settings
- Fixed terminals and apps receiving an unavailable display address or another instance’s audio port
  - Binding a custom `/run/user/0` no longer starts built-in graphics or audio services or mounts GPU shims. Automatic display setup requires a usable runtime and a `wayland-0` socket bind
  - Users manage the session bus when binding their own runtime or `/run/user/0/bus`. The native file chooser inherits the session’s display settings

## v0.7.1 (2026-12-31)

### 中文

#### 新增功能
- 长按悬浮键盘按钮可打开菜单，用于显示或隐藏键盘、切换 Android 输入法
- 新增输入法状态调试浮层，可在 **设置 → 性能浮窗 → 调试** 中开启
  - 在窗口上显示输入法状态、最近事件和应用上报的光标位置，并以 `OronixIme` 标签写入 logcat

#### 优化改进
- 内置 Wayland 合成器改用 libwayland-server 和 wlroots，改善多窗口应用的显示与输入体验
  - 弹窗和子窗口按应用已提交的布局显示并接收输入，固定尺寸对话框按当前缩放比例居中
  - 图形服务首次启动失败时仍可使用命令行。已运行的服务意外退出后，启动图形应用或新建终端可触发恢复
- Android 文件选择器改为只用于打开文件，保存与选目录始终使用 Linux 对话框
  - 已挂载的文件直接使用真实路径，其他文件生成真正只读的临时副本，直接保存会报错而不再静默丢失
  - 未安装 `zenity` 或 `kdialog` 时保存会失败并提示；**设置 → 文件选择** 会列出缺少对话框的实例
- 设置类页面改为原地更新，切换开关、选择选项或保存后不再丢失键盘焦点，开关动画也不会中断
- 内部守护进程（D-Bus、Xwayland、VTTY）改为直接启动，不再经过用户登录 Shell 或继承宿主环境变量
  - 改为使用显式最小环境直接执行，避免用户自定义默认 Shell 或登录脚本影响桌面桥接、X11 与虚拟串口；守护进程自身不加载 Zink 垫片，并自动发现 Nix profile 中的 D-Bus 服务
  - D-Bus 启动时由会话层按已解析的 GPU 配置与实例结构化 `extraEnv` 一次性下发激活环境（剥离 `LD_PRELOAD`，图形子进程按需动态恢复 Zink 垫片），不再执行 `~/.config/oronix/profile.sh`；`unset` 仅省略激活快照中的变量，不清除守护进程已继承的基础环境
- 解耦 Janux 与 Oronix 启动策略：初始环境、伪装 root、共享状态目录与 x86_64 Box64 解释器改由启动侧显式传入
  - 统一由 `GuestLaunchSpec` 与 `JanuxArgvBuilder` 构造启动参数与过滤后的宿主环境，Janux 默认使用真实凭据并通过 `--fake-root`、`--state-dir`、`--try-cwd`、`--binfmt` 显式配置（移除旧版 `ORONIX_BINFMT_*` 覆写）
- 向 Android 输入法上报文本光标位置，使用实体键盘时候选窗会跟随光标
  - 需要输入法主动请求光标位置，已在 Fcitx5 上验证。应用还没上报光标时，候选窗的位置由输入法决定

#### Bug 修复
- 修复软键盘开合导致 VSCodium 等 Wayland 应用的菜单一闪即关的问题
  - 无根窗口默认使用“光标避让”，保持应用窗口尺寸不变。Android 11 及以上系统会在键盘遮住应用上报的光标时向上平移画面。应用还没上报光标时，先按刚点按的那一行避让。已选的“压缩窗口”和“悬浮覆盖”继续生效
  - 收起键盘后，点按菜单或工具栏不会再触发自动重弹。再次点按输入框或使用悬浮按钮可重新打开键盘。部分应用在点按已聚焦的输入框时不会再次请求键盘，此时请用悬浮按钮
  - 切换输入框时，旧输入框排队中的文本、回车和退格不会再送到新输入框
- 修复编辑过程中切换 Android 输入法后无法继续输入的问题
- 修复下拉通知栏或出现系统弹窗时 Linux 应用丢失键盘焦点的问题
  - 返回后软键盘和输入状态保持不变。按住修饰键时切走，不会留下卡住的修饰键
- 修复取消启动后应用仍可能运行、重启实例后旧终端可能重复执行脚本的问题
  - 应用在排队或准备期间就能取消。停止实例会等待终端、应用和桌面窗口管理器清理完成，旧终端和桌面的延迟回调不会附着到新会话
  - 终端和应用保留真实退出码。图形应用启动器退出后，即使后台进程仍在写日志，也会及时报告退出结果
- 修复桌面拖放和文件选择在实例停止或重启时的清理问题
  - 拖入文件时，即使来源应用迟迟不返回数据，也能停止桌面和实例
  - 取消 Android 文件选择后，未完成的副本不会写入重启后的实例。D-Bus 意外退出时，已交付的只读副本会保留到实例停止
- 修复 Wayland 窗口在自定尺寸模式下最大化或全屏时显示区域偏小的问题
  - 可用区域变化时同步更新窗口布局和输入坐标。桌面窗口管理器重连后会重新收到仍有效的最大化和全屏请求
- 修复在 Wayland 应用中复制后立即切换窗口，目标应用可能收不到新内容的问题
  - 原应用可凭聚焦时最后一次按下事件的序号完成一次延迟复制。若剪贴板已更新或清空，旧请求会失效
- 修复带 `:ro`、`:rw` 或使用 `/sdcard` 等别名的挂载目录返回错误路径或多余副本的问题
- 修复多路径自定义软件 Vulkan ICD 丢失配置及 `VK_DRIVER_FILES` 空值误回退的问题
  - 分离 Vulkan ICD 导出与 Zink 垫片加载：冒号分隔的多路径自定义软件 ICD 完整保留且不启用 Zink，托管硬件驱动仅在启用 `wl-dmabuf` 时加载垫片
  - 与真实 Vulkan Loader 保持一致，仅在 `VK_DRIVER_FILES` 未定义时回退到 `VK_ICD_FILENAMES`，显式置空时不再回退
- 修复运行 32 位 x86（i386）ELF 时误走 Box64 触发循环执行，以及多进程并发初始化状态目录与挂载顺序的边界问题
  - Oronix 默认只为 `x86_64` ELF 配置 Box64 候选解释器，执行未映射的 Linux `i386` ELF 时返回 `ENOEXEC`。Janux 仍支持显式指定 `--binfmt i386=<解释器>`
  - 修复并发初始化 `--state-dir` IPC 目录的竞态，以及相对宿主运行目录路径校验与非 root 重复挂载覆盖顺序

#### 破坏性变更
- 不再支持通过 Android 文件选择器从 Linux 应用直接保存到网盘或其他应用，请先保存到实例或挂载目录
- 软件包频道下架 Oronix 自行维护的 `box64-wine` 软件包与预设，保留通用 Linux `--binfmt` 支持
  - 已安装的软件包与既有 Wine 前缀不会被删除，但不再提供频道更新；恢复引用 `box64-wine` 的旧配置备份到新实例时，该软件包会被标记为缺失

### English

#### Added
- Hold the floating keyboard button to open a menu for showing or hiding the keyboard and switching the Android input method
- Added an input method debug overlay under **Settings → Performance HUD → Debugging**
  - Shows the IME state, recent events and the caret reported by the app on top of the window, and writes them to logcat under the `OronixIme` tag

#### Improved
- The built-in Wayland compositor now uses libwayland-server and wlroots for window layout and input handling
  - Popups and subsurfaces receive input at their committed positions. Fixed-size dialogs stay centered at the current display scale
  - The command line remains available if graphics startup fails. If the compositor exits unexpectedly, launching a graphical app or opening a new terminal can restart it
- The Android file picker now only opens files; saving and folder selection always use a Linux dialog
  - Mounted files keep their real path and other files become truly read-only temporary copies, so saving over one reports an error instead of silently losing edits
  - Saving fails with a notice when neither `zenity` nor `kdialog` is installed; **Settings → File Dialogs** lists the affected instances
- Settings-style pages update in place, so flipping a switch, picking an option or saving no longer loses keyboard focus or cuts off the switch animation
- Launch internal daemons (D-Bus, Xwayland, VTTY) directly without a user login shell or inherited host environment
  - Uses an explicit minimal environment so custom user shells and login scripts no longer interfere with Portal, X11, or virtual serial daemons; daemons skip loading the Zink shim and discover D-Bus services in Nix profiles
  - Pushes a startup D-Bus activation snapshot from the session's resolved GPU config and structured instance `extraEnv` (stripping `LD_PRELOAD` while graphical children load the Zink shim dynamically), skipping `~/.config/oronix/profile.sh`; `unset` omits keys from the snapshot without clearing base vars inherited by `dbus-daemon`
- Decouple Janux from Oronix launch policy by passing initial environment, fake root, shared state dir, and x86_64 Box64 binfmt explicitly
  - Unifies launch inputs and filtered host environment construction in `GuestLaunchSpec` and `JanuxArgvBuilder`, while Janux defaults to real credentials and accepts explicit `--fake-root`, `--state-dir`, `--try-cwd`, and `--binfmt` options (removing legacy `ORONIX_BINFMT_*` overrides)
- The text cursor position is now reported to the Android IME, so candidate windows follow the cursor when typing on a physical keyboard
  - The IME has to ask for cursor updates; verified with Fcitx5. Until the app reports a cursor, the IME decides where its candidate window goes

#### Fixed
- Fixed menus closing immediately in Wayland apps such as VSCodium when the on-screen keyboard opens or closes
  - Rootless windows now default to **Pan to Cursor**, which keeps the window size stable. On Android 11 and later, the view moves up when the keyboard covers a text cursor reported by the app. Until the app reports one, the view moves for the line you tapped. Saved **Resize Window** and **Overlay** selections still apply
  - After dismissing the keyboard, tapping a menu or toolbar no longer brings it back. Tap the text field again or use the floating button to reopen it. Some apps do not ask for the keyboard again when you tap a field that already has focus; use the button there
  - Switching fields discards queued text, Enter and Backspace from the previous field
- Fixed typing no longer working after switching the Android input method while editing
- Fixed Linux apps losing keyboard focus when the notification shade or a system dialog opens
  - The on-screen keyboard and text input state are unchanged on return. A modifier held while switching away does not stay stuck
- Fixed apps starting after cancellation and old terminal windows rerunning scripts after an instance restart
  - Apps can be cancelled while queued or preparing to start. Instance shutdown waits for terminal, app and desktop window manager cleanup. Delayed terminal and desktop callbacks cannot attach to the next session
  - Terminals and apps retain their actual exit codes. GUI launchers report exit promptly even when a background process keeps writing logs
- Fixed file transfer cleanup when stopping or restarting an instance
  - A stalled file provider during a desktop drop no longer blocks desktop or instance shutdown
  - Cancelling the Android file picker prevents unfinished copies from reaching a restarted instance. Delivered read-only copies remain available until instance shutdown if D-Bus exits unexpectedly
- Fixed Wayland windows appearing too small when maximized or fullscreen in client-sized modes
  - Window layout and input coordinates now track changes to the available area. A reconnecting desktop window manager receives outstanding maximize and fullscreen requests
- Fixed copies getting lost when switching Wayland apps immediately after copying
  - The source app can finish one delayed copy using the serial of its last press while focused. Updating or clearing the clipboard invalidates the pending copy
- Fixed wrong paths or needless copies for mounts that use `:ro`, `:rw` or aliases such as `/sdcard`
- Fixed custom multi-path software Vulkan ICD configs being dropped and empty `VK_DRIVER_FILES` falling back unexpectedly
  - Separates Vulkan ICD export from Zink shim loading so colon-separated custom software ICDs stay intact without enabling Zink, and managed hardware drivers preload the shim only when `wl-dmabuf` is active
  - Matches the Vulkan Loader by falling back to `VK_ICD_FILENAMES` only when `VK_DRIVER_FILES` is unset, not when explicitly set to empty
- Fixed 32-bit x86 (i386) ELFs looping through Box64 and edge cases in concurrent state-dir init and bind precedence
  - Oronix configures Box64 candidates only for `x86_64` ELF files by default. Running an unmapped Linux `i386` ELF returns `ENOEXEC`. Janux still accepts explicit `--binfmt i386=<interp>` rules
  - Fixes the concurrent `--state-dir` initialization race along with relative host runtime path validation and non-root duplicate runtime bind precedence

#### Breaking Changes
- Linux apps can no longer save straight to cloud drives or other apps through the Android file picker; save to the instance or a mounted folder first
- Retired the Oronix-maintained `box64-wine` channel package and preset while preserving generic Linux `--binfmt` support
  - Existing installations and Wine prefixes are left intact without further channel updates; restoring an older backup that references `box64-wine` into a new instance marks that package as missing

## v0.7.0 (2026-12-29)

### 中文

#### 新增功能
- 新增零网络 `Oronix API` 伴侣桥接与可选 `termux-*` 兼容命令层
  - 接入独立零网络权限伴侣 `today.honkai.oronix.api`（`Era-Nova/oronix-api`）双向同签名 Binder 通信与按实例 `SOCK_SEQPACKET` + `SCM_RIGHTS` 代理（`/run/user/0/api.sock`），支持离线校验静态 arm64 `oronix-api-tools` 并只读挂载至 `/run/oronix/api-tools:ro`
  - 采用「全局总闸 + 按实例独立开启」双层隔离（默认关闭、零线程与零伴侣唤醒），在 **设置 → Android API**、**实例设置** 与 **扩展与组件** 完整展示伴侣状态、5 大能力域策略（只读跳转伴侣管理）、按实例快捷开关与可选 24 个 `termux-*` 兼容命令开关
- 原生支持 Linux 桌面通知桥接至 Android 通知栏
  - 按实例 D-Bus 统一承载 `org.freedesktop.Notifications`（1.2）与 `org.freedesktop.portal.Notification`（v1），支持通知替换、有界超时、操作按钮、洪泛限流与每会话 128 位 nonce 鉴权回调
- Nix 镜像与 GitHub 加速节点改由 packages 频道的 `mirrors.json` 提供
  - 取得频道前使用 APK 内置的同一份 `mirrors.json`（`make sync-assets` 从频道求值写入），之后随频道更新，按语言选择首次安装的默认镜像
  - 加固镜像 URL / SSRF 校验（拦截 CGNAT、基准测试/Fake-IP、NAT64/6to4/Teredo、非规范八进制与纯数字顶级域，镜像候选无代理时启用公网 DNS 校验）
- 新增可选的 Oronix nixpkgs 索引，内置 nixpkgs 源搜索与安装无需在手机上求值
  - 索引由 Nix 签名的 `oronix-channel-nixpkgs-index` 频道发布并跟随 nixos-unstable，只收录 cache.nixos.org 已有成品的包；在 **软件源** 中开关，关闭后回到 NixOS 频道在本机求值
- 第三方 flake 源可通过 `oronixTemplates` 输出提供模板
  - 刷新源时读取 `oronixTemplates.<system>`（格式与频道模板相同），模板随源一起出现在模板列表中，删除源即一并移除

#### 优化改进
- 首次启动先一次性设置 Nix 运行环境，完成后再从频道的完整模板列表创建实例
  - 首页只显示「设置 Oronix」，点一次即下载并校验引导包、取得 packages 频道、安装核心环境，引导包用完即删；完成后点「创建实例」从预设列表开始，推荐的预设排在最前
  - 设置在后台进行，首页显示当前步骤并可取消；未完成时显示原因，可直接重试或更换镜像
  - Oronix 自身的 Nix 操作（频道、GC 根、垃圾回收、本地导入）改在独立的运行环境中执行，不再借用某个实例
  - 更新检查会把 packages 频道移到最新版本，模板、商店、兼容规则和 GPU 驱动列表随之更新；有新的基础环境或驱动时首页提示更新
- 专项优化 `scrcpy --new-display` 虚拟屏串流体验，支持在虚拟屏内直接拉起桌面与终端
  - 通过调用方显示器绑定（`setLaunchDisplayId`）让从 `scrcpy` 虚拟屏中打开的 `DesktopHostActivity`、无根 Linux 窗口与内置终端停留在当前虚拟屏，不再跳回手机主屏
  - 外接显示器自动投屏守卫自动忽略 `"scrcpy"` 虚拟显示器，避免自动投屏或 OLED 触控板伴侣抢占 `scrcpy` 会话，并在文档中提供单窗桌面 WM 与多窗 `scrcpy` 工作流指南
- 全面精简设置页布局与全站中英文 i18n 文案，提升移动端可读性
  - 收短主设置页全部行标题至单行（避免窄屏折行），主设置页常驻副标题由 17 项减至 4 项，并移除「代理与加速」「镜像源」「软件源」及各设置子页的冗长底部注脚与自明选项副标题
  - 全站 10 组双语 i18n 文案瘦身约一半（清理 183 个无效 key，中文总字数 -49.0%、英文总字符数 -52.1%，80 字以上中文长段落清零），同时完整保留占位符、关键安全提示与设置搜索排序
- 优化主界面、平板宽屏布局与设置交互的流畅度和微动效体验
  - 为 `MainActivity` 监听器引入合帧重绘与滚动位置保留（并在设置搜索结果态屏蔽无关后台事件重绘），为 `InstanceDetailActivity` 补齐 100ms 应用搜索防抖与顶部卡片合帧刷新
  - 在 `MainActivity` 仅于「设置」标签页动态注册原生预测性返回回调（有搜索词先清搜索、再回首页，回到首页即注销以保留 Android 14+ 原生缩回桌面动效），并基于平台 `TransitionManager` / `ViewPropertyAnimator` 在 `UiKit` 补齐轻量切页淡入与新建实例高级选项平滑展开动效
  - 在 `screenWidthDp >= 840` 平板宽屏下将 `MainActivity` 底部导航切换为左侧竖向导航栏（含选中胶囊指示、系统栏/挖孔/输入法边距适配与内容区独立居中），并为组件中心、模板预设、GPU 驱动与软件源放宽宽屏布局；同时统一设置页开关为原地更新、平滑显隐或动画后合帧重绘，避免点击开关打断原生滑动动效
- 商店精选、模板与应用兼容规则改由 packages 频道提供
  - 模板逐个列出频道中的软件包，不同模板共用的包按属性名跳过，不再互相冲突
  - 已安装的旧版整包预设（如 `preset-kde`）在更新列表中显示为可拆分，拆分为模板中的各个软件包，失败时回滚到拆分前
- 底座与已装软件的 glibc 保持兼容
  - 更新底座前检查已装软件闭包中的 glibc，比新底座旧时保留当前底座，并列出需要先更新或卸载的软件
  - 安装后若软件的 glibc 比本实例图形驱动旧，提示其可能无法使用 GPU 加速；命令行程序不受影响
- 清理 Nix 存储时为每个实例和频道 profile 保留当前与上一代，仍可回滚一次
- 设置、实例页与商店的搜索框统一：点任意位置即可输入，按搜索键收起键盘

#### Bug 修复
- 修复 v0.7.0-rc1 新建的实例缺少 `/etc/profile`，终端 `PATH` 不含已安装的软件、字体配置未加载；Oronix 现在自己写入它并加载 `/etc/profile.d`
- 修复可靠性诊断将 `remove task` 误判为省电查杀的问题，并补齐异常退出尾日志与信号采集
  - 在退出归因中将 `SIGNALED (9/137)` / `USER_REQUESTED` 的 `remove task` 识别为正常划掉任务，新增 vivo `single-cleaner` 归类，改为依据 `ApplicationExitInfo.getImportance()` 判断前后台状态，并对无明确原因的 `SIGNALED` 下调置信度、明确标注重启后内存快照（`OX-7E58DD`、`OX-918C55`）
  - 在应用与专用终端退出日志中区分真实 POSIX 信号、退出码、PID、运行时长与主动停止状态，并在诊断报告中新增独立脱敏的最近 5 次异常退出尾日志区块（避免被后续日志刷屏冲掉）（`OX-FD40ED`、`OX-D7DD92`）
- 加固 Guest 登录环境与 `PATH` 同步，修复 `oronix-wm-niri` 静默退出与 `inotify` 权限报错刷屏
  - 将 `/etc/profile.d/zz-oronix-nix.sh` 同步独立拆出并强制 `0644` 权限，修复异常 `.nix-profile` 软链自愈与同步告警上报，在应用启动脚本开头加入幂等 `PATH` 兜底，并在诊断实例摘要中展示环境健康状态（`OX-7E58DD`）
  - 为 `oronix-wm-niri` 补齐连接超时与路径异常的 `stderr` 诊断输出（含 socket 路径、真实 `errno` 与 `Oronix >= v0.5.9` 宿主提示，`OX-918C55`、`OX-192CA6`），并在 `janux` 中为被 SELinux 拒绝的 `/proc/sys/fs/inotify/*` 提供只读默认值回退（`OX-D7DD92`、`OX-FD40ED`）

#### 破坏性变更
- 引导环境由 Alpine 换成两阶段 Nix 引导，旧实例的 Alpine 引导文件在升级后自动删除
  - 约 17 MB 的静态 Nix 种子每台设备只运行一次，把核心环境装进共享 `/nix` 后即删除，不再在实例内运行 `apk`
  - 核心环境与底座共享同一批包，不额外占用空间；设置中的「引导缓存」随之移除
  - 升级后首次启动会删除实例中的 Alpine 系统目录（`/bin`、`/usr`、`/lib`、`/etc/apk` 等），`/root`、`/home` 与共享 `/nix` 保持不变
- core 与底座改由 Nix 签名的 `oronix-channel-packages` 频道提供，手机上不再求值或构建
  - 只接受带频道密钥签名、且不比已装版本更旧的频道版本；底座按频道列出的路径直接下载
  - 旧底座在「组件」页显示为可更新，更新后切换到频道版本
- 移除实验性 Aquicast 浏览器/VR 串流，电脑端串流推荐改用 `scrcpy --new-display`
  - 移除内置 `CastServer`、按需 Web 客户端下载管理及对应设置项、搜索索引与中英文 i18n 文案；完整保留外接显示器投屏（含数位板模式）与外部 Linux 桌面窗口管理器（`oronix-wm-v1` / Niri）
  - 兼容读取旧版 `schemaVersion: 1` 便携配置备份时静默忽略已废弃的串流字段，并在后台自动清理历史残留的本地缓存目录
- 移除隐私模式与应用锁
  - 移除应用锁、防截屏与最近任务模糊、隐藏通知详情、文件与导出保护及「设置 → 隐私模式」，不再申请 `USE_BIOMETRIC` 权限
  - 升级后已开启的上述保护不再生效：实例文件可直接经系统文件选择器访问，通知显示实例名与窗口标题；`Oronix API` 不再因锁定拒绝调用，仍受伴侣的能力域策略限制
- 移除「模板源」，第三方模板改由 flake 源的 `oronixTemplates` 输出提供
  - 便携配置备份不再包含自定义模板源
  - 不再内置 `oronix-packages` 与 `qrzbing/nur-packages` 源（后者在 **软件源** 中作为可一键添加的建议保留），WPS 模板随之移除；已安装的软件保留在实例中，并在更新列表中显示「迁移」，改从 packages 频道安装同名软件包
- GPU 驱动改由 packages 频道的 `gpu.json` 提供并按 GPU 匹配，不再使用 `Era-Nova/oronix-gpu` 签名目录与 ZIP 驱动包
  - 应用把 GPU 读成 `{gpu, model, vendor}`，驱动的匹配项所有字段成立即匹配；默认宿主驱动是第一个带宿主构建且未声明 `defaultHost: false` 的匹配驱动，否则用系统 Vulkan，默认客体驱动是第一个带客体构建的匹配驱动，用户可安装任一驱动
  - 驱动作为共享 `/nix` 中的 store 路径由 GC root 保持；按驱动 id 与版本识别，通道换到新 nixpkgs 后自动指向同一版本的新路径，版本被移除时提示安装最新版本；本地导入经 `nix-store --add` 加入同一组 GC root
  - 移除机型不支持列表、规则正则、驱动家族、quirk 提示、宿主策略、实验/撤回标记与故障规则；没有匹配驱动的 GPU 在「GPU 驱动」页显示其 GPU 标识
  - 驱动加载时崩溃后记录下来并停止加载，可在「GPU 驱动」页「重新尝试加载」；宿主自动模式先加载已安装的宿主驱动，再用系统 Vulkan
  - 旧版驱动目录缓存、宿主驱动文件与 `/run/oronix/gpu` 客体驱动包在升级后删除，需重新一键配置
- 应用与伴侣 APK 的更新信息只读取各仓库的 `release-meta/release-manifest.json`，不再读取冻结仓库中的 `updates-v1.json`

### English

#### Added
- Add zero-network `Oronix API` companion bridge and optional `termux-*` compatibility layer
  - Integrates mutually verified same-signer Binder IPC with the standalone zero-network `today.honkai.oronix.api` companion (`Era-Nova/oronix-api`), per-instance `SOCK_SEQPACKET` + `SCM_RIGHTS` brokering (`/run/user/0/api.sock`), and offline-verified static arm64 `oronix-api-tools` bind-mounted read-only at `/run/oronix/api-tools:ro`
  - Enforces global + per-instance opt-in isolation (off by default with zero threads and zero companion wake) across **Settings → Android API**, **Instance Settings**, and **Components**, showing companion status, read-only 5-domain capability policy ceilings, per-instance quick toggles, and an optional 24-command `termux-*` compatibility switch
- Add native Linux desktop notifications bridged to Android
  - Serves both `org.freedesktop.Notifications` (1.2) and `org.freedesktop.portal.Notification` (v1) over per-instance D-Bus with replacement, bounded expiry, action buttons, flood rate-limiting, and 128-bit session-nonce verified callbacks
- Nix mirrors and GitHub accelerators come from the packages channel's `mirrors.json`
  - Until the channel is fetched, the copy bundled in the APK is used (`make sync-assets` evaluates it from the channel); after that it follows the channel, and the first-install default mirror is chosen by language
  - Hardens mirror/SSRF checks (blocking CGNAT, benchmarking/Fake-IP, NAT64/6to4/Teredo, malformed octal/numeric-TLD hosts, and enforcing public DNS on unproxied mirrored fetches)
- Add an optional Oronix nixpkgs index so the built-in nixpkgs source searches and installs without evaluating on the device
  - The Nix-signed `oronix-channel-nixpkgs-index` channel publishes it, follows nixos-unstable and lists only packages already built on cache.nixos.org; toggle it under **Sources**, and turning it off evaluates the NixOS channel on the device
- Third-party flake sources can provide templates through an `oronixTemplates` output
  - Refreshing a source reads `oronixTemplates.<system>` (the packages channel's template format); its templates appear with the source and go away when it is deleted

#### Improved
- First launch sets up the Nix runtime once, and only then are instances created from the channel's full template list
  - Home shows only **Set Up Oronix**; one tap downloads and verifies the seed, fetches the packages channel and installs the core environment and deletes the seed; **Create Instance** then opens the preset list, recommended preset first
  - Setup runs in the background while Home shows the current step with Cancel; if it does not finish, Home shows why with Retry and the mirror choice
  - Oronix's own Nix operations (channel, GC roots, garbage collection, local imports) run in a separate runtime instead of borrowing an instance
  - Update checks move the packages channel to its latest root, refreshing templates, the Store, compat rules and the GPU driver list; Home prompts when a newer base or driver is available
- Polish `scrcpy --new-display` virtual-display workflows for desktop and terminal launches
  - Pins `DesktopHostActivity`, rootless Linux windows, and built-in terminals to the caller's display (`setLaunchDisplayId`) so apps opened inside a `scrcpy` virtual display stay on that display instead of jumping back to the phone screen
  - Automatically ignores `"scrcpy"` virtual displays in the External Display auto-projection guard so `WaylandPresentation` and the OLED touchpad companion never hijack `scrcpy` sessions, paired with updated single-window Desktop WM and multi-window `scrcpy` guides
- Streamline Settings screens and condense all bilingual i18n copy across the app
  - Shortens main Settings row titles to prevent two-line wrapping, cuts persistent main-list subtitles from 17 to 4, and removes verbose textbook footers and self-explanatory option subtitles across Network/Proxy, Mirrors, Sources, and settings subpages
  - Cuts total i18n copy roughly in half across all 10 domain files (-183 unused keys, -49.0% zh-CN chars, -52.1% en chars, zero >80-char Chinese walls) while preserving format specifiers, safety notices, and search ranking
- Improve Home/Instance responsiveness, tablet wide-screen layout, switch animations, and predictive back navigation
  - Coalesces `MainActivity` listener redraws per frame while preserving scroll offsets (skipping redundant rebuilds while viewing Settings search results), and adds 100ms app-search debouncing plus coalesced hero refreshes in `InstanceDetailActivity`
  - Dynamically registers native `OnBackInvokedCallback` in `MainActivity` only while on the Settings tab (clearing search first, then returning Home and unregistering to preserve Android 14+ predictive back-to-home animation), and adds lightweight platform `UiKit` micro-transitions for tab cross-fades and smooth advanced-options expansion in `CreateInstanceActivity`
  - Switches `MainActivity` to a left navigation rail on wide tablets (`screenWidthDp >= 840`) with active pill indicator, cutout/IME insets, and content-pane centering, enables wide layout on Components, Templates, GPU Drivers, and Sources hubs, and preserves native `Switch` animations across settings screens via in-place row updates, smooth visibility toggles, and post-animation coalesced redraws
- The Store's curated list, templates and app compatibility rules come from the packages channel
  - Templates list the channel's packages one by one, and a package shared by several templates is skipped by attribute instead of colliding
  - Installed bundled presets (such as `preset-kde`) show in the update list as splittable into their template's packages, rolling back if the split fails
- Bases stay compatible with the glibc of installed packages
  - Before a base update, the glibc in each installed package's closure is checked; when one is older than the new base's, the instance keeps its base and the packages to update or remove first are listed
  - After an install, a package on an older glibc than the instance's graphics driver gets a notice that it may lose GPU acceleration; command-line programs are unaffected
- Cleaning the Nix store keeps the current and previous generation of every instance and channel profile, so each can still roll back once
- Settings, the instance page and the Store share one search box: tap anywhere on it to type, and the search key hides the keyboard

#### Fixed
- Fix instances created on v0.7.0-rc1 lacking `/etc/profile`, which left installed packages off the terminal `PATH` and fontconfig unset; Oronix now writes it to load `/etc/profile.d`
- Fix `remove task` misdiagnosis in reliability alerts and capture isolated abnormal app exit tails
  - Recognizes `remove task` under `SIGNALED (9/137)` / `USER_REQUESTED` as benign task removal, classifies vivo `single-cleaner` kills, derives foreground/background attribution from `ApplicationExitInfo.getImportance()`, lowers confidence for unconfirmed generic `SIGNALED` exits, and distinguishes post-restart memory snapshots in telemetry (`OX-7E58DD`, `OX-918C55`)
  - Logs PID, POSIX signal vs exit code, monotonic uptime, and `userStopped` on GUI app and dedicated CLI exits, exporting a dedicated redacted `[Recent Abnormal App Exits]` ring (up to 5 launches × 20 tail lines) in diagnostic reports (`OX-FD40ED`, `OX-D7DD92`)
- Harden guest login environment sync, `oronix-wm-niri` startup errors, and `janux` inotify sysctl fallbacks
  - Splits `/etc/profile.d/zz-oronix-nix.sh` sync into an isolated `0644` step, repairs malformed `.nix-profile`/runtime symlinks with sanitized warnings, prepends an idempotent `PATH` fallback to launch scripts, and reports per-instance guest env health in diagnostics (`OX-7E58DD`)
  - Prints actionable `stderr` diagnostics (socket path, preserved `errno`, and `Oronix >= v0.5.9` Desktop WM host hint; `OX-918C55`, `OX-192CA6`) when `oronix-wm-niri` fails to connect, and synthesizes read-only `-EACCES` fallbacks for `/proc/sys/fs/inotify/{max_user_watches,max_user_instances,max_queued_events}` in `janux` (`OX-D7DD92`, `OX-FD40ED`)

#### Breaking Changes
- Replace the Alpine bootstrap with a two-stage Nix bootstrap; Alpine bootstrap files in existing instances are deleted on upgrade
  - A ~17 MB static Nix seed runs once per device to install the core environment into shared `/nix`, then is deleted; instances no longer run `apk`
  - The core environment shares its packages with the bases, so it takes no extra space; the "Bootstrap cache" settings entry is removed
  - The first launch after upgrading removes Alpine system directories (`/bin`, `/usr`, `/lib`, `/etc/apk`, …) from instances, leaving `/root`, `/home`, and shared `/nix` untouched
- Core and the bases now come from the Nix-signed `oronix-channel-packages` channel; nothing is evaluated or built on the device
  - Only channel roots signed by the channel key and not older than the installed one are accepted; bases are substituted from the store paths the channel lists
  - Existing bases show as updatable under Components and move to the channel on update
- Remove experimental Aquicast browser/VR streaming in favor of `scrcpy --new-display`
  - Removes built-in `CastServer`, on-demand Web client management, settings, search entries, and bilingual i18n copy while fully preserving External Display projection (with Graphics Tablet Mode) and external Linux Desktop WMs (`oronix-wm-v1` / Niri)
  - Silently ignores retired streaming keys when importing legacy `schemaVersion: 1` portable config backups and cleans up leftover legacy local cache directories in the background
- Remove Privacy Mode and App Lock
  - Removes App Lock, screenshot blocking and Recents blur, hidden notification details, file and export protection, and **Settings → Privacy Mode**; the `USE_BIOMETRIC` permission is no longer requested
  - Protections that were turned on stop applying after the upgrade: instance files are reachable through the system file picker and notifications show instance names and window titles; `Oronix API` calls are no longer refused by a lock and stay limited by the companion's domain policies
- Template sources are removed; third-party templates come from flake sources' `oronixTemplates` output
  - Portable configuration backups no longer carry custom template sources
  - The built-in `oronix-packages` and `qrzbing/nur-packages` sources are gone (the latter stays as a one-tap suggestion under **Sources**), and so is the WPS template; installed software stays in the instance and shows **Move** in the update list to reinstall it from the packages channel
- GPU drivers come from the packages channel's `gpu.json` and are matched to the GPU, replacing the signed `Era-Nova/oronix-gpu` catalog and ZIP driver packs
  - The app reads the GPU as `{gpu, model, vendor}`; a driver matches when every field of one of its match entries holds. The default host driver is the first match with a host build whose entry lacks `defaultHost: false`, else System Vulkan; the default guest driver is the first match with a guest build; the user may install any driver
  - Drivers are store paths in shared `/nix` kept by GC roots and known by driver id and version; when the channel moves to a newer nixpkgs they follow to the path listed for the same version, and a version the channel dropped is offered the newest; local imports join the same GC roots through `nix-store --add`
  - Removes the unsupported-device list, rule regexes, driver families, quirk notices, host policy, experimental/yanked flags and fault rules; a GPU without a matching driver shows its GPU id on the GPU Drivers page
  - A driver that crashed on load is recorded and stops loading until **Retry Loading** on the GPU Drivers page; host Auto mode loads the installed host driver first, then System Vulkan
  - The old driver catalog cache, host driver files and `/run/oronix/gpu` guest packs are deleted on upgrade; run one-tap setup again
- App and companion APK updates read only each repository's `release-meta/release-manifest.json`, no longer the frozen repository's `updates-v1.json`

## v0.5.11 (2026-12-27)

### 中文

#### 新增功能
- 支持 USB 虚拟串口（`/dev/ttyACM*` / `/dev/ttyUSB*`）、伴侣内置 USB 工具免安装直用及按实例 USB 透传隔离 (#18)
  - 在 `janux` 新增按需激活的 `vtty` 虚拟串口层（`jx_vtty_proto.h` / `jx_vtty.c`），将授权的 USB 转串口设备暴露为标准 `/dev/ttyACM<0..15>`（166:*）与 `/dev/ttyUSB<0..15>`（188:*）字符设备，支持 `termios`/`termios2`、DTR/RTS/CTS/DSR 调制解调线、`TIOCEXCL`/`flock` 与 sysfs/udev 枚举，兼容未修改的 `pyserial`、`esptool`、`arduino-cli`、`minicom` 与 `mpremote`
  - 新增 `UsbToolsExtractor` 与 `UsbToolsLogic`，从已验证同签名的 `Oronix UsbBridge` 伴侣 APK 离线提取并校验静态 arm64 ELF64 多合一工具（0 `PT_INTERP` / 0 `DT_NEEDED`），以只读方式挂载至 `/run/oronix/usb-tools:ro` 并自动加入 `PATH`（开箱提供 `oronix-usb`、`oronix-usb-serial`、`oronix-usb-flash`），配套按实例串行化生命周期的 `VttySupervisor` 管理 `vtty-daemon` 启停、全局暂停/恢复、崩溃退避重拉与一键断开熔断清理
  - 将 USB 透传升级为「全局总开关 + 按实例独立开启」双层隔离模型（新实例默认关闭，旧版已开启全局 USB 的存量实例自动迁移），在 **实例设置** 与 **设置 → USB 设备（UsbBridge）** 统一快捷开关与按需重启提示
- 新增零 AndroidX 原生生物识别隐私模式与应用锁（默认关闭）
  - 基于平台原生 `BiometricPrompt`（API 29–35，含 API 29 凭据回退与无系统锁屏防死锁降级）实现 `PrivacyModeLogic`、`PrivacyController`、`PrivacyLockActivity` 与 **设置 → 隐私与应用锁**（`SECTION_PRIVACY`，2 张即时保存卡片、全局搜索索引与双语文档）
  - 通过全局 `ActivityLifecycleCallbacks` 与 `UiKit.StyledDialog` 覆盖全站 19 个 Activity 与弹窗，支持多窗口零打扰切换、Portal/SAF 选文件宽限窗、桌面快捷方式解锁后重放、熄屏即锁、`FLAG_SECURE` + `SurfaceView.setSecure`（不中断外部桌面 WM、非 HDCP 无线屏提示）、锁定态 `OronixDocumentsProvider` 拒绝访问、通知敏感详情脱敏、Aquicast Fail-Closed 锁屏自动停流及备份/诊断导出一次性鉴权（且配置导入导出严格排除 `privacy_*` 偏好）
- 软件包商店支持 Nix 文件冲突裁决、优先级共存与自动优先级保留
  - 在 `NixCommonLogic` 中新增 `ProfileConflict` 解析与多行 `extractError()` 保留（覆盖 `nix profile install`/`add` 冲突文件、已有/新包路径与优先级，以及以 `:`/`;` 结尾的多行 Nix 构建错误），`GuestCommandRunner` 同步将冲突摘要写入日志（[`3efb77c`](https://github.com/Era-Nova/oronix/commit/3efb77c)）
  - 在 `NixStoreLogic` / `NixStoreRepo` / `StorePackageDialog` 中解析 `manifest.json` 优先级、计算跨全 profile 防二次撞车的共存优先级并弹出冲突裁决对话框（支持「共存并优先新包」「共存并保留旧包」离线秒级重试及「卸载冲突包」），更新或回滚已有包时自动沿用原优先级，并在替换安装失败时通过 `OLD_PROF` 校验安全执行 `nix profile rollback` 防止误删旧包（[`3efb77c`](https://github.com/Era-Nova/oronix/commit/3efb77c)）

#### 优化改进
- 为宿主与客体 GPU 驱动安装、切换及清理补充脱敏诊断事件日志
  - 在 `TurnipStore` 与 `GuestGpuStore` 中于锁外向 `AppLogStore`（`CAT_EVENT` / `"gpu"`）记录驱动家族、频道、来源、包 ID 与短 SHA-256 摘要（不记录本地用户文件路径），提升一键诊断报告中 GPU 状态变更的可追溯性

#### Bug 修复
- 修复 `janux` 小缓冲读取 `/proc/self/fd/*` 等符号链接时静默截断客体路径的问题
  - 在 `jx_dispatch_fs.c` 的 `handle_readlinkat()` 中对 `/proc/` 路径改为先用内部 `PATH_MAX_LEN` 复用缓冲读全宿主机目标，再执行 `dmnt_dfd_lookup()` / `strip_rootfs_prefix()` 并按调用方 `bufsiz` 截断拷贝（零新增栈占用，兼容 `srt-bwrap` / Steam Linux Runtime 的 99 字节缓冲，同步规范 `bufsiz <= 0` 返回 `-EINVAL` 与空缓冲返回 `-EFAULT`，附 `test_fs_path.c` / `test_mount.c` 回归测试）
- 修复 Wayland 多矩形输入区域、HiDPI `wp_viewporter` 缩放、`xdg-shell` 校验与子表面指针跟踪缺陷
  - 为 `wl_region` 引入 16 槽零堆矩形与精确 4 向相减切分并统一接入命中与子表面穿透（解决异形/透明阴影窗口吞点击问题）；修复 `wp_viewporter` 在 `surf_log_size`/`surf_is_fully_opaque` 重复除 `scale` 的 HiDPI 缺陷并补齐 `BAD_SIZE`/`OUT_OF_BUFFER` 校验
  - 补齐 `xdg_surface` 已有 role/buffer、`xdg_toplevel` 循环 `set_parent`、`xdg_decoration` `ORPHANED`/即时 configure、`wl_pointer` confined 像素上界、子表面按键拖拽抓取与提交后静止指针重命中（实测 WLCS `PASS` 由 420 提升至 474，清零 54 条 XFAIL）
- 修复 `janux` `*at` 无效 `dirfd` 错误码、OverlayFS 链接/删除校验与空 `argv` `execve` 安全边界
  - 在 `jx_path.c` 对相对路径无效/非目录 `dirfd` 规范返回 `-EBADF`/`-ENOTDIR`（绝对路径仍按 POSIX 忽略）；在 `jx_dispatch_fs.c` 与 `jx_overlay.c` 修复 `unlinkat`/`linkat` 错误码优先级及非 overlay 复用旧目录 fd 时驱逐陈旧 `g_ovl_dirs` 槽位
  - 在 `jx_elf.c` 遵循 Linux ≥5.18（CVE-2021-4034）语义，对空 `argv={NULL}` 自动合成 `argc=1, argv={""}`（实测上游 LTP 差分 `PASS` 由 95 提升至 107，`overlay` 模式 XFAIL 清零）
- 修复 Wayland 合成器 SHM 缓冲区越界校验、嵌套子表面同步及多帧回调协议缺陷
  - 在 `wl_dispatch.c` 中修复 `wl_shm_pool.create_buffer` 负 `stride` 强转 64 位无符号整数回绕问题并规范 `WL_SHM_ERROR_INVALID_FORMAT`/`INVALID_STRIDE`/`INVALID_FD` 错误码，同步加固 `resize` 与 `SIGBUS` 错误对象上报
  - 在 `wl_subsurface.c`、`wl_dispatch_surface.c` 与 `wl_wire.c` 中修复嵌套 `sync` 父与 `desync` 孙子表面缓存被跳过的问题，将 `wl_surface.frame` 升级为 16 槽零堆 FIFO 数组避免同一 commit 多回调覆盖泄漏，并补齐 `set_buffer_scale(<= 0)` 协议错误校验（附 `wl_protocol_conformance_test.c` 回归单测）
- 修复 `janux` 在 `setfsuid`/`setfsgid`、`execve` 执行权限及 `faccessat2`/`linkat`/尾斜杠路径上的系统调用边界缺陷
  - 在 `jx_seccomp.c` 补接已实现的 `setfsuid`/`setfsgid`；在 `jx_elf.c` / `jx_mount.c` 补齐用户态 `execve`/`execveat` 对目录/非普通文件、`MS_NOEXEC` 挂载与 `X_OK` 权限校验
  - 在 `jx_dispatch_fs.c` 与 `jx_path.c` 补齐 `faccessat2` 标志校验与 `AT_SYMLINK_NOFOLLOW`/`AT_EMPTY_PATH` 兼容回退、完整支持 `linkat(AT_EMPTY_PATH)`（含 `:ro`/OverlayFS/SELinux 拷贝降级保护），并在冷路径拦截普通文件末尾 `/` 返回 `-ENOTDIR`
- 修复软件 Lavapipe Vulkan ICD 跨层误触发 Zink / Electron ANGLE Vulkan / `libzinkkopper.so` 注入及缺驱动时误扫 DRM-only ICD 的问题
  - 在 `Instance`、`GuestConfigLogic`、`DesktopEntryLogic`、`libptybridge.so` 与 `janux` 全链路显式识别软件 Lavapipe / `swrast` ICD（`lvp_*` / `lvp.*` / `swrast*`）：在「默认 Mesa」或尚未安装硬件客体驱动包时自动回退并导出 `lvp_icd.aarch64.json`（绕过原厂 Mesa 中 `libvulkan_powervr_mesa.so` 等 DRM-only ICD 的 `EACCES` 扫描），同时严禁对纯软件 ICD 启用 Zink、`libzinkkopper.so` 预载、Electron `--use-gl=angle --use-angle=vulkan` 或 `vGBM`
- 修复应用启动瞬间连续弹出子窗口时误报「后台窗口延迟打开」通知的问题
  - 在 `WindowTaskMatcher` 与 `WaylandTaskController` 新增 600 ms 窗口启动过渡宽限期（`BAL_TRANSITION_GRACE_MS`），避免另一 `WaylandActivity` 处于 `onPause → onResume` 短暂过渡间隙时对紧随其后的对话框（如 `pdfarranger` 的 `Note` 弹窗）误发 BAL 通知，待宿主 Activity 恢复前台后自动取消通知并直接拉起窗口
- 修复离线官方预设缓存中残留 `vkcube-wayland` 与旧实例缺失 `user-dirs.dirs` 兜底的问题
  - `TemplateLogic.readCustomApps()` 针对官方预设目录同步通过 `DesktopEntryLogic.migrateLegacyPresetCustomAppExec()` 将历史 `vkcube-wayland` 规范化为 `vkcube --wsi wayland`（保持第三方自定义目录原样不变）
  - 在 `GuestConfigLogic.buildFallbackUserDirsProfile()` 与 `GuestFsSync` 旧底座回退分支中补充幂等且 `set -eu` 安全的 `~/.config/user-dirs.dirs` 与标准 XDG 目录初始化，覆盖 v0.5.7 之前创建且尚未更新底座的实例
- 修复切换宿主 GPU 模式重启 Wayland 合成器时 `xwayland-satellite` 竞态退出并误报崩溃日志的问题
  - 在 `WaylandServer` 新增单调 `startGeneration` 与 `LinuxService.onBeforeWaylandRestart()` 钩子，于关闭 Wayland socket 前先标记 `XwaylandSupervisor` 为主动重启并按代次协调重拉，消除切换宿主 GPU 驱动或合成器重启时的 `code=101` 误报崩溃日志（[`b8a1713`](https://github.com/Era-Nova/oronix/commit/b8a1713)）

### English

#### Added
- Add automatic virtual USB serial (`/dev/ttyACM*` / `/dev/ttyUSB*`), zero-install companion USB tools, and per-instance USB isolation (#18)
  - Adds an on-demand `vtty` subsystem to `janux` (`jx_vtty_proto.h` / `jx_vtty.c`) exposing authorized USB serial adapters as standard `/dev/ttyACM<0..15>` (major 166) and `/dev/ttyUSB<0..15>` (major 188) devices with `termios`/`termios2`, DTR/RTS/CTS/DSR modem lines, `TIOCEXCL`/`flock`, and sysfs/udev metadata for unmodified `pyserial`, `esptool`, `arduino-cli`, `minicom`, and `mpremote`
  - Adds `UsbToolsExtractor` and `UsbToolsLogic` to extract and validate the companion-embedded static arm64 ELF64 `oronix-usb-tools` binary (0 `PT_INTERP`, 0 `DT_NEEDED`, single-signer SHA-256 verified) into read-only `/run/oronix/usb-tools:ro` on `PATH` (`oronix-usb`, `oronix-usb-serial`, `oronix-usb-flash`), paired with a serialized per-instance `VttySupervisor` managing `vtty-daemon` startup, global pause/resume, crash backoff, and kill-switch cleanup
  - Splits USB passthrough into a global master switch plus per-instance opt-in (off by default for new instances with automatic one-time migration for existing USB-enabled installs), unified across **Instance Settings** and **Settings → USB Devices (UsbBridge)** with consistent restart prompts
- Add zero-AndroidX native `BiometricPrompt` Privacy Mode and App Lock (off by default)
  - Implements platform-native `BiometricPrompt` (API 29–35 with API 29 device-credential fallback and anti-lockout degradation when no screen lock is set) across `PrivacyModeLogic`, `PrivacyController`, `PrivacyLockActivity`, and **Settings → Privacy & App Lock** (`SECTION_PRIVACY`, with live search indexing and bilingual docs)
  - Covers all 19 activities and `UiKit.StyledDialog`s via `ActivityLifecycleCallbacks` with seamless intra-app window switching, Portal/SAF grace windows, deferred shortcut replay, lock-on-screen-off, `FLAG_SECURE` + `SurfaceView.setSecure` (without recreating `DesktopHostActivity` or killing external WMs, plus non-HDCP display notice), locked `OronixDocumentsProvider` blocking, redacted `VISIBILITY_SECRET` notifications, fail-closed Aquicast lock teardown, and one-time auth on backup/diagnostic exports (`privacy_*` prefs strictly excluded from config bundles)
- Add interactive Nix profile file-conflict resolution, priority coexistence, and automatic priority preservation in Package Store
  - Adds `NixCommonLogic.ProfileConflict` parsing and bounded multi-line `extractError()` preservation (surfacing conflicting files, existing/new package names, and priority for `nix profile install`/`add` collisions as well as trailing `:`/`;` Nix errors), with conflict summaries logged via `GuestCommandRunner` ([`3efb77c`](https://github.com/Era-Nova/oronix/commit/3efb77c))
  - Parses per-element `priority` from `manifest.json`, computes collision-free coexistence priorities across the live profile, and surfaces a conflict dialog in `StorePackageDialog` (coexist preferring new/existing via offline `--priority <N>` retry, or uninstall conflicting package); preserves non-default priorities automatically on single/batch updates and rollbacks, and guards failed replacement installs with an `OLD_PROF`-verified `nix profile rollback` ([`3efb77c`](https://github.com/Era-Nova/oronix/commit/3efb77c))

#### Improved
- Log sanitized Host/Guest GPU driver install, switch, and cleanup events for diagnostics
  - Appends redacted `AppLogStore.CAT_EVENT` (`"gpu"`) entries outside locks in `TurnipStore` and `GuestGpuStore` capturing driver family, channel, source, pack ID, and short SHA-256 (omitting raw user file paths) so diagnostic reports clearly trace GPU driver changes

#### Fixed
- Fix `janux` silent guest-path truncation on small-buffer `readlink`/`readlinkat` of `/proc/self/fd/*`
  - Updates `handle_readlinkat()` in `jx_dispatch_fs.c` to read full host targets into the existing `PATH_MAX_LEN` scratch buffer for `/proc/` links before `dmnt_dfd_lookup()` and `strip_rootfs_prefix()`, then truncates the translated guest path to the caller's `bufsiz` with zero added stack usage (fixing `srt-bwrap` / Steam Linux Runtime 99-byte buffers, preserving `-EINVAL` on `bufsiz <= 0` and `-EFAULT` on `NULL` buffers, with regression coverage in `test_fs_path.c` and `test_mount.c`)
- Fix Wayland multi-rect input regions, HiDPI `wp_viewporter` scaling, `xdg-shell` validation, and subsurface pointer tracking
  - Upgrades `wl_region` to 16 zero-heap rects with 4-way subtract and subsurface fall-through (preventing shaped/CSD shadow regions from swallowing clicks), fixes double-scaling in `wp_viewporter` `surf_log_size`/`surf_is_fully_opaque`, and enforces `BAD_SIZE`/`OUT_OF_BUFFER`
  - Adds `xdg_surface` role/buffer guards, cyclic `set_parent` & `xdg_decoration` `ORPHANED`/configure compliance, confined pointer pixel upper-bound clamping, implicit subsurface button-drag grab, and stationary pointer re-hit-testing on subsurface commit (raises live WLCS passes from 420 to 474, clearing 54 XFAILs)
- Fix `janux` invalid `*at` `dirfd` error codes, OverlayFS link/unlink validation, and empty-`argv` `execve` hardening
  - Returns `-EBADF`/`-ENOTDIR` in `jx_path.c` for invalid or non-directory relative `*at` `dirfd`s while ignoring `dirfd` on absolute paths, fixes `unlinkat`/`linkat` error precedence in `jx_dispatch_fs.c`/`jx_overlay.c`, and evicts stale `g_ovl_dirs` entries on non-overlay fd reuse
  - Synthesizes `argc=1, argv={""}` for empty `argv={NULL}` in `jx_elf.c` per Linux >= 5.18 (CVE-2021-4034), raising live LTP differential passes from 95 to 107 with zero `overlay` XFAILs remaining
- Fix Wayland compositor SHM stride overflow, nested subsurface commits, multi-frame callbacks, and scale validation
  - Guards `wl_shm_pool.create_buffer` against signed negative-stride 64-bit wraparound in `wl_dispatch.c`, emits spec-compliant `WL_SHM_ERROR_INVALID_FORMAT`/`INVALID_STRIDE`/`INVALID_FD` codes across `create_pool`/`create_buffer`/`resize` and `SIGBUS`, and rejects `set_buffer_scale(<= 0)` with `WL_SURFACE_ERROR_INVALID_SCALE`
  - Fixes nested `sync` parent + `desync` grandchild cached commits and `set_desync` flushing in `wl_subsurface.c`, upgrades `wl_surface.frame` to a 16-slot zero-heap FIFO array (`WL_MAX_FRAME_CBS`) so multiple callbacks per commit never clobber, and adds `wl_protocol_conformance_test.c`
- Fix `janux` syscall conformance gaps across `setfsuid`/`setfsgid`, `execve` permissions, `faccessat2`, `linkat(AT_EMPTY_PATH)`, and trailing slashes
  - Traps `setfsuid`/`setfsgid` in `jx_seccomp.c` and enforces `!S_ISREG`, `DMNT_NOEXEC`, and `X_OK` checks in `jx_elf.c` / `jx_mount.c` across `execve`, `execveat`, shebangs, and `binfmt`
  - Validates `faccessat2` flags with `AT_SYMLINK_NOFOLLOW`/`AT_EMPTY_PATH` and `<5.8` `-ENOSYS` fallback, implements `linkat(AT_EMPTY_PATH)` with `:ro`/OverlayFS/SELinux copy fallback in `jx_dispatch_fs.c`, and returns `-ENOTDIR` for trailing slashes on non-directories in `jx_path.c`'s cold path
- Isolate software Lavapipe Vulkan ICDs from Zink, Electron ANGLE-Vulkan, vGBM, and `libzinkkopper.so` across all layers
  - Explicitly recognizes software Lavapipe / `swrast` ICDs (`lvp_*` / `lvp.*` / `swrast*`) across `Instance`, `GuestConfigLogic`, `DesktopEntryLogic`, `libptybridge.so`, and `janux`: falls back cleanly to `lvp_icd.aarch64.json` when no hardware Guest pack is active or in Stock Mesa mode (bypassing broken DRM-only Mesa ICDs such as `libvulkan_powervr_mesa.so` that fail with `EACCES`), while never enabling Zink, `libzinkkopper.so`, Electron `--use-gl=angle --use-angle=vulkan`, or `vGBM` on software-only ICDs
- Suppress spurious "Deferred background window" BAL notifications during rapid window launch transitions
  - Adds a 600 ms launch-transition grace window (`WindowTaskMatcher.BAL_TRANSITION_GRACE_MS` in `WaylandTaskController`) when another `WaylandActivity` is still transitioning through `onPause → onResume`, preventing false BAL notifications for rapid secondary dialogs (such as `pdfarranger`'s `Note` dialog) while still delivering genuine background notifications
- Normalize legacy `vkcube-wayland` in cached official preset catalogs and add `user-dirs.dirs` fallback for pre-v0.5.7 instances
  - Applies `DesktopEntryLogic.migrateLegacyPresetCustomAppExec()` in `TemplateLogic.readCustomApps()` for official catalogs so stale offline `presets-index.json` caches normalize `vkcube-wayland` to `vkcube --wsi wayland` without altering third-party catalogs
  - Adds an idempotent, `set -eu`-safe `GuestConfigLogic.buildFallbackUserDirsProfile()` snippet to `GuestFsSync`'s legacy profile fallback branch so pre-v0.5.7 instances initialize `~/.config/user-dirs.dirs` and standard XDG directories even before updating their managed base
- Fix `xwayland-satellite` restart race and false `code=101` crash logs when restarting Wayland on Host GPU mode switch
  - Adds monotonic `WaylandServer.startGeneration()` and `LinuxService.onBeforeWaylandRestart()` so `XwaylandSupervisor` marks the running instance user-stopped before the Wayland socket closes and respawns by generation, eliminating false `code=101` crash logs during Host GPU switches or compositor restarts ([`b8a1713`](https://github.com/Era-Nova/oronix/commit/b8a1713))

## Archive

- [`v0.3.0` – `v0.5.10`](docs/changelogs/v0.3-v0.5.md)
