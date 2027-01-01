package cc.dicore.caros.hardware

/**
 * 真车 [BridgeOperatingMode.BYD_HARDWARE_REFLECTION] 模式自适应遥测轮询节拍控制器。
 *
 * 节流与唤醒契约：
 * 1. 行驶态（非 `P` 挡或车速 `> 0`）或存在任意遥测语义增量时，恒定保持 [FAST_POLL_INTERVAL_MS]（`500ms`）高频反射采样；
 * 2. 当车辆处于 `P` 挡驻车静止态（`gear == "P" && speed == 0`）且 `sampleRealTelemetryDeltaOnWorker(force = false)`
 *    连续 `>= 6` 次（累计 `3 秒`）返回 `null` 无增量时，自动将后台采样周期退避至 [PARKED_IDLE_POLL_INTERVAL_MS]（`1500ms`），
 *    把驻车静止期后台线程唤醒与 14 组 [BydAutoPoller] Binder 反射频率降低 `66.7%`；
 * 3. 一旦产生任意遥测语义增量（如空调调温、车门开闭、切出 `P` 挡）或宿主 `onStart` / `onResume` 唤醒，
 *    立即清零连续空采样计数并切回 `500ms` 高频采样。
 */
class RealCarPollCadenceController(
    val fastIntervalMs: Long = FAST_POLL_INTERVAL_MS,
    val parkedBackoffIntervalMs: Long = PARKED_IDLE_POLL_INTERVAL_MS,
    val parkedNullStreakThreshold: Int = DEFAULT_PARKED_NULL_STREAK_THRESHOLD
) {

    companion object {
        /** 行驶态、活跃交互态与刚唤醒时的真车高频反射轮询间隔（500 ms）。 */
        const val FAST_POLL_INTERVAL_MS = 500L
        /** P 挡驻车静止连续无增量满 3 秒（>= 6 拍）后的自适应退避轮询间隔（1500 ms）。 */
        const val PARKED_IDLE_POLL_INTERVAL_MS = 1500L
        /** 触发驻车静止退避所需的最小连续空采样拍数（6 * 500ms = 3000ms）。 */
        const val DEFAULT_PARKED_NULL_STREAK_THRESHOLD = 6
    }

    /** 当前连续处于 `P` 挡静止且 `sampleRealTelemetryDeltaOnWorker` 返回 `null` 的拍数。 */
    @Volatile
    var consecutiveParkedIdleNulls: Int = 0
        private set

    /** 当前是否已进入 `1500ms` 驻车退避降频态。 */
    @Volatile
    var isBackedOff: Boolean = false
        private set

    /** 当前生效的目标轮询间隔（`500ms` 或 `1500ms`）。 */
    val currentIntervalMs: Long
        get() = if (isBackedOff) parkedBackoffIntervalMs else fastIntervalMs

    /**
     * 宿主 `onStart` / `onResume` 唤醒或外部强制刷新时立即重置回 `500ms` 高频采样态。
     *
     * @return 若重置前处于 `1500ms` 退避态则返回 `true`。
     */
    @Synchronized
    fun resetToFast(): Boolean {
        val wasBackedOff = isBackedOff
        consecutiveParkedIdleNulls = 0
        isBackedOff = false
        return wasBackedOff
    }

    /**
     * 记录单拍后台增量采样结果并计算下一拍应生效的轮询间隔（毫秒）。
     *
     * @param hasDelta 本次 `sampleRealTelemetryDeltaOnWorker(force = false)` 是否返回非空增量。
     * @param isParkedIdle 车辆当前是否处于 `P` 挡且车速为 `0` 的驻车静止态。
     */
    @Synchronized
    fun recordSampleAndResolveIntervalMs(
        hasDelta: Boolean,
        isParkedIdle: Boolean
    ): Long {
        if (hasDelta || !isParkedIdle) {
            consecutiveParkedIdleNulls = 0
            isBackedOff = false
            return fastIntervalMs
        }
        consecutiveParkedIdleNulls += 1
        if (consecutiveParkedIdleNulls >= parkedNullStreakThreshold) {
            isBackedOff = true
        }
        return currentIntervalMs
    }
}
