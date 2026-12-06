# Athens Framework 兼容层

Infinity X、Evolution X 和 PixelOS 共用的 Android 17 厂商兼容源码。`athens_manifest` 的三个 `default.xml` 把本仓库同步到 `vendor/xiaomi/hyperos_compat`，并锁定同一个 Git 提交。

`athens-hfcl-display-sources` 提供窗口亮度策略。三个 ROM 通过各自的 `frameworks/base` 补丁将它编入 `services.core`，由现有 `DisplayPowerController` 管理。策略修复在本仓库提交，三个 ROM 在各自构建和验证后统一更新清单中的版本。
