# Athens Framework 兼容层

Infinity X、Evolution X 和 PixelOS 共用的 Android 17 厂商兼容源码。`athens_manifest` 的三个 `default.xml` 把本仓库同步到 `vendor/xiaomi/hyperos_compat`，并锁定同一个 Git 提交。

`athens-hfcl-display-sources` 提供窗口亮度、显示色彩和护眼控制。三个 ROM 通过各自的 `frameworks/base` 补丁将这些源码编入 `services.core`，分别由 `DisplayPowerController` 和 `ColorDisplayService` 调用。

`athens-hfcl-audio-sources` 提供 `AudioService` 使用的 Bose 音效控制器。音频路由切换后会重新应用对应输出的音效。

公共实现的修复在本仓库提交，三个 ROM 验证后统一更新清单中的版本。
