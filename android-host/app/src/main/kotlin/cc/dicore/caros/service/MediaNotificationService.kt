package cc.dicore.caros.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject
import java.util.Locale

/**
 * 车载音乐与系统媒体通知实时歌名/滚动歌词监听服务（对齐前端 `core-music-card` 消费的 `music.state` 事件契约）。
 *
 * v0.2.3 媒体精准过滤与幂等去重规范：
 * 1. 硬排除宿主自身 `cc.dicore.caros` 及高德/百度车机导航、系统下载、系统 UI、设置等非音乐通知源；
 * 2. 仅当通知具备 `EXTRA_MEDIA_SESSION`、`CATEGORY_TRANSPORT`、`MediaStyle` 模板或命中车载音乐/电台包名白名单时放行；
 * 3. 对连续相同的 `(pkg, title, artist, lyric)` 四元组执行幂等去重短路，跳过重复 JNI LRC 解析与 WebView 广播。
 */
class MediaNotificationService : NotificationListenerService() {

    private data class TrackDedupSignature(
        val pkg: String,
        val title: String,
        val artist: String,
        val lyric: String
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

        /** 车载主流音乐与网络电台包名关键词白名单正则。 */
        private val CAR_MUSIC_PACKAGE_REGEX = Regex(
            pattern = "kugou|qqmusic|cloudmusic|kuwo|music|radio|ximalaya|qingting|spotify|luna|soda|ting",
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
        private var latestMusicState: String = JSONObject()
            .put("pkg", "")
            .put("title", "未在播放")
            .put("artist", "DiCore 车载音乐")
            .put("lyric", "")
            .put("lyricPrev", "")
            .put("lyricCurr", "")
            .put("lyricNext", "")
            .put("playing", false)
            .toString()

        /** 查询通知监听服务当前是否已与系统 NotificationManager 活跃绑定（供 `getSystemStatus` `notificationBound` 读取）。 */
        fun isConnected(): Boolean = listenerBound

        /** 获取最近一次捕获的 `music.state` JSON 字符串（供 `CarOSNative.musicState()` 同步读取）。 */
        fun latestMusicStateJson(): String = latestMusicState

        /** 重置曲目幂等去重状态与计数器（仅供 L3 单元测试隔离使用）。 */
        internal fun resetDedupStateForTest() {
            lastSyncedSignature = null
            syncedBroadcastCount = 0
        }

        /**
         * 判定一条系统状态栏通知是否为合法的车载媒体播放通知。
         */
        @Suppress("DEPRECATION")
        internal fun isEligibleMediaNotification(pkg: String, notification: Notification): Boolean {
            val cleanPkg = pkg.trim()
            if (cleanPkg.isEmpty()) return false
            if (cleanPkg.lowercase(Locale.ROOT) in BLOCKED_NON_MEDIA_PACKAGES) {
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
    }

    /** 实例级转发入口（便于 L3 单元测试直接在 Service 实例或伴生对象上调用）。 */
    internal fun isEligibleMediaNotification(pkg: String, notification: Notification): Boolean =
        Companion.isEligibleMediaNotification(pkg, notification)

    override fun onListenerConnected() {
        super.onListenerConnected()
        listenerBound = true
    }

    override fun onListenerDisconnected() {
        listenerBound = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val pkg = sbn.packageName?.trim().orEmpty()
        if (!isEligibleMediaNotification(pkg, notification)) return

        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        if (title.isEmpty()) return

        val artist = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val rawLyric = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        syncTrackToKernelAndFrontend(pkg = pkg, title = title, artist = artist, lyric = rawLyric)
    }

    /**
     * 同步曲目与歌词至 Rust 微内核状态树，并向前端 `core-music-card` 广播标准 `music.state` 事件。
     *
     * 若 `(pkg, title, artist, lyric)` 与上一条已同步曲目完全一致，则直接幂等短路返回 `false`。
     */
    fun syncTrackToKernelAndFrontend(
        pkg: String,
        title: String,
        artist: String,
        lyric: String,
        posMs: Long = 0L
    ): Boolean {
        val sig = TrackDedupSignature(pkg = pkg, title = title, artist = artist, lyric = lyric)
        if (sig == lastSyncedSignature) {
            return false
        }
        lastSyncedSignature = sig
        syncedBroadcastCount++

        val lrcWin = if (lyric.contains("[")) {
            runCatching { JSONObject(RustCoreBridge.parseLrcWindow(lyric, posMs)) }.getOrNull()
        } else null

        val prev = lrcWin?.optString("lyricPrev", "").orEmpty()
        val curr = lrcWin?.optString("lyricCurr", "")?.takeIf { it.isNotEmpty() } ?: lyric
        val next = lrcWin?.optString("lyricNext", "").orEmpty()

        val stateObj = JSONObject().apply {
            put("pkg", pkg)
            put("title", title)
            put("artist", artist)
            put("lyric", listOf(prev, curr, next).filter { it.isNotEmpty() }.joinToString("\n"))
            put("lyricPrev", prev)
            put("lyricCurr", curr)
            put("lyricNext", next)
            put("playing", true)
        }
        latestMusicState = stateObj.toString()

        val trackJson = JSONObject().apply {
            put("title", title)
            put("artist", artist)
            put("current_lyric", curr)
            put("playing", true)
        }
        val envelope = JSONObject().apply {
            put("plugin_id", "cc.dicore.card.media")
            put("command", JSONObject().put("SyncMediaTrack", JSONObject().put("track", trackJson)))
        }
        RustCoreBridge.executePluginCommand(envelope.toString())
        MainActivity.dispatchGlobalEvent("music.state", latestMusicState)
        return true
    }
}
