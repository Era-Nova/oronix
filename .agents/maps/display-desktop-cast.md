<!-- owns: app/java/today/honkai/oronix/display/, app/java/today/honkai/oronix/desktop/, wm/ -->
<!-- tests: make test-java && make test-jni -->

# Display, External Projection, `scrcpy` VD & Desktop WM

## Display ownership

- `app/java/today/honkai/oronix/display/WaylandActivity.java` hosts a rootless window. `display/` owns surface lifetime, task matching, popups, viewport, HUD and external projection including the phone touchpad and tablet controls.
- `app/java/today/honkai/oronix/desktop/DesktopHostActivity.java` hosts a desktop session. `desktop/` owns the WM process and its connection to the compositor. `wm/oronix-wm-niri/` is the reference Linux peer.
- Neither package may depend on `store/`. Keep task matching and display/desktop policy free of Android references. Trace launch, surface detach and close through `WaylandServer` when changing lifetime.

## Window attribution

- Only `AppProcessRunner.launchApp` registers a `PendingLaunch`. The desktop menu requests the launch once through the service.
- `WaylandWindowRegistry` uses `WindowTaskMatcher` to choose the owner in order of Xwayland PID, Xwayland SID, running app (PID, PGID, SID), parent window, then sole running instance.
- Leave unknown owners empty until asynchronous `ProcInstanceMapper` resolution. Consume metadata only within the identified instance, matching app ID for up to 30 s or falling back to its latest launch within 12 s.

## Android routing and lifecycle

- Rootless and single-window external presentation render directly through `ASurfaceControl`. Reserve the EGL sink for desktop composition. On API 35 use `View.setRequestedFrameRate` and `WindowManager.LayoutParams.setFrameRatePowerSavingsBalanced(false)` for adaptive refresh.
- Preserve caller display ID with `ActivityOptions.setLaunchDisplayId` when opening desktop, rootless or terminal activities from secondary displays including `scrcpy --new-display`.
- Exclude scrcpy virtual displays from auto-projection and phone touchpad activation. Preserve USB-C DP Alt Mode, HDMI and wireless Miracast detection. Yield by default to DeX and Android Desktop.
- Marshal close requests and notifications to the main thread to protect the Android view tree. Apply configuration changes without recreating the desktop host. Recreation destroys the surface and active WM session.

## External Linux WM protocol

- Launch `.desktop` entries tagged `X-Oronix-Desktop-WM=true` via the PTY pipe or allow manual socket attach. Export `ORONIX_WM_SOCKET=/run/user/0/oronix-wm.sock` and `WAYLAND_DISPLAY=wayland-0`.
- Bound rapid-crash retries to three (300, 800, 2000 ms), resetting after 10 s uptime.
- Keep `oronix-wm-v1` scene layers aligned 1:1 with `WLGPU_SCENE_{I,F}_*` for the lazy-loaded EGL/GLES2 sink. Plain read/write avoids Janux SIGSYS on hot frames. Use `SCM_RIGHTS` only once per `ORWM_C2H_OVERLAY_ATTACH`.

## Known Debt (Do Not Imitate)

The 600 ms background activity launch grace period masks false alerts when secondary dialogs arrive during another window’s pause/resume transition. Preserve that behavior. If races recur, model the in-flight launch and its outcome explicitly before adjusting timers.

## Verification

```bash
# Pure-JVM display & desktop unit tests + arch gate
make test-java

# Native Wayland external-display, HUD, desktop sink & wm-ipc tests
make test-jni

# Reference external Linux WM host unit tests
make -C wm/oronix-wm-niri test
```

See `docs/desktop-and-casting.md` for user-visible behavior.
