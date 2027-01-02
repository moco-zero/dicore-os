package cc.dicore.caros.service

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.session.MediaSession
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.pip.MapPackageCatalog
import org.json.JSONObject
import java.util.Locale

/**
 * 车载音乐（重点深度适配汽水音乐全系包名）与系统媒体会话/通知实时歌名、歌手、高清封面与滚动歌词监听服务。
 *
 * v0.2.5 核心升级：
 * 1. 联合 [SodaMusicController] 接入 `MediaSessionManager.getActiveSessions` 与 `MediaController.Callback`，
 *    实时同步真实 `PlaybackState`（暂停/停止或通知移除时立即推送 `playing = false`，根治黑胶暂停后仍旋转问题）；
 * 2. 融合 `MediaMetadata` 与通知 `EXTRA_TITLE` / `EXTRA_TEXT` / `EXTRA_SUB_TEXT` 提取真实歌手与 `160x160` 有界 JPEG 封面，
 *    彻底解决汽水音乐未开启通知歌词时歌手落空回退显示“酷狗音乐车机版”的问题；
 * 3. 动态维护状态栏/蓝牙逐行歌词与 LRC 滑动三行上下文窗口（`lyricPrev` / `lyricCurr` / `lyricNext`）。
 */
class MediaNotificationService : NotificationListenerService() {

    private data class TrackDedupSignature(
        val pkg: String,
        val title: String,
        val artist: String,
        val lyricPrev: String,
        val lyricCurr: String,
        val lyricNext: String,
        val playing: Boolean,
        val coverLen: Int
    )

    companion object {
        /** 硬拦截的非音乐包名集合（自身宿主、系统组件、高德/百度/腾讯车机导航、系统下载器等）。 */
        private val BLOCKED_NON_MEDIA_PACKAGES: Set<String> = setOf(
            "cc.dicore.caros",
            "android",
            "com.android.systemui",
            "com.autonavi.amapauto",
            "com.autonavi.minimap",
            "com.baidu.naviauto",
            "com.baidu.baidumap",
            "com.tencent.wecarnavi",
            "com.android.providers.downloads",
            "com.android.providers.downloads.ui",
            "com.android.settings",
            "com.android.packageinstaller",
            "com.android.phone",
            "com.android.mms",
            "com.android.bluetooth"
        )

        /** 车载主流音乐（含汽水音乐全系 `luna` / `soda`）与网络电台包名关键词白名单正则。 */
        private val CAR_MUSIC_PACKAGE_REGEX = Regex(
            pattern = "luna|soda|kugou|qqmusic|cloudmusic|kuwo|music|radio|ximalaya|qingting|spotify|ting",
            option = RegexOption.IGNORE_CASE
        )

        @Volatile
        private var listenerBound: Boolean = false

        @Volatile
        private var lastSyncedSignature: TrackDedupSignature? = null

        /** 记录累计实际穿透去重并同步至微内核/前端的曲目更新次数（供 L3 幂等去重单测精确断言）。 */
        @Volatile
        internal var syncedBroadcastCount: Int = 0
            private set

        @Volatile
        private var latestMusicState: String = buildIdleMusicStateJson(null)

        private fun buildIdleMusicStateJson(context: Context?): String =
            JSONObject()
                .put("pkg", "")
                .put("title", "等待播放音乐")
                .put("artist", SodaMusicController.resolveMusicAppDisplayName(context, null))
                .put("cover", "")
                .put("lyric", "")
                .put("lyricPrev", "")
                .put("lyricCurr", "")
                .put("lyricNext", "")
                .put("playing", false)
                .toString()

        /** 查询通知监听服务当前是否已与系统 NotificationManager 活跃绑定（供 `getSystemStatus` `notificationBound` 读取）。 */
        fun isConnected(): Boolean = listenerBound

        /** 获取最近一次捕获的 `music.state` JSON 字符串（空闲态副标题自动对齐当前默认音乐应用名如“汽水音乐”）。 */
        fun latestMusicStateJson(): String {
            val cur = runCatching { JSONObject(latestMusicState) }.getOrNull()
            if (cur != null && cur.optString("pkg", "").isEmpty() && !cur.optBoolean("playing", false)) {
                cur.put("artist", SodaMusicController.resolveMusicAppDisplayName(null, null))
                return cur.toString()
            }
            return latestMusicState
        }

        /** 重置曲目幂等去重状态与计数器（仅供 L3 单元测试隔离使用）。 */
        internal fun resetDedupStateForTest() {
            lastSyncedSignature = null
            syncedBroadcastCount = 0
            SodaMusicController.resetStateForTest()
            latestMusicState = buildIdleMusicStateJson(null)
        }

        /** 判断指定包名是否允许作为车载音乐媒体会话/通知来源（排除宿主与高德/百度全系及改包共存版导航）。 */
        internal fun isAllowedMediaSourcePackage(rawPkg: String): Boolean {
            val clean = rawPkg.trim()
            if (clean.isEmpty()) return false
            val low = clean.lowercase(Locale.ROOT)
            if (low in BLOCKED_NON_MEDIA_PACKAGES) return false
            if (MapPackageCatalog.isMapPackage(clean)) return false
            if (low.startsWith("com.autonavi.") || low.startsWith("com.byd.autonavi") || low.startsWith("com.baidu.")) {
                return false
            }
            return true
        }

        /**
         * 判定一条系统状态栏通知是否为合法的车载媒体播放通知。
         */
        @Suppress("DEPRECATION")
        internal fun isEligibleMediaNotification(pkg: String, notification: Notification): Boolean {
            val cleanPkg = pkg.trim()
            if (!isAllowedMediaSourcePackage(cleanPkg)) {
                return false
            }

            val extras = notification.extras
            // 特征 ①：携带系统 MediaSession Token
            if (extras != null && extras.get(Notification.EXTRA_MEDIA_SESSION) != null) {
                return true
            }
            // 特征 ②：通知分类为媒体传输控制 CATEGORY_TRANSPORT
            if (notification.category == Notification.CATEGORY_TRANSPORT) {
                return true
            }
            // 特征 ③：通知样式模板为 MediaStyle 或 DecoratedMediaCustomViewStyle
            val template = extras?.getCharSequence(Notification.EXTRA_TEMPLATE)?.toString()
                ?: extras?.getString(Notification.EXTRA_TEMPLATE)
                .orEmpty()
            if (template.contains("MediaStyle", ignoreCase = true) ||
                template.contains("DecoratedMediaCustomViewStyle", ignoreCase = true)
            ) {
                return true
            }
            // 特征 ④：包名命中车载音乐/电台应用白名单正则
            return CAR_MUSIC_PACKAGE_REGEX.containsMatchIn(cleanPkg)
        }

        /** 当媒体会话销毁或媒体通知被移除时，立即将当前对应音乐卡片置为 `playing = false` 停止黑胶旋转。 */
        internal fun markPackageStoppedIfActive(context: Context?, pkg: String) {
            val cleanPkg = pkg.trim()
            if (cleanPkg.isEmpty()) return
            val cur = runCatching { JSONObject(latestMusicState) }.getOrNull() ?: return
            if (cur.optString("pkg", "") != cleanPkg || !cur.optBoolean("playing", false)) {
                return
            }
            val snap = SodaMusicController.ResolvedMediaSnapshot(
                pkg = cleanPkg,
                title = cur.optString("title", "等待播放音乐"),
                artist = cur.optString("artist", SodaMusicController.resolveMusicAppDisplayName(context, cleanPkg)),
                lyricPrev = cur.optString("lyricPrev", ""),
                lyricCurr = cur.optString("lyricCurr", ""),
                lyricNext = cur.optString("lyricNext", ""),
                coverDataUrl = cur.optString("cover", ""),
                playing = false,
                positionMs = cur.optLong("positionMs", 0L)
            )
            publishResolvedSnapshot(snap)
        }

        /**
         * 将标准化解析快照经过幂等去重后写入 Rust 微内核状态树并向前端广播 `music.state`。
         */
        internal fun publishResolvedSnapshot(snap: SodaMusicController.ResolvedMediaSnapshot): Boolean {
            val sig = TrackDedupSignature(
                pkg = snap.pkg,
                title = snap.title,
                artist = snap.artist,
                lyricPrev = snap.lyricPrev,
                lyricCurr = snap.lyricCurr,
                lyricNext = snap.lyricNext,
                playing = snap.playing,
                coverLen = snap.coverDataUrl.length
            )
            if (sig == lastSyncedSignature) {
                return false
            }
            lastSyncedSignature = sig
            syncedBroadcastCount++

            val joinedLyric = listOf(snap.lyricPrev, snap.lyricCurr, snap.lyricNext)
                .filter { it.isNotEmpty() }
                .joinToString("\n")

            val stateObj = JSONObject().apply {
                put("pkg", snap.pkg)
                put("title", snap.title)
                put("artist", snap.artist)
                put("cover", snap.coverDataUrl)
                put("lyric", joinedLyric)
                put("lyricPrev", snap.lyricPrev)
                put("lyricCurr", snap.lyricCurr)
                put("lyricNext", snap.lyricNext)
                put("playing", snap.playing)
                put("positionMs", snap.positionMs)
            }
            latestMusicState = stateObj.toString()

            val trackJson = JSONObject().apply {
                put("title", snap.title)
                put("artist", snap.artist)
                put("current_lyric", snap.lyricCurr)
                put("playing", snap.playing)
            }
            val envelope = JSONObject().apply {
                put("plugin_id", "cc.dicore.card.media")
                put("command", JSONObject().put("SyncMediaTrack", JSONObject().put("track", trackJson)))
            }
            RustCoreBridge.executePluginCommand(envelope.toString())
            MainActivity.dispatchGlobalEvent("music.state", latestMusicState)
            cc.dicore.caros.overlay.GlobalBarService.notifyContentUpdatedIfShowing()
            return true
        }
    }

    /** 实例级转发入口（便于 L3 单元测试直接在 Service 实例或伴生对象上调用）。 */
    internal fun isEligibleMediaNotification(pkg: String, notification: Notification): Boolean =
        Companion.isEligibleMediaNotification(pkg, notification)

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerBound = true
        runCatching {
            SodaMusicController.registerSessionListeners(
                context = applicationContext,
                listenerComponent = ComponentName(applicationContext, MediaNotificationService::class.java)
            )
        }
    }

    override fun onListenerDisconnected() {
        listenerBound = false
        SodaMusicController.unregisterSessionListeners()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName?.trim().orEmpty()
        if (!isEligibleMediaNotification(pkg, notification)) return

        val extras = notification.extras ?: return
        @Suppress("DEPRECATION")
        val token = extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
        val appCtx = runCatching { applicationContext }.getOrNull()
        if (appCtx != null && token != null) {
            SodaMusicController.bindControllerFromTokenIfNeeded(appCtx, pkg, token)
        }

        val boundController = SodaMusicController.getBoundControllerForPackage(pkg)
        val metadata = runCatching { boundController?.metadata }.getOrNull()
        val playbackState = runCatching { boundController?.playbackState }.getOrNull()

        val notifTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val notifSub = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val notifText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val largeIconDrawable = extractNotificationLargeIcon(appCtx, notification)
        val isOngoing = (notification.flags and Notification.FLAG_ONGOING_EVENT) != 0

        val snap = SodaMusicController.buildSnapshotFromSources(
            context = appCtx,
            pkg = pkg,
            metadata = metadata,
            playbackState = playbackState,
            notifTitle = notifTitle,
            notifText = notifText,
            notifSubText = notifSub,
            notifLargeIcon = largeIconDrawable,
            defaultPlayingWhenNoSession = isOngoing || playbackState == null
        ) ?: return

        publishResolvedSnapshot(snap)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return
        val controller = SodaMusicController.getBoundControllerForPackage(pkg)
        if (controller != null &&
            SodaMusicController.isPlaybackStatePlaying(runCatching { controller.playbackState }.getOrNull())
        ) {
            return
        }
        markPackageStoppedIfActive(runCatching { applicationContext }.getOrNull(), pkg)
    }

    @Suppress("DEPRECATION")
    private fun extractNotificationLargeIcon(context: Context?, notification: Notification): Drawable? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && context != null) {
            val icon = runCatching { notification.getLargeIcon() }.getOrNull()
            if (icon != null) {
                runCatching { icon.loadDrawable(context) }.getOrNull()?.let { return it }
            }
        }
        val legacyBmp = notification.largeIcon
        if (legacyBmp != null && !legacyBmp.isRecycled && context != null) {
            return BitmapDrawable(context.resources, legacyBmp)
        }
        return null
    }

    /**
     * 兼容直接传入曲目与歌词字段的同步入口（供既有 L3 单测及无 `StatusBarNotification` 路径复用）。
     */
    fun syncTrackToKernelAndFrontend(
        pkg: String,
        title: String,
        artist: String,
        lyric: String,
        posMs: Long = 0L,
        playing: Boolean = true,
        coverDataUrl: String = ""
    ): Boolean {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) return false
        val resolvedArtist = artist.trim().ifEmpty {
            SodaMusicController.resolveMusicAppDisplayName(runCatching { applicationContext }.getOrNull(), pkg)
        }
        val lrcTriple = if (lyric.contains("[")) {
            val rustWin = runCatching { JSONObject(RustCoreBridge.parseLrcWindow(lyric, posMs)) }.getOrNull()
            if (rustWin != null && rustWin.optInt("count", 0) > 0) {
                Triple(
                    rustWin.optString("lyricPrev", ""),
                    rustWin.optString("lyricCurr", ""),
                    rustWin.optString("lyricNext", "")
                )
            } else {
                SodaMusicController.parseLrcWindowFallback(lyric, posMs) ?: Triple("", lyric.trim(), "")
            }
        } else {
            Triple("", lyric.trim(), "")
        }

        val snap = SodaMusicController.ResolvedMediaSnapshot(
            pkg = pkg.trim(),
            title = cleanTitle,
            artist = resolvedArtist,
            lyricPrev = lrcTriple.first,
            lyricCurr = lrcTriple.second,
            lyricNext = lrcTriple.third,
            coverDataUrl = coverDataUrl,
            playing = playing,
            positionMs = posMs
        )
        return publishResolvedSnapshot(snap)
    }
}
