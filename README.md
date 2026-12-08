# HyperOS Framework 兼容层（HFCL）

HFCL 为运行 Android 17 的 Athens 设备提供小米厂商功能的共享实现。构建清单将本仓库固定到指定提交，检出至 `vendor/xiaomi/hyperos_compat`。宿主模块按需引用对应的 Soong 源码组。[模块定义](Android.bp)

| 共享源码 | 接入 |
| --- | --- |
| 窗口亮度、辅助光感、色彩、护眼和纸质纹理 | `AutomaticBrightnessController`、`DisplayPowerController` 和 `ColorDisplayService` |
| Bose 与 Dolby 音效、按游戏调音、解锁和输出重建后的调音恢复 | `AudioService`、`SpatializerHelper` |
| 小窗几何、启动校验、停靠状态和边缘手势 | WindowManager 和 WMShell 的 ProtoLog 源码组 |
| MiPush 通知桥、渠道复制和通知小图标资源与判定 | `services.core` 和 `SystemUI-core` |
| 游戏 HDR 档案、延时和重试、FrameMaster 通信、原厂游戏名单、CPU 读数 | `services.core` |
| QTI WLAN 读数、会话和关闭态 | `services.core` 的 WLAN 读数开关 |
| 小米账号与 NFC 共享库、TSM Provider 与停止状态保护 | Framework Provider、PackageManager 和 ActivityManager |
| 原厂侧栏录屏的确认提示 | `SystemUI-core` 的录屏确认界面 |
| HyperOS 焦点通知协议解析 | `SystemUI-core` 的焦点通知解析入口 |
| MiVK、SurfaceFlinger 运动向量、插帧回调和帧率统计 | `libvulkan`、SurfaceFlinger 及对应的原生测试模块 |
| 账号库、NFC 门卡会话与授权声明、aptX Adaptive 桥接 | `device/xiaomi/athens` 的现有模块与产品配置 |
| 游戏增强、插帧会话、Joyose 档案和游戏温控 | `services.core` |
| 游戏增强、Joyose 和 MiPush 的现有测试 | `FrameworksServicesTests` 和 `FrameworksUiServicesNotificationTests` |
| 耳机模式应答、小米与 Redmi MMA、AirPods 和部件状态 | 可选的 `AthensEarbuds` 服务与 Settings 的蓝牙设备详情页 |
| 小米相机与 TSM 授权、TSM 中文资源别名 | `AthensTsmConsent` 和 `ResourcesManager` |
