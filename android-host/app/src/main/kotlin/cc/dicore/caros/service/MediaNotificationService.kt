package cc.dicore.caros.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject

/**
 * 车载音乐与系统媒体通知实时歌名/滚动歌词监听服务（对齐前端 `core-music-card` 消费的 `music.state` 事件契约）。
 */
class MediaNotificationService : NotificationListenerService() {

    companion object {
        @Volatile
        private var listenerBound: Boolean = false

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
    }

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
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        if (title.isEmpty()) return

        val pkg = sbn.packageName.orEmpty()
        val artist = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val rawLyric = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        syncTrackToKernelAndFrontend(pkg = pkg, title = title, artist = artist, lyric = rawLyric)
    }

    /**
     * 同步曲目与歌词至 Rust 微内核状态树，并向前端 `core-music-card` 广播标准 `music.state` 事件。
     */
    fun syncTrackToKernelAndFrontend(
        pkg: String,
        title: String,
        artist: String,
        lyric: String,
        posMs: Long = 0L
    ) {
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
    }
}
