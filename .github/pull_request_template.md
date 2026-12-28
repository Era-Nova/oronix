## Summary / 变更摘要

<!--
What changed and why (English or Chinese). / 简述改动内容与原因（中英文均可）。
Related Issue / 关联 Issue: Closes # / Fixes # / Refs #
-->

## Type of Change / 变更类型

- [ ] Bug fix / 缺陷修复
- [ ] Feature or enhancement / 新功能或优化
- [ ] Refactor or architecture / 重构或架构调整
- [ ] Docs or i18n (`docs/`, `app/i18n/`) / 文档或多语言翻译
- [ ] Build, CI, or tests / 构建、CI 或测试

## Affected Areas / 涉及模块

- [ ] `janux` / `ptybridge` (`janux/`, `app/jni/pty/`)
- [ ] Wayland / X11 / GPU (`app/jni/wayland/`, `app/jni/gpu/`, `wm/`)
- [ ] Audio / Gamepad / USB (`app/jni/audio/`, `app/jni/gamepad/`, `usb/`)
- [ ] Android App (`app/java/today/honkai/oronix/`)
- [ ] Translations / Docs / Changelog (`app/i18n/`, `docs/`, `CHANGELOG.md`)
- [ ] Build / CI / Tools (`Makefile`, `tools/`, `.github/`)

## Verification / 测试与验证

- [ ] `make test`
- [ ] `make i18n` (if i18n changed / 修改翻译时)
- [ ] `make android-bins` / `make apk` (if JNI or Android changed / 修改原生或 Android 时)
- [ ] `python3 -m unittest discover -s tools -p 'test_*.py' -v` (included in `make test-java`)
- [ ] Tested on device / 实机验证: <!-- Device / SoC / Android -->

## Checklist / 提交前自检

- [ ] **License / 贡献授权**: Agreed to the dual-licensing terms (`GPL-3.0-only` + commercial relicensing) in [CONTRIBUTING.md](CONTRIBUTING.md). / 已阅读并同意双协议贡献条款。
- [ ] **Arch checks / 架构检查**: `./tools/check-arch.sh` passes (all 7 checks: package layout, anchors, `store/` boundary, pure-JVM, zero AndroidX/Accessibility/USB perms, agent docs). / 静态架构与文档检查全部通过。
- [ ] **Build & C Rules / 构建规范**: No Gradle or bundled GPU `.so`; new pure-JVM production classes registered in `tools/pure-jvm-classes.txt`; C code `-Werror` & `_FORTIFY_SOURCE=3` clean. / 符合免 Gradle、纯 JVM 清单注册与 C 编译规范。
- [ ] **Docs & Sync / 同步更新**: Synced `app/i18n/`, paired `docs/` & `docs/zh-CN/`, `SettingsSearchLogic` (if needed), and 2-level `CHANGELOG.md` `## Unreleased` (if user-facing). / 按需同步双语资源、文档与变更日志。
