package cc.dicore.caros.ui

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * L3 Android 宿主组件单元测试：地图空洞触摸穿透几何矩阵与模态弹窗防误触锁死测试。
 *
 * 严格覆盖《DiCore 架构与测试总纲 v1.0》第三章 L3 要求：
 * 1. 点击位于 `mapHoleRectPx` 空洞内部且 `mapPassThrough == true` -> 必须穿透（`dispatchTouchEvent` 返回 `false`）；
 * 2. 点击位于顶栏、底栏空调 Dock、右侧音乐卡与车况胎压卡 -> 必须由 Layer 1 UI 层消费（返回 `true`）；
 * 3. 当打开设置弹窗或应用抽屉（`mapPassThrough == false`）时点击原地图空洞中心 -> **严禁穿透**（返回 `true`）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TouchPassThroughHostTest {

    @Test
    fun testMapHolePassThroughGeometricMatrixAndModalLock() {
        val context: Context = RuntimeEnvironment.getApplication()
        val controller = TouchPassThroughController()
        val host = TransparentUiHost(context, controller)

        // 模拟比亚迪 1920x1080 横屏车机分辨率下的三栏布局（顶栏 48px，底栏 68px，左侧 56% 宽度为 1075px）
        controller.updateMapHoleRect(left = 0, top = 48, right = 1075, bottom = 1012)
        assertTrue("初始无弹窗时 mapPassThrough 必须开启", controller.mapPassThrough)

        // 1. 点击地图镂空区内部（x=450, y=520）-> 必须穿透给底层 Layer 0 高德地图（dispatchTouchEvent 返回 false）
        val mapCenterTap = obtainTapEvent(x = 450f, y = 520f)
        assertFalse(
            "地图空洞内部点击必须返回 false 以穿透至底层画中画地图",
            host.dispatchTouchEvent(mapCenterTap)
        )
        mapCenterTap.recycle()

        // 2. 点击顶栏状态区（x=450, y=20）、底部空调 Dock（x=450, y=1050）、右侧音乐/车况卡片区（x=1400, y=400）-> 必须拦截消费
        val uiPoints = listOf(
            450f to 20f,    // 顶部灵动状态栏
            450f to 1050f,  // 底部常驻空调 Dock
            1400f to 300f,  // 右侧媒体歌词卡
            1400f to 780f,  // 右侧车况四轮胎压卡
            1075f to 520f   // 镂空矩形右边界外侧首像素
        )
        for ((px, py) in uiPoints) {
            val uiTap = obtainTapEvent(px, py)
            assertTrue(
                "桌面 UI 区域 ($px, $py) 点击必须由 Layer 1 消费，严禁穿透地图",
                host.dispatchTouchEvent(uiTap)
            )
            uiTap.recycle()
        }

        // 3. 打开桌面设置面板弹窗 -> mapPassThrough 必须立即置为 false，点击原地图中心严禁穿透
        host.cardsView.setSettingsModalVisible(true)
        assertFalse("设置弹窗开启后 mapPassThrough 必须立即锁死为 false", controller.mapPassThrough)

        val blockedMapTap = obtainTapEvent(x = 450f, y = 520f)
        assertTrue(
            "设置弹窗打开期间点击原地图区域严禁穿透（必须返回 true 拦截）",
            host.dispatchTouchEvent(blockedMapTap)
        )
        blockedMapTap.recycle()

        // 4. 关闭设置面板后但应用抽屉仍打开时，依旧保持防穿透锁死；全部关闭后立即恢复穿透
        controller.setModalOpen(DesktopGlassCardsView.MODAL_TAG_APP_DRAWER, true)
        host.cardsView.setSettingsModalVisible(false)
        assertFalse("应用抽屉仍开启时严禁提前恢复地图穿透", controller.mapPassThrough)

        controller.setModalOpen(DesktopGlassCardsView.MODAL_TAG_APP_DRAWER, false)
        assertTrue("所有模态层关闭后应自动恢复地图穿透", controller.mapPassThrough)

        val resumedMapTap = obtainTapEvent(x = 450f, y = 520f)
        assertFalse(
            "所有弹窗关闭后地图空洞点击应恢复穿透",
            host.dispatchTouchEvent(resumedMapTap)
        )
        resumedMapTap.recycle()
    }

    @Test
    fun testIncrementalKernelEventUpdatesCardsCleanly() {
        val context: Context = RuntimeEnvironment.getApplication()
        val host = TransparentUiHost(context)

        val sampleEventJson = """
            {
              "ok": true,
              "data": {
                "state_diff": {
                  "speed_kmh": 58.6,
                  "gear": "Drive",
                  "soc_percent": 82.4,
                  "ev_range_km": 410,
                  "tire_pressure": {
                    "front_left_kpa": 245,
                    "front_right_kpa": 245,
                    "rear_left_kpa": 248,
                    "rear_right_kpa": 248
                  },
                  "media": {
                    "title": "🚗 夜曲",
                    "artist": "周杰伦",
                    "current_lyric": "为您弹奏肖邦的夜曲",
                    "playing": true
                  }
                },
                "actions": [],
                "standby_suspended": false
              }
            }
        """.trimIndent()

        host.applyKernelEventJson(sampleEventJson)
        assertTrue(host.cardsView.telemetryCardText.text.toString().contains("58.6 km/h"))
        assertTrue(host.cardsView.telemetryCardText.text.toString().contains("左前245"))
        assertTrue(host.cardsView.mediaCardText.text.toString().contains("🚗 夜曲 - 周杰伦"))
        assertEquals(
            "DiCore 迪核桌面  |  挡位: Drive  |  Rust 微内核在线",
            host.cardsView.topStatusText.text.toString()
        )
    }

    private fun obtainTapEvent(x: Float, y: Float): MotionEvent {
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
    }
}
