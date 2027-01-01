# DiCore 架构遗留风险与四层自动化测试边界登记册（P3 专项）

> **维护基线**：`v0.2.3 -> v0.2.4` 准入终检销项  
> **适用范围**：Android 极薄双层宿主（`cc.dicore.caros`）与 Rust 微内核（`crates/*`）

本文件如实登记 `v0.2.3` 三轮终检识别出的 **P3 级架构语义边界与功能占位项**，明确代码精确位置、现行安全防线、L1~L4 自动化测试覆盖边界以及后续真机/版本演进准入条件，杜绝测试假阳或未声明占位行为误导上层调用方。

---

## 一、 P3-1：异步广播 `Binder.getCallingUid()` 系统语义与 `SimDebugReceiver` 测试边界

- **代码位置**：
  - [`SimDebugReceiver.kt`](../android-host/app/src/main/kotlin/cc/dicore/caros/debug/SimDebugReceiver.kt)
  - [`AndroidManifest.xml`](../android-host/app/src/main/AndroidManifest.xml)（`<receiver android:name=".debug.SimDebugReceiver" android:permission="android.permission.DUMP">`）
- **风险机理与架构边界**：
  1. 在 Android 7.0 ~ Android 13（API 24 ~ 33，含比亚迪 DiLink 3.0 / 4.0 Android 10）系统框架中，普通 `sendBroadcast` 由 `system_server`（`ActivityManagerService` -> `BroadcastQueue`）异步派发至目标进程主线程，因此在 `BroadcastReceiver.onReceive()` 执行栈内直接调用 `Binder.getCallingUid()` 返回的是宿主自身进程 `Process.myUid()`，**无法单独依靠 `Binder.getCallingUid()` 在 Android < 14 真机上区分异步广播原始发送方**。
  2. **真机实际生效的权威安全防线**：
     - **防线 A（OS 组件级权限硬门禁，API 24~35 全覆盖）**：`AndroidManifest.xml` 为 `SimDebugReceiver` 绑定了 `android.permission.DUMP`（系统 `signature|privileged|development` 保护级别）。普通第三方应用无法获授 `DUMP` 权限，`ActivityManagerService` 在 `broadcastIntentLocked` 阶段即直接丢弃未授权发送方的 `SIM_STATE` 广播，仅 `UID 2000`（ADB Shell）与系统特权进程可投递。
     - **防线 B（Android 14+ 真实发送方纵深校验）**：`SimDebugReceiver` 新增反射调用 API 34+ `BroadcastReceiver.getSentFromUid()`，在支持该接口的 ROM（如 DiLink 5.0+ 高版本内核）上对异步广播真实发送方 UID 执行二次白名单核验（仅允许 `myUid`、`2000`、`1000`）。
     - **防线 C（实车总线硬隔离）**：一旦 `BydRawBridge` 探测到实车 `BYDAuto` 服务在线（`isRealCarHardwareProvider() == true`），接收器无条件短路退出，严禁任何广播修改实车仪表显示。
- **测试边界声明**：
  - **L3（Robolectric 无头单测）**：通过构造注入 `callingUidProvider` 与 `sentFromUidProvider` 验证接收器分支过滤逻辑与真车硬锁逻辑；但 **Robolectric 不会完整模拟 `ActivityManagerService` 跨进程异步派发时的 `DUMP` 权限校验与 `Binder` 线程上下文切换**。
  - **L4（静态二进制 Manifest 门禁 + 真机 ADB 验证）**：由 `P3RiskBoundaryContractTest` 与 `scripts/audit_apk.py` 锁定 `AndroidManifest.xml` 中 `SimDebugReceiver` 必须携带 `android:permission="android.permission.DUMP"`；跨进程无 `DUMP` 权限第三方 App 发送广播被系统拦截的端到端行为，属于模拟器/实车系统集成测试边界。

---

## 二、 P3-2：`StudioWindow$StudioBridge` AI 改码循环与工作室语音输入占位项登记

- **代码位置**：
  - [`StudioWindow.kt`](../android-host/app/src/main/kotlin/cc/dicore/caros/ui/StudioWindow.kt)（内部类 `StudioBridge`：`run`、`steer`、`cancel`、`listen`、`finish`）
- **已实装能力 vs 占位项边界**：
  1. **100% 已实装生产能力**：
     - `Studio.command(token, json)`：完整对接 Rust `PluginManager`，支持 `list`、`read`、`save`（`replace_if_current` 乐观锁防并发覆盖）、`rollback`（8 版本 `.backups` 快照回滚）、`reset`（内置插件恢复出厂）、`toggle`、`delete`、`reload`（实时触发顶层桌面 `window.__carosHotReload`）；
     - `Studio.model()` / `editStudioKey()` / `discardKey()` / `keyState()` / `configure()` / `fetchModels()`：完整对接 Rust `StudioModelStore` 与 `SafePublicHttpsTransport` 同源 HTTPS 模型列表探测。
  2. **v0.2.x 明确登记为占位项（Placeholder）的接口**：
     - `Studio.run(id, text, history)` / `steer(id, text)` / `cancel()`：当前版本执行 Studio 独立 API 密钥存在性校验后，回发携带 `"placeholder": true` 的 `studio.done` 就绪确认，**尚未接入多轮 LLM Agent 工具调用自动改写插件源码循环**；
     - `Studio.listen()` / `finish(submit)`：当前版本未内置原生麦克风流式火山引擎 ASR 录音管道，调用 `listen()` 时固定回发 `speech.error` 提示并返回 `false`（与 `CarOSNativeBridge.speechStartAsr` 语音占位策略一致）。
- **测试边界声明**：
  - **L1/L2**：全量覆盖底层 `PluginManager` 原子写/乐观锁/回滚与 `StudioModelStore` 密钥暂存隔离；
  - **L3**：由 `VirtualAssetAndStudioLifecycleTest` 与 `P3RiskBoundaryContractTest` 覆盖 `StudioWindow` WebView 懒加载、2 分钟空闲回收、`403` 离线沙箱，以及 `StudioBridge.run`（未配密钥报错 / 已配密钥返回 `placeholder: true`）、`cancel/steer` 状态翻转与 `listen` 错误回传契约；多轮 AI 自动生成插件代码的端到端评估待 v0.3.x 接入 Agent Loop 后纳入专项测试。

---

## 三、 P3-3：`SysProviderDelegate`（`sysSettingAsync` 写分支与 `sysQueryProviderAsync`）只读沙箱占位登记

- **代码位置**：
  - [`SysProviderDelegate.kt`](../android-host/app/src/main/kotlin/cc/dicore/caros/bridge/SysProviderDelegate.kt)（`handleSysSetting`、`queryProvider`）
  - [`CarOSNativeBridge.kt`](../android-host/app/src/main/kotlin/cc/dicore/caros/bridge/CarOSNativeBridge.kt)（`sysSettingAsync`、`sysQueryProviderAsync`）
- **已实装能力 vs 占位项边界**：
  1. **权限硬门禁与只读查询（已实装）**：
     - `sysGetProp(pluginId, key)`：经 `car.provider` 鉴权后反射读取只读 `android.os.SystemProperties`；
     - `sysSettingAsync(..., op="get", ns, key, ...)`：经 `car.provider` 鉴权后真实读取 `Settings.System` / `Settings.Secure` / `Settings.Global` 当前值（返回 `placeholder: false`）。
  2. **v0.2.x 明确登记为只读沙箱占位项的分支**：
     - `sysSettingAsync(..., op="put", ...)`：先强制校验 `sys.control` 权限域（拒绝 `__dashboard__`、空主体与未获授第三方插件）；鉴权通过后为防止第三方扩展直接篡改车机系统级 `Settings` 表引发固件状态异常，当前仅返回契约兼容的只读沙箱占位响应（`"persisted": false, "placeholder": true`），**不向 Android `ContentResolver` 写入系统设置**（真机系统授权统一收口至受控的 `oneClickAuthorize` 本机 ADB 脚本）；
     - `sysQueryProviderAsync(...)`：经 `car.provider` 鉴权后固定返回空结果集 `{"uri": ..., "rows": [], "placeholder": true}`，**不向插件暴露任意 `content://` ContentProvider 游标读取能力**（与 WebView 禁用 `content://` 隔离边界保持一致）。
- **测试边界声明**：
  - **L3**：由 `P3RiskBoundaryContractTest` 覆盖 `get` 真实读取 `Settings`（兼容 `runtime.js` 传入空串 `value=""`）、`put` 的 `sys.control` 越权拒绝与获授时 `persisted=false, placeholder=true` 零副作用保证，以及 `queryProvider` 的 `car.provider` 鉴权与空行占位契约；全部 14 个内置 `core-*` 插件均不依赖上述两个占位写/查分支。

---

## 四、 四层自动化测试与真机联调边界总表

| 模块 / 风险项 | L1 / L2 (Rust 单测 & FFI) | L3 (Robolectric 宿主单测) | L4 (APK 二进制审计 & CI) | 车机模拟器 / 实车集成边界 |
| :--- | :--- | :--- | :--- | :--- |
| 本机 `127.0.0.1:5555` ADB `CMD_AUTH` | 回环 Mock `adbd` 挑战握手、公钥注册、>32KB 截断退出码保留 | JCA RSA-2048 `NONEwithRSA` 签名密码学验算、524B 公钥结构编码 | JNI 符号表与 ProGuard 保留规则构建验证 | 实车 `AndroidKeyStore` 硬件 TEE 密钥生成与首次系统授权弹窗确认 |
| `CarDashboardWebView` 导航与虚拟域隔离 | — | `shouldOverrideUrlLoading` 顶层/iframe 阻断、`403` 穿越拦截 | 14 个内置插件与 `dashboard` 静态资产完整性硬校验 | 真机 Chromium 内核渲染帧率与复杂 CSS `clip-path` 镂空合成 |
| `SimDebugReceiver` 仿真广播安全 | `SimCar` JSON 补丁清洗与原子落盘 | 注入式 `callingUid` / `sentFromUid` 分支拦截与真车硬锁 | `AndroidManifest.xml` `android.permission.DUMP` 声明校验 | Android OS `ActivityManagerService` 对无 `DUMP` 权限跨进程广播的系统级拦截 |
| `StudioBridge` AI / `sysSettingAsync` 占位 | `PluginManager` & `StudioModelStore` 全量契约 | 鉴权拦截、缺密钥报错、`placeholder=true` 确定性回包与零系统篡改 | 产物打包与混淆保留校验 | v0.3+ 接入真实流式 ASR 与 Agent 改码循环后的端到端评测 |
