# Athens Framework 兼容层

Infinity X、Evolution X 和 PixelOS 共用的 Android 17 厂商兼容源码。`athens_manifest` 的三个 `default.xml` 把本仓库同步到 `vendor/xiaomi/hyperos_compat`，并锁定同一个 Git 提交。

| 共享源码 | 接入 |
| --- | --- |
| 窗口亮度、色彩、护眼和纸质纹理 | `DisplayPowerController` 和 `ColorDisplayService` |
| Bose 与 Dolby 音效控制、效果参数和按游戏调音 | `AudioService` |
| 小窗几何、启动校验、停靠状态和边缘手势 | WindowManager 和 WMShell 的 ProtoLog 源码组 |
| MiPush 通知桥和通知小图标 | `services.core` 和 `SystemUI-core` |
| 游戏 HDR 档案与 FrameMaster 通信、原厂游戏名单、CPU 读数 | `services.core` |
| QTI WLAN 读数、会话和关闭态 | `services.core` 的 WLAN 读数开关 |
| 小米账号与 NFC 共享库、TSM Provider 与停止状态保护 | Framework Provider、PackageManager 和 ActivityManager |
| 原厂侧栏录屏的确认提示 | Infinity X 的 `SystemUI-core` |
| 游戏增强、插帧会话、Joyose 档案和游戏温控 | Infinity X 与 Evolution X 的 `services.core` |
| 游戏增强、Joyose 和 MiPush 的现有测试 | `FrameworksServicesTests` 和 `FrameworksUiServicesNotificationTests` |

公共实现的修复在本仓库提交，三个 ROM 验证后统一更新清单中的版本。
