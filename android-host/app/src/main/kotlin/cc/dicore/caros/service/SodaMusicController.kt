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
import android.widget.Toast
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.pip.MapPackageCatalog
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

    /** 冷启动过渡态默认主标题（未保留历史曲目时展示，50ms 内即时响应点击且不虚转黑胶）。 */
    const val TRANSITION_LOADING_TITLE: String = "正在后台启动播放…"

    /** 冷启动汽水音乐后等待 `MediaSession` 上线自动触发 `play()` / `playFromSearch()` 的有界有效窗口（毫秒）。 */
    const val DEFAULT_COLD_START_TTL_MS: Long = 8_000L

    /** 当目标音乐包声明了 `MediaBrowserService` 时，等待第一层绑定生效后再按需升级第三层离屏虚拟屏的窗口（毫秒）。 */
    internal const val BROWSER_TO_OFFSCREEN_ESCALATE_DELAY_MS: Long = 350L

    /** 无 `UID 2000` 特权且第一、二层仍未能后台唤醒目标应用时的硬性零跳转兜底检查点（毫秒）。 */
    internal const val NO_UID2000_NON_JUMP_FALLBACK_MS: Long = 2_200L

    /** 冷启动音乐应用建连期的六阶梯轮询兜底时间点（毫秒，覆盖 DiLink 4.0 实车后台冷启动建会话全周期）。 */
    internal val COLD_START_RETRY_STEP_DELAYS_MS: LongArray =
        longArrayOf(600L, 1_300L, 2_200L, 3_500L, 5_000L, 6_500L)

    private data class PendingShizukuResumeRequest(
        val appContext: Context,
        val targetPkg: String,
        val searchPhrase: String?,
        val searchExtras: Bundle?
    )

    private val coldStartWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dicore-music-coldstart").apply { isDaemon = true }
    }

    /** 可注入单调时钟（供 L3 单元测试推进冷启动有效期与六阶梯重试）。 */
    internal var clockMsProvider: () -> Long = { SystemClock.uptimeMillis() }

    /** 可选测试钩子：记录冷启动唤醒所采用的实际纯后台通道（`"media_browser"` | `"media_button_broadcast"` | `"uid2000_bg_display"` | `"awaiting_shizuku_auth"` | `"blocked_no_uid2000"`）。 */
    @Volatile
    internal var lastWakeChannelForTest: String = ""
        private set

    /** 记录最近一次无特权不跳转兜底向用户发出的温和提示文案（供 L3 单测断言）。 */
    @Volatile
    internal var lastToastMessageForTest: String = ""
        private set

    /** 累计在冷启动会话上线或阶梯轮询中触发 `play()` / `playFromSearch()` 的次数（供 L3 单元测试验证上线即播与进入播放态立即停试）。 */
    @Volatile
    internal var coldStartAutoPlayTriggerCountForTest: Int = 0
        private set

    private var preColdStartSnapshot: ResolvedMediaSnapshot? = null
    private var pendingColdStartPlayPkg: String = ""
    private var pendingColdStartExpireAtMs: Long = 0L
    private var pendingColdStartSearchPhrase: String? = null
    private var pendingColdStartSearchExtras: Bundle? = null
    private var pendingAllowPrivilegePrompt: Boolean = true
    @Volatile
    private var layer3DispatchedForCurrentColdStart: Boolean = false
    private var pendingAfterShizukuAuth: PendingShizukuResumeRequest? = null
    private var shizukuResumeListenerRegistered: Boolean = false
    private val shizukuAuthResumeListener: () -> Unit = {
        handleShizukuAuthorizedForPendingMusic()
    }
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

    /** 重置全部内存缓存、离屏虚拟屏与会话监听（供服务断开或 L3 单元测试隔离使用）。 */
    fun resetStateForTest() {
        unregisterSessionListeners()
        clearPendingColdStartPlay()
        MusicBrowserWakeHelper.resetForTest()
        SodaBgAudioHost.resetForTest()
        if (shizukuResumeListenerRegistered) {
            shizukuResumeListenerRegistered = false
            ShizukuPrivilegeClient.removeAuthorizationGrantedListener(shizukuAuthResumeListener)
        }
        synchronized(stateLock) {
            preColdStartSnapshot = null
            pendingAfterShizukuAuth = null
            cachedCoverKey = ""
            cachedCoverDataUrl = ""
            rollingSongKey = ""
            lockedSongArtist = ""
            rollingLyricHistory.clear()
        }
        clockMsProvider = { SystemClock.uptimeMillis() }
        lastWakeChannelForTest = ""
        lastToastMessageForTest = ""
        coldStartAutoPlayTriggerCountForTest = 0
        transportHookForTest = null
    }

    /** 宿主 `MainActivity` 最终销毁时释放 `MediaBrowser` 临时连接与 `64x64` 离屏音频虚拟屏。 */
    fun releaseHostResourcesOnDestroy() {
        MusicBrowserWakeHelper.disconnectActiveBrowser()
        SodaBgAudioHost.releaseAll()
    }

    /** 查询指定音乐包此前是否已在 `DiCoreBgAudioHost` 离屏虚拟屏中静默冷启动驻留。 */
    fun isHostedOnBackgroundDisplay(rawPkg: String): Boolean =
        SodaBgAudioHost.isHostedOnBackgroundDisplay(rawPkg)

    /** 在用户主动将音乐包迁回主屏 `Display 0` 全屏展示后清除离屏驻留标记。 */
    fun clearHostedOnBackgroundDisplay(rawPkg: String) {
        SodaBgAudioHost.clearHostedOnBackgroundDisplay(rawPkg)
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
                        onColdStartPlaybackConfirmed()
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
     * 登记冷启动待自动开播（或语音搜索点歌）状态，并同时挂载 `600 / 1300 / 2200 / 3500 / 5000 / 6500ms` 六阶梯轮询兜底：
     * - 一旦汽水音乐 `MediaSession` 通过 `MediaBrowser`、`OnActiveSessionsChangedListener` 或 `MediaNotificationService` 上线，
     *   [attachSingleController] 0 延迟立即调用 `transportControls.play()` 或 `playFromSearch()`；
     * - 若上线瞬间播放器内部解码器尚未准备完毕，后续阶梯轮询会自动补发，一旦进入 `STATE_PLAYING` 立即停止重试并断开临时 `MediaBrowser`。
     */
    @JvmOverloads
    fun armPendingColdStartPlay(
        context: Context,
        targetPkg: String,
        ttlMs: Long = DEFAULT_COLD_START_TTL_MS,
        searchPhrase: String? = null,
        searchExtras: Bundle? = null,
        allowPrivilegePrompt: Boolean = true
    ) {
        val cleanPkg = targetPkg.trim()
        if (cleanPkg.isEmpty()) return
        val appCtx = context.applicationContext ?: context
        clearPendingColdStartPlay()
        val safeTtl = ttlMs.coerceIn(1_000L, 15_000L)
        synchronized(stateLock) {
            pendingColdStartPlayPkg = cleanPkg
            pendingColdStartExpireAtMs = clockMsProvider() + safeTtl
            pendingColdStartSearchPhrase = searchPhrase?.trim()?.takeIf { it.isNotEmpty() }
            pendingColdStartSearchExtras = searchExtras?.let { Bundle(it) }
            pendingAllowPrivilegePrompt = allowPrivilegePrompt
            layer3DispatchedForCurrentColdStart = false
            for (delayMs in COLD_START_RETRY_STEP_DELAYS_MS) {
                val stepTask = Runnable {
                    executeColdStartLadderStep(appCtx, delayMs)
                }
                scheduledColdStartRunnables.add(stepTask)
                mainHandler.postDelayed(stepTask, delayMs)
            }
            val expireTask = Runnable {
                if (hasPendingColdStartPlayForTest() && !isCurrentlyPlaying()) {
                    cancelPendingColdStartAndRestoreSnapshot(appCtx)
                }
            }
            scheduledColdStartRunnables.add(expireTask)
            mainHandler.postDelayed(expireTask, safeTtl)
        }
    }

    /** 清空待自动开播挂起状态并取消所有尚未触发的阶梯重试定时器。 */
    fun clearPendingColdStartPlay() {
        val toCancel: List<Runnable>
        synchronized(stateLock) {
            pendingColdStartPlayPkg = ""
            pendingColdStartExpireAtMs = 0L
            pendingColdStartSearchPhrase = null
            pendingColdStartSearchExtras = null
            layer3DispatchedForCurrentColdStart = false
            toCancel = scheduledColdStartRunnables.toList()
            scheduledColdStartRunnables.clear()
        }
        for (r in toCancel) {
            mainHandler.removeCallbacks(r)
        }
    }

    private fun onColdStartPlaybackConfirmed() {
        synchronized(stateLock) {
            preColdStartSnapshot = null
        }
        clearPendingColdStartPlay()
        MusicBrowserWakeHelper.disconnectActiveBrowser()
    }

    /** 在冷启动挂起期内再次点击 `play_pause` 或触发无特权不跳转兜底时，立即取消挂起并恢复静默/上一曲文案。 */
    internal fun cancelPendingColdStartAndRestoreSnapshot(context: Context) {
        val prevSnap = synchronized(stateLock) {
            val saved = preColdStartSnapshot
            preColdStartSnapshot = null
            saved
        }
        clearPendingColdStartPlay()
        MusicBrowserWakeHelper.disconnectActiveBrowser()
        val restored = prevSnap ?: ResolvedMediaSnapshot(
            pkg = "",
            title = "等待播放音乐",
            artist = resolveMusicAppDisplayName(context, null),
            lyricPrev = "",
            lyricCurr = "",
            lyricNext = "",
            coverDataUrl = "",
            playing = false,
            positionMs = 0L
        )
        MediaNotificationService.publishResolvedSnapshot(restored)
    }

    private fun publishColdStartTransitionSnapshot(context: Context, targetPkg: String) {
        val cur = runCatching { JSONObject(MediaNotificationService.latestMusicStateJson()) }.getOrNull()
        val curTitle = cur?.optString("title", "")?.trim().orEmpty()
        val curLyricCurr = cur?.optString("lyricCurr", "")?.trim().orEmpty()
        val alreadyTransition = curTitle == TRANSITION_LOADING_TITLE || curLyricCurr.startsWith("正在后台静默唤醒 ")
        if (!alreadyTransition) {
            val hasRealPreviousSong = cur != null &&
                curTitle.isNotEmpty() &&
                curTitle != "等待播放音乐" &&
                curTitle != "暂未播放" &&
                curTitle != "未在播放"
            synchronized(stateLock) {
                preColdStartSnapshot = if (hasRealPreviousSong) {
                    ResolvedMediaSnapshot(
                        pkg = cur!!.optString("pkg", targetPkg),
                        title = curTitle,
                        artist = cur.optString("artist", "").ifBlank { resolveMusicAppDisplayName(context, targetPkg) },
                        lyricPrev = cur.optString("lyricPrev", ""),
                        lyricCurr = curLyricCurr,
                        lyricNext = cur.optString("lyricNext", ""),
                        coverDataUrl = cur.optString("cover", ""),
                        playing = false,
                        positionMs = cur.optLong("positionMs", 0L)
                    )
                } else {
                    null
                }
            }
        }
        val appDisplayName = resolveMusicAppDisplayName(context, targetPkg)
        val retained = synchronized(stateLock) { preColdStartSnapshot }
        val transitionTitle = if (retained != null && retained.pkg == targetPkg && retained.title.isNotBlank()) {
            retained.title
        } else {
            TRANSITION_LOADING_TITLE
        }
        val transitionCover = if (retained != null && retained.pkg == targetPkg) retained.coverDataUrl else ""
        MediaNotificationService.publishResolvedSnapshot(
            ResolvedMediaSnapshot(
                pkg = targetPkg,
                title = transitionTitle,
                artist = appDisplayName,
                lyricPrev = "",
                lyricCurr = "正在后台静默唤醒 ${appDisplayName}…",
                lyricNext = "",
                coverDataUrl = transitionCover,
                playing = false,
                positionMs = 0L
            )
        )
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
                dispatchPendingColdStartToHook(hook)
            }
            if (hook.isPlaying) {
                onColdStartPlaybackConfirmed()
            }
            return true
        }
        val ctrl = findBestControllerForControl(cleanPkg) ?: return false
        checkAndTriggerPendingColdStartOnController(context.applicationContext ?: context, cleanPkg, ctrl)
        return true
    }

    private fun dispatchPendingColdStartToHook(hook: TransportTestHook) {
        val (phrase, extras) = synchronized(stateLock) {
            pendingColdStartSearchPhrase to pendingColdStartSearchExtras
        }
        if (!phrase.isNullOrBlank()) {
            hook.playFromSearch(phrase, extras ?: Bundle())
        } else {
            hook.play()
        }
    }

    private fun dispatchPendingColdStartToController(controller: MediaController) {
        val (phrase, extras) = synchronized(stateLock) {
            pendingColdStartSearchPhrase to pendingColdStartSearchExtras
        }
        if (!phrase.isNullOrBlank()) {
            runCatching { controller.transportControls.playFromSearch(phrase, extras ?: Bundle()) }
        } else {
            runCatching { controller.transportControls.play() }
        }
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
                    onColdStartPlaybackConfirmed()
                    return
                }
                coldStartAutoPlayTriggerCountForTest++
                dispatchPendingColdStartToHook(hook)
                if (hook.isPlaying) {
                    onColdStartPlaybackConfirmed()
                }
                return
            }
        }
        val pb = runCatching { controller.playbackState }.getOrNull()
        if (isPlaybackStatePlaying(pb)) {
            onColdStartPlaybackConfirmed()
            return
        }
        coldStartAutoPlayTriggerCountForTest++
        dispatchPendingColdStartToController(controller)
        if (isPlaybackStatePlaying(runCatching { controller.playbackState }.getOrNull())) {
            onColdStartPlaybackConfirmed()
        }
    }

    private fun executeColdStartLadderStep(appCtx: Context, stepDelayMs: Long) {
        val pendingPkg: String
        val expireAt: Long
        val savedPhrase: String?
        val savedExtras: Bundle?
        val allowPrompt: Boolean
        synchronized(stateLock) {
            pendingPkg = pendingColdStartPlayPkg
            expireAt = pendingColdStartExpireAtMs
            savedPhrase = pendingColdStartSearchPhrase
            savedExtras = pendingColdStartSearchExtras
            allowPrompt = pendingAllowPrivilegePrompt
        }
        if (pendingPkg.isEmpty()) return
        if (clockMsProvider() >= expireAt) {
            cancelPendingColdStartAndRestoreSnapshot(appCtx)
            return
        }

        transportHookForTest?.let { hook ->
            if (hook.packageName == pendingPkg || isSodaMusicPackage(hook.packageName)) {
                if (hook.isPlaying) {
                    onColdStartPlaybackConfirmed()
                    return
                }
                coldStartAutoPlayTriggerCountForTest++
                dispatchPendingColdStartToHook(hook)
                if (hook.isPlaying) {
                    onColdStartPlaybackConfirmed()
                }
                return
            }
        }

        val ctrl = findBestControllerForControl(pendingPkg)
        if (ctrl != null) {
            val pb = runCatching { ctrl.playbackState }.getOrNull()
            if (isPlaybackStatePlaying(pb)) {
                onColdStartPlaybackConfirmed()
                pushFromController(appCtx, ctrl, pendingPkg)
                return
            }
            coldStartAutoPlayTriggerCountForTest++
            dispatchPendingColdStartToController(ctrl)
            if (isPlaybackStatePlaying(runCatching { ctrl.playbackState }.getOrNull())) {
                onColdStartPlaybackConfirmed()
            }
            pushFromController(appCtx, ctrl, pendingPkg)
            return
        }

        // 若第三层尚未派发且此刻 UID 2000 已就绪，立即补派离屏虚拟屏静默启动
        if (!layer3DispatchedForCurrentColdStart && Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = false)) {
            triggerLayer3OffscreenWake(appCtx, pendingPkg, savedPhrase, savedExtras)
            return
        }

        // 无 UID 2000 且第一、二层在 2200ms 后仍未能后台唤醒目标音乐应用：硬性不跳转桌面兜底
        if (!layer3DispatchedForCurrentColdStart &&
            stepDelayMs >= NO_UID2000_NON_JUMP_FALLBACK_MS &&
            !Uid2000PrivilegeEngine.isUid2000Ready(allowBlockingAdbProbe = false)
        ) {
            handleNoUid2000NonJumpingFallback(
                appCtx = appCtx,
                failedPkg = pendingPkg,
                searchPhrase = savedPhrase,
                searchExtras = savedExtras,
                allowPrompt = allowPrompt
            )
            return
        }

        // 会话仍在离屏初始化建连期：补发显式 ComponentName ACTION_MEDIA_BUTTON 唤醒广播（0 界面切换）
        coldStartAutoPlayTriggerCountForTest++
        MusicBrowserWakeHelper.sendExplicitMediaButtonBroadcast(appCtx, pendingPkg, KeyEvent.KEYCODE_MEDIA_PLAY)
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
                    curTitle != "等待播放音乐" && curTitle != "未在播放" && curTitle != TRANSITION_LOADING_TITLE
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
     * 定向媒体播放控制：
     * 1. 若目标音乐已有活跃 `MediaController`，直接通过 `transportControls` 执行精准零跳转播控；
     * 2. 若目标音乐处于未启动冷态且收到播放指令，启动**三层零跳转纯后台静默冷启动引擎**（`MediaBrowser` -> 显式 `ACTION_MEDIA_BUTTON` -> `UID 2000` `64x64` 离屏虚拟屏），
     *    绝对禁止在主屏 `Display 0` 启动任何第三方 Activity；若在冷启动挂起期内再次点击 `play_pause` 则立即取消挂起并恢复静默文案。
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
            if (!playingNow && (cmd == "pause" || (cmd == "play_pause" && hasPendingColdStartPlayForTest()))) {
                runCatching { tc.pause() }
                cancelPendingColdStartAndRestoreSnapshot(context)
                return true
            }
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

        // 冷启动挂起期内再次点击 play_pause（或 pause）：立即取消挂起并恢复静默/上一曲文案
        if (hasPendingColdStartPlayForTest() && !isCurrentlyPlaying() && (cmd == "play_pause" || cmd == "pause")) {
            cancelPendingColdStartAndRestoreSnapshot(context)
            return true
        }

        // 冷态收到播放指令：进入 100% 纯后台三层静默冷启动引擎（主屏 0 跳转、0 闪烁）
        val wantsPlay = cmd == "play" || ((cmd == "play_pause" || cmd.isEmpty()) && !isCurrentlyPlaying())
        if (wantsPlay && targetPkg.isNotBlank()) {
            return startPureBackgroundColdStartWake(
                context = context,
                targetPkg = targetPkg,
                searchPhrase = null,
                searchExtras = null,
                allowPrivilegePrompt = true
            )
        }

        val keyCode = when (cmd) {
            "prev", "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
            "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
            "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
            "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
            else -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        }
        if (targetPkg.isNotBlank() && (cmd == "prev" || cmd == "previous" || cmd == "next")) {
            MusicBrowserWakeHelper.sendExplicitMediaButtonBroadcast(context, targetPkg, keyCode)
        }
        return dispatchGlobalAudioMediaKey(context, keyCode)
    }

    /**
     * AI 语音助手点歌与搜索播放实装（对应 `CarOSNative.musicPlayFor(callerToken, query, artist, mode)`）。
     *
     * 严守纯后台零跳转契约：无论目标音乐应用是否已在运行，全程绝不在主屏 `Display 0` 启动任何第三方 Activity。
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

        // 1. 通用播放/续播（无特定曲目词）：纯后台静默唤醒目标汽水音乐并触发 play()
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

        // 3. 冷态纯后台三层静默唤醒（MediaBrowser / 显式 MEDIA_BUTTON / UID 2000 离屏 DiCoreBgAudioHost 投射 MEDIA_PLAY_FROM_SEARCH），主屏 0 跳转
        if (targetPkg.isBlank()) {
            return JSONObject()
                .put("ok", false)
                .put("pkg", "")
                .put("query", searchPhrase)
                .put("artist", ar)
                .put("mode", mode)
                .put("error", "未检测到兼容音乐应用")
        }
        val woke = startPureBackgroundColdStartWake(
            context = context,
            targetPkg = targetPkg,
            searchPhrase = searchPhrase,
            searchExtras = extras,
            allowPrivilegePrompt = true
        )
        return JSONObject()
            .put("ok", woke)
            .put("pkg", targetPkg)
            .put("query", searchPhrase)
            .put("artist", ar)
            .put("mode", mode)
            .put("channel", "background_cold_start_search")
    }

    /**
     * 上车冷启动延迟 3.5 秒温和自动续播（仅当 `music.auto_resume_boot == "true"` 且当前未在播放时触发，全程纯后台 0 跳转且不弹授权框）。
     */
    fun triggerGentleBootAutoResume(context: Context): Boolean {
        if (!RustCoreBridge.getKv("music.auto_resume_boot", "false").equals("true", ignoreCase = true)) {
            return false
        }
        if (isCurrentlyPlaying()) return false
        val targetPkg = resolvePreferredMusicPackage(context)
        if (targetPkg.isBlank()) return false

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
        return startPureBackgroundColdStartWake(
            context = context,
            targetPkg = targetPkg,
            searchPhrase = null,
            searchExtras = null,
            allowPrivilegePrompt = false
        )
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

    /**
     * 三层零跳转纯后台冷启动唤醒主引擎（绝对禁止在主屏 `Display 0` 启动任何第三方 Activity）：
     * - 0ms：发布过渡快照（`"正在后台启动播放…"` / `"正在后台静默唤醒 <应用名>…"`, `playing = false`）；
     * - 第一层：若目标包声明 `MediaBrowserService`，主线程绑定 `MediaBrowser` 并在 `onConnected` 即刻触发 `play()` / `playFromSearch()`；
     * - 第二层：枚举静态 `ACTION_MEDIA_BUTTON` 接收器发送带 `ComponentName` 与 `FLAG_INCLUDE_STOPPED_PACKAGES` 的显式播放广播；
     * - 第三层：当 `UID 2000` 就绪且目标包无 `MediaBrowserService`（或 `350ms` 内仍未上线会话）时，
     *   投射至常驻 `64x64` 离屏虚拟屏 `DiCoreBgAudioHost` 静默初始化播放器；
     * - 无 `UID 2000` 2200ms 兜底：清除过渡态，按需请求一次 Shizuku 授权并在获批后自动走第三层续播，否则温和 Toast 引导授权。
     */
    private fun startPureBackgroundColdStartWake(
        context: Context,
        targetPkg: String,
        searchPhrase: String?,
        searchExtras: Bundle?,
        allowPrivilegePrompt: Boolean
    ): Boolean {
        val cleanPkg = targetPkg.trim()
        if (cleanPkg.isEmpty()) return false
        val appCtx = context.applicationContext ?: context

        // 1. 立即推送卡片过渡快照（点击 50ms 内即时反馈，未真正出声前不虚转黑胶）
        publishColdStartTransitionSnapshot(appCtx, cleanPkg)

        // 2. 登记冷启动状态与 600..6500ms 六阶梯轮询
        armPendingColdStartPlay(
            context = appCtx,
            targetPkg = cleanPkg,
            ttlMs = DEFAULT_COLD_START_TTL_MS,
            searchPhrase = searchPhrase,
            searchExtras = searchExtras,
            allowPrivilegePrompt = allowPrivilegePrompt
        )

        // 3. 第一层：MediaBrowser 标准后台服务绑定（免特权、0 界面跳转）
        val browserServiceComp = MusicBrowserWakeHelper.findMediaBrowserServiceComponent(appCtx.packageManager, cleanPkg)
        var browserBindStarted = false
        if (browserServiceComp != null) {
            browserBindStarted = MusicBrowserWakeHelper.connectAndWakeViaMediaBrowser(
                context = appCtx,
                serviceComponent = browserServiceComp
            ) { sessionToken ->
                bindControllerFromTokenIfNeeded(appCtx, cleanPkg, sessionToken)
            }
            if (browserBindStarted) {
                lastWakeChannelForTest = "media_browser"
            }
        }

        // 4. 第二层：显式 ComponentName 定向 ACTION_MEDIA_BUTTON DOWN/UP 唤醒广播
        val sentReceivers = MusicBrowserWakeHelper.sendExplicitMediaButtonBroadcast(
            context = appCtx,
            targetPkg = cleanPkg,
            keyCode = KeyEvent.KEYCODE_MEDIA_PLAY
        )
        if (!browserBindStarted && sentReceivers > 0) {
            lastWakeChannelForTest = "media_button_broadcast"
        }

        // 5. 第三层：UID 2000 64x64 离屏虚拟屏 DiCoreBgAudioHost 静默冷启动
        if (browserServiceComp == null) {
            triggerLayer3OffscreenWake(appCtx, cleanPkg, searchPhrase, searchExtras)
        } else {
            val delayedEscalate = Runnable {
                if (isPendingColdStartMatch(appCtx, cleanPkg) &&
                    findBestControllerForControl(cleanPkg) == null &&
                    transportHookForTest == null
                ) {
                    triggerLayer3OffscreenWake(appCtx, cleanPkg, searchPhrase, searchExtras)
                }
            }
            synchronized(stateLock) {
                scheduledColdStartRunnables.add(delayedEscalate)
            }
            mainHandler.postDelayed(delayedEscalate, BROWSER_TO_OFFSCREEN_ESCALATE_DELAY_MS)
        }
        return true
    }

    private fun triggerLayer3OffscreenWake(
        appCtx: Context,
        targetPkg: String,
        searchPhrase: String?,
        searchExtras: Bundle?
    ) {
        if (layer3DispatchedForCurrentColdStart) return
        val runSyncForTest = ShizukuPrivilegeClient.syncWorkerForTest || Uid2000PrivilegeEngine.testOverride != null
        val task = {
            if (!layer3DispatchedForCurrentColdStart && isPendingColdStartMatch(appCtx, targetPkg)) {
                val launched = SodaBgAudioHost.launchPackageOnOffscreenDisplay(
                    context = appCtx,
                    targetPkg = targetPkg,
                    searchPhrase = searchPhrase,
                    searchExtras = searchExtras
                )
                if (launched) {
                    layer3DispatchedForCurrentColdStart = true
                    lastWakeChannelForTest = "uid2000_bg_display"
                }
            }
        }
        if (runSyncForTest) {
            task()
        } else {
            coldStartWorker.execute { runCatching { task() } }
        }
    }

    private fun handleNoUid2000NonJumpingFallback(
        appCtx: Context,
        failedPkg: String,
        searchPhrase: String?,
        searchExtras: Bundle?,
        allowPrompt: Boolean
    ) {
        cancelPendingColdStartAndRestoreSnapshot(appCtx)
        if (!allowPrompt) return

        val appName = resolveMusicAppDisplayName(appCtx, failedPkg)
        if (ShizukuPrivilegeClient.isBinderAlive() && !ShizukuPrivilegeClient.isAuthorized()) {
            ensureShizukuAuthResumeListenerRegistered()
            synchronized(stateLock) {
                pendingAfterShizukuAuth = PendingShizukuResumeRequest(
                    appContext = appCtx,
                    targetPkg = failedPkg,
                    searchPhrase = searchPhrase,
                    searchExtras = searchExtras?.let { Bundle(it) }
                )
            }
            val prompted = ShizukuPrivilegeClient.requestAuthorization()
            if (prompted) {
                lastWakeChannelForTest = "awaiting_shizuku_auth"
                notifyGentleToast(appCtx, "请允许 Shizuku 授权，授权后将自动在后台静默启动$appName")
                return
            }
            synchronized(stateLock) {
                pendingAfterShizukuAuth = null
            }
        }

        lastWakeChannelForTest = "blocked_no_uid2000"
        notifyGentleToast(appCtx, "请先在系统设置点击“连接读取”授权 Shizuku，即可后台免跳转冷启动$appName")
    }

    @Synchronized
    private fun ensureShizukuAuthResumeListenerRegistered() {
        if (shizukuResumeListenerRegistered) return
        shizukuResumeListenerRegistered = true
        ShizukuPrivilegeClient.addAuthorizationGrantedListener(shizukuAuthResumeListener)
    }

    private fun handleShizukuAuthorizedForPendingMusic() {
        val resumeReq = synchronized(stateLock) {
            val req = pendingAfterShizukuAuth
            pendingAfterShizukuAuth = null
            req
        } ?: return
        val resumeTask = Runnable {
            if (!isCurrentlyPlaying()) {
                startPureBackgroundColdStartWake(
                    context = resumeReq.appContext,
                    targetPkg = resumeReq.targetPkg,
                    searchPhrase = resumeReq.searchPhrase,
                    searchExtras = resumeReq.searchExtras,
                    allowPrivilegePrompt = false
                )
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            resumeTask.run()
        } else {
            mainHandler.post(resumeTask)
        }
    }

    private fun notifyGentleToast(context: Context, message: String) {
        lastToastMessageForTest = message
        val activeMain = MainActivity.getActiveActivity() as? MainActivity
        if (activeMain != null && !activeMain.isFinishing) {
            activeMain.showToast(message)
            return
        }
        val postToast = Runnable {
            runCatching { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            postToast.run()
        } else {
            mainHandler.post(postToast)
        }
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
