package cc.dicore.caros.overlay

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.MainActivity
import cc.dicore.caros.ffi.RustCoreBridge
import cc.dicore.caros.hardware.ScreenRotationCoordinator
import cc.dicore.caros.service.CarAccessibilityService
import cc.dicore.caros.service.MediaNotificationService
import cc.dicore.caros.service.SodaMusicController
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
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowSettings
import java.util.concurrent.TimeUnit

/**
 * L3 Android 宿主单元测试（v0.2.5 跨应用全局悬浮灵动返回胶囊与 15.6 寸旋转屏横竖屏智能联动专项）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "w1280dp-h720dp-land")
class GlobalCapsuleAndScreenRotationTest {

    @Before
    fun setUp() {
        val ctx = RuntimeEnvironment.getApplication()
        RustCoreBridge.initKernel(useMockSource = true, filesDir = ctx.filesDir.absolutePath)
        ShadowSettings.setCanDrawOverlays(true)
        CarAccessibilityService.resetStateForTest()
        ScreenRotationCoordinator.resetForTest()
        MediaNotificationService.resetDedupStateForTest()
    }

    @After
    fun tearDown() {
        ShadowSettings.setCanDrawOverlays(false)
        CarAccessibilityService.resetStateForTest()
        ScreenRotationCoordinator.resetForTest()
        MediaNotificationService.resetDedupStateForTest()
    }

    @Test
    fun testGlobalCapsuleLifecycleSummaryDragSnapSingleAndDoubleTap() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(app)

        // 1. 预设车速 72km/h D 挡与汽水音乐滚动歌词“故事的小黄花”
        RustCoreBridge.simApplyCommand("set", "speed", "72")
        RustCoreBridge.simApplyCommand("set", "gear", "D")
        MediaNotificationService.publishResolvedSnapshot(
            SodaMusicController.ResolvedMediaSnapshot(
                pkg = "com.luna.music",
                title = "晴天",
                artist = "周杰伦",
                lyricPrev = "",
                lyricCurr = "故事的小黄花",
                lyricNext = "",
                coverDataUrl = "",
                playing = true,
                positionMs = 15_000L
            )
        )

        val svcController = Robolectric.buildService(GlobalBarService::class.java).create()
        val service = svcController.get()
        val actController = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()

        try {
            // 2. MainActivity 在前台 (onResume) 时悬浮胶囊必须自动隐藏（0 遮挡桌面）
            service.onStartCommand(Intent(app, GlobalBarService::class.java).setAction(GlobalBarService.ACTION_HOST_FOREGROUND), 0, 1)
            assertFalse("MainActivity 处于前台时严禁显示全局悬浮胶囊", GlobalBarService.isCapsuleShowing())

            // 3. MainActivity 退至后台 (onStop，如切去全屏高德/汽水音乐) -> 自动挂载显示胶囊
            actController.pause().stop()
            service.onStartCommand(Intent(app, GlobalBarService::class.java).setAction(GlobalBarService.ACTION_HOST_BACKGROUND), 0, 2)
            assertTrue("切入后台且开启悬浮窗权限后必须显示全局返回胶囊", GlobalBarService.isCapsuleShowing())

            val capsule = GlobalBarService.activeCapsuleViewForTest()
            assertNotNull(capsule)
            assertEquals("迪核 | 72km/h D | 故事的小黄花", capsule!!.currentSummaryText())

            // 4. 拖拽手势测试：大幅横向拖动胶囊松手后自动吸附右边缘并持久化 KV，且绝不误判为单击回桌面
            while (shadowApp.nextStartedActivity != null) { /* 清空历史启动队列 */ }
            capsule.bindWindowGeometry(winX = 40, winY = 200, screenW = 1920, screenH = 1080)
            var fakeClock = 10_000L
            capsule.clockMsProvider = { fakeClock }

            dispatchRawTouch(capsule, MotionEvent.ACTION_DOWN, 50f, 210f)
            dispatchRawTouch(capsule, MotionEvent.ACTION_MOVE, 1650f, 240f)
            dispatchRawTouch(capsule, MotionEvent.ACTION_UP, 1650f, 240f)
            ShadowLooper.idleMainLooper(500, TimeUnit.MILLISECONDS)

            assertNull("拖拽移动松手后严禁误触发单击拉回桌面", shadowApp.nextStartedActivity)
            val snappedX = RustCoreBridge.getKv("overlay.capsule_x", "-1").toInt()
            assertTrue("靠近右侧松手后应自动吸附屏幕右边缘并持久化至 KV", snappedX > 1500)

            // 5. 双击胶囊快捷切换音乐播放/暂停
            var playPauseToggled = 0
            SodaMusicController.transportHookForTest = object : SodaMusicController.TransportTestHook {
                override val packageName: String = "com.luna.music"
                override val isPlaying: Boolean = true
                override fun play() { playPauseToggled++ }
                override fun pause() { playPauseToggled++ }
                override fun skipToNext() {}
                override fun skipToPrevious() {}
                override fun playFromSearch(query: String, extras: Bundle) {}
            }
            fakeClock += 1_000L
            dispatchRawTouch(capsule, MotionEvent.ACTION_DOWN, 1700f, 240f)
            dispatchRawTouch(capsule, MotionEvent.ACTION_UP, 1700f, 240f)
            fakeClock += 100L
            dispatchRawTouch(capsule, MotionEvent.ACTION_DOWN, 1700f, 240f)
            dispatchRawTouch(capsule, MotionEvent.ACTION_UP, 1700f, 240f)
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)
            assertEquals("双击胶囊必须触发音乐播放/暂停且不拉回桌面", 1, playPauseToggled)
            assertNull(shadowApp.nextStartedActivity)

            // 6. 单击胶囊 0 延迟拉回 MainActivity 并自动收起胶囊
            fakeClock += 1_000L
            dispatchRawTouch(capsule, MotionEvent.ACTION_DOWN, 1700f, 240f)
            dispatchRawTouch(capsule, MotionEvent.ACTION_UP, 1700f, 240f)
            ShadowLooper.idleMainLooper(300, TimeUnit.MILLISECONDS)

            val homeIntent = shadowApp.nextStartedActivity
            assertNotNull("单击胶囊必须立即拉回 MainActivity", homeIntent)
            assertEquals(MainActivity::class.java.name, homeIntent.component?.className)
            assertTrue(homeIntent.getBooleanExtra(CarAccessibilityService.EXTRA_FROM_HOME_INTERCEPT, false))
            assertFalse("拉回桌面后胶囊应立即自动隐藏", GlobalBarService.isCapsuleShowing())
        } finally {
            actController.destroy()
            service.onDestroy()
        }
    }

    @Test
    fun test156InchScreenRotationSteeringKeyAndPortraitAppAutoLinkage() {
        val app = RuntimeEnvironment.getApplication()
        val shadowPm = Shadows.shadowOf(app.packageManager)

        // 注册竖屏应用（手机版抖音）与横屏应用（车机高德）
        val portraitAct = ActivityInfo().apply {
            packageName = "com.ss.android.ugc.aweme"
            name = "com.ss.android.ugc.aweme.splash.SplashActivity"
            applicationInfo = ApplicationInfo().apply { packageName = "com.ss.android.ugc.aweme" }
            screenOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            enabled = true
            exported = true
        }
        shadowPm.installPackage(PackageInfo().apply {
            packageName = "com.ss.android.ugc.aweme"
            applicationInfo = portraitAct.applicationInfo
            activities = arrayOf(portraitAct)
        })

        val rotatedTargets = mutableListOf<Boolean>()
        ScreenRotationCoordinator.rotationHookForTest = { isPortrait -> rotatedTargets.add(isPortrait) }

        val accService = Robolectric.buildService(CarAccessibilityService::class.java).create().get()
        try {
            accService.onServiceConnected()
            var fakeClock = 5_000L
            CarAccessibilityService.clockMsProvider = { fakeClock }

            // 1. 出厂默认 keys.master_enabled="false"：连接无障碍服务后严禁挂载 FLAG_REQUEST_FILTER_KEY_EVENTS，所有按键直通原车系统
            assertEquals("false", RustCoreBridge.getKv("keys.master_enabled", "true"))
            assertFalse("默认关闭总开关时按键过滤激活位必须为 false", accService.isKeyEventFilterFlagActive)
            assertEquals(
                "默认关闭总开关时 serviceInfo.flags 严禁包含 FLAG_REQUEST_FILTER_KEY_EVENTS",
                0,
                accService.currentAppliedServiceInfoFlags() and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            )
            assertFalse(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 288)))
            assertFalse(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 288)))
            assertFalse(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 305)))
            assertFalse(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 305)))
            assertFalse(ScreenRotationCoordinator.isCurrentlyPortrait(app))

            // 2. 15 秒按键学习态动态按需挂载 FLAG_REQUEST_FILTER_KEY_EVENTS，捕获一次按键后立即自动卸下该 Flag
            CarAccessibilityService.setLearningActive(true)
            assertTrue(accService.isKeyEventFilterFlagActive)
            assertTrue(
                "进入 15 秒按键学习态时必须动态开启 FLAG_REQUEST_FILTER_KEY_EVENTS",
                (accService.currentAppliedServiceInfoFlags() and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0
            )
            assertTrue("学习态下首次 ACTION_DOWN 应成功捕获键码", accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 294)))
            assertFalse("捕获完成后且总开关关闭时必须立即卸下按键过滤 Flag", accService.isKeyEventFilterFlagActive)
            assertEquals(
                0,
                accService.currentAppliedServiceInfoFlags() and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            )

            // 3. 开启 keys.master_enabled="true"，但所有槽位均处于默认未绑定 ("none") 状态：
            //    动态挂载 FLAG_REQUEST_FILTER_KEY_EVENTS，且宋PLUS DM-i 的 288/305/304/311/294/300 在 ACTION_DOWN 与 ACTION_UP 均 100% return false 交回原车！
            RustCoreBridge.setKv("keys.master_enabled", "true")
            CarAccessibilityService.refreshKeyEventFilterPolicy()
            assertTrue(accService.isKeyEventFilterFlagActive)
            assertTrue(
                (accService.currentAppliedServiceInfoFlags() and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS) != 0
            )
            for (unboundCode in listOf(288, 305, 304, 311, 294, 300, 293)) {
                assertFalse(
                    "未绑定自定义动作时键码 [$unboundCode] ACTION_DOWN 必须立即 return false 原样放行给原车系统",
                    accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, unboundCode))
                )
                assertFalse(
                    "未绑定自定义动作时键码 [$unboundCode] ACTION_UP 必须立即 return false 原样放行给原车系统",
                    accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, unboundCode))
                )
            }
            assertFalse("未绑定 singleRotate 时严禁擅自翻转屏幕或吞掉 288/305 按键", ScreenRotationCoordinator.isCurrentlyPortrait(app))

            // 4. 显式将 singleRotate 绑定为 rotate_screen、singleRm (294) 绑定为 music_play_pause：
            //    已绑定的 288/305 (Rotate) 与 294 (Rm) 正常拦截执行；未绑定的 304 (原车语音) 与 311 (电话) 及硬排除音量键 291/292/24/25 依然 100% return false！
            RustCoreBridge.setKv(
                "keys.bindings",
                """{"singleRotate":"rotate_screen","singleRm":"music_play_pause","singleVoice":"none"}"""
            )
            assertTrue(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 288)))
            fakeClock += 80L
            assertTrue(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 288)))
            assertTrue("显式绑定 singleRotate=rotate_screen 后按宋PLUS 288 旋转键应切换为竖屏", ScreenRotationCoordinator.isCurrentlyPortrait(app))
            assertEquals("portrait", ScreenRotationCoordinator.lastExecutedOrientation)

            // 再次按下 305 旋转键回正横屏
            fakeClock += 200L
            assertTrue(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 305)))
            fakeClock += 80L
            assertTrue(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 305)))
            assertFalse("再次按方向盘旋转键应切回横屏", ScreenRotationCoordinator.isCurrentlyPortrait(app))
            assertEquals("landscape", ScreenRotationCoordinator.lastExecutedOrientation)

            assertTrue("已绑定的 294 (Rm 右侧 * 键) 应正常响应拦截", accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, 294)))
            assertTrue(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, 294)))
            for (stillNativeCode in listOf(304, 311, 291, 292, 24, 25, 26, 3, 4)) {
                assertFalse(
                    "未绑定的原车语音/电话键及硬排除系统键 [$stillNativeCode] 必须 100% return false 放行",
                    accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, stillNativeCode))
                )
                assertFalse(accService.onKeyEvent(KeyEvent(KeyEvent.ACTION_UP, stillNativeCode)))
            }

            // 关闭总开关后立即动态卸下 FLAG_REQUEST_FILTER_KEY_EVENTS
            RustCoreBridge.setKv("keys.master_enabled", "false")
            CarAccessibilityService.refreshKeyEventFilterPolicy()
            assertEquals(
                0,
                accService.currentAppliedServiceInfoFlags() and AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
            )

            // 2. 开启 ui.auto_rotate_portrait_apps=true：进入竖屏应用自动切竖屏，返回迪核桌面自动回正横屏
            RustCoreBridge.setKv("ui.auto_rotate_portrait_apps", "true")
            RustCoreBridge.setKv("ui.force_land", "true")

            @Suppress("DEPRECATION")
            val enterPortraitEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = "com.ss.android.ugc.aweme"
                className = "com.ss.android.ugc.aweme.splash.SplashActivity"
            }
            accService.onAccessibilityEvent(enterPortraitEvent)
            assertTrue("进入声明为 PORTRAIT 的第三方应用时应自动切竖屏", ScreenRotationCoordinator.isCurrentlyPortrait(app))

            @Suppress("DEPRECATION")
            val returnHomeEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                packageName = app.packageName
                className = MainActivity::class.java.name
            }
            accService.onAccessibilityEvent(returnHomeEvent)
            assertFalse("回到迪核 MainActivity 后应立即自动回正横屏", ScreenRotationCoordinator.isCurrentlyPortrait(app))
            assertEquals("landscape", ScreenRotationCoordinator.lastExecutedOrientation)

            // 3. [P1-ROT1] 画中画虚拟屏内嵌投射竖屏应用 com.autonavi.minimap 且 MainActivity 处于前台时，严禁误翻转 15.6 寸旋转屏！
            val minimapAct = ActivityInfo().apply {
                packageName = "com.autonavi.minimap"
                name = "com.autonavi.map.activity.NewMapActivity"
                applicationInfo = ApplicationInfo().apply { packageName = "com.autonavi.minimap" }
                screenOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                enabled = true
                exported = true
            }
            shadowPm.installPackage(PackageInfo().apply {
                packageName = "com.autonavi.minimap"
                applicationInfo = minimapAct.applicationInfo
                activities = arrayOf(minimapAct)
            })
            val mainCtrl = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
            try {
                assertTrue(MainActivity.isCurrentlyResumed())
                mainCtrl.get().layer0PipHost.openAppInPip("com.autonavi.minimap")
                assertTrue(MainActivity.isPackageEmbeddedInActivePip("com.autonavi.minimap"))
                rotatedTargets.clear()

                @Suppress("DEPRECATION")
                val pipEmbeddedWindowEvent = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED).apply {
                    packageName = "com.autonavi.minimap"
                    className = "com.autonavi.map.activity.NewMapActivity"
                }
                accService.onAccessibilityEvent(pipEmbeddedWindowEvent)
                assertFalse("画中画内嵌投射竖屏移动版高德时严禁将 15.6 寸主屏误翻转为竖屏", ScreenRotationCoordinator.isCurrentlyPortrait(app))
                assertTrue("画中画内嵌虚拟屏窗口事件不得触发任何物理旋转指令", rotatedTargets.isEmpty())
            } finally {
                mainCtrl.pause().stop().destroy()
            }
        } finally {
            accService.onDestroy()
        }
    }

    private fun dispatchRawTouch(view: FloatingCapsuleView, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(now, now, action, x, y, 0)
        view.onTouchEvent(ev)
        ev.recycle()
    }
}
