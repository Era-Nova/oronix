# Oronix (`wmdroid`) — Contributor & AI Agent Guide

Oronix (`today.honkai.oronix`, `arm64-v8a`, `minSdk=29`, `targetSdk=35`) runs unmodified Linux CLI/GUI (Wayland & rootless X11) apps on non-rooted Android without Termux, `proot`/`ptrace`, or a VM. Built **without Gradle** (Java 11 + C, zero AndroidX, zero bundled GPU drivers).

## 1. Architecture & Domain Maps

```text
Android UI (Java 11, UiKit + FormBuilder — zero AndroidX/Compose)
  └─► LinuxService (foregroundServiceType="specialUse|microphone")
        ├─► TermServer / PulseServer / GamepadServer / UsbServer / ApiServer / PortalBridge
        ├─► XwaylandSupervisor (xwayland-satellite + rootless X11 IME/clipboard/XDND)
        ├─► WaylandServer (libwlbridge.so → ASurfaceControl; wl_shm | dmabuf → Host Vulkan)
        └─► PtyBridge → libjanux.so (static-pie, zero libc/PT_INTERP/relocs, seccomp+SIGSYS)
              └─ seed → core Nix env + shared /nix + per-instance glibc rootfs
```

For a local edit, read the 1–2 affected maps below. **For lifecycle, state ownership, settings, or policy changes, trace actual callers across domains** (UI/IPC → persistence → runtime consumers → native/guest) and find who can cancel, fail, restart, or release the operation.

| Domain Map | Owned Areas | Read Before Editing |
| :--- | :--- | :--- |
| `.agents/maps/janux-runtime.md` | `janux/`, `app/jni/pty/` | seccomp/SIGSYS, procfs/mount/`:ro` binds, ELF preload, PTY spawn, Linux 4.9/5.x |
| `.agents/maps/wayland-compositor.md` | `app/jni/wayland/`, `WaylandServer` | `libwlbridge.so`, `g_lock`, Mailbox/vsync/`wp_presentation`, XKB/cursor, `wl_wm_ipc` |
| `.agents/maps/gpu-drivers.md` | `app/jni/gpu/`, `gpu/` | Host Vulkan (Turnip/PanVK/SysVk), `zinkkopper`/`vgbm`/`hwstub`, `/run/oronix/gpu:ro` |
| `.agents/maps/display-desktop-cast.md` | `display/`, `desktop/`, `wm/` | `WaylandActivity`, external displays, `scrcpy` virtual displays, HUD, `oronix-wm-niri` |
| `.agents/maps/input-ime-keybridge.md` | `input/` | Touch/trackpad/stylus, IME modes & soft-mod routing, modifier rail, `KeyBridge` |
| `.agents/maps/audio-gamepad-usb.md` | `app/jni/audio/`, `app/jni/gamepad/`, `usb/` | PulseAudio↔AAudio playback & mic hub, virtual evdev, `UsbServer`/`UsbBridge`/OTG |
| `.agents/maps/portal-x11-clipboard.md` | `portal/`, `x11/`, `api/` | D-Bus portal (`OpenURI`/`FileChooser`/Notifications), `Oronix API` bridge, Documents/Clip, X11 |
| `.agents/maps/nix-distro-store-templates.md` | `distro/`, `store/`, `template/` | Instances, managed bases, shared `/nix`, Flake prefetch, Store, presets, backup |
| `.agents/maps/service-terminal-reliability.md` | `core/`, `platform/`, `LinuxService` | Session lifecycle, `TermServer`/terminals, WakeLock, OEM/phantom reliability, doctor |
| `.agents/maps/ui-settings-i18n.md` | `ui/`, `app/i18n/` | `UiKit`/`FormBuilder`, Global & Instance Settings, `SettingsSearchLogic`, i18n |
| `.agents/maps/updates-security-release.md` | `.github/`, Manifest, ProGuard | 3-tier updates, verified installer, RC/formal releases, CHANGELOG, companion repos |
| `.agents/maps/build-testing-ci.md` | `Makefile`, `tools/`, `app/test/` | No-Gradle build, R8/DEX checks, host C/Java/Janux tests, CI matrix, asset sync |

## 2. Architecture Discipline & Known Debt (Anti-Band-Aid Rule)

**Architectural soundness overrides outdated map notes.** Preserve observable contracts; split, rename, or delete internals as needed and update stale maps in the same change.

Before coding on any **Known Debt**, cross-domain lifecycle, or repeat bug, check the stop triggers below and compare root-cause extraction vs. patching first (propose the structural fix when extraction crosses task scope):

| Stop when the change would… | Structural response |
| :--- | :--- |
| Cancel another layer's implicit magic (e.g., env flag undoing preload injection) | Give one layer explicit policy and test its consumers. |
| Copy a third companion bridge or extractor | Share mechanics while keeping companion permission ceilings separate. |
| Fix a second bug in the same concurrency or lifecycle path | Model transitions and cleanup under one owner/state machine with host tests — never sleeps, retries, or flags. |
| Add a static forwarding method to a root Manifest or JNI anchor | Call the owner directly. If that would create a package cycle, define a narrow interface in the consuming package. |

### Known Debt — Do Not Imitate

| Current debt | Direction when touched |
| :--- | :--- |
| Process-wide static locks in runtime, GPU and Nix code | Narrow synchronization around the protected state and preserve the lock order below. |
| `OronixActivity` `removeAllViews()` rebuilds and switch redraw deferral | Update persistent rows in place while preserving focus and scroll. |
| Scattered `/run/` marker files | Trace readers and writers together before consolidating guest launch policy. |
| Duplicated `*BridgeClient` Binder transport code & Android runtime orchestration | Share companion Binder connection mechanics while preserving each companion's permission checks, and keep extracting host-testable transitions. |

## 3. True Hard Invariants (Non-Negotiable)

`make apk` compiles `core/` alone with only `I18n` and `S`, so a `core/` reference to any other Oronix package fails to compile. The 7 static checks in `tools/check-arch.sh` run in `make test-java` (including JDK-free ARM64 CI):

| Check | Requirement |
| :--- | :--- |
| 1–2. Packages & Anchors | Match package to directory; zero internal wildcard imports; keep 6 Manifest (`OronixApp`, `MainActivity`, `ShortcutLaunchActivity`, `OronixDocumentsProvider`, `OronixClipProvider`, `LinuxService`) and 4 JNI (`WaylandServer`, `PulseServer`, `PtyBridge`, `GamepadServer`) anchors in `today.honkai.oronix`. |
| 3. `store/` boundary | Only the root, `ui/` and `template/` packages may reference `store/` from outside it. |
| 4. Pure-JVM | Register pure-JVM production classes once in `tools/pure-jvm-classes.txt`; zero `android.*` refs in manifest classes or `app/test/`; tests auto-discover via `PureJvmTestRunner` on JDK 11+. |
| 5–6. UI & Manifest | Zero AndroidX, `AlertDialog`, or `Spinner` in `app/java/` (`--release 11 -Xlint:deprecation`); main Manifest/APK declare zero `BIND_ACCESSIBILITY_SERVICE`/`AccessibilityService` and zero USB permissions. |
| 7. Agent docs | `tools/check-agents.py` enforces budgets, prose density, live paths, 1:1 map index, module ownership, and `<= 12` internal source file refs per map. |

- **Security & redaction**: redact credentials, tokens, proxies, and private paths in every diagnostic report/upload (`DiagnosticsLogic.redact()`); keep secrets out of logs and backups.
- **Nix & UI responsiveness**: use `--max-jobs 0` (never `--max-jobs 1` + fallback); lazy-load JNI bridges; keep I/O, `/proc`, logcat, probes, and Nix off the UI thread.
- **Active lock ordering** (while static locks remain): keep HTTP prefetch and `GUEST_GPU_LOCK`/`HOST_TURNIP_LOCK`/`HOST_SYSVK_LOCK` outside `SharedNixStore.NIX_LOCK`; keep `WaylandServer.class → HOST_SYSVK_LOCK` acyclic; never hold Wayland `g_lock` across GPU, Binder, or blocking calls.
- **Zero internal compat shells**: update all in-repo callers/tests together and delete dead overloads immediately (preserve persisted user-data/wire migrations and Android API compat).
- **16 KB & ELF baselines (`make android-bins`)**: all arm64 `.so`s require `-Wl,-z,max-page-size=16384`; `libjanux.so` has 0 libc/`PT_INTERP`/`R_AARCH64_*`; `libzinkkopper.so` & `libvgbm.so` have 0 `DT_NEEDED`/Android-RELR (`libvgbm.so`: 0 internal `JUMP_SLOT`/`GLOB_DAT`); `libwlbridge.so` has 0 static EGL/GLES/Vulkan `DT_NEEDED`; `libhardware.so` exports unversioned `hw_get_module` + `call_once` with 0 `VERDEF`.

## 4. Common Commands & Specialized Rules

```bash
make i18n                # Compile & validate modular i18n tables (JDK 11+)
./tools/check-arch.sh    # All 7 static architecture & doc checks
make test-java           # Arch gates + scripts + all tools/test_*.py + isolated JVM suites
make test-jni            # Host C bridge tests (Wayland, GPU shims, audio, PTY, gamepad)
make test-janux          # Host janux build + C regression suite (or make -C janux test SUITE=fs)
make test                # Full host pyramid (janux + jni + java)
make android-bins && make apk   # Release arm64 .so + R8/DEX-checked APK (BUILD_TYPE=debug for D8)
```

- **Ubuntu CI `_FORTIFY_SOURCE=3` & ARM64 `-Werror`**: always inspect `read`/`write`/`chdir`/`ftruncate`/`chown`/`getcwd` return values and never pass literal `NULL` to `__nonnull` wrappers (details in `.agents/maps/build-testing-ci.md`).
- **UI, Settings, Release, CHANGELOG & Companion Repos**: follow `.agents/maps/ui-settings-i18n.md` for settings/i18n/doc sync, and `.agents/maps/updates-security-release.md` for RC vs. formal version bumps, bilingual 2-level `CHANGELOG.md` (`Refs: OX-XXXXXX`), and external companion repositories.
