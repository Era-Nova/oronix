# Janux

`janux` is a self-contained, zero-libc, freestanding `static-pie` in-process Linux runtime for `x86_64` and `aarch64` (`arm64`). It requires no Android SDK, no JDK, no `ptrace`/`proot`, and no root privileges.

## Architecture

### Single-Translation-Unit (Unity Build) & Seccomp BPF Model

`janux` compiles through a single entry file ([janux.c](janux.c)) that `#include`s all headers (`include/jx_*.h`) and modules (`src/jx_*.c`) in strict acyclic topological order into ONE translation unit:

- **Zero relocations & zero `PT_INTERP`**: Built with `-ffreestanding -nostdlib -fPIE -static-pie -Wl,--no-dynamic-linker` and verified by `readelf -r` (0 `R_X86_64_*`/`R_AARCH64_*`) and `readelf -l` (0 `INTERP`).
- **Reverse-range Seccomp BPF (`[__executable_start, _etext)`)**:
  1. The host BPF program checks `arch` and `nr` first (allowing Linux 5.11+ constant-action allow-bitmap caching for hot untrapped syscalls such as `read`, `write`, `mmap`, `futex`, `pipe`, `epoll`, `fork`, `pthread_create`).
  2. Only trapped syscalls jump to the shared tail that compares `instruction_pointer` against `[g_host_text_lo, g_host_text_hi)` (derived from linker symbols `__executable_start` and `_etext`).
  3. Raw syscalls issued inside `janux`'s own `.text` execute directly in the host kernel; guest syscalls outside that range trap with `SECCOMP_RET_TRAP` (`SIGSYS`) into `sigsys_handler` on `janux`'s protected `sigaltstack` arena.
  4. Nested guest `seccomp` filters are transparently wrapped with the same host-text `ALLOW` prefix and dry-run in an in-process cBPF VM for trapped syscalls.
- **Passive Android Zygote `robust_list` Fallback (`src/jx_robust.c`)**:
  - `janux`'s own BPF intentionally does **not** trap `set_robust_list` or `get_robust_list`: on native Linux both stay in the kernel constant-action allow bitmap (zero `SIGSYS` overhead, zero `.bss` pages faulted, full kernel `exit_robust_list()` preserved).
  - Under Android Zygote's `app_seccomp_filter` (`SECCOMP_RET_TRAP` on `nr=99/100`), `jx_robust.c` stores per-TID `struct robust_list_head *` pointers in a process-private 4096-slot `.bss` hash table (Knuth backward-shift deletion, dynamic `tgkill(..., 0)` dead-TID reaping, PID-tagged fork-safe spinlock, `execve` reset, and lock-free guest memory writes compatible with `PAGE_GUARD`/`protectDB`).
  - **Scope & limits**: supports up to 4095 simultaneously live threads with non-NULL heads, satisfies glibc NPTL and Steam (`steamclient.so`) IPC robust-list checks, and returns `-EPERM` for cross-process `get_robust_list`; because Zygote prevents `set_robust_list` from reaching the kernel, ungraceful thread death (`SIGKILL`/crash) while holding a `PTHREAD_MUTEX_ROBUST` lock cannot trigger kernel `FUTEX_OWNER_DIED` / `EOWNERDEAD` recovery.
- **Layered Path Resolution Fast-Paths (`src/jx_path.c`, `src/jx_dir_cache.c`)**:
  - **Layer 1 (zero-cache)**: `RP_DEFER_LEAF` skips leaf `readlinkat` and executes `stat`/`newfstatat`/`statx`/`open`/`openat`/`access(F_OK)` optimistically with `NOFOLLOW` (falling back on `S_ISLNK`/`-ELOOP`/`-ENOTDIR`). For host-passthrough leaves (`leaf_is_pass`, e.g. `/proc/self/fd/*`, `/proc/mounts`, `/dev/std*`, `/sys/class/*`), `open`/`openat` omits the guaranteed-`-ELOOP` `O_NOFOLLOW` probe and avoids a redundant second path walk.
  - **Layer 2 (zero hidden FDs)**: deep uncached paths (`depth >= 4`) open `host_parent` with `O_PATH|O_DIRECTORY|O_NOFOLLOW`, verify exact `d_path` equality via `readlinkat("/proc/self/fd/<pfd>")`, perform the leaf op relative to `pfd`, and close `pfd` before returning from `SIGSYS`.
  - **Layer 3 (`JANUX_ENABLE_DIR_CACHE=1`)**: caches verified non-symlink directories inside `g_rootfs` in a lock-free 512×2 `.bss` seqlock table keyed by a 1-page `MAP_SHARED` epoch (`<ipc_dir>/dirgen`), bumped on `symlink*`/`link*`/`rename*`/`rmdir`/`chroot`/mount mutations and automatically bypassed in dynamic mount mode or on read-only rootfs.
  - **Known limit (`/proc` magic links)**: `/proc`, `/sys` and `/dev` are host passthroughs, so once a path enters `/proc` the remaining components are resolved by the host kernel without guest symlink handling. Paths such as `/proc/self/root/...` or `/proc/self/cwd/../../..` therefore traverse the host filesystem rather than the guest rootfs (the virtual `/proc/.../status`, `auxv` and `/proc/sys/kernel/hostname` views are bypassed through that spelling; the canonical paths are unaffected).
- **SELinux `linkat` Copy Fallback & Virtual `st_nlink` (`src/jx_dispatch_fs.c`, `src/jx_cred.c`)**:
  - Android `untrusted_app`/`shell` SELinux denies hard links (`linkat` → `-EACCES`/`-EPERM`), so `host_linkat_or_copy()` and `host_linkat_fd_or_copy()` fall back to `copy_file_range(2)` (read/write on older kernels), copying symlinks as symlinks and rejecting directories with `-EPERM`.
  - Because copied aliases are distinct inodes (`st_nlink == 1`), a process-local 64-group `.bss` table records each copied link's `(dev, ino)` pair; `patch_fake_stat()`/`patch_fake_statx()` report `st_nlink` as the number of live group members, and `unlink`/`unlinkat` plus rename-overwrite drop members (clearing a group at one member). This preserves shadow-utils' `link(tmp, lock)` + `stat(tmp).st_nlink == 2` lock protocol (`useradd`/`adduser`/`usermod` on Debian rootfs) without kernel hard links. **Scope & limits**: the table follows in-process `execve` but is not shared with forked processes; at most 64 groups × 8 members; `stat` pays only a `g_hlx_count == 0` branch while no copy-link exists.
- **AF_UNIX Filesystem Socket Emulation over the Abstract Namespace (`src/jx_dispatch_fs.c`)**:
  - Android SELinux denies `bind()` on filesystem `AF_UNIX` paths for the `shell`/`untrusted_app` domains (no `sock_file` create in `shell_data_file`/`app_data_file`), so `tmux`, `ssh-agent`, `gpg-agent` and Python ≥ 3.14's default `multiprocessing` `forkserver` (which binds a listener under `$TMPDIR`) fail with `EACCES`.
  - On `bind()` → `-EACCES` the dispatcher binds a deterministic abstract name (`\0janux-unix-<FNV-1a-64(host path)>`) and creates a regular placeholder file at the path so `chmod`/`stat`/`unlink` and stale-socket checks keep working; `connect()` on a placeholder (regular-file) path is routed to the same abstract name. `getsockname()`/`getpeername()` report the filesystem path the program passed instead of the internal abstract name. Native binds (abstract sockets, `/dev/socket/*`) are untouched. **Scope & limits**: the hash -> path map is a 16-entry per-process table (paths over 107 bytes are truncated), so a peer's path is only translated in a process that bound or connected it; `lstat()`/`ls` show the placeholder as a regular file rather than `S_IFSOCK`, and the placeholder must be creatable (writable directory inside the rootfs or a bind).
- **Virtual `NETLINK_AUDIT` Socket Fallback (`src/jx_netlink.c`, `src/jx_dispatch_fs.c`)**:
  - Android SELinux denies `socket(AF_NETLINK, SOCK_RAW, NETLINK_AUDIT)` with `EACCES` even for app/shell domains (kernels built without audit return `EAFNOSUPPORT`/`EPROTONOSUPPORT`). libaudit's `audit_open()` returns `-1`, and shadow-utils (`useradd`/`groupadd`/`usermod`/`passwd` on Debian/Ubuntu rootfs) abort with `Cannot open audit interface - aborting.` unless `errno` is `EINVAL`/`EPROTONOSUPPORT`/`EAFNOSUPPORT`.
  - BPF traps only `socket(AF_NETLINK, *, NETLINK_AUDIT)`; the dispatcher runs the real syscall first and, only on denial (`EACCES`/`EPERM`/`EAFNOSUPPORT`/`EPROTONOSUPPORT`), returns an unconnected `AF_UNIX` `SOCK_DGRAM` fd (`SOCK_CLOEXEC`/`SOCK_NONBLOCK` preserved), tracked by `(dev, ino)` in an 8-slot `.bss` table so `dup()`/`fork()`/fd reuse keep identifying it. `audit_open()`'s `fcntl(F_SETFD, FD_CLOEXEC)` succeeds; `bind()`/`getsockname()` answer as `AF_NETLINK`; `sendto(..., sockaddr_nl, 12)` returns 0 without sending. libaudit's `__audit_send()` treats a short non-error send as success (`audit_send()` returns the positive sequence number), so `audit_log_*()` reports success without `check_ack()`'s `poll()`/`recvfrom()` wait (a full-length return would wait up to 80 × 500 ms; an error return makes `chpasswd`/PAM fail with `PAM_SYSTEM_ERR`). A successful native socket is never replaced; no netlink traffic or audit log is emitted.
- **Breakpad `PTRACE_ATTACH`/`PTRACE_SEIZE` Guard & Synthetic `/proc/net/tcp[6]` (`src/jx_net_tcp.c`)**:
  - Conditionally traps `__NR_ptrace` strictly for `PTRACE_ATTACH`/`PTRACE_SEIZE` (keeping `PTRACE_TRACEME`/`CONT`/`PEEK*` untrapped) and returns `-EPERM` by default so Breakpad crash dumpers exit cleanly instead of freezing threads in SIGSYS+SIGSTOP deadlock; opt-in via `ORONIX_ALLOW_PTRACE_ATTACH=1` (dynamically refreshed post-commit on `execve`).
  - Lazily maps `<ipc_dir>/net_tcp` (`MAP_SHARED`, 512 64-byte slots, PID-tagged cross-process atomic spinlock + per-slot seqlock with `SIGKILL`/odd-`seq` recovery) to synthesize `/proc/net/tcp`, `/proc/net/tcp6`, and `/proc/(self|thread-self|<pid>)/net/tcp[6]` strictly on host `-EACCES` (Android 10-16 Enforcing SELinux), enabling `lsof -i TCP@...` with zero traps on `read`/`write`/`recvfrom`/`close`.
- **Android SELinux `memfd` Read-Only Reopen Fallback (`src/jx_procfs.c`, `src/jx_main.c`)**:
  - Standard AOSP SELinux (Android 10–17) denies `open("/proc/self/fd/<memfd>", O_RDONLY)` (`appdomain_tmpfs:file` / `memfd_file` lacks `open`), triggering a Parent-vs-Child `F_GET_SEALS` mismatch crash in Firefox ≥ 155 (Mozilla Bug 2045119).
  - `c_main()` runs a one-time ~3 µs startup capability probe (`probe_memfd_caps`) before installing seccomp. On Linux ≥ 5.1 (and AOSP-backported 4.14/4.19 supporting `F_SEAL_FUTURE_WRITE`), **zero BPF instructions are added**: `host_open_with_proc_fallback()` reacts only on `-EACCES` for own-process `/proc/(self|thread-self|<pid>|<tid>)/fd/<N>` opens matching a strict `O_RDONLY` flag allowlist (`O_ACCMODE | O_CLOEXEC | O_NONBLOCK [| O_LARGEFILE]`), duplicates the fd first (`F_DUPFD[_CLOEXEC]`, eliminating close/reuse TOCTOU), and verifies the duplicated fd's `readlinkat` targets `"/memfd:mozilla-ipc"` (`' '` or `'-'`) with sealable or write-sealed `F_GET_SEALS`. All Gecko processes stay 100% on RAM-backed sealed `memfd` (`F_SEAL_SHRINK | F_SEAL_GROW`, plus `Platform::Freeze()` applying `F_SEAL_FUTURE_WRITE`, which clears `VM_MAYWRITE` in `shmem_mmap()` so `mprotect(PROT_WRITE)` fails `-EACCES` and `mmap(RW)`/`write`/`ftruncate`/`fallocate` fail `-EPERM`), while Chromium (`shared-memory-region`) and non-Gecko memfds remain untouched (`-EACCES`).
  - On rare unpatched `< 5.1` kernels where `open("/proc/self/fd/<memfd>", O_RDONLY)` returns `-EACCES` **and** `F_ADD_SEALS(F_SEAL_FUTURE_WRITE)` fails, `janux` conditionally traps `__NR_memfd_create` and returns `-ENOSYS` strictly for `"mozilla-ipc"` / `"mozilla-ipc-*"` so Parent and Child cleanly agree on `/dev/shm` with genuine `O_RDONLY` handles.
  - **Anti-pattern warning**: never combine this fallback with `MOZ_SHM_NO_SEALS=1` on Linux ≥ 6.3 (`MFD_NOEXEC_SEAL` implicitly clears `F_SEAL_SEAL`, causing Firefox's `Freeze()` to skip `F_SEAL_FUTURE_WRITE` on the duplicated fd).
- **Virtual `/proc/.../auxv`, `status` & Hostname, Symlink `st_size` Normalization (`src/jx_procfs.c`, `src/jx_elf.c`, `src/jx_path.c`)**:
  - `/proc/(self|thread-self|<pid>|<tid>)/auxv` serves a snapshot of the guest auxv built by `build_guest_stack()`; `AT_EXECFN` is the pathname string passed to `execve` (switched to the interpreter path on `#!`/binfmt hops), matching Linux. Rust std (Ubuntu 26.04's uutils coreutils multicall applets) picks its applet from `basename(AT_EXECFN)`.
  - Some Android filesystems (f2fs on e.g. vivo kernels) report a padded inode size for symlinks (18/34 bytes); `stat`/`lstat`/`statx`/`fstat` normalize `st_size` to the real `readlink()` length so tools such as `dpkg-realpath` (which asserts `st_size == readlink()` result) work.
  - Under `--fake-root`, `/proc/(self|thread-self|<pid>|<tid>)/status` rewrites the `Uid:`/`Gid:`/`Groups:` lines to the virtual credentials (the host kernel reports the real Android uid 2000 there); the first 8 KiB of the host status are rewritten into a memfd.
  - `uname()` and `/proc/sys/kernel/hostname` report a virtual nodename seeded from `<rootfs>/etc/hostname` (or `<ipc_dir>/hostname`). `sethostname()` under `--fake-root` stores the override in `<ipc_dir>/hostname`, shared by all processes of the deployment; inside a virtual `CLONE_NEWUTS` namespace the override stays process-local.
- **In-Process Dynamic Mount Table, Virtual Namespaces & Userspace OverlayFS (`src/jx_mount.c`, `src/jx_overlay.c`, `JANUX_ENABLE_DYN_MOUNT=1`)**:
  - Zero overhead in static mode; lazily promotes `/`, `-b` binds, and implicit `/proc`/`/sys`/`/dev`/`/dev/shm` into a 512-entry `.bss` mount table (256 KiB string arena, seqlock readers, fork-safe spinlock writer, compaction GC) on the first `clone(CLONE_NEW*)`/`unshare`/`mount`/`pivot_root`/`mount_setattr`, or at startup when `--ro-root` is passed.
  - **Read-only CLI binds (`-b host:guest:ro` / `:rw`) & rootfs write protection (`--ro-root` + repeatable `-w <guest_path>`)**:
    - CLI `-b host:guest:ro` binds (such as `/host/tools:/opt/tools:ro`) enforce `-EROFS` in both static and dynamic mount modes with an immutable `DMNT_LOCK_RDONLY` lock that neither `--ro-root`/`-w` nor guest `MS_REMOUNT`/`mount_setattr` can clear (`-EPERM`), trap `fchmod`/`fchown`/`fsetxattr`/`fremovexattr` with both real and virtual credentials and `fstatfs` (`ST_RDONLY`), and enforce RO containment across `/proc/(self|thread-self|<pid>)[/task/<tid>]/(fd|cwd|root|map_files|exe)` magic symlinks.
    - `--ro-root` initializes `/` and all CLI `-b` mounts with `DMNT_RDONLY` (preserving `DMNT_LOCK_RDONLY` on `:ro` binds and keeping `/proc`, `/sys`, `/dev`, and `/dev/shm` writable), resolves symlinks on each `-w` target (up to 128 entries) without overriding `DMNT_LOCK_RDONLY` mounts, exposes `ST_RDONLY` via `statfs`/`fstatfs`, blocks `AF_UNIX` `bind()` and mountpoint `unlink`/`rmdir`/`rename` on RO parents (`-EROFS`/`-EBUSY`), keeps virtual char-device placeholders (`/dev/input/event*`, `/dev/hidraw*`, `/dev/bus/usb/BBB/DDD`) usable for `O_RDWR`/`access(W_OK)`, and leaves `g_dyn_mnt_topo_dirty == 0` so Layer 1–3 read fast paths incur zero overhead.
  - Supports real `bwrap` (including `--overlay`, `--tmp-overlay`, `--ro-overlay`, `--unshare-net`, `--unshare-all`, and `--seccomp <fd>`) and Nix `buildFHSEnv` without host mount/userns syscalls or `close()`/`write()`/`recvfrom()`/`lseek()` traps (`MS_BIND`/`MS_REC`, single-file binds, `tmpfs` under `<ipc_dir>/mnt/<pid>-<seq>`, `proc`/`devpts`/`sysfs`, multi-lower RW/RO `overlay` with atomic workdir copy-up, collision-free `<workdir>/.jx_wh/` whiteouts/opaques, and merged `getdents64`, `MS_REMOUNT`, `MS_MOVE`, `mount_setattr`, `umount2(MNT_DETACH)`, classic and stacked `.`/`.` two-stage `pivot_root`, `DMNT_RDONLY` `-EROFS` enforcement, live-verified `fd -> vpath` cache, `memfd`-backed `uid_map`/`gid_map`/`setgroups`, synthetic `/proc/self/mountinfo`, virtual `CLONE_NEWNET` Netlink loopback ACK swap + Android `SIOCGIFINDEX` `AF_INET` fallback, and Android SELinux `/proc/sys/kernel/overflow{u,g}id` fallbacks).
  - **Scope & limits**: `unshare(CLONE_NEWTIME)` and unsupported kernel filesystems (`ext4`/`fuse`/`squashfs`) honestly return `-EPERM`; virtual OverlayFS supports up to 32 active mounts and 16 lowers per mount, enforces Linux `redirect_dir=off` (`-EXDEV` on lower/merged dir rename), keeps `upperdir` free of `.wh*`/`.jx_*` metadata, and treats sub-directory bind-mounts of an overlay as binding the resolved layer; `CLONE_NEWPID` and `CLONE_NEWNET` are emulated in-process for `bwrap` compatibility without kernel PID or network isolation (and without mutating host network interfaces).

### Module Layout

```text
janux/
├── janux.c                # Thin Unity Build driver (strict topological #include order)
├── janux.mk               # Shared build flags & source lists (used by root & standalone Makefile)
├── Makefile               # Standalone zero-Android/zero-JDK build, test, bench, clean
├── include/
│   ├── jx_config.h        # Compile-time feature flag defaults (JANUX_ENABLE_*)
│   ├── jx_uapi.h          # Kernel UAPI constants, ABI structs, _Static_assert checks
│   ├── jx_state.h         # Core constants, structs, linker symbols, global runtime state
│   ├── jx_internal.h      # Minimal cross-module forward prototypes
│   ├── jx_exec_policy.h   # Optional compile-time exec policy and default no-op hooks
│   ├── jx_vinput_proto.h  # Canonical virtual evdev/hidraw wire protocol contract
│   └── jx_vusb_proto.h    # Canonical virtual USB (vusb) SOCK_SEQPACKET wire contract
├── src/
│   ├── jx_arch.c          # x86_64 / aarch64 raw syscalls, icache/TLS, stack pivot, _start
│   ├── jx_base.c          # Freestanding libc, fmt_u64/fmt_proc_fd, scratch pool
│   ├── jx_nix_cache.c     # Lock-free 2-way seqlock cache for read-only /nix/store paths
│   ├── jx_dir_cache.c     # Cross-process coherent rootfs directory non-symlink cache (Layer 3)
│   ├── jx_vinput.c        # Virtual /dev/input/event*, /dev/hidraw*, uevent fallback
│   ├── jx_vusb.c          # Virtual /dev/bus/usb/BBB/DDD, sysfs, live uevent & SCM_RIGHTS broker
│   ├── jx_path.c          # Virtual rootfs, -b bind mounts, layered fast-path & symlink-jailing resolver
│   ├── jx_net_tcp.c       # Cross-process TCP socket registry & Android SELinux /proc/net/tcp[6] fallback
│   ├── jx_procfs.c        # Unified jx_maps_iter() /proc/self/maps parser, /proc,/sys & SELinux memfd DupReadOnly fallbacks
│   ├── jx_mount.c         # In-process dynamic mount table & virtual namespace engine (bwrap/buildFHSEnv)
│   ├── jx_overlay.c       # Userspace virtual OverlayFS engine (bwrap --overlay/--tmp-overlay/--ro-overlay)
│   ├── jx_netlink.c       # Android SELinux RTM_GETLINK fallback, virtual CLONE_NEWNET loopback ACK & NETLINK_AUDIT socket fallback
│   ├── jx_cred.c          # Fake-root virtual credentials, copy-link st_nlink, stat/SCM_CREDENTIALS/SO_PEERCRED
│   ├── jx_sysv.c          # Userspace SysV shm*/sem* IPC emulation
│   ├── jx_robust.c        # Passive Android Zygote set_robust_list/get_robust_list fallback
│   ├── jx_seccomp.c       # Host BPF compiler, nested guest cBPF VM, SIGSYS forwarding
│   ├── jx_execmod.c       # Android SELinux mprotect(PROT_EXEC) atomic mremap fallback
│   ├── jx_elf.c           # In-process ELF64 & #! loader, dethread, auxv, comm/cmdline stealth
│   ├── jx_dispatch_fs.c   # Path, filesystem, metadata, socket, and ioctl dispatch handlers
│   ├── jx_dispatch.c      # Top-level SIGSYS handler & exec/signal/cred/compat dispatch
│   └── jx_main.c          # Host segment/VA discovery, CLI parsing, initial cwd, c_main
└── test/                  # Modular C regression suite & microbenchmark (run.sh)
```

## Compile-Time Feature Flags

Standalone `make -C janux` uses the no-op hooks in [`include/jx_exec_policy.h`](include/jx_exec_policy.h). Both standalone and embedded builds support `--binfmt` independently of these hooks.

An embedding build can define `JANUX_EXEC_POLICY_INC` as a quoted include path. Oronix still uses `oronix_exec_policy.c` to request Chromium/Electron’s `--no-sandbox` at `argv[1]` and restore the Zink shim in `LD_PRELOAD`. The ELF loader applies the changes within its staging limits.

Pass overrides via `EXTRA_CFLAGS="-D..."`:

| Flag | Default | Description |
| :--- | :---: | :--- |
| `JANUX_ENABLE_SYSV` | `1` | Userspace SysV `shm*`/`sem*` IPC emulation (`0` compiles stubs returning `-ENOSYS` and omits SysV BPF traps) |
| `JANUX_ENABLE_BINFMT` | `1` | At `0`, omits foreign ELF dispatch and rule storage and rejects `--binfmt` with exit status 2. Argument and preload hooks remain active. |
| `JANUX_ENABLE_VINPUT` | `1` | Virtual `/dev/input/event*`, `/dev/hidraw*`, and `NETLINK_KOBJECT_UEVENT` subsystem (its `ioctl` BPF rule allows `(cmd & 0xFFFF) == 0x4800` / `DMA_HEAP_IOCTL_ALLOC` directly via `SECCOMP_RET_ALLOW` so `/dev/dma_heap/*` GPU allocations incur zero `SIGSYS` traps while all Linux `hidraw` ioctls `nr=0x01..0x0d` remain intercepted) |
| `JANUX_ENABLE_DIR_CACHE` | `1` | Cross-process coherent rootfs directory non-symlink cache (`MAP_SHARED` epoch `<ipc_dir>/dirgen`) |
| `JANUX_ENABLE_DYN_MOUNT` | `1` | In-process dynamic mount table & virtual namespaces (`mount`/`umount2`/`pivot_root`/`unshare`/`mount_setattr`) |
| `JANUX_ENABLE_TEST_HOOKS` | `1` | Enables `ORONIX_TEST_FORCE_EXECMOD_FALLBACK=1` test hook (disabled in Android NDK builds) |

## Standalone Build, Test & Benchmark

Requires only `gcc` (or `clang`) with `-static-pie`, `binutils` (`readelf`), and `make`:

```bash
# Build ./janux (with zero-reloc and zero-PT_INTERP verification)
make -C janux

# Build with feature flags / strict warnings
make -C janux clean && make -C janux EXTRA_CFLAGS="-DJANUX_ENABLE_VINPUT=0 -Werror"

# Run full regression suite (or a single suite: fs, proc, sig, sysv, execmod, android, vinput, vusb, vtty, mount, robind)
make -C janux test
make -C janux test SUITE=fs

# Run microbenchmark (supports --markdown / --json via BENCH_ARGS)
make -C janux bench
make -C janux bench BENCH_ARGS="--markdown"

# Clean standalone artifacts (janux/janux and janux/build)
make -C janux clean
```

## CLI Usage

```bash
./janux/janux [--fake-root] [--try-cwd <guest_dir>] [--state-dir <host_dir>] [--ro-root] [-w <guest_path>]... [-b host[:guest[:ro|:rw]]]... [--binfmt <arch>=<interp>]... [--] <rootfs_dir> <guest_cmd> [args...]
```

Janux uses the caller's real UID and GID by default. Pass `--fake-root` to start with virtual UID and GID 0. In either mode Janux passes the caller's environment unchanged to the ELF loader. The caller supplies any guest values for `PATH`, `HOME`, `TMPDIR`, `TERM`, `USER` and `LOGNAME`. An empty environment stays empty.

- `--try-cwd` selects the initial **guest** directory. Janux follows guest symlinks and binds after mount setup. If the option is absent or the directory is inaccessible, the guest starts in `/` without a warning.
- `--state-dir` selects the **host** directory (`<ipc_dir>` above) for shared state, including `dirgen`, SysV IPC, TCP and mount data. Janux can create the final directory under an existing directory parent; existing non-directories, dangling symlinks and missing or non-directory parents exit with status 2. Without this option it uses `<rootfs>/dev/shm/.sysv` if `<rootfs>/dev/shm` is a directory, otherwise `<rootfs>/tmp/.janux-sysv`. A bind at `/run/user/0` has no effect on this choice.

Both options require absolute paths shorter than 4096 bytes. The state directory cannot be `/`, including repeated slashes. Each option takes its last value. Unknown options, missing option arguments and invalid directory arguments produce a diagnostic on stderr and exit with status 2. Use `--` before a rootfs path beginning with `-`.

### Foreign ELF interpreters

Repeat `--binfmt <arch>=<interp>` to supply ordered candidates for `x86_64` (ELF64) or `i386` (ELF32). Janux validates and counts native architecture rules but never redirects native ELFs. By default, Oronix’s `JanuxArgvBuilder` configures Box64 candidates for `x86_64` ELF files. Linux `i386` ELF files remain unmapped, so running one returns `ENOEXEC`. The former `ORONIX_BINFMT_*` overrides have been removed.

- An absolute guest path must be 2–4095 bytes and cannot end in `/`. A bare command must be 1–255 bytes, contain no `/` and differ from `.` and `..`.
- Janux copies up to 32 rules at startup. Interpreter strings share 16,384 bytes including their terminating NULs. Invalid rules and capacity errors produce a diagnostic on stderr and exit with status 2.
- On each exec, Janux tries matching rules in CLI order. Bare commands search only absolute directories in that exec’s guest `PATH`, skipping empty and relative entries. The first executable regular file wins. The interpreter receives the guest ELF path followed by the original arguments starting at `argv[1]`. A foreign ELF with no matching interpreter or one still foreign after two redirects fails with `ENOEXEC`.

```bash
env -i PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/opt/tools \
  HOME=/home/alice USER=alice LOGNAME=alice TMPDIR=/tmp TERM=xterm-256color \
  ./janux/janux --try-cwd /home/alice --state-dir "$HOME/.janux-state" --ro-root \
  -w /tmp -w /var/tmp -w /home/alice -w /mnt \
  -b "$HOME/nix:/nix" -b "$HOME/tools:/opt/tools:ro" -b "$HOME/work:/mnt/work" \
  --binfmt x86_64=box64 --binfmt x86_64=/run/current-system/sw/bin/box64 \
  -- ./work/rootfs /bin/sh -l
```
