package cc.dicore.caros.service

import android.app.SearchManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.view.KeyEvent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.pip.MapPackageCatalog
import cc.dicore.caros.pip.PipDisplayHost
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.Executors

/**
 * 汽水音乐（`com.luna.music*` / `com.ss.android.soda.music`）及车载音乐全系 `MediaSession` 原生直连、
 * 高清专辑封面有界编码、滚动单行/LRC 歌词三行上下文窗口、定向播控与 AI 语音搜索点歌协调器。
 */
object SodaMusicController {

    /** 专辑封面输出最大边长（像素，严控 IPC 与 WebView Data URL 体积）。 */
    const val COVER_MAX_EDGE_PX = 160

    /** 专辑封面 JPEG 压缩质量。 */
    private const val COVER_JPEG_QUALITY = 82

    /** 汽水音乐已知全系包名集合（手机版 / 车机版 / Auto 共存版 / 字节 Soda 版）。 */
    val SODA_MUSIC_PACKAGES: List<String> = listOf(
        "com.luna.music.car",
        "com.luna.music.auto",
        "com.luna.music",
        "com.ss.android.soda.music"
    )

    /** 主流车载音乐备选包名优先级表。 */
    private val KNOWN_MUSIC_PACKAGES: List<String> = SODA_MUSIC_PACKAGES + listOf(
        "com.tencent.qqmusiccar",
        "com.kugou.android.auto",
        "com.netease.cloudmusic.iot",
        "cn.kuwo.kwmusiccar",
        "com.tencent.qqmusic",
        "com.netease.cloudmusic",
        "com.kugou.android",
        "cn.kuwo.player",
        "com.ximalaya.ting.android.car",
        "com.ximalaya.ting.android"
    )

    /** 无具体曲目搜索词、代表“直接播放 / 每日推荐 / 继续播放”的通用唤醒短语集合。 */
    private val GENERIC_PLAY_QUERIES: Set<String> = setOf(
        "",
        "音乐",
        "歌",
        "歌曲",
        "放歌",
        "播放",
        "播放音乐",
        "继续播放",
        "每日推荐",
        "推荐音乐",
        "随便听听",
        "汽水音乐"
    )

    /** 解析后的标准化曲目、封面与三行歌词快照。 */
    data class ResolvedMediaSnapshot(
        val pkg: String,
        val title: String,
        val artist: String,
        val lyricPrev: String,
        val lyricCurr: String,
        val lyricNext: String,
        val coverDataUrl: String,
        val playing: Boolean,
        val positionMs: Long
    )

    /** 单个活跃 `MediaController` 的回调注册封装。 */
    private class ControllerBinding(
        val pkg: String,
        val controller: MediaController,
        val callback: MediaController.Callback
    )

    private val stateLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeBindings = LinkedHashMap<String, ControllerBinding>()
    private var sessionsChangedListener: MediaSessionManager.OnActiveSessionsChangedListener? = null
    private var registeredManager: MediaSessionManager? = null

    // 封面有界单槽签名缓存（同一首歌滚动刷新歌词时 0 重复 Bitmap 缩放与 JPEG 编码）
    private var cachedCoverKey: String = ""
    private var cachedCoverDataUrl: String = ""

    // 单曲滚动单行歌词上下文窗口状态（支持汽水音乐状态栏/蓝牙逐行刷新三行滚动展示）
    private var rollingSongKey: String = ""
    private var lockedSongArtist: String = ""
    private val rollingLyricHistory = ArrayDeque<String>()

    /** 冷启动汽水音乐后等待 `MediaSession` 上线自动触发 `play()` 的有效窗口（毫秒）。 */
    const val DEFAULT_COLD_START_TTL_MS: Long = 6_000L

    /** `UID 2000` 后台拉起汽水音乐后将迪核桌面平滑切回前台的缓冲延迟（毫秒）。 */
    private const val RETURN_HOST_FOREGROUND_DELAY_MS: Long = 450L

    /** 冷启动音乐应用建连期的五阶梯轮询兜底时间点（毫秒，覆盖 DiLink 4.0 实车 `1.8s ~ 3.5s` 冷启动建会话耗时）。 */
    internal val COLD_START_RETRY_STEP_DELAYS_MS: LongArray =
        longArrayOf(700L, 1_500L, 2_500L, 3_800L, 5_000L)

    private val coldStartWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-music-coldstart").apply { isDaemon = true }
    }

    /** 可注入单调时钟（供 L3 单元测试推进冷启动 6 秒有效期与多阶梯重试）。 */
    internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

    /** 可选测试钩子：记录冷启动唤醒所采用的实际启动通道（`"uid2000"` | `"foreground_activity"` | `"accessibility"` | `"app_context"`）。 */
    @Volatile
    internal var lastWakeChannelForTest: String = ""
        private set

    /** 累计在冷启动会话上线或阶梯轮询中触发 `play()` 的次数（供 L3 单元测试验证上线即播与进入播放态立即停试）。 */
    @Volatile
    internal var coldStartAutoPlayTriggerCountForTest: Int = 0
        private set

    private var pendingColdStartPlayPkg: String = ""
    private var pendingColdStartExpireAtMs: Long = 0L
    private val scheduledColdStartRunnables = ArrayList<Runnable>()

    /** 可选测试桩：注入模拟的活跃控制器操作钩子（供 Robolectric L3 无头测试验证定向播控与 `playFromSearch`）。 */
    internal interface TransportTestHook {
        val packageName: String
        val isPlaying: Boolean
        fun play()
        fun pause()
        fun skipToNext()
        fun skipToPrevious()
        fun playFromSearch(query: String, extras: Bundle)
    }

    @Volatile
    internal var transportHookForTest: TransportTestHook? = null

    /** 重置全部内存缓存与会话监听（供服务断开或 L3 单元测试隔离使用）。 */
    fun resetStateForTest() {
        unregisterSessionListeners()
        clearPendingColdStartPlay()
        synchronized(stateLock) {
            cachedCoverKey = ""
            cachedCoverDataUrl = ""
            rollingSongKey = ""
            lockedSongArtist = ""
            rollingLyricHistory.clear()
        }
        clockMsProvider = { SystemClock.uptimeMillis() }
        lastWakeChannelForTest = ""
        coldStartAutoPlayTriggerCountForTest = 0
        transportHookForTest = null
    }

    /** 判断指定包名（或应用展示标题）是否属于汽水音乐全变体家族。 */
    @JvmOverloads
    fun isSodaMusicPackage(rawPkg: String?, appLabel: String? = null): Boolean {
        val low = rawPkg?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (low == "cc.dicore.caros" || low == "com.xiaodi.caros") return false
        if (low.isNotEmpty() && (
                low in SODA_MUSIC_PACKAGES ||
                    low.startsWith("com.luna.") ||
                    low.contains("soda.music") ||
                    low.startsWith("com.ss.android.soda")
                )
        ) {
            return true
        }
        val lbl = appLabel?.trim().orEmpty()
        return lbl.contains("汽水音乐")
    }

    /** 解析音乐包名对应的友好中文应用名称（消除未播放或无副标题时回退显示“酷狗音乐车机版”的问题）。 */
    fun resolveMusicAppDisplayName(context: Context?, rawPkg: String?): String {
        val pkg = rawPkg?.trim().orEmpty()
        val low = pkg.lowercase(Locale.ROOT)
        when {
            isSodaMusicPackage(low) -> return "汽水音乐"
            low.contains("qqmusic") -> return "QQ音乐"
            low.contains("cloudmusic") -> return "网易云音乐"
            low.contains("kugou") -> return "酷狗音乐"
            low.contains("kuwo") -> return "酷我音乐"
            low.contains("ximalaya") -> return "喜马拉雅"
            low.contains("qingting") -> return "蜻蜓FM"
        }
        if (context != null && pkg.isNotEmpty()) {
            val pm = context.packageManager
            val label = runCatching {
                val ai = pm.getApplicationInfo(pkg, 0)
                pm.getApplicationLabel(ai).toString().trim()
            }.getOrNull()
            if (!label.isNullOrEmpty() && !label.equals(pkg, ignoreCase = true)) {
                return label
            }
        }
        // 未指定包名时检查用户设置的默认音乐应用名
        val savedDefault = RustCoreBridge.getKv("apps.default.music", "").trim()
        if (savedDefault.isNotEmpty() && savedDefault != pkg) {
            return resolveMusicAppDisplayName(context, savedDefault)
        }
        return "汽水音乐"
    }

    /**
     * 解析当前首选的目标音乐应用包名：
     * 1. 优先读取用户在「常用应用 → 音乐」设置的 `apps.default.music`（若已安装）；
     * 2. 未设置时优先匹配车机已安装的汽水音乐全系包名；
     * 3. 其次回退当前活跃的 `MediaSession` 包名或其他已安装车载音乐包。
     */
    fun resolvePreferredMusicPackage(context: Context): String {
        transportHookForTest?.packageName?.takeIf { it.isNotBlank() }?.let { hookPkg ->
            val saved = RustCoreBridge.getKv("apps.default.music", "").trim()
            if (saved.isEmpty() || saved == hookPkg) return hookPkg
        }
        val pm = context.packageManager
        val saved = RustCoreBridge.getKv("apps.default.music", "").trim()
        if (saved.isNotEmpty() && MapPackageCatalog.resolveLaunchIntent(pm, saved) != null) {
            return saved
        }
        for (sodaPkg in SODA_MUSIC_PACKAGES) {
            if (MapPackageCatalog.resolveLaunchIntent(pm, sodaPkg) != null) {
                return sodaPkg
            }
        }
        scanDynamicInstalledSodaMusicPackage(pm)?.let { return it }
        synchronized(stateLock) {
            activeBindings.keys.firstOrNull { isSodaMusicPackage(it) }?.let { return it }
            activeBindings.keys.firstOrNull()?.let { return it }
        }
        for (candidate in KNOWN_MUSIC_PACKAGES) {
            if (MapPackageCatalog.resolveLaunchIntent(pm, candidate) != null) {
                return candidate
            }
        }
        return saved
    }

    /**
     * 动态扫描车机已安装应用中所有标题含 `"汽水音乐"` 或包名含 `com.luna.` / `soda.music` 的可启动变体包（覆盖共存版与车友定制版）。
     */
    private fun scanDynamicInstalledSodaMusicPackage(pm: android.content.pm.PackageManager?): String? {
        if (pm == null) return null
        val apps = runCatching { pm.getInstalledApplications(0) }.getOrNull().orEmpty()
        for (ai in apps) {
            val pkg = ai.packageName?.trim().orEmpty()
            if (pkg.isEmpty()) continue
            val lbl = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, ai)
            if (isSodaMusicPackage(pkg, lbl) && MapPackageCatalog.resolveLaunchIntent(pm, pkg) != null) {
                return pkg
            }
        }
        val probe = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = runCatching { pm.queryIntentActivities(probe, 0) }.getOrNull().orEmpty()
        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName?.trim().orEmpty()
            if (pkg.isEmpty()) continue
            val lbl = runCatching { ri.loadLabel(pm)?.toString()?.trim() }.getOrNull()
                ?: MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, ri.activityInfo?.applicationInfo)
            if (isSodaMusicPackage(pkg, lbl) && MapPackageCatalog.resolveLaunchIntent(pm, pkg) != null) {
                return pkg
            }
        }
        return null
    }

    /**
     * 在 [MediaNotificationService.onListenerConnected] 时挂载系统 `MediaSessionManager` 实时会话与进度/暂停态监听。
     */
    fun registerSessionListeners(context: Context, listenerComponent: ComponentName) {
        val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager ?: return
        unregisterSessionListeners()
        val changeListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            bindActiveControllers(context, controllers.orEmpty())
        }
        val initialControllers = runCatching {
            msm.addOnActiveSessionsChangedListener(changeListener, listenerComponent, mainHandler)
            msm.getActiveSessions(listenerComponent)
        }.getOrNull().orEmpty()
        registeredManager = msm
        sessionsChangedListener = changeListener
        bindActiveControllers(context, initialControllers)
    }

    /** 解绑全部 `MediaSessionManager` 与 `MediaController.Callback` 监听。 */
    fun unregisterSessionListeners() {
        val listener = sessionsChangedListener
        val msm = registeredManager
        sessionsChangedListener = null
        registeredManager = null
        if (msm != null && listener != null) {
            runCatching { msm.removeOnActiveSessionsChangedListener(listener) }
        }
        synchronized(stateLock) {
            for (binding in activeBindings.values) {
                runCatching { binding.controller.unregisterCallback(binding.callback) }
            }
            activeBindings.clear()
        }
    }

    /** 当通知携带 `EXTRA_MEDIA_SESSION` Token 时按需补充绑定其 `MediaController`。 */
    fun bindControllerFromTokenIfNeeded(context: Context, rawPkg: String, token: MediaSession.Token?) {
        if (token == null) return
        val pkg = rawPkg.trim()
        if (pkg.isEmpty() || !MediaNotificationService.isAllowedMediaSourcePackage(pkg)) return
        val controller = runCatching { MediaController(context.applicationContext, token) }.getOrNull() ?: return
        attachSingleController(context.applicationContext, controller, explicitPkg = pkg)
    }

    private fun bindActiveControllers(context: Context, controllers: List<MediaController>) {
        val appCtx = context.applicationContext
        val incomingByPkg = LinkedHashMap<String, MediaController>()
        for (c in controllers) {
            val pkg = c.packageName?.trim().orEmpty()
            if (pkg.isEmpty() || !MediaNotificationService.isAllowedMediaSourcePackage(pkg)) continue
            incomingByPkg[pkg] = c
        }
        synchronized(stateLock) {
            val stalePkgs = activeBindings.keys.filter { it !in incomingByPkg.keys }
            for (stale in stalePkgs) {
                activeBindings.remove(stale)?.let { old ->
                    runCatching { old.controller.unregisterCallback(old.callback) }
                }
            }
        }
        for (controller in incomingByPkg.values) {
            attachSingleController(appCtx, controller)
        }
    }

    private fun attachSingleController(
        appCtx: Context,
        controller: MediaController,
        explicitPkg: String? = null
    ) {
        val pkg = explicitPkg?.trim()?.takeIf { it.isNotEmpty() }
            ?: controller.packageName?.trim().orEmpty()
        if (pkg.isEmpty() || !MediaNotificationService.isAllowedMediaSourcePackage(pkg)) return
        synchronized(stateLock) {
            val existing = activeBindings[pkg]
            if (existing != null && existing.controller.sessionToken == controller.sessionToken) {
                // 会话已绑定但仍可能处于冷启动待开播窗口，立即复检触发一次
                checkAndTriggerPendingColdStartOnController(appCtx, pkg, controller)
                return
            }
            existing?.let { runCatching { it.controller.unregisterCallback(it.callback) } }
            val cb = object : MediaController.Callback() {
                override fun onMetadataChanged(metadata: MediaMetadata?) {
                    pushFromController(appCtx, controller, pkg)
                }

                override fun onPlaybackStateChanged(state: PlaybackState?) {
                    if (isPlaybackStatePlaying(state) && isPendingColdStartMatch(appCtx, pkg)) {
                        clearPendingColdStartPlay()
                    }
                    pushFromController(appCtx, controller, pkg)
                }

                override fun onSessionDestroyed() {
                    synchronized(stateLock) {
                        activeBindings.remove(pkg)
                    }
                    MediaNotificationService.markPackageStoppedIfActive(appCtx, pkg)
                }
            }
            runCatching { controller.registerCallback(cb, mainHandler) }
            activeBindings[pkg] = ControllerBinding(pkg, controller, cb)
        }
        checkAndTriggerPendingColdStartOnController(appCtx, pkg, controller)
        pushFromController(appCtx, controller, pkg)
    }

    /**
     * 登记冷启动待自动开播状态（`ttlMs = 6000ms`），并同时挂载 `700 / 1500 / 2500 / 3800 / 5000ms` 五阶梯轮询兜底：
     * - 一旦汽水音乐 `MediaSession` 通过 `OnActiveSessionsChangedListener` 或 `MediaNotificationService.onNotificationPosted` 上线，
     *   [attachSingleController] 0 延迟立即调用 `transportControls.play()`；
     * - 若上线瞬间播放器内部解码器尚未准备完毕，后续阶梯轮询会自动补发 `play()`，一旦进入 `STATE_PLAYING` 立即停止全部重试并刷新歌词卡。
     */
    fun armPendingColdStartPlay(
        context: Context,
        targetPkg: String,
        ttlMs: Long = DEFAULT_COLD_START_TTL_MS
    ) {
        val cleanPkg = targetPkg.trim()
        if (cleanPkg.isEmpty()) return
        val appCtx = context.applicationContext ?: context
        clearPendingColdStartPlay()
        synchronized(stateLock) {
            pendingColdStartPlayPkg = cleanPkg
            pendingColdStartExpireAtMs = clockMsProvider() + ttlMs.coerceIn(1_000L, 15_000L)
            for (delayMs in COLD_START_RETRY_STEP_DELAYS_MS) {
                val stepTask = Runnable {
                    executeColdStartLadderStep(appCtx, delayMs)
                }
                scheduledColdStartRunnables.add(stepTask)
                mainHandler.postDelayed(stepTask, delayMs)
            }
        }
    }

    /** 清空待自动开播挂起状态并取消所有尚未触发的阶梯重试定时器。 */
    fun clearPendingColdStartPlay() {
        val toCancel: List<Runnable>
        synchronized(stateLock) {
            pendingColdStartPlayPkg = ""
            pendingColdStartExpireAtMs = 0L
            toCancel = scheduledColdStartRunnables.toList()
            scheduledColdStartRunnables.clear()
        }
        for (r in toCancel) {
            mainHandler.removeCallbacks(r)
        }
    }

    internal fun hasPendingColdStartPlayForTest(): Boolean = synchronized(stateLock) {
        pendingColdStartPlayPkg.isNotEmpty() && clockMsProvider() < pendingColdStartExpireAtMs
    }

    /** 供 L3 单元测试模拟汽水音乐进程完成冷启动并注册上线 `MediaSession` 时的即时触发路径。 */
    internal fun notifySessionOnlineForTest(context: Context, pkg: String): Boolean {
        val cleanPkg = pkg.trim()
        if (!isPendingColdStartMatch(context, cleanPkg)) return false
        val hook = transportHookForTest
        if (hook != null && (hook.packageName == cleanPkg || isSodaMusicPackage(hook.packageName))) {
            if (!hook.isPlaying) {
                coldStartAutoPlayTriggerCountForTest++
                hook.play()
            }
            if (hook.isPlaying) {
                clearPendingColdStartPlay()
            }
            return true
        }
        val ctrl = findBestControllerForControl(cleanPkg) ?: return false
        checkAndTriggerPendingColdStartOnController(context.applicationContext ?: context, cleanPkg, ctrl)
        return true
    }

    private fun isPendingColdStartMatch(context: Context?, candidatePkg: String): Boolean {
        val clean = candidatePkg.trim()
        if (clean.isEmpty()) return false
        val pending: String
        val expireAt: Long
        synchronized(stateLock) {
            pending = pendingColdStartPlayPkg
            expireAt = pendingColdStartExpireAtMs
        }
        if (pending.isEmpty()) return false
        if (clockMsProvider() >= expireAt) {
            clearPendingColdStartPlay()
            return false
        }
        if (clean.equals(pending, ignoreCase = true)) return true
        val pm = context?.packageManager
        val candLbl = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, clean)
        val pendLbl = MapPackageCatalog.resolveInstalledAppLabelOrNull(pm, pending)
        return isSodaMusicPackage(clean, candLbl) && isSodaMusicPackage(pending, pendLbl)
    }

    private fun checkAndTriggerPendingColdStartOnController(
        appCtx: Context,
        pkg: String,
        controller: MediaController
    ) {
        if (!isPendingColdStartMatch(appCtx, pkg)) return
        transportHookForTest?.let { hook ->
            if (hook.packageName == pkg || isSodaMusicPackage(hook.packageName)) {
                if (hook.isPlaying) {
                    clearPendingColdStartPlay()
                    return
                }
                coldStartAutoPlayTriggerCountForTest++
                hook.play()
                if (hook.isPlaying) {
                    clearPendingColdStartPlay()
                }
                return
            }
        }
        val pb = runCatching { controller.playbackState }.getOrNull()
        if (isPlaybackStatePlaying(pb)) {
            clearPendingColdStartPlay()
            return
        }
        coldStartAutoPlayTriggerCountForTest++
        runCatching { controller.transportControls.play() }
        if (isPlaybackStatePlaying(runCatching { controller.playbackState }.getOrNull())) {
            clearPendingColdStartPlay()
        }
    }

    private fun executeColdStartLadderStep(appCtx: Context, stepDelayMs: Long) {
        val pendingPkg: String
        val expireAt: Long
        synchronized(stateLock) {
            pendingPkg = pendingColdStartPlayPkg
            expireAt = pendingColdStartExpireAtMs
        }
        if (pendingPkg.isEmpty()) return
        if (clockMsProvider() >= expireAt) {
            clearPendingColdStartPlay()
            return
        }

        transportHookForTest?.let { hook ->
            if (hook.packageName == pendingPkg || isSodaMusicPackage(hook.packageName)) {
                if (hook.isPlaying) {
                    clearPendingColdStartPlay()
                    return
                }
                coldStartAutoPlayTriggerCountForTest++
                hook.play()
                if (hook.isPlaying) {
                    clearPendingColdStartPlay()
                }
                return
            }
        }

        val ctrl = findBestControllerForControl(pendingPkg)
        if (ctrl != null) {
            val pb = runCatching { ctrl.playbackState }.getOrNull()
            if (isPlaybackStatePlaying(pb)) {
                clearPendingColdStartPlay()
                pushFromController(appCtx, ctrl, pendingPkg)
                return
            }
            coldStartAutoPlayTriggerCountForTest++
            runCatching { ctrl.transportControls.play() }
            if (isPlaybackStatePlaying(runCatching { ctrl.playbackState }.getOrNull())) {
                clearPendingColdStartPlay()
            }
            pushFromController(appCtx, ctrl, pendingPkg)
            return
        }

        // 会话尚未注册上线：发送定向 MEDIA_BUTTON 唤醒广播（中后段阶梯同步辅以系统音频媒体播放键）
        coldStartAutoPlayTriggerCountForTest++
        sendTargetedMediaButtonBroadcast(appCtx, pendingPkg, KeyEvent.KEYCODE_MEDIA_PLAY)
        if (stepDelayMs >= 2_500L) {
            dispatchGlobalAudioMediaKey(appCtx, KeyEvent.KEYCODE_MEDIA_PLAY)
        }
    }

    private fun pushFromController(context: Context, controller: MediaController, explicitPkg: String? = null) {
        val pkg = explicitPkg?.trim()?.takeIf { it.isNotEmpty() }
            ?: controller.packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val meta = runCatching { controller.metadata }.getOrNull()
        val pb = runCatching { controller.playbackState }.getOrNull()
        val snap = buildSnapshotFromSources(
            context = context,
            pkg = pkg,
            metadata = meta,
            playbackState = pb,
            notifTitle = "",
            notifText = "",
            notifSubText = "",
            notifLargeIcon = null
        ) ?: return
        MediaNotificationService.publishResolvedSnapshot(snap)
    }

    /** 读取指定包名当前绑定的活跃 `MediaController`（若有）。 */
    internal fun getBoundControllerForPackage(pkg: String): MediaController? =
        synchronized(stateLock) { activeBindings[pkg.trim()]?.controller }

    /** 判断 `PlaybackState` 状态码是否处于真实播放态（`STATE_PAUSED` / `STOPPED` / `NONE` 严格返回 `false`）。 */
    fun isPlaybackStatePlaying(state: PlaybackState?): Boolean {
        val code = state?.state ?: return false
        return code == PlaybackState.STATE_PLAYING || code == PlaybackState.STATE_FAST_FORWARDING
    }

    /** 查询当前桌面媒体状态是否处于活跃播放中（供上车自动续播幂等判断）。 */
    fun isCurrentlyPlaying(): Boolean {
        transportHookForTest?.let { return it.isPlaying }
        return runCatching {
            JSONObject(MediaNotificationService.latestMusicStateJson()).optBoolean("playing", false)
        }.getOrDefault(false)
    }

    /**
     * 融合 `MediaMetadata`、`PlaybackState` 与状态栏通知字段，提取真实歌名、真实歌手、高清有界封面与滑动三行歌词。
     */
    fun buildSnapshotFromSources(
        context: Context?,
        pkg: String,
        metadata: MediaMetadata?,
        playbackState: PlaybackState?,
        notifTitle: String,
        notifText: String,
        notifSubText: String,
        notifLargeIcon: Drawable?,
        defaultPlayingWhenNoSession: Boolean = true
    ): ResolvedMediaSnapshot? {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return null

        val metaTitle = metadata?.extractFirstNonBlank(
            MediaMetadata.METADATA_KEY_TITLE,
            MediaMetadata.METADATA_KEY_DISPLAY_TITLE
        ).orEmpty()
        val metaArtist = metadata?.extractFirstNonBlank(
            MediaMetadata.METADATA_KEY_ARTIST,
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_AUTHOR,
            MediaMetadata.METADATA_KEY_WRITER
        ).orEmpty()
        val metaAlbum = metadata?.extractFirstNonBlank(MediaMetadata.METADATA_KEY_ALBUM).orEmpty()
        val metaLyric = metadata?.extractFirstNonBlank(
            "android.media.metadata.LYRIC",
            MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION
        ).orEmpty()

        val nTitle = notifTitle.trim()
        val nText = notifText.trim()
        val nSub = notifSubText.trim()

        val resolvedTitle = metaTitle.ifEmpty { nTitle }
        if (resolvedTitle.isEmpty()) {
            // 若仅收到暂停/停止的 PlaybackState 变更而无新 Metadata，同步更新既有曲目的播放态
            if (playbackState != null && !isPlaybackStatePlaying(playbackState)) {
                val cur = runCatching { JSONObject(MediaNotificationService.latestMusicStateJson()) }.getOrNull()
                val curTitle = cur?.optString("title").orEmpty()
                if (cur != null && cur.optString("pkg") == cleanPkg && curTitle.isNotBlank() &&
                    curTitle != "等待播放音乐" && curTitle != "未在播放"
                ) {
                    return ResolvedMediaSnapshot(
                        pkg = cleanPkg,
                        title = cur.optString("title"),
                        artist = cur.optString("artist").ifBlank { resolveMusicAppDisplayName(context, cleanPkg) },
                        lyricPrev = cur.optString("lyricPrev"),
                        lyricCurr = cur.optString("lyricCurr"),
                        lyricNext = cur.optString("lyricNext"),
                        coverDataUrl = cur.optString("cover"),
                        playing = false,
                        positionMs = playbackState.position.coerceAtLeast(0L)
                    )
                }
            }
            return null
        }

        val appDisplayName = resolveMusicAppDisplayName(context, cleanPkg)
        val songKey = "$cleanPkg|$resolvedTitle"

        val (resolvedArtist, candidateLyric) = synchronized(stateLock) {
            if (rollingSongKey != songKey) {
                rollingSongKey = songKey
                lockedSongArtist = ""
                rollingLyricHistory.clear()
            }
            resolveArtistAndRawLyricLocked(
                metaTitle = metaTitle,
                metaArtist = metaArtist,
                metaAlbum = metaAlbum,
                metaLyric = metaLyric,
                nTitle = nTitle,
                nText = nText,
                nSub = nSub,
                appDisplayName = appDisplayName
            )
        }

        val playing = playbackState?.let { isPlaybackStatePlaying(it) } ?: defaultPlayingWhenNoSession
        val posMs = playbackState?.position?.coerceAtLeast(0L) ?: 0L

        val (prevLine, currLine, nextLine) = resolveThreeLineLyrics(
            songKey = songKey,
            rawLyric = candidateLyric,
            posMs = posMs
        )

        val coverUrl = extractOrReuseCoverDataUrl(
            pkg = cleanPkg,
            title = resolvedTitle,
            artist = resolvedArtist,
            metadata = metadata,
            notifLargeIcon = notifLargeIcon
        )

        return ResolvedMediaSnapshot(
            pkg = cleanPkg,
            title = resolvedTitle,
            artist = resolvedArtist,
            lyricPrev = prevLine,
            lyricCurr = currLine,
            lyricNext = nextLine,
            coverDataUrl = coverUrl,
            playing = playing,
            positionMs = posMs
        )
    }

    private fun resolveArtistAndRawLyricLocked(
        metaTitle: String,
        metaArtist: String,
        metaAlbum: String,
        metaLyric: String,
        nTitle: String,
        nText: String,
        nSub: String,
        appDisplayName: String
    ): Pair<String, String> {
        if (metaArtist.isNotEmpty()) {
            lockedSongArtist = metaArtist
            val lyric = when {
                metaLyric.contains("[") -> metaLyric
                nText.isNotEmpty() &&
                    !nText.equals(metaArtist, ignoreCase = true) &&
                    !nText.equals(metaAlbum, ignoreCase = true) &&
                    !nText.equals("$metaArtist - $metaAlbum", ignoreCase = true) &&
                    !nText.equals(metaTitle, ignoreCase = true) -> nText
                metaTitle.isNotEmpty() && nTitle.isNotEmpty() &&
                    !nTitle.equals(metaTitle, ignoreCase = true) &&
                    !nTitle.contains(metaTitle) -> nTitle
                else -> metaLyric
            }
            return metaArtist to lyric
        }

        if (nSub.isNotEmpty()) {
            if (nSub.equals(appDisplayName, ignoreCase = true) && !nText.contains("[")) {
                val art = nText.ifEmpty { appDisplayName }
                if (lockedSongArtist.isEmpty()) lockedSongArtist = art
                return lockedSongArtist to ""
            }
            lockedSongArtist = nSub
            return nSub to nText
        }

        // 无 MediaMetadata artist 且无 EXTRA_SUB_TEXT（如汽水音乐基础通知：EXTRA_TITLE=歌名, EXTRA_TEXT=歌手 或 滚动歌词）
        if (nText.contains("[")) {
            val art = lockedSongArtist.ifEmpty { appDisplayName }
            return art to nText
        }
        if (nText.isNotEmpty()) {
            if (lockedSongArtist.isEmpty()) {
                // 该曲目首帧 EXTRA_TEXT 锁定为歌手名（如“周杰伦”），杜绝回退为空字符串触发前端“酷狗音乐车机版”
                lockedSongArtist = nText
                return nText to ""
            }
            if (nText.equals(lockedSongArtist, ignoreCase = true)) {
                return lockedSongArtist to ""
            }
            // 同一首曲目后续 EXTRA_TEXT 随播放进度变化：保持已锁定歌手名，将变化文本识别为状态栏实时滚动单行歌词
            return lockedSongArtist to nText
        }
        return lockedSongArtist.ifEmpty { appDisplayName } to ""
    }

    private fun resolveThreeLineLyrics(
        songKey: String,
        rawLyric: String,
        posMs: Long
    ): Triple<String, String, String> {
        val clean = rawLyric.trim()
        if (clean.isEmpty()) {
            synchronized(stateLock) {
                if (rollingSongKey == songKey && rollingLyricHistory.isNotEmpty()) {
                    val curr = rollingLyricHistory.last()
                    val prev = if (rollingLyricHistory.size >= 2) {
                        rollingLyricHistory.elementAt(rollingLyricHistory.size - 2)
                    } else ""
                    return Triple(prev, curr, "")
                }
            }
            return Triple("", "", "")
        }

        // 1. 标准带时间戳的 LRC 文本：优先交由 Rust 微内核解析器（JVM 无头单测自动走纯 Kotlin LRC 兜底）
        if (clean.contains("[") && clean.contains("]")) {
            val rustWin = runCatching { JSONObject(RustCoreBridge.parseLrcWindow(clean, posMs)) }.getOrNull()
            if (rustWin != null && rustWin.optInt("count", 0) > 0) {
                return Triple(
                    rustWin.optString("lyricPrev", ""),
                    rustWin.optString("lyricCurr", ""),
                    rustWin.optString("lyricNext", "")
                )
            }
            parseLrcWindowFallback(clean, posMs)?.let { return it }
        }

        // 2. 多行纯文本歌词
        if (clean.contains('\n')) {
            val lines = clean.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isNotEmpty()) {
                val mid = lines.size / 2
                val prev = lines.getOrNull(mid - 1).orEmpty()
                val curr = lines[mid]
                val next = lines.getOrNull(mid + 1).orEmpty()
                return Triple(prev, curr, next)
            }
        }

        // 3. 汽水音乐状态栏/蓝牙实时逐行推送的单行滚动歌词：维护滑动上下文窗口
        synchronized(stateLock) {
            if (rollingSongKey != songKey) {
                rollingSongKey = songKey
                rollingLyricHistory.clear()
            }
            if (rollingLyricHistory.lastOrNull() != clean) {
                if (rollingLyricHistory.size >= 24) {
                    rollingLyricHistory.removeFirst()
                }
                rollingLyricHistory.addLast(clean)
            }
            val curr = rollingLyricHistory.last()
            val prev = if (rollingLyricHistory.size >= 2) {
                rollingLyricHistory.elementAt(rollingLyricHistory.size - 2)
            } else ""
            return Triple(prev, curr, "")
        }
    }

    /** 纯 Kotlin 轻量 LRC 时间窗口兜底解析器（确保宿主机 Robolectric L3 测试不加载 `.so` 时同样精确切分三行歌词）。 */
    internal fun parseLrcWindowFallback(rawLrc: String, posMs: Long): Triple<String, String, String>? {
        val tagRegex = Regex("""\[(\d{1,2}):(\d{2})(?:[.:](\d{1,3}))?]""")
        val timed = mutableListOf<Pair<Long, String>>()
        for (rawLine in rawLrc.lines()) {
            val matches = tagRegex.findAll(rawLine).toList()
            if (matches.isEmpty()) continue
            val text = rawLine.substring(matches.last().range.last + 1).trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val fracStr = m.groupValues[3]
                val ms = when (fracStr.length) {
                    1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                    3 -> fracStr.toLongOrNull() ?: 0L
                    else -> 0L
                }
                timed.add((min * 60_000L + sec * 1_000L + ms) to text)
            }
        }
        if (timed.isEmpty()) return null
        timed.sortBy { it.first }
        var activeIdx = 0
        for (i in timed.indices) {
            if (timed[i].first <= posMs) activeIdx = i else break
        }
        val prev = timed.getOrNull(activeIdx - 1)?.second.orEmpty()
        val curr = timed[activeIdx].second
        val next = timed.getOrNull(activeIdx + 1)?.second.orEmpty()
        return Triple(prev, curr, next)
    }

    private fun extractOrReuseCoverDataUrl(
        pkg: String,
        title: String,
        artist: String,
        metadata: MediaMetadata?,
        notifLargeIcon: Drawable?
    ): String {
        val rawBitmap: Bitmap? = metadata?.extractFirstBitmap(
            MediaMetadata.METADATA_KEY_ALBUM_ART,
            MediaMetadata.METADATA_KEY_ART,
            MediaMetadata.METADATA_KEY_DISPLAY_ICON
        ) ?: drawableToBitmapSafe(notifLargeIcon)

        val baseTrackKey = "$pkg|$title|$artist"
        if (rawBitmap == null) {
            synchronized(stateLock) {
                if (cachedCoverKey.startsWith("$baseTrackKey|") && cachedCoverDataUrl.isNotEmpty()) {
                    return cachedCoverDataUrl
                }
            }
            return ""
        }

        val fullKey = "$baseTrackKey|${rawBitmap.width}x${rawBitmap.height}@${rawBitmap.generationId}"
        synchronized(stateLock) {
            if (cachedCoverKey == fullKey && cachedCoverDataUrl.isNotEmpty()) {
                return cachedCoverDataUrl
            }
        }

        val encoded = encodeBitmapToBoundedJpegDataUrl(rawBitmap)
        if (encoded.isNotEmpty()) {
            synchronized(stateLock) {
                cachedCoverKey = fullKey
                cachedCoverDataUrl = encoded
            }
        }
        return encoded
    }

    /** 将任意尺寸专辑封面等比压缩至 `<= 160x160` JPEG Base64 Data URL。 */
    internal fun encodeBitmapToBoundedJpegDataUrl(src: Bitmap): String {
        if (src.isRecycled || src.width <= 0 || src.height <= 0) return ""
        var scaled: Bitmap? = null
        return try {
            val maxSide = maxOf(src.width, src.height)
            val targetBmp = if (maxSide > COVER_MAX_EDGE_PX) {
                val ratio = COVER_MAX_EDGE_PX.toFloat() / maxSide.toFloat()
                val tw = (src.width * ratio).toInt().coerceAtLeast(1)
                val th = (src.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(src, tw, th, true).also {
                    if (it !== src) scaled = it
                }
            } else {
                src
            }
            val baos = ByteArrayOutputStream()
            if (!targetBmp.compress(Bitmap.CompressFormat.JPEG, COVER_JPEG_QUALITY, baos)) return ""
            val b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
            if (b64.isNullOrEmpty()) "" else "data:image/jpeg;base64,$b64"
        } catch (_: Throwable) {
            ""
        } finally {
            scaled?.takeIf { it !== src }?.let { runCatching { it.recycle() } }
        }
    }

    private fun drawableToBitmapSafe(drawable: Drawable?): Bitmap? {
        if (drawable == null) return null
        if (drawable is BitmapDrawable && drawable.bitmap != null && !drawable.bitmap.isRecycled) {
            return drawable.bitmap
        }
        return try {
            val w = drawable.intrinsicWidth.takeIf { it > 0 }?.coerceAtMost(COVER_MAX_EDGE_PX) ?: COVER_MAX_EDGE_PX
            val h = drawable.intrinsicHeight.takeIf { it > 0 }?.coerceAtMost(COVER_MAX_EDGE_PX) ?: COVER_MAX_EDGE_PX
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawable.setBounds(0, 0, w, h)
            drawable.draw(canvas)
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 定向媒体播放控制：优先定位用户所选默认音乐（或汽水音乐）的 `MediaController.transportControls` 执行精准控制；
     * 若点击播放时目标音乐尚未在后台运行，自动静默唤醒并在会话就绪后触发续播，最后回退系统全局媒体按键。
     */
    fun sendTargetedMediaControl(context: Context, rawCmd: String): Boolean {
        val cmd = rawCmd.trim().lowercase(Locale.ROOT)
        val targetPkg = resolvePreferredMusicPackage(context)

        transportHookForTest?.let { hook ->
            when (cmd) {
                "prev", "previous" -> hook.skipToPrevious()
                "next" -> hook.skipToNext()
                "play" -> hook.play()
                "pause" -> hook.pause()
                else -> if (hook.isPlaying) hook.pause() else hook.play()
            }
            return true
        }

        val controller = findBestControllerForControl(targetPkg)
        if (controller != null) {
            val tc = controller.transportControls
            val playingNow = isPlaybackStatePlaying(runCatching { controller.playbackState }.getOrNull())
            val invoked = runCatching {
                when (cmd) {
                    "prev", "previous" -> tc.skipToPrevious()
                    "next" -> tc.skipToNext()
                    "play" -> tc.play()
                    "pause" -> tc.pause()
                    else -> if (playingNow) tc.pause() else tc.play()
                }
                true
            }.getOrDefault(false)
            if (invoked) return true
        }

        // 若是播放/切换播放指令且目标音乐应用尚未建立会话（冷态）：登记 6s 待开播状态 + 可靠拉起 + 会话上线 0 延迟开播与五阶梯重试
        val wantsPlay = cmd == "play" || ((cmd == "play_pause" || cmd.isEmpty()) && !isCurrentlyPlaying())
        if (wantsPlay && targetPkg.isNotBlank()) {
            armPendingColdStartPlay(context, targetPkg, ttlMs = DEFAULT_COLD_START_TTL_MS)
            sendTargetedMediaButtonBroadcast(context, targetPkg, KeyEvent.KEYCODE_MEDIA_PLAY)
            if (wakeMusicPackageBackgroundOrLaunch(context, targetPkg)) {
                return true
            }
        }

        val keyCode = when (cmd) {
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        return dispatchGlobalAudioMediaKey(context, keyCode)
    }

    /**
     * AI 语音助手点歌与搜索播放实装（对应 `CarOSNative.musicPlayFor(callerToken, query, artist, mode)`）。
     */
    fun playMusicFromVoiceOrSearch(
        context: Context,
        rawQuery: String,
        rawArtist: String,
        rawMode: String
    ): JSONObject {
        val q = rawQuery.trim()
        val ar = rawArtist.trim()
        val mode = rawMode.trim().ifEmpty { "search" }
        val targetPkg = resolvePreferredMusicPackage(context)
        val combined = listOf(ar, q).filter { it.isNotEmpty() }.joinToString(" ").trim()
        val isGenericResume = ar.isEmpty() && (q in GENERIC_PLAY_QUERIES || mode.equals("resume", ignoreCase = true))

        val extras = Bundle().apply {
            putString(SearchManager.QUERY, combined.ifEmpty { q })
            if (ar.isNotEmpty() && q.isEmpty()) {
                putString(MediaStore.EXTRA_MEDIA_FOCUS, MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE)
                putString(MediaStore.EXTRA_MEDIA_ARTIST, ar)
            } else if (q.isNotEmpty()) {
                putString(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/audio")
                putString(MediaStore.EXTRA_MEDIA_TITLE, q)
                if (ar.isNotEmpty()) putString(MediaStore.EXTRA_MEDIA_ARTIST, ar)
            }
        }

        // 0. 单元测试钩子路径
        transportHookForTest?.let { hook ->
            if (isGenericResume && q != "每日推荐") {
                hook.play()
                return JSONObject()
                    .put("ok", true)
                    .put("pkg", hook.packageName)
                    .put("query", q)
                    .put("artist", ar)
                    .put("mode", mode)
                    .put("channel", "media_session_play")
            }
            hook.playFromSearch(combined.ifEmpty { q }, extras)
            return JSONObject()
                .put("ok", true)
                .put("pkg", hook.packageName)
                .put("query", combined.ifEmpty { q })
                .put("artist", ar)
                .put("mode", mode)
                .put("channel", "media_session_search")
        }

        // 1. 通用播放/续播（无特定曲目词）：直接唤醒目标汽水音乐并触发 play()
        if (isGenericResume && q != "每日推荐") {
            val ok = sendTargetedMediaControl(context, "play")
            return JSONObject()
                .put("ok", ok)
                .put("pkg", targetPkg)
                .put("query", q)
                .put("artist", ar)
                .put("mode", mode)
                .put("channel", "targeted_resume")
        }

        val searchPhrase = combined.ifEmpty { "每日推荐" }
        val controller = findBestControllerForControl(targetPkg)

        // 2. 优先通过已连接的 MediaController.transportControls.playFromSearch 直接免跳转点歌
        if (controller != null) {
            val sessionDispatched = runCatching {
                controller.transportControls.playFromSearch(searchPhrase, extras)
                true
            }.getOrDefault(false)
            if (sessionDispatched) {
                return JSONObject()
                    .put("ok", true)
                    .put("pkg", controller.packageName ?: targetPkg)
                    .put("query", searchPhrase)
                    .put("artist", ar)
                    .put("mode", mode)
                    .put("channel", "media_session_search")
            }
        }

        // 3. 通过标准 MEDIA_PLAY_FROM_SEARCH Intent 定向拉起目标音乐包执行搜索播放
        val pm = context.packageManager
        if (targetPkg.isNotBlank() && pm != null) {
            val searchIntent = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                setPackage(targetPkg)
                putExtras(extras)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (pm.resolveActivity(searchIntent, 0) != null) {
                val started = CarAccessibilityService.launchActivitySafe(searchIntent) ||
                    runCatching { context.startActivity(searchIntent); true }.getOrDefault(false)
                if (started) {
                    return JSONObject()
                        .put("ok", true)
                        .put("pkg", targetPkg)
                        .put("query", searchPhrase)
                        .put("artist", ar)
                        .put("mode", mode)
                        .put("channel", "intent_play_from_search")
                }
            }
        }

        // 4. 兜底冷启动唤醒目标汽水音乐并挂载多阶梯会话 playFromSearch / play()
        val woke = if (targetPkg.isNotBlank()) {
            armPendingColdStartPlay(context, targetPkg, ttlMs = DEFAULT_COLD_START_TTL_MS)
            wakeMusicPackageBackgroundOrLaunch(context, targetPkg)
        } else {
            false
        }
        mainHandler.postDelayed({
            val lateCtrl = findBestControllerForControl(targetPkg)
            if (lateCtrl != null) {
                runCatching { lateCtrl.transportControls.playFromSearch(searchPhrase, extras) }
                runCatching { lateCtrl.transportControls.play() }
            }
        }, 1_500L)

        return JSONObject()
            .put("ok", woke || targetPkg.isNotBlank())
            .put("pkg", targetPkg)
            .put("query", searchPhrase)
            .put("artist", ar)
            .put("mode", mode)
            .put("channel", if (woke) "wake_and_play" else "media_key_fallback")
    }

    /**
     * 上车冷启动延迟 3.5 秒温和自动续播（仅当 `music.auto_resume_boot == "true"` 且当前未在播放时触发）。
     */
    fun triggerGentleBootAutoResume(context: Context): Boolean {
        if (!RustCoreBridge.getKv("music.auto_resume_boot", "false").equals("true", ignoreCase = true)) {
            return false
        }
        if (isCurrentlyPlaying()) return false
        val targetPkg = resolvePreferredMusicPackage(context)
        if (targetPkg.isBlank()) return false

        // 优先使用已活跃会话或 MEDIA_BUTTON 广播静默续播，避免抢占迪核桌面主屏幕焦点
        transportHookForTest?.let {
            it.play()
            return true
        }
        findBestControllerForControl(targetPkg)?.let { ctrl ->
            return runCatching {
                ctrl.transportControls.play()
                true
            }.getOrDefault(false)
        }
        val sentBroadcast = sendTargetedMediaButtonBroadcast(context, targetPkg, KeyEvent.KEYCODE_MEDIA_PLAY)
        dispatchGlobalAudioMediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
        return sentBroadcast
    }

    private fun findBestControllerForControl(preferredPkg: String): MediaController? {
        synchronized(stateLock) {
            if (preferredPkg.isNotBlank()) {
                activeBindings[preferredPkg]?.controller?.let { return it }
            }
            activeBindings.values.firstOrNull { isSodaMusicPackage(it.pkg) }?.controller?.let { return it }
            activeBindings.values.firstOrNull {
                isPlaybackStatePlaying(runCatching { it.controller.playbackState }.getOrNull())
            }?.controller?.let { return it }
            return activeBindings.values.firstOrNull()?.controller
        }
    }

    private fun sendTargetedMediaButtonBroadcast(context: Context, pkg: String, keyCode: Int): Boolean {
        return runCatching {
            val down = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                setPackage(pkg)
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            }
            val up = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                setPackage(pkg)
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
            context.sendBroadcast(down)
            context.sendBroadcast(up)
            true
        }.getOrDefault(false)
    }

    /**
     * 冷态唤醒目标音乐应用进程（专治 DiLink 4.0 后台关联启动拦截器静默吞掉 `AccessibilityService.startActivity` 的缺陷）：
     * 1. **优先级 ①（`UID 2000` 特权唤醒）**：当 `Shizuku` 已授权或 `LocalADB` 已授信时，执行 `am start -n <pkg>/<launchCls>` 可靠拉起进程，
     *    若迪核原本处于前台（`MainActivity.isCurrentlyResumed()`），在 `450ms` 后自动将 `cc.dicore.caros/.MainActivity` 拉回前台保持桌面不丢失；
     * 2. **优先级 ②（无 `UID 2000` 前台关联直拉）**：优先通过当前前台 `MainActivity.getActiveActivity()?.startActivity(launch)` 直接拉起
     *    （彻底规避后台 Service `startActivity` 被 ROM 静默吞掉），仅在无活跃前台 Activity 时才回退 `CarAccessibilityService` 与 `applicationContext`。
     */
    internal fun wakeMusicPackageBackgroundOrLaunch(context: Context, pkg: String): Boolean {
        val pm = context.packageManager ?: return false
        val launch = MapPackageCatalog.resolveLaunchIntent(pm, pkg) ?: return false
        val hostWasResumed = MainActivity.isCurrentlyResumed()
        val selfPkg = context.packageName

        val resolvedComp = launch.component ?: runCatching {
            pm.resolveActivity(launch, 0)?.activityInfo?.let { ai ->
                if (!ai.packageName.isNullOrBlank() && !ai.name.isNullOrBlank()) {
                    ComponentName(ai.packageName, ai.name)
                } else null
            }
        }.getOrNull()

        // ① UID 2000（Shizuku / LocalADB）已就绪：am start 可靠唤醒 + 450ms 自动切回迪核前台
        if ((Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = false) ||
                ShizukuPrivilegeClient.isAuthorized()) &&
            resolvedComp != null &&
            PipDisplayHost.isSafeShellPackageName(resolvedComp.packageName) &&
            PipDisplayHost.isSafeShellComponentClass(resolvedComp.className)
        ) {
            lastWakeChannelForTest = "uid2000"
            val wakeCmd = "am start --activity-single-top -n ${resolvedComp.packageName}/${resolvedComp.className}"
            val dispatchWake = {
                val res = Uid2000PrivilegeEngine.execPrivilegedCommand(
                    cmd = wakeCmd,
                    timeoutMs = 3_000,
                    allowAdbEnroll = false
                )
                res.optBoolean("ok", false)
            }
            if (ShizukuPrivilegeClient.syncWorkerForTest) {
                dispatchWake()
            } else {
                coldStartWorker.execute { runCatching { dispatchWake() } }
            }
            if (hostWasResumed && PipDisplayHost.isSafeShellPackageName(selfPkg)) {
                mainHandler.postDelayed({
                    val returnCmd =
                        "am start --activity-reorder-to-front --activity-single-top -n $selfPkg/.MainActivity"
                    if (ShizukuPrivilegeClient.syncWorkerForTest) {
                        Uid2000PrivilegeEngine.execPrivilegedCommand(returnCmd, timeoutMs = 2_500, allowAdbEnroll = false)
                    } else {
                        coldStartWorker.execute {
                            runCatching {
                                Uid2000PrivilegeEngine.execPrivilegedCommand(
                                    returnCmd,
                                    timeoutMs = 2_500,
                                    allowAdbEnroll = false
                                )
                            }
                        }
                    }
                }, RETURN_HOST_FOREGROUND_DELAY_MS)
            }
            return true
        }

        // ② 无 UID 2000：优先通过当前前台 MainActivity 直接前台关联拉起（绝不再优先走易被静默吞掉的后台 Service startActivity）
        val activeActivity = MainActivity.getActiveActivity()?.takeIf { !it.isFinishing }
        if (activeActivity != null) {
            val startedFromFg = runCatching {
                val fgLaunch = Intent(launch).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                activeActivity.startActivity(fgLaunch)
                true
            }.getOrDefault(false)
            if (startedFromFg) {
                lastWakeChannelForTest = "foreground_activity"
                if (hostWasResumed && CarAccessibilityService.isConnected()) {
                    mainHandler.postDelayed({
                        val backToDesktop = Intent(context, MainActivity::class.java).apply {
                            addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_NO_ANIMATION
                            )
                        }
                        CarAccessibilityService.launchActivitySafe(backToDesktop)
                    }, 550L)
                }
                return true
            }
        }

        // ③ 无前台 Activity（如后台悬浮胶囊双击或方控按键触发）时才回退无障碍服务上下文与 applicationContext
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (CarAccessibilityService.launchActivitySafe(launch)) {
            lastWakeChannelForTest = "accessibility"
            return true
        }
        val appStarted = runCatching {
            context.startActivity(launch)
            true
        }.getOrDefault(false)
        if (appStarted) {
            lastWakeChannelForTest = "app_context"
        }
        return appStarted
    }

    private fun dispatchGlobalAudioMediaKey(context: Context, keyCode: Int): Boolean {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return runCatching {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
            true
        }.getOrDefault(false)
    }

    private fun MediaMetadata.extractFirstNonBlank(vararg keys: String): String {
        for (k in keys) {
            val cs = runCatching { getText(k) }.getOrNull()?.toString()?.trim()
            if (!cs.isNullOrEmpty()) return cs
            val str = runCatching { getString(k) }.getOrNull()?.trim()
            if (!str.isNullOrEmpty()) return str
        }
        return ""
    }

    private fun MediaMetadata.extractFirstBitmap(vararg keys: String): Bitmap? {
        for (k in keys) {
            val bmp = runCatching { getBitmap(k) }.getOrNull()
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                return bmp
            }
        }
        return null
    }
}
