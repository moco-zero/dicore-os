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
    fun testPureBackgroundLayer3OffscreenDisplayPlayVoiceSearchAndExplicitMainDisplayMigrate() {
        val context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(context)
        val mobileSodaPkg = "com.luna.music"
        // 模拟手机版汽水音乐：无 MediaBrowserService，含主入口与 MEDIA_PLAY_FROM_SEARCH 搜索点歌 Activity
        installMockLaunchableMusicPackage(
            context = context,
            pkg = mobileSodaPkg,
            label = "汽水音乐",
            activityCls = "com.luna.music.MainActivity",
            browserServiceCls = null,
            mediaButtonReceiverCls = null,
            searchPlayActivityCls = "com.luna.music.SearchPlayActivity"
        )
        assertEquals(mobileSodaPkg, SodaMusicController.resolvePreferredMusicPackage(context))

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
                    .put("output", "Starting: Intent")
                    .put("channel", "Shizuku")
            }
        })

        // 注入可验证 ID 的 64x64 离屏虚拟屏工厂（同时验证常驻复用不提前销毁）
        var offscreenReleaseCount = 0
        SodaBgAudioHost.displayFactoryForTest = { _, _ ->
            object : SodaBgAudioHost.ManagedBgDisplay {
                override val displayId: Int = 27
                override fun release() {
                    offscreenReleaseCount++
                }
            }
        }

        val actCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = actCtrl.get()
        while (shadowApp.nextStartedActivity != null) { /* 清空宿主自身启动队列 */ }
        Shadows.shadowOf(activity).clearNextStartedActivities()

        var virtualNowMs = 50_000L
        SodaMusicController.clockMsProvider = { virtualNowMs }

        val session = MediaSession(context, "SodaOffscreenColdStartSession")
        try {
            // 1. 冷态点击桌面音乐卡片播放：必须投射至 64x64 DiCoreBgAudioHost (--display 27)，主屏 0 次前台跳转、0 次拉回桌面闪屏
            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
            assertNull("离屏虚拟屏冷启动严禁在主屏启动任何 Activity", shadowApp.nextStartedActivity)
            assertNull("前台 MainActivity 严禁发生跳转", Shadows.shadowOf(activity).nextStartedActivity)
            assertEquals("uid2000_bg_display", SodaMusicController.lastWakeChannelForTest)
            assertEquals(27, SodaBgAudioHost.activeBackgroundDisplayId())
            assertEquals(1, SodaBgAudioHost.displayCreateCountForTest)
            assertTrue(SodaMusicController.isHostedOnBackgroundDisplay(mobileSodaPkg))

            val expectedBgPlayCmd =
                "appops set $mobileSodaPkg RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
                    "appops set $mobileSodaPkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true; " +
                    "am start --display 27 --activity-no-animation -n $mobileSodaPkg/$mobileSodaPkg.MainActivity"
            assertTrue(
                "必须通过 UID 2000 赋权后台运行并投射至离屏 --display 27",
                executedShellCmds.contains(expectedBgPlayCmd)
            )
            assertFalse(
                "严禁在主屏启动后再延迟 450ms 执行 am start 拉回迪核桌面",
                executedShellCmds.any { it.contains("cc.dicore.caros/.MainActivity") }
            )

            // 前 800ms 播放器尚在离屏 Activity.onCreate 初始化（跨过 600ms 首阶梯点，会话尚未上线）
            virtualNowMs += 800L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(800))

            // 800ms 时会话注册上线，但内部解码器首次 play() 尚未就绪；随后 1300ms 阶梯重试自动进入 STATE_PLAYING
            var playAttempts = 0
            var hookPlaying = false
            SodaMusicController.transportHookForTest = object : SodaMusicController.TransportTestHook {
                override val packageName: String = mobileSodaPkg
                override val isPlaying: Boolean get() = hookPlaying
                override fun play() {
                    playAttempts++
                    if (playAttempts >= 2) {
                        hookPlaying = true
                        val snap = SodaMusicController.buildSnapshotFromSources(
                            context = context,
                            pkg = mobileSodaPkg,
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

            SodaMusicController.bindControllerFromTokenIfNeeded(context, mobileSodaPkg, session.sessionToken)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(1, playAttempts)
            assertTrue(SodaMusicController.hasPendingColdStartPlayForTest())

            virtualNowMs += 600L // 推进跨过 1300ms 阶梯点
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600))
            assertEquals(2, playAttempts)
            assertFalse(SodaMusicController.hasPendingColdStartPlayForTest())
            assertTrue(JSONObject(MediaNotificationService.latestMusicStateJson()).getBoolean("playing"))
            assertEquals("播放期间离屏虚拟屏必须保持常驻复用，严禁提前释放触发 onDisplayRemoved 回迁主屏", 0, offscreenReleaseCount)

            // 3. 验证冷态 AI 语音搜索点歌 playMusicFromVoiceOrSearch：同样投射至离屏 --display 27，主屏 0 次 startActivity，会话上线自动触发 playFromSearch
            SodaMusicController.unregisterSessionListeners()
            SodaMusicController.transportHookForTest = null
            MediaNotificationService.publishResolvedSnapshot(
                SodaMusicController.ResolvedMediaSnapshot(
                    pkg = "",
                    title = "等待播放音乐",
                    artist = "汽水音乐",
                    lyricPrev = "",
                    lyricCurr = "",
                    lyricNext = "",
                    coverDataUrl = "",
                    playing = false,
                    positionMs = 0L
                )
            )
            executedShellCmds.clear()

            val voiceRes = SodaMusicController.playMusicFromVoiceOrSearch(context, "晴天", "周杰伦", "search")
            assertTrue(voiceRes.optBoolean("ok"))
            assertEquals("background_cold_start_search", voiceRes.optString("channel"))
            assertNull("AI 语音点歌严禁在主屏直接 startActivity(MEDIA_PLAY_FROM_SEARCH)", shadowApp.nextStartedActivity)
            assertNull(Shadows.shadowOf(activity).nextStartedActivity)
            assertEquals("离屏虚拟屏必须全局唯一常驻复用，不重复创建", 1, SodaBgAudioHost.displayCreateCountForTest)
            assertTrue(
                "AI 语音点歌必须将 MEDIA_PLAY_FROM_SEARCH 投射至离屏 --display 27",
                executedShellCmds.any {
                    it.contains("am start --display 27 --activity-no-animation -a android.media.action.MEDIA_PLAY_FROM_SEARCH -n $mobileSodaPkg/$mobileSodaPkg.SearchPlayActivity") &&
                        it.contains("--es query '周杰伦 晴天'")
                }
            )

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
            val searchSession = MediaSession(context, "SodaVoiceColdSearchSession")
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

            // 4. 用户主动点击黑胶唱片（调用 AppCatalogHelper.launchApp）：
            // 4a. UID 2000 就绪时：执行 am start --display 0 平滑迁回主屏 Display 0 并移出 bgHostedMusicPackages
            executedShellCmds.clear()
            assertTrue(SodaMusicController.isHostedOnBackgroundDisplay(mobileSodaPkg))
            assertTrue(AppCatalogHelper.launchApp(context, null, mobileSodaPkg))
            assertEquals(
                "am start --display 0 --activity-clear-top --activity-new-task -n $mobileSodaPkg/$mobileSodaPkg.MainActivity",
                executedShellCmds.last()
            )
            assertFalse("迁回主屏后必须移出 bgHostedMusicPackages", SodaMusicController.isHostedOnBackgroundDisplay(mobileSodaPkg))

            // 4b. 模拟离屏唤醒后 Shizuku 断开（无 UID 2000）再点击黑胶唱片：通过前台 MainActivity + launchDisplayId=0 + CLEAR_TOP 拉回主屏
            assertTrue(SodaBgAudioHost.launchPackageOnOffscreenDisplay(context, mobileSodaPkg))
            assertTrue(SodaMusicController.isHostedOnBackgroundDisplay(mobileSodaPkg))
            ShizukuPrivilegeClient.resetForTest()
            Shadows.shadowOf(activity).clearNextStartedActivities()

            assertTrue(AppCatalogHelper.launchApp(context, null, mobileSodaPkg))
            assertFalse(SodaMusicController.isHostedOnBackgroundDisplay(mobileSodaPkg))
            val startedForResult = Shadows.shadowOf(activity).nextStartedActivityForResult
            assertNotNull("无 UID 2000 时点击黑胶唱片必须优先由前台 MainActivity 拉起", startedForResult)
            assertEquals(mobileSodaPkg, startedForResult.intent.component?.packageName)
            val expectedClearFlags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            assertEquals(expectedClearFlags, startedForResult.intent.flags and expectedClearFlags)
            assertEquals(
                Display.DEFAULT_DISPLAY,
                startedForResult.options?.getInt("android.activity.launchDisplayId", -1)
            )
        } finally {
            session.release()
            actCtrl.pause().stop().destroy()
            assertEquals("宿主 MainActivity 最终销毁时必须释放 64x64 离屏虚拟屏", 1, offscreenReleaseCount)
        }
    }

    @Test
    fun testNoUid2000FallbackNeverJumpsDesktopAndAutoResumesOnShizukuGrant() {
        val context = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(context)
        val mobileSodaPkg = "com.luna.music"
        installMockLaunchableMusicPackage(
            context = context,
            pkg = mobileSodaPkg,
            label = "汽水音乐"
        )

        val actCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = actCtrl.get()
        while (shadowApp.nextStartedActivity != null) { /* 清空启动记录 */ }
        Shadows.shadowOf(activity).clearNextStartedActivities()

        var virtualNowMs = 90_000L
        SodaMusicController.clockMsProvider = { virtualNowMs }

        try {
            // 1. Shizuku 未启动且无 LocalADB：2200ms 后严禁回退 startActivity 跳走桌面，必须清除过渡态并温和提示授权 Shizuku
            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
            virtualNowMs += 2_300L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_300))

            assertNull("无 UID 2000 兜底严禁调用 startActivity 跳走桌面", shadowApp.nextStartedActivity)
            assertNull(Shadows.shadowOf(activity).nextStartedActivity)
            assertEquals("blocked_no_uid2000", SodaMusicController.lastWakeChannelForTest)
            assertFalse(SodaMusicController.hasPendingColdStartPlayForTest())
            assertEquals("等待播放音乐", JSONObject(MediaNotificationService.latestMusicStateJson()).getString("title"))
            assertEquals(
                "请先在系统设置点击“连接读取”授权 Shizuku，即可后台免跳转冷启动汽水音乐",
                SodaMusicController.lastToastMessageForTest
            )

            // 2. Shizuku 服务在线但尚未授权：2200ms 自动请求一次授权，用户点击允许后自动走第三层离屏虚拟屏后台续播
            var permissionRequestedCount = 0
            var shizukuGranted = false
            val executedCmds = mutableListOf<String>()
            ShizukuPrivilegeClient.syncWorkerForTest = true
            ShizukuPrivilegeClient.overrideBackendForTest(object : ShizukuPrivilegeClient.Backend {
                override fun isManagerInstalled(context: Context): Boolean = true
                override fun pingBinder(): Boolean = true
                override fun checkSelfPermission(): Int =
                    if (shizukuGranted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
                override fun requestPermission(requestCode: Int) {
                    permissionRequestedCount++
                }
                override fun execRemoteShell(cmd: String, timeoutMs: Int): JSONObject {
                    executedCmds.add(cmd)
                    return JSONObject().put("ok", true).put("exitCode", 0)
                }
            })
            SodaBgAudioHost.displayFactoryForTest = { _, _ ->
                object : SodaBgAudioHost.ManagedBgDisplay {
                    override val displayId: Int = 31
                    override fun release() {}
                }
            }

            assertTrue(SodaMusicController.sendTargetedMediaControl(context, "play_pause"))
            virtualNowMs += 2_300L
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2_300))

            assertEquals("awaiting_shizuku_auth", SodaMusicController.lastWakeChannelForTest)
            assertEquals(1, permissionRequestedCount)
            assertNull(shadowApp.nextStartedActivity)

            // 模拟用户在 Shizuku 弹窗点击「允许」：自动进入第三层离屏虚拟屏 --display 31 后台唤醒
            shizukuGranted = true
            ShizukuPrivilegeClient.simulatePermissionResultForTest(grantResult = PackageManager.PERMISSION_GRANTED)
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            assertNull("授权回调自动后台续播同样必须保持主屏 0 跳转", shadowApp.nextStartedActivity)
            assertEquals("uid2000_bg_display", SodaMusicController.lastWakeChannelForTest)
            assertTrue(
                executedCmds.any {
                    it.contains("am start --display 31 --activity-no-animation -n $mobileSodaPkg/$mobileSodaPkg.MainActivity")
                }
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
