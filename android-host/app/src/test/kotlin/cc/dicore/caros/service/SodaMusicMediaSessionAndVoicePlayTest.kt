package cc.dicore.caros.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Looper
import android.util.Base64
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration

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
        ShizukuPrivilegeClient.resetForTest()
        MediaNotificationService.resetDedupStateForTest()
    }

    /** 在 ShadowPackageManager 中注册一个可启动的第三方定制版汽水音乐安装包。 */
    @Suppress("DEPRECATION")
    private fun installMockLaunchableMusicPackage(
        context: Context,
        pkg: String,
        label: String,
        activityCls: String = "$pkg.MainActivity"
    ) {
        val spm = Shadows.shadowOf(context.packageManager)
        val appInfo = ApplicationInfo().apply {
            packageName = pkg
            name = label
            nonLocalizedLabel = label
        }
        val actInfo = ActivityInfo().apply {
            packageName = pkg
            name = activityCls
            applicationInfo = appInfo
            enabled = true
            exported = true
            nonLocalizedLabel = label
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkg
            versionName = "2.9.0"
            applicationInfo = appInfo
            activities = arrayOf(actInfo)
        }
        spm.installPackage(pkgInfo)
        val ri = android.content.pm.ResolveInfo().apply {
            activityInfo = actInfo
            nonLocalizedLabel = label
        }
        spm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg),
            ri
        )
        spm.addResolveInfoForIntent(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            ri
        )
    }

    @Test
    fun testColdStartWakeForegroundActivityAndImmediatePlayWhenSessionComesOnline() {
        val context = RuntimeEnvironment.getApplication()
        val customPkg = "cn.carclub.qishui_coexist"
        installMockLaunchableMusicPackage(
            context = context,
            pkg = customPkg,
            label = "汽水音乐车机共存版"
        )

        // 1. 验证未在固定 SODA_MUSIC_PACKAGES 列表中的改包名“汽水音乐车机共存版”也能被动态自动识别
        assertEquals(customPkg, SodaMusicController.resolvePreferredMusicPackage(context))

        // 2. 启动迪核 MainActivity 置于前台，无 UID 2000 且汽水音乐未在后台（无 MediaSession）
        val actCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = actCtrl.get()
        Shadows.shadowOf(activity).clearNextStartedActivities()

        var virtualNowMs = 10_000L
        SodaMusicController.clockMsProvider = { virtualNowMs }

        // 点击桌面歌词卡片播放按钮（冷态）：必须优先由前台 MainActivity 关联拉起，并挂起 6s 待自动开播状态
        assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
        assertEquals("foreground_activity", SodaMusicController.lastWakeChannelForTest)
        assertTrue(SodaMusicController.hasPendingColdStartPlayForTest())

        val launchedIntent = Shadows.shadowOf(activity).nextStartedActivity
        assertNotNull("无 UID 2000 时必须通过前台 MainActivity 直接拉起汽水音乐，杜绝后台 Service 静默被吞", launchedIntent)
        assertEquals(customPkg, launchedIntent.component?.packageName ?: launchedIntent.`package`)

        // 3. 模拟 DiLink 4.0 冷启动耗时 2.1s：前 1.6s 会话尚未建好（跨过 700ms 与 1500ms 阶梯，待开播状态依然存活）
        virtualNowMs += 1_600L
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1_600))
        assertTrue("2.1s 冷启动建连期内待开播状态不得提前失效", SodaMusicController.hasPendingColdStartPlayForTest())

        // 4. 在 2.1s 时汽水音乐完成初始化并注册 MediaSession 上线
        var sessionPlayInvocations = 0
        var sessionPlaying = false
        val session = MediaSession(context, "SodaColdStartSession")
        try {
            SodaMusicController.transportHookForTest = object : SodaMusicController.TransportTestHook {
                override val packageName: String = customPkg
                override val isPlaying: Boolean get() = sessionPlaying
                override fun play() {
                    sessionPlayInvocations++
                    sessionPlaying = true
                    val snap = SodaMusicController.buildSnapshotFromSources(
                        context = context,
                        pkg = customPkg,
                        metadata = MediaMetadata.Builder()
                            .putString(MediaMetadata.METADATA_KEY_TITLE, "兰亭序")
                            .putString(MediaMetadata.METADATA_KEY_ARTIST, "周杰伦")
                            .build(),
                        playbackState = PlaybackState.Builder()
                            .setState(PlaybackState.STATE_PLAYING, 320L, 1.0f)
                            .build(),
                        notifTitle = "",
                        notifText = "",
                        notifSubText = "",
                        notifLargeIcon = null
                    )!!
                    MediaNotificationService.publishResolvedSnapshot(snap)
                }
                override fun pause() { sessionPlaying = false }
                override fun skipToNext() {}
                override fun skipToPrevious() {}
                override fun playFromSearch(query: String, extras: Bundle) {}
            }
            session.isActive = true

            virtualNowMs += 500L
            SodaMusicController.bindControllerFromTokenIfNeeded(context, customPkg, session.sessionToken)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals("MediaSession 上线瞬间必须 0 延迟立即触发 transportControls.play()", 1, sessionPlayInvocations)
            assertFalse("进入 STATE_PLAYING 后必须立即清除待开播重试任务", SodaMusicController.hasPendingColdStartPlayForTest())

            val stateAfterOnline = JSONObject(MediaNotificationService.latestMusicStateJson())
            assertTrue(stateAfterOnline.getBoolean("playing"))
            assertEquals("兰亭序", stateAfterOnline.getString("title"))
            assertEquals("周杰伦", stateAfterOnline.getString("artist"))

            // 5. 继续推进至 5.5s，确认后续 2500/3800/5000ms 阶梯已全部取消，不会重复发送 play()
            virtualNowMs += 3_500L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3_500))
            assertEquals("进入播放态后后续阶梯不得重复触发 play()", 1, sessionPlayInvocations)
        } finally {
            session.release()
            actCtrl.pause().stop().destroy()
        }
    }

    @Test
    fun testColdStartWakeViaUid2000AndLadderRetryWhenFirstPlayIgnored() {
        val context = RuntimeEnvironment.getApplication()
        val lunaVariantPkg = "com.luna.custom.player"
        installMockLaunchableMusicPackage(
            context = context,
            pkg = lunaVariantPkg,
            label = "车载音乐客户端"
        )
        assertEquals("包名含 com.luna.* 的变体也应被自动识别为首选汽水音乐", lunaVariantPkg, SodaMusicController.resolvePreferredMusicPackage(context))

        val executedShellCmds = mutableListOf<String>()
        ShizukuPrivilegeClient.syncWorkerForTest = true
        ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
            override fun isManagerInstalled(context: Context): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun checkSelfPermission(): Int = android.content.pm.PackageManager.PERMISSION_GRANTED
            override fun requestPermission(requestCode: Int) {}
            override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                executedShellCmds.add(cmd)
                return JSONObject()
                    .put("ok", true)
                    .put("exitCode", 0)
                    .put("output", "Starting: Intent")
                    .put("channel", "Shizuku")
            }
        })

        val actCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        var virtualNowMs = 50_000L
        SodaMusicController.clockMsProvider = { virtualNowMs }

        val session = MediaSession(context, "SodaLadderRetrySession")
        try {
            // 1. UID 2000 就绪且迪核在前台时点击播放：优先走 am start 可靠唤醒，并在 450ms 后自动将迪核拉回前台
            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play"))
            assertEquals("uid2000", SodaMusicController.lastWakeChannelForTest)
            assertTrue(
                executedShellCmds.any {
                    it == "am start --activity-single-top -n $lunaVariantPkg/$lunaVariantPkg.MainActivity"
                }
            )

            virtualNowMs += 500L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            assertTrue(
                "迪核原处于前台时，450ms 后必须自动执行 am start 将迪核桌面平滑切回前台",
                executedShellCmds.any {
                    it == "am start --activity-reorder-to-front --activity-single-top -n cc.dicore.caros/.MainActivity"
                }
            )

            // 2. 模拟会话在 900ms 上线但播放器内部初始化尚未就绪（首次 play 未切入 STATE_PLAYING），验证 1500ms 阶梯自动补发成功
            var playAttempts = 0
            var hookPlaying = false
            SodaMusicController.transportHookForTest = object : SodaMusicController.TransportTestHook {
                override val packageName: String = lunaVariantPkg
                override val isPlaying: Boolean get() = hookPlaying
                override fun play() {
                    playAttempts++
                    if (playAttempts >= 2) {
                        hookPlaying = true
                        val snap = SodaMusicController.buildSnapshotFromSources(
                            context = context,
                            pkg = lunaVariantPkg,
                            metadata = MediaMetadata.Builder()
                                .putString(MediaMetadata.METADATA_KEY_TITLE, "夜曲")
                                .putString(MediaMetadata.METADATA_KEY_ARTIST, "周杰伦")
                                .build(),
                            playbackState = PlaybackState.Builder()
                                .setState(PlaybackState.STATE_PLAYING, 100L, 1.0f)
                                .build(),
                            notifTitle = "",
                            notifText = "",
                            notifSubText = "",
                            notifLargeIcon = null
                        )!!
                        MediaNotificationService.publishResolvedSnapshot(snap)
                    }
                }
                override fun pause() { hookPlaying = false }
                override fun skipToNext() {}
                override fun skipToPrevious() {}
                override fun playFromSearch(query: String, extras: Bundle) {}
            }
            session.isActive = true

            virtualNowMs += 400L // 900ms
            SodaMusicController.bindControllerFromTokenIfNeeded(context, lunaVariantPkg, session.sessionToken)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, playAttempts)
            assertTrue("首次 play 未进入 PLAYING 时阶梯任务必须继续保留", SodaMusicController.hasPendingColdStartPlayForTest())

            // 推进到 1500ms 阶梯点：自动触发第 2 次 play() 并进入 STATE_PLAYING，随即终止后续重试
            virtualNowMs += 700L // 1600ms
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(700))
            assertEquals(2, playAttempts)
            assertFalse(SodaMusicController.hasPendingColdStartPlayForTest())
            assertTrue(JSONObject(MediaNotificationService.latestMusicStateJson()).getBoolean("playing"))

            // 继续推进至 5.5s，确认后续阶梯不再重复触发
            virtualNowMs += 4_000L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4_000))
            assertEquals(2, playAttempts)
        } finally {
            session.release()
            actCtrl.pause().stop().destroy()
        }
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
