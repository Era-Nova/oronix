<!-- owns: app/java/today/honkai/oronix/distro/, app/java/today/honkai/oronix/store/, app/java/today/honkai/oronix/template/, app/assets/mirrors/ -->
<!-- tests: make test-java -->

# Nix, Distro, Package Store & Templates

## Ownership and runtime layout

- `distro/` provisions instances, projects guest config and runs per-instance Nix profile and source operations (`NixStoreRepo`). `core/` holds their pure command and source logic (`NixStoreLogic`, `StorePrefs`). `store/` is only the package store and source screens. `template/` owns presets and reviewed imports.
- Before provisioning cross-check `Os.uname().machine`, `Build.SUPPORTED_64_BIT_ABIS` and packaged `libjanux.so` ELF64 `e_machine`. Reject translated or x86_64 emulators and missing libraries. Verify the `oronix-seed` SHA-256 even on cache hits. The seed's Nix substitutes `core` from the packages channel into GC root `oronix/core` and is then deleted. `syncCoreLinks` links core `bin/*` into `/usr/bin` on each launch.
- Share `<filesDir>/nix` at `/nix`. Isolate `<filesDir>/instances/<id>`, `/nix/var/nix/profiles/oronix/<safeId>/profile` and `/nix/var/nix/gcroots/oronix/<safeId>/{runtime,opengl-driver,fonts-conf,config}`.
- Core and bases come from the packages channel `Era-Nova/oronix-channel-packages` (`ChannelLogic`, `ChannelStore`). Fetch the unsigned pointer, realise the root trusting only the channel key, require `ca` null and `seq` at least the current root and the APK floor `Spec.minSeq`, then `nix-env --set` `/nix/var/nix/profiles/oronix/channels/packages`.
- `InstanceProvisioner` links `outputs.json` `bases.<profile>.{runtime,config[,fonts-conf,opengl-driver]}` as the instance GC roots with `nix-store -r --max-jobs 0`; nothing is evaluated on the device. A base is outdated when its roots differ from the current channel or the cached pointer moved. Desktop supplies WSI in `/run/current-system/sw/share/nix-ld/lib`, CLI supplies unzip and both supply patchelf.
- Before moving the roots, `GlibcLogic` finds the oldest glibc in each installed package's closure and keeps the base when one is older than `channel.json` `glibc`.
- After installs, Store and templates warn about packages whose closure glibc is older than the instance's `opengl-driver`: their programs may lose GPU acceleration.
- Guest GPU drivers are store paths behind GC roots in shared `/nix`. Without active hardware, use `lvp_icd.aarch64.json` to avoid DRM-only Mesa ICDs. Software ICDs cannot activate Zink, its preload shim, Electron ANGLE-Vulkan or vGBM.

## Guest configuration

Project the config GC root into `$HOME/.local/state/oronix/config` for root and normal users. Source `profile.d/*.sh`, `/etc/oronix/instance-env.sh` (`KEY=VALUE`, `!KEY`, `unset KEY`) and readable regular `${XDG_CONFIG_HOME:-$HOME/.config}/oronix/profile.sh` without a rebuild.

- Preserve `GSETTINGS_BACKEND=keyfile`, `GTK_A11Y=none`, `applications.menu` and idempotent `user-dirs.dirs` with a `set -eu`-safe fallback for pre-v0.5.7 instances.
- Launch recipes and per-app env come from the packages channel `compat.json`, which `PackagesRootStore` reloads with `mirrors.json` when the channel root changes. Launch scripts drop dangerous env keys such as `LD_PRELOAD`, `PATH` and `ORONIX_*` from it and from bundles.

## Mirrors, credentials and archive import

1. Nix mirrors, GitHub accelerators and the default mirror per app language come from the packages channel's `mirrors.json` (`MirrorsLogic`). Until the channel is fetched they come from `app/assets/mirrors/mirrors.json`, because the seed and the first pointer are downloaded before Nix exists.
   - nix.conf lists the mirror at priority 10, its `backup` at 20 and cache.nixos.org at 40. Extra caches are all the user's own.
   - In GitHub `auto` mode, Chinese-language or China-region users try the accelerators in order before github.com.
2. Fetch GitHub archives **outside** `NIX_LOCK`. Retry transient 502/503/504. Direct fallback allows 15 s connect and 30 s stalled. Limit archives to 64 MiB, validate gzip and bound revision probing. Reject HTTPS downgrades and redirects from non-loopback to loopback.
3. Keep extraction inside the canonical root including parents. Require `lstat` regular files for hardlink fallback. Drain PAX metadata over 1 MiB without losing tar framing.
4. Serialize shared store writes. For prefetch, lock around `nix store prefetch-file --unpack --json`, canonical non-symlink checks on guest tmp, unpack directory, `flake.nix` and `flake.lock`, and atomic GC pinning.
5. Preserve `?narHash=`, verify explicit 40-hex SHAs and historical hash pins, and retain store-path revision fallback, exit 137 and `extra-substituters`. Store’s default revision, NAR hash and path are a nixos-unstable revision the built-in source starts at; the packages channel follows the index channel's `latest` daily.

- Recheck PAT eligibility **on every hop**. Only direct HTTPS port 443 without userinfo to `api.github.com`, `github.com`, `codeload.github.com`, `raw.githubusercontent.com` or `gist.githubusercontent.com` may receive Bearer auth. Exclude mirrors and presigned CDNs. Disable redirects on rate-limit probes.
- Keep PATs in private `oronix_secrets` outside backups. After the `nix.local.conf` include, emit `!include /etc/nix/oronix-access-tokens.conf`. Write `extra-access-tokens = github.com=<token>` only to that 0600 `O_NOFOLLOW` file and delete it when cleared. Keep secrets out of the config editor.

## Substitution and profile transactions

- GC (`ReliabilityLogic.NIX_GC_CMD`) keeps the current and previous generation of every instance and channel profile, then runs `nix-store --gc`.
- Run `nix build --dry-run` then substitute with `--max-jobs 0`. Never enable fallback with `--max-jobs 1`. Flake packages build locally only when whitelisted and confirmed.
- The Store home lists the packages channel's `store.json` (`StoreCatalogLogic`). Channel packages install by store path under `channel:packages` (`install-store-path`): realise with `--max-jobs 0`, or for unfree items build the listed `.drv` with `--max-jobs 1` and substituted inputs.
- A channel package updates when the current root names another path for its attr.
- With `StorePrefs.usesNixpkgsIndex` (default on), the built-in `nixos-unstable` source locks to the `latest` revision of the nixpkgs index channel `Era-Nova/oronix-channel-nixpkgs-index` (`NixpkgsIndexStore`); off, it follows the official channel and evaluates on the device. Pointer `aarch64-linux/<rev>` names a root signed by the index key alone whose `nixpkgs.json` names that rev; GC root `nixpkgs-index-<sourceId>` keeps it.
- With the index, search reads its `index.tsv.gz`, and probe and install use the listed store path. They evaluate the flake only for a local build when no cache serves the path; an indexed revision has no local source, so Nix fetches `github:NixOS/nixpkgs/<rev>?narHash=` then.
- For `nix profile install` or `add` conflicts retain the path, both packages and store paths, removal key, priority and bounded indented error continuations. Log the summary. Offer removal or offline coexistence using collision-free priorities across the live profile excluding the replacement key.
- Default priority is 5. Preserve custom values on single and batch updates and rollback. Emit two tokens `--priority <N>`. Nix rejects the equals form. Guard failed replacements after removal with `OLD_PROF`-verified `nix profile rollback`.

## Presets and migration

- A custom flake source may export `oronixTemplates.<system>` in the `templates.nix` format, its `packages` naming the flake's own packages. Refreshing or switching the source evaluates it (`nix-query.sh flake-templates`) into `<filesDir>/store/templates-<sourceId>.json`. IDs are namespaced `<sourceId>:<templateId>`. Reserve defaults and quick start for official templates.
- Official presets come from the packages channel's `templates.json`: a list of channel package attributes, each installed by store path as its own profile element under `channel:packages`, plus settings and `builtin:` launchers.
- An installed `oronix-preset-*` bundle shows as a Store update that splits it into its template's packages in one profile generation (`ChannelLogic.bundledPresetTemplate`, `NixStoreRepo.replaceInstall`).
- An install from `ChannelLogic.RETIRED_FLAKE_SOURCE_ID` shows as a Store update that moves it to the channel package with the same attribute.
- Third-party presets never build locally and require review with custom apps, extra env and arguments unchecked. Defer app customization until the install succeeds to prevent broken launchers. Migrate `vkcube-wayland` to `vkcube --wsi wayland` only in existing instance data.
- Schema v2 `instance` shares strip proxy, binds, Vulkan ICD and secrets. `backup` normalizes pinned GPU to default and retains Mesa. Exclude GitHub tokens, privacy settings, driver crash-on-load records, rootfs paths, Nix blobs and home files.
- Allow SAF, HTTPS/GitHub Raw with mirror failover and SSRF checks, or one sync target. Preview sensitive fields expanded verbatim and unchecked, including apps, env, arguments, network/sources, host binds and ICD. Never overwrite a rootfs. Apply as unofficial.

## Known Debt (Do Not Imitate)

The process-wide `SharedNixStore.NIX_LOCK` couples all instances. Keep HTTP prefetch and all three GPU locks outside it while it exists. Separate preparation from serialized mutation when changing ownership.

## Verification

```bash
# Static architecture checks + all pure-JVM Java tests
make test-java

# Focused domain test runs (core, distro, store, template)
for cls in core.ChannelLogicTest core.NixpkgsIndexLogicTest core.GlibcLogicTest core.NixCommonLogicTest core.MirrorsLogicTest core.MirrorLogicTest core.GithubMirrorPolicyTest \
           core.GuestConfigLogicTest core.TarGzLogicTest distro.AppCompatLogicTest \
           distro.DesktopEntryLogicTest core.NixStoreLogicTest core.StoreCatalogLogicTest \
           template.ConfigBundleLogicTest template.TemplateLogicTest; do
  java -cp build/test-classes "today.honkai.oronix.$cls"
done
```
