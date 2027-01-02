package cc.dicore.caros.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.PlaybackState
import android.os.Bundle
import android.util.Base64
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * L3 Android 宿主单元测试（v0.2.5 汽水音乐 MediaSession 直连、高清有界封面、滚动歌词、暂停同步、语音点歌与上车续播专项）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class SodaMusicMediaSessionAndVoicePlayTest {

    private class NoopEmitter : HostEventEmitter {
        override fun dispatchEventToJs(type: String, payloadJson: String) {}
        override fun showToast(message: String) {}
        override fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}
        override fun updateMapPassThrough(enabled: Boolean) {}
        override fun updateImmersiveNavHidden(hidden: Boolean) {}
        override fun performSystemNav(action: String) {}
        override fun openStudioWindow() {}
        override fun syncStudioTheme(themeJson: String) {}
        override fun rebootHostApp() {}
    }

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        MediaNotificationService.resetDedupStateForTest()
    }

    @After
    fun tearDown() {
        MediaNotificationService.resetDedupStateForTest()
    }

    @Test
    fun testSodaPackagesMetadataCoverBoundedJpegPauseStopAndRollingLyrics() {
        val context: Context = RuntimeEnvironment.getApplication()

        // 1. 验证汽水音乐全系包名识别与空闲默认副标题不再显示“酷狗音乐车机版”
        for (pkg in listOf("com.luna.music", "com.luna.music.car", "com.luna.music.auto", "com.ss.android.soda.music")) {
            assertTrue(SodaMusicController.isSodaMusicPackage(pkg))
            assertEquals("汽水音乐", SodaMusicController.resolveMusicAppDisplayName(context, pkg))
        }
        val idleJson = JSONObject(MediaNotificationService.latestMusicStateJson())
        assertEquals("等待播放音乐", idleJson.getString("title"))
        assertEquals("汽水音乐", idleJson.getString("artist"))
        assertFalse(idleJson.getBoolean("playing"))
        assertEquals(
            "迪核 | 0km/h P | 回桌面",
            cc.dicore.caros.overlay.FloatingCapsuleView.formatSummaryText(
                """{"speed":0,"gear":"P"}""",
                idleJson.toString()
            )
        )
        assertFalse("重打包高德共存版严禁被识别为音乐通知源", MediaNotificationService.isAllowedMediaSourcePackage("com.amap.auto.coexist"))

        // 2. 构造 512x512 专辑原图 + MediaMetadata + PlaybackState(STATE_PLAYING, pos=42s)
        val rawCover = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(32, 160, 120))
        }
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "七里香")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "周杰伦")
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, rawCover)
            .build()
        val playingState = PlaybackState.Builder()
            .setState(PlaybackState.STATE_PLAYING, 18_500L, 1.0f)
            .build()
        val lrcText = "[00:05.00]窗外的麻雀 在电线杆上多嘴\n[00:15.00]你说这一句 很有夏天的感觉\n[00:26.00]手中的铅笔 在纸上来来回回"

        val snap = SodaMusicController.buildSnapshotFromSources(
            context = context,
            pkg = "com.luna.music",
            metadata = metadata,
            playbackState = playingState,
            notifTitle = "七里香",
            notifText = lrcText,
            notifSubText = "",
            notifLargeIcon = null
        )!!
        assertTrue(MediaNotificationService.publishResolvedSnapshot(snap))

        val statePlaying = JSONObject(MediaNotificationService.latestMusicStateJson())
        assertEquals("com.luna.music", statePlaying.getString("pkg"))
        assertEquals("七里香", statePlaying.getString("title"))
        assertEquals("周杰伦", statePlaying.getString("artist"))
        assertTrue(statePlaying.getBoolean("playing"))
        assertEquals("窗外的麻雀 在电线杆上多嘴", statePlaying.getString("lyricPrev"))
        assertEquals("你说这一句 很有夏天的感觉", statePlaying.getString("lyricCurr"))
        assertEquals("手中的铅笔 在纸上来来回回", statePlaying.getString("lyricNext"))

        // 验证封面已等比压缩为 <= 160x160 JPEG Data URL
        val coverUrl = statePlaying.getString("cover")
        assertTrue(coverUrl.startsWith("data:image/jpeg;base64,"))
        val decodedBytes = Base64.decode(coverUrl.removePrefix("data:image/jpeg;base64,"), Base64.DEFAULT)
        val decodedBmp = BitmapFactory.decodeByteArray(decodedBytes, 0, decodedBytes.size)
        assertTrue(decodedBmp.width <= SodaMusicController.COVER_MAX_EDGE_PX)
        assertTrue(decodedBmp.height <= SodaMusicController.COVER_MAX_EDGE_PX)

        // 3. 切换至 STATE_PAUSED：必须穿透去重立即推送 playing = false 停止黑胶旋转，且保留封面与当前歌词
        val pausedState = PlaybackState.Builder()
            .setState(PlaybackState.STATE_PAUSED, 21_000L, 0.0f)
            .build()
        val pausedSnap = SodaMusicController.buildSnapshotFromSources(
            context = context,
            pkg = "com.luna.music",
            metadata = metadata,
            playbackState = pausedState,
            notifTitle = "",
            notifText = "",
            notifSubText = "",
            notifLargeIcon = null
        )!!
        assertTrue("同曲目由播放切为暂停必须穿透去重立即广播", MediaNotificationService.publishResolvedSnapshot(pausedSnap))
        val statePaused = JSONObject(MediaNotificationService.latestMusicStateJson())
        assertFalse("暂停后 playing 必须立即变为 false", statePaused.getBoolean("playing"))
        assertEquals("七里香", statePaused.getString("title"))
        assertEquals(coverUrl, statePaused.getString("cover"))

        // 4. 汽水音乐未开启通知歌词时（无 MediaMetadata，EXTRA_TITLE=歌名, EXTRA_TEXT=歌手名）+ 后续状态栏逐行滚动歌词
        MediaNotificationService.resetDedupStateForTest()
        val firstNotifSnap = SodaMusicController.buildSnapshotFromSources(
            context = context,
            pkg = "com.luna.music.car",
            metadata = null,
            playbackState = null,
            notifTitle = "晴天",
            notifText = "周杰伦",
            notifSubText = "",
            notifLargeIcon = null
        )!!
        MediaNotificationService.publishResolvedSnapshot(firstNotifSnap)
        val firstJson = JSONObject(MediaNotificationService.latestMusicStateJson())
        assertEquals("周杰伦", firstJson.getString("artist"))
        assertEquals("", firstJson.getString("lyricCurr"))

        // 随后同一首歌收到两行状态栏单行歌词刷新 -> 保持歌手“周杰伦”并构建滑动上下文
        val line1Snap = SodaMusicController.buildSnapshotFromSources(
            context = context,
            pkg = "com.luna.music.car",
            metadata = null,
            playbackState = null,
            notifTitle = "晴天",
            notifText = "故事的小黄花",
            notifSubText = "",
            notifLargeIcon = null
        )!!
        MediaNotificationService.publishResolvedSnapshot(line1Snap)

        val line2Snap = SodaMusicController.buildSnapshotFromSources(
            context = context,
            pkg = "com.luna.music.car",
            metadata = null,
            playbackState = null,
            notifTitle = "晴天",
            notifText = "从出生那年就飘着",
            notifSubText = "",
            notifLargeIcon = null
        )!!
        MediaNotificationService.publishResolvedSnapshot(line2Snap)
        val rollingJson = JSONObject(MediaNotificationService.latestMusicStateJson())
        assertEquals("周杰伦", rollingJson.getString("artist"))
        assertEquals("故事的小黄花", rollingJson.getString("lyricPrev"))
        assertEquals("从出生那年就飘着", rollingJson.getString("lyricCurr"))

        // 通知移除后立即标记 playing = false
        val svc = Robolectric.buildService(MediaNotificationService::class.java).create().get()
        MediaNotificationService.markPackageStoppedIfActive(context, "com.luna.music.car")
        assertFalse(JSONObject(MediaNotificationService.latestMusicStateJson()).getBoolean("playing"))
        svc.onDestroy()
    }

    @Test
    fun testTargetedControlVoiceMusicPlayForAndBootAutoResume() {
        val context: Context = RuntimeEnvironment.getApplication()
        val actions = mutableListOf<String>()
        var lastSearchQuery = ""
        var hookPlaying = false

        SodaMusicController.transportHookForTest = object : SodaMusicController.TransportTestHook {
            override val packageName: String = "com.luna.music"
            override val isPlaying: Boolean get() = hookPlaying
            override fun play() {
                hookPlaying = true
                actions.add("play")
            }
            override fun pause() {
                hookPlaying = false
                actions.add("pause")
            }
            override fun skipToNext() {
                actions.add("next")
            }
            override fun skipToPrevious() {
                actions.add("prev")
            }
            override fun playFromSearch(query: String, extras: Bundle) {
                hookPlaying = true
                lastSearchQuery = query
                actions.add("search:$query")
            }
        }

        val rawBridge = BydRawBridge(context).apply { initialize() }
        val bridge = CarOSNativeBridge(context, rawBridge, { null }, NoopEmitter())
        try {
            val aiVoiceTok = bridge.issueHostPluginContext("core-ai-voice")

            // 1. 语音点歌 musicPlayFor("晴天", "周杰伦", "search") 真实驱动汽水音乐 playFromSearch
            val playRes = JSONObject(bridge.musicPlayFor(aiVoiceTok, "晴天", "周杰伦", "search"))
            assertTrue(playRes.optBoolean("ok"))
            assertEquals("com.luna.music", playRes.optString("pkg"))
            assertEquals("周杰伦 晴天", lastSearchQuery)

            // 2. 定向媒体播控（暂停 / 下一首 / 上一首）
            assertTrue(bridge.musicControlFor(aiVoiceTok, "play_pause"))
            assertFalse(hookPlaying)
            assertTrue(bridge.musicControlFor(aiVoiceTok, "next"))
            assertTrue(actions.contains("next"))

            // 3. 上车自动续播开关：默认 false 不触发，开启 music.auto_resume_boot=true 且未在播放时自动触发续播
            assertFalse(SodaMusicController.triggerGentleBootAutoResume(context))
            RustCoreBridge.setKv("music.auto_resume_boot", "true")
            assertTrue(SodaMusicController.triggerGentleBootAutoResume(context))
            assertTrue(hookPlaying)

            // 4. 0 权限第三方插件严禁调用 musicPlayFor 或读取 music.auto_resume_boot
            RustCoreBridge.pluginCreate("""{"id":"ext-zero-music","name":"ZeroMusic","slot":"extra-cards"}""")
            val setTok = bridge.issueHostPluginContext("core-settings-studio")
            for (dom in listOf("byd.read", "byd.write", "car.provider", "sys.control", "sys.shell", "net.access", "plugin.manage")) {
                bridge.setPluginPermission(setTok, "ext-zero-music", dom, "deny")
            }
            val zeroTok = bridge.issueHostPluginContext("ext-zero-music")
            assertTrue(JSONObject(bridge.musicPlayFor(zeroTok, "晴天", "周杰伦", "search")).optBoolean("denied"))
            assertEquals("fallback", bridge.getKvFor(zeroTok, "music.auto_resume_boot", "fallback"))
        } finally {
            bridge.shutdown()
        }
    }
}
