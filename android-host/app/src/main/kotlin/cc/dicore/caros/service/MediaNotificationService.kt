package cc.dicore.caros.service

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONObject

/**
 * 车载音乐与系统媒体通知实时歌名/歌词监听服务。
 *
 * 从系统媒体通知提取曲目标题、歌手及滚动歌词文本，通过 JSON 安全编码送入 Rust 微内核状态树，
 * 由微内核 60ms 节流器合并后推送至右侧毛玻璃媒体卡片与顶部灵动岛。
 */
class MediaNotificationService : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val extras = notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        if (title.isEmpty()) return

        val subText = extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.trim().orEmpty()
        val bodyLyric = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()

        syncTrackToKernel(title = title, artist = subText, lyric = bodyLyric)
    }

    /**
     * 将曲目与歌词封装为符合 `dicore-plugin` `sys.control` 权限契约的 JSON 指令提交微内核。
     */
    fun syncTrackToKernel(title: String, artist: String, lyric: String) {
        val trackJson = JSONObject().apply {
            put("title", title)
            put("artist", artist)
            put("current_lyric", lyric)
            put("playing", true)
        }
        val commandObj = JSONObject().apply {
            put("SyncMediaTrack", JSONObject().put("track", trackJson))
        }
        val envelope = JSONObject().apply {
            put("plugin_id", "cc.dicore.card.media")
            put("command", commandObj)
        }
        RustCoreBridge.executePluginCommand(envelope.toString())
    }
}
