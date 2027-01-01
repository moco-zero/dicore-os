package cc.dicore.caros.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject

/**
 * 比亚迪方向盘实体按键（`0x130` 语音键、`0x125` 滚轮按压键、旋转键、自定义键）无障碍捕获与重映射服务。
 *
 * 通过 [RustCoreBridge.resolveSteeringKey] 调用 `dicore-auto` 方控规则引擎解析槽位与绑定动作，
 * 并向前端 `core-steering-keys` / `core-settings-studio` 实时推送 `hardware.key_raw`、`hardware.voice_key`、`hardware.phone_key`。
 */
class CarAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        private var learningUntilElapsedMs: Long = 0L

        @Volatile
        private var allowOemHomeUntilMs: Long = 0L

        @Volatile
        private var activeServiceInstance: CarAccessibilityService? = null

        /** 开启或关闭 15 秒方控按键学习捕获窗口（对应 `CarOSNative.learnButton`）。 */
        fun setLearningActive(start: Boolean) {
            learningUntilElapsedMs = if (start) {
                System.currentTimeMillis() + 15_000L
            } else {
                0L
            }
        }

        fun isLearningActive(): Boolean = System.currentTimeMillis() < learningUntilElapsedMs

        /** 用户主动点击“返回原车桌面”时临时放行 12 秒，防止无障碍服务立即抢回焦点。 */
        fun allowOemHomeTemporarily(durationMs: Long) {
            allowOemHomeUntilMs = System.currentTimeMillis() + durationMs.coerceAtLeast(0L)
        }

        fun isOemHomeTemporarilyAllowed(): Boolean = System.currentTimeMillis() < allowOemHomeUntilMs

        /** 优先借助已连接的无障碍服务上下文启动外部 Activity（避免后台拉起限制）。 */
        fun launchActivitySafe(intent: Intent): Boolean {
            val svc = activeServiceInstance ?: return false
            return runCatching {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                svc.startActivity(intent)
                true
            }.getOrDefault(false)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeServiceInstance = this
    }

    override fun onDestroy() {
        if (activeServiceInstance === this) activeServiceInstance = null
        super.onDestroy()
    }

    private var downTimestampMs: Long = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 仅在原车强跳 OEM Launcher 且开启拦截策略时可选处理，绝不读取屏幕敏感文本
    }

    override fun onInterrupt() {}

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val ke = event ?: return false
        val code = ke.keyCode

        if (isLearningActive() && ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
            learningUntilElapsedMs = 0L
            val payload = JSONObject()
                .put("keyCode", code)
                .put("keyName", KeyEvent.keyCodeToString(code))
                .put("learning", true)
                .put("longPress", false)
                .put("holdMs", 0)
            MainActivity.dispatchGlobalEvent("hardware.key_raw", payload.toString())
            return true
        }

        if (RustCoreBridge.getKv("keys.master_enabled", "true") == "false") {
            return super.onKeyEvent(event)
        }

        val resolved = runCatching {
            JSONObject(RustCoreBridge.resolveSteeringKey(code, "single"))
        }.getOrNull() ?: return super.onKeyEvent(event)
        if (!resolved.optBoolean("matched", false)) {
            return super.onKeyEvent(event)
        }

        val slot = resolved.optString("slot", "")
        val dedicatedLp = resolved.optBoolean("dedicatedLongPress", false)

        if (ke.action == KeyEvent.ACTION_DOWN && ke.repeatCount == 0) {
            downTimestampMs = System.currentTimeMillis()
            if (dedicatedLp) {
                dispatchSteeringKey(code, slot, holdMs = 550L, isLong = true)
                return true
            }
            return true
        }

        if (ke.action == KeyEvent.ACTION_UP) {
            if (!dedicatedLp) {
                val hold = (System.currentTimeMillis() - downTimestampMs).coerceAtLeast(0L)
                dispatchSteeringKey(code, slot, holdMs = hold, isLong = hold >= 550L)
            }
            return true
        }
        return super.onKeyEvent(event)
    }

    private fun dispatchSteeringKey(keyCode: Int, slot: String, holdMs: Long, isLong: Boolean) {
        val gesture = if (isLong) "long" else "single"
        val resolved = runCatching {
            JSONObject(RustCoreBridge.resolveSteeringKey(keyCode, gesture))
        }.getOrNull()
        val boundAct = resolved?.optString("boundAction", "").orEmpty()
        var handledNative = false
        if (boundAct == "go_home") {
            runCatching {
                startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                handledNative = true
            }
        }
        if (slot == "Voice" && !isLong) {
            MainActivity.dispatchGlobalEvent("hardware.voice_key", JSONObject().put("keyCode", keyCode).toString())
        } else if (slot == "Phone" && !isLong) {
            MainActivity.dispatchGlobalEvent("hardware.phone_key", JSONObject().put("keyCode", keyCode).toString())
        }
        val rawPayload = JSONObject()
            .put("keyCode", keyCode)
            .put("slot", slot)
            .put("keyName", KeyEvent.keyCodeToString(keyCode))
            .put("holdMs", holdMs)
            .put("longPress", isLong)
            .put("learning", false)
            .put("handledNative", handledNative)
        MainActivity.dispatchGlobalEvent("hardware.key_raw", rawPayload.toString())
    }
}
