<!-- owns: app/java/today/honkai/oronix/core/, app/java/today/honkai/oronix/platform/, app/assets/term/, app/assets/scripts/ -->
<!-- tests: make test-java && make test-ptybridge-jni -->

# Service, Terminal, Reliability & Diagnostics

## Boundaries and lifetime

- `app/java/today/honkai/oronix/LinuxService.java` owns foreground service commands, notifications and runtime policy changes. In `app/java/today/honkai/oronix/platform/`, query `SessionManager` for instance state, `AppProcessRunner` for launch events and running apps, `TerminalSessionManager` for PTYs, `WakeLockController` for lock state and `ProcInstanceMapper` for PID attribution.
- `app/java/today/honkai/oronix/core/` supplies configuration, persistence and shared utilities with zero reverse dependencies. `make apk` compiles it alone with `I18n` and `S`, so it cannot reference other Oronix packages. `GuestCommandRunner` in `platform/` executes guest commands over PTY pipes and records failures.
- `OronixApp` compares `Application.getProcessName()` with the package name. Only the main process initializes app state and handles configuration and memory callbacks. Keep script I/O and JNI loading off the cold start path.
- Atomically sync `app/assets/scripts/bin/` into `/etc/oronix/scripts/` (0755, prune stale scripts) before guest pipe launch and during runtime config sync. Clean stale runtime and retired cache directories in the background.
- `CompanionLinkLifecycle` owns demand, bindings and registration identity. Disabling a bridge atomically withdraws the session and fails connection waiters. Keep persistent listeners and never replay submitted calls. `CompanionBinderTransport` verifies packages off main before binding and registration. Its serial IPC queue owns each registered session through initialization and unregister, including late results after disconnect.
- Use the least privileged active subset of `specialUse|microphone`. Preserve notification actions `ACTION_STOP_ALL`, `ACTION_DISABLE_MIC`, `ACTION_DISABLE_USB` (disconnect both device and storage sessions), `ACTION_DISABLE_API` and `ACTION_RESTORE_AUDIO`.
- Dispatch `today.honkai.oronix.LAUNCH_APP` and `oronix://launch` only to visible, non-terminal GUI catalog apps.

## Instance ownership

- `InstanceLifecycleState` publishes only `RUNNING` sessions to launches and notifications; a stop during `STARTING` cancels publication. `SessionSubsystems` builds sessions on `SessionResourceStack` (two-phase LIFO: bridges/dirs, orphan-kill barrier, then daemons) so rollback and stop share one reverse drain. Each instance owns one lease per acquired bridge. USB/API use `BridgeEndpointRegistry`.
- Reserve the first custom `/run/user/0` bind before collecting services. Only a managed runtime acquires Wayland and Pulse leases, mounts GPU shims and hosts the instance daemons.
- `WaylandLifecycle` separates holders from live runs. Initial failure withdraws provisional leases and leaves CLI available. The compositor reports shared socket cleanup errors separately from instance teardown and rechecks ownership on the next demand. Existing leases survive loop failure for recovery on demand.
- Validate the target session and its actual socket binding before launching a built-in desktop or GUI. Ordinary apps with explicit external displays retain their launch path. Gate Xwayland and runtime markers by the successful run.
- `SessionManager` detaches a running session into `STOPPING` once. Detachment closes admission. Signal every task before waiting for any rollback or reader. Service destruction queues the wait behind the active command. Release session resources only after the tasks finish. Only the matching session can finish teardown. If cleanup throws, wake the waiter with failure and retain the busy slot. Never infer filesystem safety from the running count.
- Reset and delete reserve the next stopped transition through `runExclusiveInstanceMutation`. Abort on contention, interruption or a 15-second stop timeout. Hold `MUTATING` through all rootfs and store changes.
- Route microphone, audio focus and CPU wake lock writes through `LinuxService`, including notification actions and config imports. `PrefsStore` and `PlatformPrefs` setters only persist values.

## Terminal and process contracts

- `GuestProcess` owns signals, reaping and I/O for commands, terminals, GUI launchers, daemons and chooser helpers. Requesting stop leaves the real exit status intact. The reader finishes output independently of exit. Synchronous teardown waits for both.
- Revalidate a window stop against the original session, compositor generation, window, client start time and launch. Only PID or PGID can select a managed group. An independent native client can be stopped directly after protected PID checks. Never redirect a stale action or signal an X11 proxy.
- Shared shells and dedicated scripts use a loopback `TermServer` serving offline `app/assets/term/`. Closing transport never announces child exit. Activity recreation detaches the WebView. Reattach by document and request identity to the live terminal or replay its failure or exit. Close a retired document without relaunching the script.
- Keep only unbound requests in the service queue. Each published `InstanceSession` owns its terminals, desktop hosts and GUI launches through `SessionTasks`. Match callbacks and cancellation to the original request and session even after an ID is reused. Cancellation revokes that request’s window metadata. Successful launchers can exit before their windows appear. Report that exit immediately and continue consuming inherited logs until EOF or teardown.
- Bind only `127.0.0.1:0` and require a 128-bit `SecureRandom` token. Reject duplicate Origin headers. WebSocket Origin may be absent or exactly `http://127.0.0.1:<port>` or `http://localhost:<port>`. Reject `null` and cross-origin values.
- Attribute live children via `/proc` and track guest `SIGKILL` separately from Android `ApplicationExitInfo`. On PTY spawn failure report `execve` errno to stderr using async-signal-safe operations before `_exit(127)`.
- Count dedicated and shared terminals in diagnostics. Record script open, failure and exit events with bounded ANSI-stripped tails for abnormal exits.

## Android and OEM pitfalls

| Signal | How to interpret it |
| --- | --- |
| `:gpu_probe`, WebView `[ISOLATED NOT NEEDED]` or `:sandboxed_process*` | `ReliabilityLogic.isMainAppProcess` excludes these exits before classification and before advancing `KEY_LAST_SEEN_APP_EXIT_TS`. Diagnostics label them as isolated. |
| MagicOS or EMUI `iAwareF[SystemManager]` and `iAwareF[SystemManagerSwipeUp]` | Distinguish force-stops from benign clear-data exits. |
| HyperOS or MIUI `SwipeUpClean` and vivo `single-cleaner` | Classify as `OEM_SWIPE_FORCE_STOP`. Leave normal remove-task and update exits at `NONE`. |
| `MiResMonitor`, `PowerKeeper` or `Millet` | Distinguish wake lock from background kills across `OTHER`, `USER_REQUESTED`, `EXCESSIVE_RESOURCE_USAGE`, `FREEZER` and signals 9/137. |
| Unconfirmed `SIGNALED` | Use low confidence. Derive `bg=` from exit importance and label later RAM readings `postRestartMem=`. |
| Phantom process monitor | API 31 lacks `READ_DEVICE_CONFIG` access, so report `UNKNOWN`. On later APIs prefer `Settings.Global`, then `persist.sys.fflag.override.settings_enable_monitor_phantom_procs` via NDK, then enabled. Hide the /32 cap below 31 or when disabled. |

## Diagnostics and privacy

- MagicOS and HyperOS can suppress logcat. Keep bounded app, event and Wayland memory rings and separate abnormal exits (five entries, up to 20 lines each with PID, signal, uptime and user-stop status).
- Preserve native Wayland errors, throttled dmabuf failures and first-frame summaries in the 32 KiB Modified-UTF-8-safe ring under a leaf lock. Reading logs must return empty if the bridge is unloaded.
- Collect off the UI thread. Include runtime ABI, bootstrap cache, per-instance environment, GPU variant and presentation sync, vGBM, abnormal exits and only the configured/absent status of GitHub auth. Record sanitized GPU and distro events outside locks.
- Pass **every report and upload** through `DiagnosticsLogic.redact()`. Strip URL userinfo, auth, cookie, token, password, secret and proxy values, Nix `(extra-)?access-tokens=` lines, `gh[pousr]_*` and `github_pat_*` tokens, home usernames and external storage subpaths. Preserve `/nix/store`, `/etc`, `/proc`, package name and stack traces.
- User-requested uploads POST redacted text to `https://oronix-doctor.honkai.today/diag` (zero-storage worker, HTTPS only, no redirects). Truncate safely at 64 KiB UTF-8. Accept only `^OX-[0-9A-F]{4,8}$` references.

## Known Debt (Do Not Imitate)

- A settled dedicated terminal replays the exit event and releases the transport. If a successful short command finishes before the WebView connects, its scrollback is unavailable.
- Pure JVM tests cover `InstanceLifecycleState`, `SessionTasks`, `SessionResourceStack`, `SharedServiceLease`, `BridgeEndpointRegistry`, `CompanionLinkLifecycle`, `WaylandLifecycle` and `WaylandSession`. End-to-end Android service orchestration and runtime filesystem projections remain outside the host suites. Keep extracting pure-JVM state transitions when adding new lifecycle logic.

## Verification

```bash
# JVM tests observe teardown waiting for desktop shutdown and launch rollback.
make test-java
# Host JNI tests cover reader shutdown, GUI exit callbacks and inherited output.
make test-ptybridge-jni

# Focused pure-JVM tests
java -cp build/test-classes today.honkai.oronix.platform.ReliabilityLogicTest
java -cp build/test-classes today.honkai.oronix.platform.DiagnosticsLogicTest

# Native wl_log ring & ptybridge host C tests
make test-jni
./build/wl_log_test && ./build/ptybridge_test
```
