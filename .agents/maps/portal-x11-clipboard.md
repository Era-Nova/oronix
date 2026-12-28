<!-- owns: app/java/today/honkai/oronix/portal/, app/java/today/honkai/oronix/x11/, app/java/today/honkai/oronix/api/ -->
<!-- tests: make test-java -->

# Portal, X11 Bridges, Clipboard & Oronix API

## Boundaries

`portal/` translates per-instance D-Bus requests to Android documents, dialogs and notifications. `x11/` handles X11 input, drops and clipboard exchange. `api/` brokers guest access to the companion. Keep codecs, policy, validation and XDND session logic Android-free. Trace grants and FD lifetime through the service, guest and recipient.

## Portals and file containment

- Run one `dbus-daemon` per active instance with D-Bus SASL and wire framing. Report unexpected kills to reliability monitoring. Serve `org.freedesktop.portal` OpenURI, FileChooser v3 and Settings (Read, ReadAll and service theme broadcasts).
- Keep `app/java/today/honkai/oronix/OronixDocumentsProvider.java` and `app/java/today/honkai/oronix/OronixClipProvider.java` pinned at root. Documents authority `today.honkai.oronix.documents` requires `MANAGE_DOCUMENTS`. Scope document IDs to instance home and downsample thumbnails.
- For both providers and OpenFile, enforce canonical root containment and block `.ssh`. Check `lstat`, open with `O_NOFOLLOW | O_CLOEXEC` and verify `S_ISREG` by fstat. Receive guest FDs with `MSG_CMSG_CLOEXEC` and validate inside instance home before Android handoff.
- Strip userinfo, path, query and fragment from OpenURI log labels. Retain ports only for loopback.
- Keep FileChooser registered for portal-only clients like Zed. Default to native Wayland dialogs via zenity, then kdialog, then Android SAF. Support explicit SAF selection.
- Prevent recursive portals in chooser children with `GTK_USE_PORTAL=0` and `GDK_DEBUG=no-portals`. Quote each argv token. Put `--` before kdialog paths and keep `*` in Qt name filters to avoid MIME interpretation. Guard cancellation against PID reuse. Read output using `O_NOFOLLOW` and fstat.
- Serve `org.freedesktop.Notifications` 1.2 and portal Notification v1 on normal and urgent Android channels. Support replacement, bounded expiry, actions, flood limits and Privacy Mode redaction. Keep the receiver unexported, verify 128-bit session nonces in constant time and avoid notification trampolines on Android 12+.

## Oronix API

- Per-instance `/run/user/0/api.sock` uses `SOCK_SEQPACKET` and `SCM_RIGHTS` under `BridgeEndpointRegistry` (`SharedServiceLease`). Require global enablement and verify exclusive UID and sole signer SHA-256 of zero-network `today.honkai.oronix.api` before binding. Disabled means zero threads or Binder wakeups. Close ParcelFileDescriptors on every broker and async client path.
- Keep `api/` free of `platform/` imports. Inject host foreground and privacy-lock checks per endpoint/call via `ApiHostPolicy` (fail-closed when absent). Respect all five companion policy ceilings from `DOMAIN_DEVICE` through `DOMAIN_NEARBY`. Present `EVENT_ACTION_REQUIRED` only for a matching pending call while foreground and unlocked.
- Verify embedded `oronix-api-tools` offline through `core/` `CompanionToolsExtractor` (≤4 MiB static arm64 ELF64, no PT_INTERP or DT_NEEDED, exact `0555` binary and symlink inventory). Bind `/run/oronix/api-tools:ro` with `oronix-api` and only enable the 24 `termux-*` symlinks when compatibility is on.

## X11, drops and clipboard

- `DndBridge` and `X11ImeBridge` read session state through `X11SessionAccess.current()`. `OronixApp` installs the `platform/` implementation in the main process. Before installation lookups return no session or sockets. Keep `x11/` free of `platform/` imports.
- Supervise `xwayland-satellite -glamor none -nolisten tcp` per instance. Respawn on process exit or Unix socket loss. Without DRI3, append `lvp_icd.aarch64.json` for X11 fallback while retaining Wayland hardware ICDs.
- Respect the 104-byte X11 Unix socket limit. Query XTEST, inspect master and both XTEST and Xwayland slaves, and avoid occupied or modifier keycodes. Use up to 32 temporary slots, reload XKB and pace press/release pairs one character at a time for WPS Qt5 XEmbed.
- Keep virtual-modifier shortcuts FIFO with XTEST commits (queue limit 64). Route Android and desktop drops to `wl_data_device` or serialized XDND. Complete the atomic handshake at drop time, without hover-time XdndPosition previews.
- Sync UTF-8 text and PNG/JPEG/BMP up to 16 MiB. Inspect MIME and URI before text coercion. Android `coerceToText()` turns image URIs into pasted strings. Verify magic and size both ways. Stage host images asynchronously with dimension and pixel limits. Bound guest cache by file count and bytes and expose via `content://today.honkai.oronix.clipboard/...`.
- Keep ext and zwlr data control off by default. Hide primary selection from Box64 and never forward it to Android via `CB_CLIP_*`.

## Known Debt (Do Not Imitate)

- Janux can silently restore Zink. Until launch policy is unified, Xwayland needs `ORONIX_DISABLE_ZINK_SHIM=1` and must unset `LD_PRELOAD`, `MESA_LOADER_DRIVER_OVERRIDE`, `GALLIUM_DRIVER` and `DISPLAY`. Avoid more counteracting flags.
- Trace marker readers before replacing `<rtDir>/xwayland-display` or `/run/user/0/portal-use-android-filechooser`. Only the chooser opt-in marker with no external projection permits `GTK_USE_PORTAL=1` and `GDK_DEBUG=portals`.
- Keep XDND serialized under `X11_DND_LOCK` while it exists. Consolidate duplicated companion Binder client mechanics (`ApiBridgeClient`/`UsbBridgeClient`/`KeyBridgeClient`) without sharing permission decisions.

## Verification

```bash
# Architecture checks + pure-JVM tests (DbusCodec, DocumentsLogic, PortalFileChooserLogic, ClipboardLogic, DndLogic, X11WireCodec)
make test-java

# Targeted pure-JVM runs
java -cp build/test-classes today.honkai.oronix.portal.DbusCodecTest
java -cp build/test-classes today.honkai.oronix.portal.DocumentsLogicTest
java -cp build/test-classes today.honkai.oronix.portal.PortalFileChooserLogicTest
java -cp build/test-classes today.honkai.oronix.portal.PortalNotificationLogicTest
java -cp build/test-classes today.honkai.oronix.api.ApiBridgeLogicTest
java -cp build/test-classes today.honkai.oronix.api.ApiServerLogicTest
java -cp build/test-classes today.honkai.oronix.api.ApiToolsLogicTest
java -cp build/test-classes today.honkai.oronix.x11.ClipboardLogicTest
java -cp build/test-classes today.honkai.oronix.x11.DndLogicTest
java -cp build/test-classes today.honkai.oronix.x11.X11SessionAccessTest
java -cp build/test-classes today.honkai.oronix.x11.X11WireCodecTest

# Host C Wayland clipboard & primary-selection isolation suites
make test-jni
./build/wl_clipboard_test && ./build/wl_primary_selection_test
```
