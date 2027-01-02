package cc.dicore.caros.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Process
import cc.dicore.caros.BuildConfig
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.ota.OtaHttpsDownloader
import java.util.Locale

/**
 * ADB 仿真车况广播注入入口（供电脑端 1920x1080@280dpi 车机模拟器实时驱动桌面卡片与联动）。
 *
 * 安全防护架构与异步广播测试边界（详见 `docs/RISK_AND_TEST_BOUNDARIES.md` P3-1）：
 * 1. **系统级主防线（Android 7~15 全版本生效）**：在 `AndroidManifest.xml` 显式声明 `android:permission="android.permission.DUMP"`
 *    （`signature|privileged|development` 级系统权限），由 `ActivityManagerService` 在广播入队阶段硬拦截一切普通第三方应用；
 *    注意在 Android 7~13 异步广播 `onReceive` 回调期间，`Binder.getCallingUid()` 返回宿主自身 `Process.myUid()` 而非原始发送方 UID；
 * 2. **运行时纵深校验（API 34+ `getSentFromUid` + 单测可注入 `callingUidProvider`）**：在 Android 14+ (API 34+) 额外通过反射调用
 *    `BroadcastReceiver.getSentFromUid()` 校验真实异步广播发送方 UID（仅放行 `UID 2000`、`SYSTEM_UID 1000` 或自身 UID）；
 * 3. **真车硬件硬锁**：当检测到真实比亚迪 `BYDAuto` 总线在线（`bydSdkAvailable == true`）时无条件忽略一切仿真广播。
 */
class SimDebugReceiver internal constructor(
    private val callingUidProvider: () -> Int,
    private val isRealCarHardwareProvider: () -> Boolean,
    private val sentFromUidProvider: (BroadcastReceiver) -> Int
) : BroadcastReceiver() {

    /**
     * 显式声明 Java `public` 无参构造器（`<init>()V`）：
     * 供 Android 系统 `ActivityManagerService` / `AppComponentFactory` 反射实例化静态注册广播接收器，
     * 彻底根治 Release R8 字节码缺失 `public <init>()V` 触发 `InstantiationException` 崩溃问题。
     */
    constructor() : this(
        callingUidProvider = { Binder.getCallingUid() },
        isRealCarHardwareProvider = { MainActivity.isRealBydHardwareActive() },
        sentFromUidProvider = { receiver -> resolveSentFromUidReflective(receiver) }
    )

    /** 供 L3 单元测试按需注入发送方 UID 与真车硬件在线状态的次级有参构造器。 */
    @JvmOverloads
    constructor(
        callingUidProvider: () -> Int,
        isRealCarHardwareProvider: () -> Boolean = { MainActivity.isRealBydHardwareActive() }
    ) : this(
        callingUidProvider = callingUidProvider,
        isRealCarHardwareProvider = isRealCarHardwareProvider,
        sentFromUidProvider = { receiver -> resolveSentFromUidReflective(receiver) }
    )

    companion object {
        const val ACTION_DICORE_SIM_STATE = "cc.dicore.caros.SIM_STATE"
        const val ACTION_LEGACY_XIAODI_SIM_STATE = "com.xiaodi.caros.SIM_STATE"
        const val EXTRA_OTA_SIM_FEED_URL = "ota_sim_feed_url"
        const val EXTRA_OTA_SIM_CERT_SHA256 = "ota_sim_cert_sha256"
        const val ADB_SHELL_UID = 2000

        /** 仅供 L3 单元测试验证非 `-sim` 正式版硬禁用模拟 OTA 源注入。 */
        @Volatile
        @get:JvmSynthetic
        @set:JvmSynthetic
        internal var versionNameProviderForTest: () -> String = { BuildConfig.VERSION_NAME }

        /** Android 14+ (API 34+) 反射读取异步广播真实发送方 UID；低版本系统不支持时返回 `-1` 交由 Manifest `DUMP` 权限兜底。 */
        internal fun resolveSentFromUidReflective(receiver: BroadcastReceiver): Int = runCatching {
            val m = BroadcastReceiver::class.java.getMethod("getSentFromUid")
            (m.invoke(receiver) as? Int) ?: -1
        }.getOrDefault(-1)

        internal fun isTrustedSenderUid(uid: Int): Boolean =
            uid == Process.myUid() || uid == ADB_SHELL_UID || uid == Process.SYSTEM_UID
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        val ev = intent ?: return
        val act = ev.action ?: return
        if (act != ACTION_DICORE_SIM_STATE && act != ACTION_LEGACY_XIAODI_SIM_STATE) return

        // 1. UID 安全门禁：校验 Binder 调用方 UID 及 Android 14+ 真实异步广播发送方 sentFromUid（若可用）
        val callerUid = callingUidProvider()
        if (!isTrustedSenderUid(callerUid)) {
            return
        }
        val sentUid = sentFromUidProvider(this)
        if (sentUid > 0 && !isTrustedSenderUid(sentUid)) {
            return
        }

        // 2. 真车硬件保护：连接真实比亚迪 BYDAuto 总线时严禁仿真广播篡改实车显示
        if (isRealCarHardwareProvider()) {
            return
        }

        // 3. 确保微内核已挂载持久化路径（即使桌面尚未启动先收到广播也能正确落盘 sim_car.json / kv_store.json）
        if (context != null && !MainActivity.hasActiveInstance()) {
            RustCoreBridge.initKernel(useMockSource = true, filesDir = context.filesDir.absolutePath)
        }

        // 3.5 仅在 -sim 开发模拟包且非真车硬件环境下，支持注入模拟器本地 HTTPS OTA 源与固定证书指纹
        if (versionNameProviderForTest().endsWith("-sim")) {
            var otaKvUpdated = false
            if (ev.hasExtra(EXTRA_OTA_SIM_FEED_URL)) {
                val feedUrl = ev.getStringExtra(EXTRA_OTA_SIM_FEED_URL)?.trim().orEmpty()
                RustCoreBridge.setKv(OtaHttpsDownloader.KV_CUSTOM_MANIFEST_URL, feedUrl)
                otaKvUpdated = true
            }
            if (ev.hasExtra(EXTRA_OTA_SIM_CERT_SHA256)) {
                val certSha = ev.getStringExtra(EXTRA_OTA_SIM_CERT_SHA256)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                RustCoreBridge.setKv(OtaHttpsDownloader.KV_SIM_LOOPBACK_CERT_SHA256, certSha)
                otaKvUpdated = true
            }
            if (otaKvUpdated) {
                RustCoreBridge.flushStorage()
            }
        }

        // 4. 按 reset -> state JSON 补丁 -> key/value 优先级更新 Rust SimCar
        val updatedTelemetryJson = when {
            extractFlag(ev, "reset") -> RustCoreBridge.simApplyCommand("reset", "", "")
            !ev.getStringExtra("state").isNullOrBlank() ->
                RustCoreBridge.simApplyCommand("patch", ev.getStringExtra("state").orEmpty(), "")
            !ev.getStringExtra("key").isNullOrBlank() ->
                RustCoreBridge.simApplyCommand(
                    "set",
                    ev.getStringExtra("key").orEmpty(),
                    ev.getStringExtra("value").orEmpty()
                )
            else -> RustCoreBridge.getBydTelemetry()
        }

        // 5. 立即向当前活跃桌面 WebView 实时推送 car.telemetry 与外设变更事件
        MainActivity.pushTelemetryToActiveWebView(updatedTelemetryJson)
    }

    private fun extractFlag(intent: Intent, key: String): Boolean {
        val extras = intent.extras ?: return false
        if (!extras.containsKey(key)) return false
        @Suppress("DEPRECATION")
        return when (val raw = extras.get(key)) {
            is Boolean -> raw
            is Number -> raw.toInt() != 0
            is String -> raw.trim().equals("true", ignoreCase = true) || raw.trim() == "1"
            else -> false
        }
    }
}
