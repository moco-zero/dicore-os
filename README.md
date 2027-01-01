# DiCore（迪核桌面 / `dicore-os`）

> **面向比亚迪 DiLink 车机的开源高性能双层桌面系统**  
> **核心理念**：“Android 极薄双层宿主做壳与桥，Rust 微内核接管一切脑与脉。”

- **Android 应用包名**：`cc.dicore.caros`
- **开源许可证**：`Apache-2.0`（100% 干净自研实现）
- **兼容平台**：Android 7.0 ~ Android 15+（覆盖 DiLink 2.0 / 3.0 / 4.0 / 5.0 车机及通用模拟器）

---

## 一、 系统分层与模块化架构

```text
dicore-os/
├── Cargo.toml                     # Rust Workspace 根配置（极致体积优化与 Clippy 零 unwrap 门禁）
├── .cargo/config.toml             # Android NDK 16KB ELF 页对齐链接参数配置
├── crates/
│   ├── dicore-protocol/           # 领域模型子模块：error / feature_id / vehicle / command / event
│   ├── dicore-bus/                # 总线引擎子模块：source / sanitizer / state_tree / throttler / mock_engine
│   ├── dicore-auto/               # 联动引擎子模块：clock / rule / turn_signal / cabin_assist / engine
│   ├── dicore-plugin/             # 权限网关子模块：capability / manifest / gateway
│   └── dicore-ffi/                # JNI 安全出口子模块：guard / runtime / jni_api（产出 libdicore_jni.so）
├── android-host/                  # Android 极薄双层桌面宿主（cc.dicore.caros, minSdk 24, targetSdk 34）
│   └── app/                       # Layer 0 高德/百度导航画中画 + Layer 1 全透明毛玻璃卡片与空洞触摸穿透
└── .github/workflows/
    └── ci-build.yml               # GitHub Actions 双架构交叉编译、四层自动化测试与签名 APK 审计流水线
```

---

## 二、 核心技术特性与性能红线

1. **极简门面与单一职责模块化**：所有 Crate 严格执行 Facade-Only 门面规范（`lib.rs <= 60` 行，零业务逻辑与单测堆砌），按独立职责拆分子模块与分离式测试文件。
2. **双层叠加与防误触空洞穿透**：Layer 0 在 Android 8.0+ 原生嵌入 `VirtualDisplay` 导航画中画，Android 7.x 自动降级全屏拉起；Layer 1 维护 `mapHoleRectPx` 与 `mapPassThrough` 穿透锁，打开弹窗自动锁死穿透。
3. **比亚迪特征总线脏值防火墙与双类型回探**：内置 `65535` / `-10011` / `-10013`（自动回退 `getDouble` 并缓存类型）清洗防火墙，非真车环境无缝切换 `MockVehicleEngine`。
4. **60ms 时间窗增量节流与零待机功耗**：严格执行相等不推与 15~20Hz 合并快照，息屏/切后台/STR 休眠立即挂起遥测（待机 CPU `< 1%`）。
5. **7 域细粒度插件权限网关与底盘安全隔离**：正交管控 `byd.read`、`byd.write` 等七大权限域，100% 硬件级拦截底盘制动、转向力矩与动力控制特征。

---

## 三、 四层全链路自动化测试体系

- **L1（Rust 核心确定性单测）**：总线脏值注入、转向灯脉冲防抖虚拟时钟测试、7 域正交权限矩阵越权拦截测试。
- **L2（FFI 跨语言契约与异常隔离测试）**：中文歌词 / Emoji / 大负载序列化无损校验、`std::panic::catch_unwind` 100% 拦截测试桩。
- **L3（Android 宿主组件单测）**：地图空洞触摸穿透几何矩阵测试、非比亚迪环境反射失败安全降级测试、低版本 API 画中画降级测试。
- **L4（端到端驾驶剧本回放与 APK 静态审计）**：完整行车剧本回放集成测试，以及 CI 对包名、双 ABI `.so`、16KB 页对齐与 `<= 6.5 MB` 体积红线的自动核验。

---

## 四、 免责声明

本项目为独立开源车机桌面软件，仅调用应用层公开接口与舒适域常规状态辅助能力，**严禁也不包含任何底盘制动、转向、动力系统的干预逻辑**。请在驻车安全前提下安装与调试。
