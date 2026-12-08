# Athens Framework 兼容层

Infinity X、Evolution X 和 PixelOS 共用的 Android 17 厂商兼容源码。`athens_manifest` 的三个 `default.xml` 把本仓库同步到 `vendor/xiaomi/hyperos_compat`，并锁定同一个 Git 提交。

| 共享源码 | 接入 |
| --- | --- |
| 窗口亮度、辅助光感、色彩、护眼和纸质纹理 | `AutomaticBrightnessController`、`DisplayPowerController` 和 `ColorDisplayService` |
| Bose 与 Dolby 音效、按游戏调音、解锁和输出重建后的调音恢复 | `AudioService`、`SpatializerHelper` |
| 小窗几何、启动校验、停靠状态和边缘手势 | WindowManager 和 WMShell 的 ProtoLog 源码组 |
| MiPush 通知桥、渠道复制和通知小图标资源与判定 | `services.core` 和 `SystemUI-core` |
| 游戏 HDR 档案、延时和重试、FrameMaster 通信、原厂游戏名单、CPU 读数 | `services.core` |
| QTI WLAN 读数、会话和关闭态 | `services.core` 的 WLAN 读数开关 |
| 小米账号与 NFC 共享库、TSM Provider 与停止状态保护 | Framework Provider、PackageManager 和 ActivityManager |
| 原厂侧栏录屏的确认提示 | Infinity X 的 `SystemUI-core` |
| HyperOS 焦点通知协议解析 | Infinity X r4 与 r5 的 `SystemUI-core` |
| MiVK、SurfaceFlinger 运动向量、插帧回调和帧率统计 | Infinity X 与 Evolution X 的 Vulkan、SurfaceFlinger 和原有测试模块 |
| 账号库、NFC 门卡会话与授权声明、aptX Adaptive 桥接 | `device/xiaomi/athens` 的现有模块与产品配置 |
| 游戏增强、插帧会话、Joyose 档案和游戏温控 | Infinity X 与 Evolution X 的 `services.core` |
| 游戏增强、Joyose 和 MiPush 的现有测试 | `FrameworksServicesTests` 和 `FrameworksUiServicesNotificationTests` |
| 耳机模式应答、小米与 Redmi MMA、AirPods 和部件状态 | 可选的 `AthensEarbuds` 以及各 ROM 的蓝牙设置 |
| 小米相机与 TSM 授权、TSM 中文资源别名 | `AthensTsmConsent` 和 `ResourcesManager` |

公共实现的修复在本仓库提交，三个 ROM 验证后统一更新清单中的版本。
