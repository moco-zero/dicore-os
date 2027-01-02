package cc.dicore.caros.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Looper
import android.provider.MediaStore
import android.service.media.MediaBrowserService
import android.util.Base64
import android.view.Display
import android.view.KeyEvent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.bridge.AppCatalogHelper
import cc.dicore.caros.bridge.CarOSNativeBridge
import cc.dicore.caros.bridge.HostEventEmitter
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.BydRawBridge
import cc.dicore.caros.shizuku.ShizukuPrivilegeClient
import cc.dicore.caros.shizuku.Uid2000PrivilegeEngine
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        Uid2000PrivilegeEngine.resetForTest()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        MediaNotificationService.resetDedupStateForTest()
    }

    @After
    fun tearDown() {
        Uid2000PrivilegeEngine.resetForTest()
        MediaNotificationService.resetDedupStateForTest()
    }

    /** 在 ShadowPackageManager 中注册可启动的汽水音乐变体包（可选附带 MediaBrowserService、静态 MEDIA_BUTTON Receiver 与搜索点歌 Activity）。 */
    @Suppress("DEPRECATION")
    private fun installMockLaunchableMusicPackage(
        context: Context,
        pkg: String,
        label: String,
        activityCls: String = "$pkg.MainActivity",
        browserServiceCls: String? = null,
        mediaButtonReceiverCls: String? = null,
        searchPlayActivityCls: String? = null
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
        val allActivities = mutableListOf(actInfo)
        var searchActInfo: ActivityInfo? = null
        if (!searchPlayActivityCls.isNullOrBlank()) {
            searchActInfo = ActivityInfo().apply {
                packageName = pkg
                name = searchPlayActivityCls
                applicationInfo = appInfo
                enabled = true
                exported = true
                nonLocalizedLabel = label
            }
            allActivities.add(searchActInfo)
        }
        val pkgInfo = PackageInfo().apply {
            packageName = pkg
            versionName = "2.9.0"
            applicationInfo = appInfo
            activities = allActivities.toTypedArray()
        }
        spm.installPackage(pkgInfo)
        val ri = ResolveInfo().apply {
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

        if (!browserServiceCls.isNullOrBlank()) {
            val sInfo = ServiceInfo().apply {
                packageName = pkg
                name = browserServiceCls
                applicationInfo = appInfo
                enabled = true
                exported = true
            }
            val sRi = ResolveInfo().apply { serviceInfo = sInfo }
            spm.addResolveInfoForIntent(
                Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(pkg),
                sRi
            )
        }

        if (!mediaButtonReceiverCls.isNullOrBlank()) {
            val rInfo = ActivityInfo().apply {
                packageName = pkg
                name = mediaButtonReceiverCls
                applicationInfo = appInfo
                enabled = true
                exported = true
            }
            val rRi = ResolveInfo().apply { activityInfo = rInfo }
            spm.addResolveInfoForIntent(
                Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg),
                rRi
            )
        }

        if (searchActInfo != null) {
            val searchRi = ResolveInfo().apply { activityInfo = searchActInfo }
            spm.addResolveInfoForIntent(
                Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg),
                searchRi
            )
        }
    }

    @Test
    fun testPureBackgroundLayer1MediaBrowserLayer2BroadcastAndSecondClickCancelZeroJump() {
        val context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(context)
        val customPkg = "cn.carclub.qishui_coexist"
        installMockLaunchableMusicPackage(
            context = context,
            pkg = customPkg,
            label = "汽水音乐车机共存版",
            browserServiceCls = "$customPkg.CarMediaBrowserService",
            mediaButtonReceiverCls = "$customPkg.MediaButtonReceiver"
        )

        assertEquals(customPkg, SodaMusicController.resolvePreferredMusicPackage(context))

        val actCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = actCtrl.get()
        while (shadowApp.nextStartedActivity != null) { /* 清空宿主自身启动记录 */ }
        Shadows.shadowOf(activity).clearNextStartedActivities()
        shadowApp.clearBroadcastIntents()

        var virtualNowMs = 10_000L
        SodaMusicController.clockMsProvider = { virtualNowMs }

        var pendingBrowserConnectedCb: ((MediaSession.Token) -> Unit)? = null
        var browserDisconnectedCount = 0
        MusicBrowserWakeHelper.browserBridgeOverrideForTest = object : MusicBrowserWakeHelper.BrowserSessionBridge {
            override fun connect(
                appCtx: Context,
                serviceComponent: ComponentName,
                onConnected: (MediaSession.Token) -> Unit,
                onFailedOrSuspended: () -> Unit
            ): () -> Unit {
                assertEquals(ComponentName(customPkg, "$customPkg.CarMediaBrowserService"), serviceComponent)
                pendingBrowserConnectedCb = onConnected
                return { browserDisconnectedCount++ }
            }
        }

        val session = MediaSession(context, "SodaBrowserColdStartSession")
        try {
            // 1. 首次点击桌面音乐卡片播放按钮（冷态）：立即发布过渡反馈（playing=false 不虚转黑胶）+ 第一层 MediaBrowser + 第二层显式广播，主屏 0 跳转
            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
            assertNull("桌面卡片点播放严禁在主屏启动任何第三方 Activity", shadowApp.nextStartedActivity)
            assertNull("前台 MainActivity 严禁产生任何前台跳转", Shadows.shadowOf(activity).nextStartedActivity)
            assertEquals("media_browser", SodaMusicController.lastWakeChannelForTest)
            assertTrue(SodaMusicController.hasPendingColdStartPlayForTest())

            val transitionJson = JSONObject(MediaNotificationService.latestMusicStateJson())
            assertEquals(SodaMusicController.TRANSITION_LOADING_TITLE, transitionJson.getString("title"))
            assertEquals("汽水音乐车机共存版", transitionJson.getString("artist"))
            assertEquals("正在后台静默唤醒 汽水音乐车机共存版…", transitionJson.getString("lyricCurr"))
            assertFalse("真正出声前严禁虚转黑胶", transitionJson.getBoolean("playing"))

            // 验证第二层显式 ComponentName + FLAG_INCLUDE_STOPPED_PACKAGES + FLAG_RECEIVER_FOREGROUND 广播已发出
            val mediaBtnBroadcasts = shadowApp.broadcastIntents.filter { it.action == Intent.ACTION_MEDIA_BUTTON }
            assertEquals(2, mediaBtnBroadcasts.size)
            assertEquals(ComponentName(customPkg, "$customPkg.MediaButtonReceiver"), mediaBtnBroadcasts[0].component)
            val expectedFlags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND
            assertEquals(expectedFlags, mediaBtnBroadcasts[0].flags and expectedFlags)
            @Suppress("DEPRECATION")
            val downEv = mediaBtnBroadcasts[0].getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
            assertEquals(KeyEvent.ACTION_DOWN, downEv?.action)
            assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, downEv?.keyCode)

            // 2. 在冷启动挂起期内再次点击 play_pause：必须立即取消挂起、断开 MediaBrowser 并恢复静默文案
            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
            assertFalse(SodaMusicController.hasPendingColdStartPlayForTest())
            assertEquals(1, browserDisconnectedCount)
            val cancelledJson = JSONObject(MediaNotificationService.latestMusicStateJson())
            assertEquals("等待播放音乐", cancelledJson.getString("title"))
            assertEquals("", cancelledJson.getString("lyricCurr"))
            assertFalse(cancelledJson.getBoolean("playing"))

            // 3. 再次点击播放并在 MediaBrowser.onConnected 回调后 0ms 自动触发 play()，开播成功后自动 disconnect() 防泄漏
            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
            assertNull(shadowApp.nextStartedActivity)
            var sessionPlayInvocations = 0
            var sessionPlaying = false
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

            virtualNowMs += 200L
            assertNotNull(pendingBrowserConnectedCb)
            pendingBrowserConnectedCb!!.invoke(session.sessionToken)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertEquals("MediaBrowser onConnected 必须 0 延迟触发 play()", 1, sessionPlayInvocations)
            assertFalse("进入 STATE_PLAYING 后必须清除待开播重试任务", SodaMusicController.hasPendingColdStartPlayForTest())
            assertEquals("开播成功后必须自动 disconnect() 释放 MediaBrowser 连接", 0, MusicBrowserWakeHelper.activeBrowserBindCountForTest)
            assertEquals(2, browserDisconnectedCount)
            assertNull("全程主屏 0 次 Activity 跳转", shadowApp.nextStartedActivity)

            val playingJson = JSONObject(MediaNotificationService.latestMusicStateJson())
            assertTrue(playingJson.getBoolean("playing"))
            assertEquals("兰亭序", playingJson.getString("title"))
            assertEquals("周杰伦", playingJson.getString("artist"))

            // 推进至 7.0s，确认 600..6500ms 后续阶梯已全部取消不重复触发
            virtualNowMs += 6_800L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(6_800))
            assertEquals(1, sessionPlayInvocations)
        } finally {
            session.release()
            actCtrl.pause().stop().destroy()
        }
    }

    @Test
    fun testZeroWindowStandardServiceWakeNeverUsesOffscreenDisplayOrAmStartAndPromptsManualOpen() {
        val context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(context)
        val mobileSodaPkg = "com.luna.music"
        // 模拟手机版汽水音乐：无 MediaBrowserService，含静态 MEDIA_BUTTON 广播接收器与标准主入口
        installMockLaunchableMusicPackage(
            context = context,
            pkg = mobileSodaPkg,
            label = "汽水音乐",
            activityCls = "com.luna.music.MainActivity",
            browserServiceCls = null,
            mediaButtonReceiverCls = "com.luna.music.MediaButtonReceiver",
            searchPlayActivityCls = "com.luna.music.SearchPlayActivity"
        )
        assertEquals(mobileSodaPkg, SodaMusicController.resolvePreferredMusicPackage(context))

        // 即便 Shizuku UID 2000 已授权在线，桌面音乐卡片点播放也严禁调用任何 am start --display 后台偷跑 Activity
        val executedShellCmds = mutableListOf<String>()
        ShizukuPrivilegeClient.syncWorkerForTest = true
        ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
            override fun isManagerInstalled(context: Context): Boolean = true
            override fun pingBinder(): Boolean = true
            override fun checkSelfPermission(): Int = PackageManager.PERMISSION_GRANTED
            override fun requestPermission(requestCode: Int) {}
            override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                executedShellCmds.add(cmd)
                return JSONObject()
                    .put("ok", true)
                    .put("exitCode", 0)
                    .put("output", "OK")
                    .put("channel", "Shizuku")
            }
        })

        val actCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = actCtrl.get()
        while (shadowApp.nextStartedActivity != null) { /* 清空宿主自身启动队列 */ }
        Shadows.shadowOf(activity).clearNextStartedActivities()
        shadowApp.clearBroadcastIntents()

        var virtualNowMs = 50_000L
        SodaMusicController.clockMsProvider = { virtualNowMs }

        try {
            // 1. 冷态点击桌面音乐卡片播放：仅允许发显式 ACTION_MEDIA_BUTTON 广播，严禁任何 UID 2000 am start 或主屏跳转
            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
            assertNull("桌面音乐卡片点播放严禁启动任何 Activity", shadowApp.nextStartedActivity)
            assertNull("前台 MainActivity 严禁发生跳转", Shadows.shadowOf(activity).nextStartedActivity)
            assertTrue("严禁通过 UID 2000 执行任何 am start 离屏偷拉命令", executedShellCmds.isEmpty())
            assertEquals("media_button_broadcast", SodaMusicController.lastWakeChannelForTest)

            val mediaBroadcasts = shadowApp.broadcastIntents.filter { it.action == Intent.ACTION_MEDIA_BUTTON }
            assertEquals("必须向静态媒体按键接收器发送 DOWN/UP 显式广播", 2, mediaBroadcasts.size)

            // 2. 若手机版音乐进程彻底未启动且不支持后台服务唤醒：2200ms 后仅温和 Toast 提示点击音乐封面打开一次音乐应用，绝不偷拉 Activity
            virtualNowMs += 2_300L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_300))

            assertNull("兜底提示后依然严禁后台偷拉任何 Activity", shadowApp.nextStartedActivity)
            assertNull(Shadows.shadowOf(activity).nextStartedActivity)
            assertTrue("全程 0 次 UID 2000 Shell 调用", executedShellCmds.isEmpty())
            assertEquals("service_wake_unavailable", SodaMusicController.lastWakeChannelForTest)
            assertFalse(SodaMusicController.hasPendingColdStartPlayForTest())
            assertEquals("等待播放音乐", JSONObject(MediaNotificationService.latestMusicStateJson()).getString("title"))
            assertEquals(
                SodaMusicController.COLD_START_MANUAL_OPEN_TIP,
                SodaMusicController.lastToastMessageForTest
            )

            // 3. 若广播唤醒了音乐后台服务并注册上线 MediaSession：自动触发 playFromSearch / play，全程 0 窗口焦点抢占
            val voiceRes = SodaMusicController.playMusicFromVoiceOrSearch(context, "晴天", "周杰伦", "search")
            assertTrue(voiceRes.optBoolean("ok"))
            assertNull(shadowApp.nextStartedActivity)
            assertTrue(executedShellCmds.isEmpty())

            var capturedSearchPhrase = ""
            var searchPlaying = false
            SodaMusicController.transportHookForTest = object : SodaMusicController.TransportTestHook {
                override val packageName: String = mobileSodaPkg
                override val isPlaying: Boolean get() = searchPlaying
                override fun play() {}
                override fun pause() {}
                override fun skipToNext() {}
                override fun skipToPrevious() {}
                override fun playFromSearch(query: String, extras: Bundle) {
                    capturedSearchPhrase = query
                    searchPlaying = true
                }
            }
            val searchSession = MediaSession(context, "SodaVoiceBroadcastWakeSession")
            try {
                searchSession.isActive = true
                virtualNowMs += 300L
                SodaMusicController.bindControllerFromTokenIfNeeded(context, mobileSodaPkg, searchSession.sessionToken)
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals("周杰伦 晴天", capturedSearchPhrase)
                assertFalse(SodaMusicController.hasPendingColdStartPlayForTest())
            } finally {
                searchSession.release()
            }

            // 4. 点击黑胶唱片封面或应用抽屉里的音乐图标：统一走标准全屏 getLaunchIntentForPackage + FLAG_ACTIVITY_NEW_TASK 启动，0 次 am start --display 0
            executedShellCmds.clear()
            Shadows.shadowOf(activity).clearNextStartedActivities()
            assertTrue(AppCatalogHelper.launchApp(context, null, mobileSodaPkg))
            assertTrue("点击音乐封面启动必须走干净标准 startActivity，严禁调 UID 2000 am start", executedShellCmds.isEmpty())
            val launchedIntent = Shadows.shadowOf(activity).nextStartedActivity
            assertNotNull("必须通过标准全屏 startActivity 在主屏启动音乐应用", launchedIntent)
            assertEquals(mobileSodaPkg, launchedIntent.component?.packageName)
            assertEquals(
                Intent.FLAG_ACTIVITY_NEW_TASK,
                launchedIntent.flags and Intent.FLAG_ACTIVITY_NEW_TASK
            )
        } finally {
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
