# DiCore（迪核 CarOS / `dicore-os`）

> **面向比亚迪 DiLink 车机的开源高性能双层 WebView + Rust 微内核桌面系统**  
> **核心理念**：“前端表现层 1:1 像素级还原，Android 极薄双层宿主做壳与桥，底层核心引擎全量下沉 Rust 微内核。”

- **Android 应用包名**：`cc.dicore.caros`
- **当前版本**：`v0.2.4`（宿主真实插件上下文句柄绑定 + 多端点模型探测同源密钥隔离 + 本机 ADB 回环硬边界与 KeyStore RSA 认证 + 双 Flavor 免拦截直装）
- **开源许可证**：底层微内核与宿主桥接层采用 `Apache-2.0`（前端 UI 资产来源详见 [`NOTICE`](./NOTICE)）
- **兼容平台**：Android 7.0 ~ Android 15+（`minSdk 24`, `targetSdk 30`，深度适配比亚迪 DiLink 2.0 / 3.0 / 4.0 / 5.0 车机、手机及电脑端 1920x1080@280dpi 车机模拟器）

---

## 一、 系统分层与模块化架构（v2.0）

```text
dicore-os/
├── Cargo.toml                     # Rust 7-Crate Workspace 根配置（opt-level="z", Fat LTO, Clippy 零 unwrap）
├── NOTICE                         # 开源版权与原版前端 UI 资源来源声明
├── .cargo/config.toml             # Android NDK 16KB ELF 页对齐链接参数配置
├── crates/
│   ├── dicore-protocol/           # 45+ 项标准 car.telemetry 契约、RPC 响应信封与错误枚举
│   ├── dicore-bus/                # VehicleSignals 批量解码清洗、SimCar(sim_car.json) 持久化、FeatureIndex 检索与 27 项车控编排
│   ├── dicore-config/             # 24 项核心配置、持久化 KV 引擎(默认 theme.slot="5")、API 端点规范化与同源密钥脱敏
│   ├── dicore-adb/                # 纯 Rust 本机 127.0.0.1:5555 ADB TCP 握手执行器与一键自授权指令编排
│   ├── dicore-auto/               # 虚拟时钟条件联动状态机、LRC 歌词 +150ms 前瞻解析与方控 0x130/0x125 按键映射
│   ├── dicore-plugin/             # PluginManager(内置解包/原子写/乐观锁/8 版本 .backups 回滚) + 7 域 CapabilityGateway
│   └── dicore-ffi/                # 按域拆分的 JNI 安全出口(guard/runtime/jni_bus/jni_plugin/jni_config/jni_adb, 100% catch_unwind)
├── android-host/                  # Android 极薄双层 WebView 宿主（cc.dicore.caros, minSdk 24, targetSdk 30, bydDirect/standardLauncher 双 Flavor）
│   └── app/src/main/
│       ├── assets/                # 1:1 完整挂载原版 dashboard、12 套主题壁纸图标与全部 14 个 core-* 内置插件（由 https://appassets.androidplatform.net 安全托管）
│       └── kotlin/cc/dicore/caros/# Layer 0 PipDisplayHost + Layer 1 CarDashboardWebView("CarOSNative") + StudioWindow("Studio", 懒加载) + SimDebugReceiver
├── scripts/
│   ├── check_facade_lines.py      # 极简门面（lib.rs/mod.rs <= 60 行零业务堆砌）静态架构门禁
│   └── audit_apk.py               # L4 签名 APK 双 ABI、16KB 对齐、14 插件前端资产完整性与 <= 8.50 MB 体积门禁
└── .github/workflows/
    └── ci-build.yml               # GitHub Actions 原生四层自动化测试、双架构交叉编译与签名 APK 打包流水线
```

---

## 二、 核心技术特性与性能红线

1. **前端 UI 1:1 原版还原与热重载生态兼容**：完整内置 12 套主题壁纸与 14 个核心卡片插件（顶部状态栏、天气时间、黑胶逐行歌词、SOC 保电回馈、行程能耗、胎压转角指南针、车速转速、座椅快捷车控、底部 46dp 空调导航栏、方控学习、雨刮联动、行程报表、AI 语音、设置中心与独立插件工作室），100% 兼容 `window.CarOSNative`、`window.__carosEvent` 与 `window.Studio` 桥接协议。
2. **双层叠加与 `#pip-hole` 像素级穿透**：Layer 0 `PipDisplayHost` 实时跟随前端 `setMapHoleRect`（CSS px × density）重定位虚拟导航屏并推送 `pip.visibility` 配合壁纸圆角 `clip-path` 挖洞；模态弹窗打开时立即调用 `setMapPassThrough(false)` 锁死穿透；顶部居中长按 `850ms` 提供原生呼出 `StudioWindow` 逃生通道。
3. **底层全量 Rust 微内核与极简门面纪律**：所有 Crate 严格执行 `lib.rs <= 60` 行极简门面红线，将 45+ 项车况清洗、`sim_car.json` 原子持久化、8 版本插件快照回滚、7 域权限矩阵、API 密钥同源隔离脱敏及本机 ADB 协议栈全部下沉至 Rust 实现。
4. **电脑端车机模拟器 ADB 实时联动**：内置 `SimDebugReceiver`（同时监听 `cc.dicore.caros.SIM_STATE` 与 `com.xiaodi.caros.SIM_STATE`，限 `UID 2000`），支持通过 ADB 广播实时注入行车状态流驱动桌面仪表与卡片。

---

## 三、 资源来源与免责声明

- 前端桌面布局、主题壁纸图标及 14 个内置卡片 UI 资源源自小迪 CarOS `v1.2.0` 公开源码包（保持 1:1 视觉与插件接口兼容），底层 Rust 微内核与 Android 双层桥接宿主由 DiCore 团队基于 `Apache-2.0` 全新设计重构（详见 [`NOTICE`](./NOTICE)）。
- 本项目仅调用应用层公开接口与座舱舒适域状态辅助能力，**严禁也不包含任何底盘制动、转向、动力系统的干预逻辑**。请在驻车安全前提下安装与调试。
