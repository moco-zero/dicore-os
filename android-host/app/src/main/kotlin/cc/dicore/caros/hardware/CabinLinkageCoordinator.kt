package cc.dicore.caros.hardware

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 宋PLUS DM-i 座舱智能舒适联动包宿主真车执行器（v0.2.5 功能 C）。
 *
 * 在 100% 兼容原有 `core-wiper-linkage` 雨刮/P挡解带关空调规则基础上，闭环执行 3 项 DM-i 专属联动：
 * 1. **冬夏上车自动座椅温控**（`linkage.seasonal_seat_auto`，默认 `"false"`）：
 *    冷启动会话首次读到真实有效 `innerTemp` 时，`<= 10℃` 自动开启主驾加热 2 挡，`>= 30℃` 自动开启主驾通风 2 挡；
 *    运行满 15 分钟自动降为 1 挡；期间若车主手动调整过座椅挡位则立即退出自动接管（100% 尊重人工操作）；
 * 2. **挂 R 挡倒车自动压低音乐音量**（`linkage.r_gear_duck_vol`，默认 `"true"`）：
 *    `gear` 进入 `"R"` 时记录当前 `STREAM_MUSIC` 音量并压低至 `min(curVol, 3)`，离开 `"R"`（且无开门降音激活）时平滑恢复原音量；
 * 3. **挂 P 挡解安全带未关窗提醒**（`linkage.p_window_alert`，默认 `"true"`）：
 *    `"P"` 挡下主驾安全带发生 `true -> false` 解开边沿（或熄火下电前）且真实已观测 `windows` 存在任一开度 `> 0` 时，
 *    立即触发 Toast + TTS 语音提醒 `"请注意，检测到车窗尚未关严"`（带 60 秒防重复轰炸冷却）。
 */
class CabinLinkageCoordinator(
    private val context: Context,
    private val emitter: HostEventEmitter,
    private val seatActionExecutor: (action: String, level: Int) -> Boolean,
    private val musicVolumeGetter: () -> Int = {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        runCatching { am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1 }.getOrDefault(-1)
    },
    private val musicVolumeSetter: (Int) -> Int = { target ->
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am == null) -1 else runCatching {
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val clamped = target.coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, clamped, 0)
            clamped
        }.getOrDefault(-1)
    },
    private val ttsSpeakerOverride: ((String) -> Unit)? = null
) {

    companion object {
        const val SEAT_STEP_DOWN_DURATION_MS = 15L * 60L * 1_000L
        const val WINDOW_ALERT_COOLDOWN_MS = 60_000L
        const val UNCLOSED_WINDOW_ALERT_MESSAGE = "请注意，检测到车窗尚未关严"
    }

    private enum class AutoSeatMode { HEAT, VENT }

    /** 可注入单调时钟（供 L3 单元测试推进 15 分钟降挡与 60 秒未关窗冷却）。 */
    internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

    private val lock = Any()
    private var initialTempEvaluated = false
    private var activeSeatMode: AutoSeatMode? = null
    private var expectedSeatLevel: Int = 0
    private var seatEchoConfirmed = false
    private var seatStartedAtMs: Long = 0L
    private var seatSteppedDown = false
    private var seatManualOverridden = false

    private var rGearVolumeDucked = false
    private var savedPreReverseVol: Int = -1
    private var duckedTargetVol: Int = -1

    private var prevDriverBelt: Boolean? = null
    private var lastTelemetrySnapshot: JSONObject? = null
    private var lastWindowAlertAtMs: Long = -120_000L

    private var nativeTts: TextToSpeech? = null
    private var nativeTtsReady: Boolean = false

    /** 查询当前冬夏座椅自动温控是否已因人工调挡退出接管（供 L3 单元测试断言）。 */
    internal fun isSeatManualOverridden(): Boolean = synchronized(lock) { seatManualOverridden }

    /**
     * 每当收到最新遥测 JSON 时推进宋PLUS DM-i 三大座舱联动规则。
     */
    fun onTelemetryUpdated(telemetryJson: String) {
        val tel = runCatching { JSONObject(telemetryJson) }.getOrNull() ?: return
        synchronized(lock) {
            lastTelemetrySnapshot = tel
            val nowMs = clockMsProvider()
            evaluateSeasonalSeatLocked(tel, nowMs)
            evaluateReverseGearDuckLocked(tel)
            evaluateParkUnclosedWindowLocked(tel, nowMs, isShutdownCheck = false)
            if (tel.has("belt") && !tel.isNull("belt")) {
                prevDriverBelt = tel.optBoolean("belt")
            }
        }
    }

    /**
     * 在宿主 `onStop`（车机熄火 STR 待机前）对当前驻车未关窗状态做一次安全兜底检查。
     */
    fun onBeforeHostStandby() {
        synchronized(lock) {
            val tel = lastTelemetrySnapshot ?: return
            evaluateParkUnclosedWindowLocked(tel, clockMsProvider(), isShutdownCheck = true)
        }
    }

    /** 释放系统 TTS 资源。 */
    fun release() {
        val tts = synchronized(lock) {
            val cur = nativeTts
            nativeTts = null
            nativeTtsReady = false
            cur
        }
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
    }

    private fun isKvEnabled(key: String, defaultEnabled: Boolean): Boolean {
        val raw = RustCoreBridge.getKv(key, if (defaultEnabled) "true" else "false").trim()
        return raw.equals("true", ignoreCase = true) || raw == "1"
    }

    private fun evaluateSeasonalSeatLocked(tel: JSONObject, nowMs: Long) {
        if (!isKvEnabled("linkage.seasonal_seat_auto", false)) return
        val bydSdk = tel.optBoolean("bydSdk", false)
        val canSetSeat = !bydSdk || (tel.optJSONObject("controlAccess")?.optBoolean("setting", false) == true)

        if (!initialTempEvaluated) {
            if (!tel.has("innerTemp") || tel.isNull("innerTemp") || !canSetSeat) return
            val innerTemp = tel.optDouble("innerTemp", Double.NaN)
            if (!innerTemp.isFinite()) return
            initialTempEvaluated = true
            if (innerTemp <= 10.0) {
                if (seatActionExecutor("driver_seat_heat", 2)) {
                    activeSeatMode = AutoSeatMode.HEAT
                    expectedSeatLevel = 2
                    seatEchoConfirmed = tel.has("driverSeatHeat") && tel.optInt("driverSeatHeat", -1) == 2
                    seatStartedAtMs = nowMs
                    appendLinkageLog("冬夏温控 · 车内 ${innerTemp.toInt()}℃ (<=10℃)，自动开启主驾座椅加热 2 挡")
                }
            } else if (innerTemp >= 30.0) {
                if (seatActionExecutor("driver_seat_vent", 2)) {
                    activeSeatMode = AutoSeatMode.VENT
                    expectedSeatLevel = 2
                    seatEchoConfirmed = tel.has("driverSeatVent") && tel.optInt("driverSeatVent", -1) == 2
                    seatStartedAtMs = nowMs
                    appendLinkageLog("冬夏温控 · 车内 ${innerTemp.toInt()}℃ (>=30℃)，自动开启主驾座椅通风 2 挡")
                }
            }
            return
        }

        if (seatManualOverridden || seatSteppedDown) return
        val mode = activeSeatMode ?: return
        val seatField = if (mode == AutoSeatMode.HEAT) "driverSeatHeat" else "driverSeatVent"

        if (tel.has(seatField) && !tel.isNull(seatField)) {
            val observedLv = tel.optInt(seatField, -1)
            if (observedLv == expectedSeatLevel) {
                seatEchoConfirmed = true
            } else if (observedLv >= 0 && (seatEchoConfirmed || nowMs - seatStartedAtMs >= 3_000L)) {
                // 车主手动调节了座椅加热/通风挡位：立即退出自动接管
                seatManualOverridden = true
                activeSeatMode = null
                appendLinkageLog("冬夏温控 · 检测到车主手动调节座椅挡位，已退出自动温控接管")
                return
            }
        }

        if (nowMs - seatStartedAtMs >= SEAT_STEP_DOWN_DURATION_MS && canSetSeat) {
            val actName = if (mode == AutoSeatMode.HEAT) "driver_seat_heat" else "driver_seat_vent"
            val label = if (mode == AutoSeatMode.HEAT) "座椅加热" else "座椅通风"
            if (seatActionExecutor(actName, 1)) {
                seatSteppedDown = true
                expectedSeatLevel = 1
                appendLinkageLog("冬夏温控 · 主驾${label}运行满 15 分钟，已自动降为 1 挡")
            }
        }
    }

    private fun evaluateReverseGearDuckLocked(tel: JSONObject) {
        if (!tel.has("gear") || tel.isNull("gear")) return
        val gear = tel.optString("gear", "").trim()
        if (gear.isEmpty()) return

        if (gear.equals("R", ignoreCase = true)) {
            if (!isKvEnabled("linkage.r_gear_duck_vol", true) || rGearVolumeDucked) return
            val curVol = musicVolumeGetter()
            if (curVol <= 0) return
            val targetVol = minOf(curVol, 3)
            savedPreReverseVol = curVol
            duckedTargetVol = targetVol
            rGearVolumeDucked = true
            if (targetVol < curVol) {
                val applied = musicVolumeSetter(targetVol)
                if (applied >= 0) {
                    appendLinkageLog("倒车降音 · 挂入 R 挡压低音乐音量 ($curVol → $applied)")
                }
            }
        } else if (rGearVolumeDucked) {
            val doorOpenNow = tel.has("doorOpen") && tel.optBoolean("doorOpen", false)
            val doorDuckEnabled = isKvEnabled("linkage.door_low_vol", false)
            if (doorOpenNow && doorDuckEnabled) {
                return
            }
            val restoreTarget = savedPreReverseVol
            val ducked = duckedTargetVol
            rGearVolumeDucked = false
            savedPreReverseVol = -1
            duckedTargetVol = -1
            val curVol = musicVolumeGetter()
            if (restoreTarget > ducked && (curVol == ducked || curVol <= 3)) {
                val restored = musicVolumeSetter(restoreTarget)
                if (restored >= 0) {
                    appendLinkageLog("倒车降音 · 离开 R 挡平滑恢复音乐音量 ($restored)")
                }
            }
        }
    }

    private fun evaluateParkUnclosedWindowLocked(
        tel: JSONObject,
        nowMs: Long,
        isShutdownCheck: Boolean
    ) {
        if (!isKvEnabled("linkage.p_window_alert", true)) return
        val gear = tel.optString("gear", "").trim()
        if (!gear.equals("P", ignoreCase = true)) return

        val curBelt = if (tel.has("belt") && !tel.isNull("belt")) tel.optBoolean("belt") else null
        val unbuckledEdge = prevDriverBelt == true && curBelt == false
        if (!unbuckledEdge && !isShutdownCheck) return

        if (!hasAnyObservedOpenWindow(tel)) return
        if (nowMs - lastWindowAlertAtMs < WINDOW_ALERT_COOLDOWN_MS) return

        lastWindowAlertAtMs = nowMs
        emitter.showToast(UNCLOSED_WINDOW_ALERT_MESSAGE)
        speakAlertMessage(UNCLOSED_WINDOW_ALERT_MESSAGE)
        appendLinkageLog("未关窗提醒 · P 挡检测到车窗未关严，已播报提醒")
    }

    private fun hasAnyObservedOpenWindow(tel: JSONObject): Boolean {
        if (!tel.has("windows") || tel.isNull("windows")) return false
        val winVal = tel.opt("windows") ?: return false
        return when (winVal) {
            is JSONArray -> (0 until winVal.length()).any { idx -> winVal.optInt(idx, 0) > 0 }
            is Number -> winVal.toInt() > 0
            is Boolean -> winVal
            else -> false
        }
    }

    private fun speakAlertMessage(message: String) {
        val hook = ttsSpeakerOverride
        if (hook != null) {
            hook.invoke(message)
            return
        }
        runCatching {
            val existing = nativeTts
            if (existing != null && nativeTtsReady) {
                existing.speak(message, TextToSpeech.QUEUE_FLUSH, null, "dicore_window_alert")
            } else if (existing == null) {
                var created: TextToSpeech? = null
                created = TextToSpeech(context.applicationContext) { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        nativeTtsReady = true
                        created?.language = Locale.CHINA
                        created?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "dicore_window_alert")
                    }
                }
                nativeTts = created
            }
            Unit
        }
    }

    private fun appendLinkageLog(msg: String) {
        runCatching {
            val raw = RustCoreBridge.getKv("linkage.logs", "[]")
            val oldArr = runCatching { JSONArray(raw) }.getOrNull() ?: JSONArray()
            val ts = SimpleDateFormat("HH:mm:ss", Locale.CHINA).format(Date())
            val nextArr = JSONArray()
            val entry = JSONObject().put("ts", ts).put("msg", msg)
            nextArr.put(entry)
            val limit = minOf(oldArr.length(), 29)
            for (i in 0 until limit) {
                oldArr.optJSONObject(i)?.let { nextArr.put(it) }
            }
            RustCoreBridge.setKv("linkage.logs", nextArr.toString())
            emitter.dispatchEventToJs("linkage.log", entry.toString())
        }
    }
}
