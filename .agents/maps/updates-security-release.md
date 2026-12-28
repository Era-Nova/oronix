<!-- owns: .github/, app/AndroidManifest.xml, app/proguard-rules.pro -->
<!-- tests: python3 -m unittest tools/test_gen_release_manifest.py -v && make test-java -->

# Updates, Security Hygiene & Release Pipeline

## Update policy

Trace `platform/` refresh and installation through verification in `core/` to the component UI. `.github/workflows/release.yml` publishes metadata that installed clients consume.

| Tier | Allowed passive behavior |
| --- | --- |
| `SILENT_DATA` | Refresh mirror catalog v1, GPU catalog v2, compatibility recipes and preset index with ETags. Verify both catalog signatures. |
| `NOTIFY_BINARY` | Check metadata for Oronix, KeyBridge, UsbBridge, API, GPU drivers and managed bases. Never auto-download binaries. Check companions passively only when installed. Show Home and Settings alerts only for installed, unskipped updates. |
| `MANUAL_STORE` | Nix Package Store requires manual action. |

- Respect the auto-check toggle, Wi-Fi/unmetered default, 12-hour cooldown and single active refresh. Handle 404, network and parse errors silently. Coalesce snapshots off-thread and publish in order. Keep PackageManager and hash I/O off the UI thread.
- Fetch catalog `.sig` with identity encoding. Check pinned ECDSA P-256, canonical Base64 and ASN.1 DER, and monotonic `catalogSeq`. Preserve offline `app/assets/gpu/rules-seed.json` and `app/assets/mirrors/mirrors-seed.json`.
- Fetch each APK manifest directly from `raw.githubusercontent.com/Era-Nova/<repo>/release-meta/release-manifest.json`. Support ETag 304, private `O_NOFOLLOW` 0600 caches, 32 KiB limit and exact `id` and `packageName` checks. Retain `updates-v1.json` fallback for legacy clients through v0.5.9 and managed base metadata.

## Installer trust boundary

1. Require `REQUEST_INSTALL_PACKAGES`. Restrict origin URLs to HTTPS GitHub and raw.githubusercontent.com under `Era-Nova/` or legacy `qrzbing/`. Reject loopback and revalidate every redirect and GitHub PAT destination. Never forward credentials to mirrors.
2. Cap downloads at 64 MiB. Use private `O_NOFOLLOW` staging (0700), streaming SHA-256 and constant-time digest comparison.
3. Before installation inspect the archive with `GET_SIGNING_CERTIFICATES`. Require the exact package, minimum expected versionCode, no host downgrade and exactly one signer matching the trusted certificate SHA-256.
4. Stream via `O_RDONLY | O_NOFOLLOW` into `PackageInstaller.Session`. Use an explicit-package mutable `PendingIntent` and `RECEIVER_NOT_EXPORTED` on API 33+. Abandon on cancellation or error to avoid exhausting Android’s session quota. Always delete staging.

## Android privacy and packaging

- Keep Accessibility services, `BIND_ACCESSIBILITY_SERVICE` and USB permissions out of `app/AndroidManifest.xml` and the APK. Discover KeyBridge, UsbBridge and API through `<queries>`. Companions use the same signing cert, enforce network, permission and DEX gates and check vendored IPC contracts with `make check-sync`.
- Exclude `oronix_secrets.xml`, `instances`, `shared_ssh` and `ssh_keys` from cloud and device transfer in `app/res/xml/backup_rules.xml` and `app/res/xml/data_extraction_rules.xml`. Exclude all `privacy_*` keys from configuration bundles.
- Cover every activity with application lifecycle callbacks. Use native `BiometricPrompt` with `USE_BIOMETRIC` on API 29+, scope deprecated calls to API 29 and retain `KeyguardManager` fallback. Keep `PrivacyLockActivity` `singleTop`, never `singleTask`. Never recreate `DesktopHostActivity` for privacy mode.
- Match `app/proguard-rules.pro` and `tools/verify-dex-contracts.py` for Manifest `<init>()V`, JNI anchors and native methods, and every `GetStaticMethodID` callback.

## Release workflow

Increment `android:versionCode` once per RC and again for final. Match the tag minus `v` in Manifest `versionName`, `MirrorLogic.DEFAULT_USER_AGENT` and `OronixActivity.FALLBACK_VERSION`. Commit the version bump, tag and push. CI checks tag against Manifest. Release tests must read the current version or use fixtures.

- **RC** tags use `vX.Y.Z-rcN` for the next version. SemVer orders a prerelease below its matching stable version. Avoid rolling tags. Leave `## Unreleased` and legacy update metadata untouched. CI groups feat/fix commits, publishes GitHub prerelease, skips `release-meta` and sends the debug APK to Telegram dev.
- **Final** tags use `vX.Y.Z`. Promote `## Unreleased` to `## vX.Y.Z (YYYY-MM-DD)` in `CHANGELOG.md`. Keep historical entries and bilingual (`### 中文` / `### English`) two-level bullets: short top-level summary with indented details (Telegram and release webhooks strip details). Cite diagnostic IDs (`OX-XXXXXX`) only in indented detail bullets and the commit body/trailer (`Refs: OX-XXXXXX`). Optionally run `make sync-assets`.
- Final CI runs `make test` and release generator tests, signs release and debug APKs, generates schema v1 `release-manifest.json`, publishes GitHub Latest and updates the orphan `release-meta` branch. Keep `--check-downgrade-against` so exit 10 skips older reruns. Telegram receives the release APK in the formal channel and debug APK in dev. Asset freshness is advisory.

## External Companion Repositories

| Repository | Role |
| :--- | :--- |
| `Era-Nova/oronix-gpu` | Oronix Driver Spec v1 packs (Turnip, PanVK universal & Kirin 990), ECDSA P-256 signed `catalog/v2/index.json` & `rules-seed.json`. |
| `Era-Nova/oronix-mirrors` | ECDSA P-256 signed official mirrors, Quick Profiles, GitHub proxies, extra caches & source catalog (`catalog/v1/index.json` & `mirrors-seed.json`). |
| `Era-Nova/oronix-channel-packages` | Nix-signed packages channel: core, managed bases, Oronix packages, Store catalog, presets, compat rules. |
| `Era-Nova/oronix-packages` | Legacy `updates-v1.json`. |
| `Era-Nova/oronix-keyboard` | Zero-network, zero-permission `Oronix KeyBridge` companion APK (`today.honkai.oronix.keybridge`, Binder IPC v1, same cert). |
| `Era-Nova/oronix-usbbridge` | Zero-network `Oronix UsbBridge` companion APK (`today.honkai.oronix.usbbridge`, Binder IPC v1, policy ceiling) + Linux CLIs. |
| `Era-Nova/oronix-api` | Zero-network `Oronix API` companion APK (`today.honkai.oronix.api`, Binder IPC v1, 5-domain policy ceiling) + `oronix-api-tools`. |
| `qrzbing/nur-packages` | Third-party NUR Flake source with the Honkai Attic cache, offered as `NixStoreLogic.QRZBING_NUR_SUGGESTION`. |

## Verification

```bash
# Schema v1 release-manifest generator, URL allowlist, CHANGELOG extractor & anti-downgrade tests
python3 -m unittest tools/test_gen_release_manifest.py -v

# Static architecture checks (incl. Manifest Accessibility hygiene) + Update/ComponentHub tests
make test-java
java -cp build/test-classes today.honkai.oronix.core.UpdateManifestLogicTest
java -cp build/test-classes today.honkai.oronix.core.ComponentHubLogicTest
```
