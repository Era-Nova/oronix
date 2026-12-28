<!-- owns: Makefile, tools/, app/test/ -->
<!-- tests: make test -->

# Build System, Native & Java Testing, and CI

## Build boundaries

`Makefile` drives the Gradle-free Android build, host test lists and ELF checks. `janux/janux.mk` shares runtime flags. `tools/` owns generators and gates. Host fixtures live in `app/test/` and `janux/test/`. See `tools/bench-pkg-managers/` for Android benchmarks.

1. `make i18n` runs `tools/I18nCompiler.java` on JDK 11+ and writes generated sources and assets under `build/`.
2. `make android-bins` targets `aarch64-linux-android29-clang`. Release strips all symbols from Janux and unneeded symbols elsewhere. Never bundle third-party GPU drivers.
3. `make apk` compiles and links resources with `aapt2` and generated keep rules. Compile Java with `--release 11 -Xlint:deprecation` and remove inlined `S.class`. Release defaults to R8 with `build/mapping.txt`, debug to D8 (`USE_R8=0`).
4. Run `tools/verify-dex-contracts.py` after either compiler. Preserve Manifest constructors, JNI anchors and native methods. Register new C `GetStaticMethodID` callbacks there and in `app/proguard-rules.pro`.
5. Use deterministic ZIP times (1980), deflated release libraries and `zipalign -f -p -z 4`, stored debug libraries and `zipalign -f -p 4`. `tools/sign-apk.sh` accepts `KEYSTORE_PROPERTIES`, `KEYSTORE` or the debug keystore. Check the packaged Manifest for Accessibility declarations with `aapt2 dump`.

`make sync-assets` imports recipes, presets and featured packages from `ORONIX_PACKAGES_DIR` (default `../oronix-packages`), migrating the preset flake owner from qrzbing to Era-Nova. Optional `ORONIX_GPU_DIR` and `ORONIX_MIRRORS_DIR` supply offline catalog seeds.

## ELF and host gates

- All `arm64-v8a` ELF64 libraries need `-Wl,-z,max-page-size=16384` and `PT_LOAD` alignment ≥ 0x4000. Janux allows no `R_AARCH64_*` relocations or `PT_INTERP`. `libwlbridge.so` must load EGL, GLES and Vulkan lazily.
- Build Zink and vGBM shims with `-nostdlib`, no `DT_NEEDED` or Android/RELR relocations. vGBM needs `-Wl,-Bsymbolic-functions` and zero internal `JUMP_SLOT` or `GLOB_DAT`. Host JNI tests also check shim dependencies and relocations.
- `libhardware.so` needs unversioned global `FUNC` exports `hw_get_module` and `call_once` without `VERDEF` or `VERDEFNUM`. Forward to `pthread_once` without `<threads.h>` to avoid the NDK 30 `__RENAME`.
- `make test` runs Janux (host binary and `janux/test/run.sh`), JNI (cached C objects, host stubs and mocks), then Java. `make bench-janux` adds benchmarks. Register host tests in `Makefile`.
- `make test-java` runs `tools/check-arch.sh`, guest script syntax/line-ending checks, and `python3 -m unittest discover -s tools -p 'test_*.py'` (even with `SKIP_JAVA_TESTS=1`). Register pure-JVM production classes once in `tools/pure-jvm-classes.txt`; `app/test/` `*Test` classes are auto-discovered and run in a single JVM with per-suite isolated `URLClassLoader` via `PureJvmTestRunner` (no Android or JUnit).
- Check 7 runs `tools/check-agents.py` (A–D: budgets, prose density, live paths, index parity, headers, ownership; E: `<= 12` unique internal source file paths per map).
- `make apk` compiles in layers against `android.jar` and the layers below only: `core/` with `I18n` and `S`, then `widget/` with `R`, then the rest. An upward reference fails to compile.

## CI and toolchain pitfalls

- Inspect both jobs in `.github/workflows/ci.yml`. `build` runs the host suite, Android packaging and `apksigner verify` on Ubuntu. `test-janux-arm64` uses Ubuntu ARM64 GCC/Clang with `-Werror`, the `JANUX_ENABLE_{VINPUT,BINFMT,SYSV,TEST_HOOKS}=0` matrix and `make CC=gcc SKIP_JAVA_TESTS=1 test`.
- WLCS (`app/test/wlcs/`) and curated LTP differential tests (`janux/test/conformance/`) run in separate non-blocking workflows. Check non-login `PATH`, `/dev` enumeration, idle wakeups and toggle races when integrating cross-domain changes.
- Ubuntu glibc `_FORTIFY_SOURCE=3` catches ignored results that default NixOS GCC may miss. Check `read`, `write`, `chdir`, `ftruncate`, `chown` and `getcwd` even if cast to `void`. ARM64 `__nonnull` rejects `utimensat(fd, NULL, ts, 0)`. Use `futimens` or a raw `SYS_utimensat` syscall.
- Smoke compile with `cc -O2 -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=3 -Wall -Wextra -Werror -Ijanux/test <file.c> -o /tmp/check && rm -f /tmp/check`.
- Start multi-line Make shell conditionals with `set -eu`. ARM64 Ubuntu musl wrappers may be named `aarch64-linux-musl-gcc`. Detect `musl-gcc.specs` for `-static -no-pie`. Supply missing kernel UAPI headers by staging only `linux`, `asm-generic` and `asm` with `-idirafter`. Avoid `-I/usr/include`.

## Verification

```bash
# Full local test pyramid (janux + host C JNI suites + check-arch.sh + i18n + pure-JVM Java tests)
make test

# Targeted gates & suites
./tools/check-arch.sh
make i18n && make test-java
make test-jni
make test-janux
make -C janux test SUITE=robind
python3 -m unittest discover -s tools -p 'test_*.py' -v

# Optional upstream conformance suites (zero APK impact, isolated from daily make test)
make test-wlcs
make test-janux-ltp CASE=openat01 MODE=overlay

# Android arm64-v8a native libs + signed APK (BUILD_TYPE=release default, or BUILD_TYPE=debug / USE_R8=0)
make android-bins && make apk
```
