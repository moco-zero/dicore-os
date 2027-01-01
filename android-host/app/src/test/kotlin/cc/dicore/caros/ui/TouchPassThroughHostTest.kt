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
 * L3 Android 宿主组件单元测试：双层 WebView `#pip-hole` CSS 转物理像素、触摸空洞穿透矩阵与模态防穿透锁测试。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class TouchPassThroughHostTest {

    @Test
    fun testCssToPhysicalMapHoleRectAndModalLockOnDashboardWebView() {
        val context: Context = RuntimeEnvironment.getApplication()
        val controller = TouchPassThroughController()
        var mapDisplaying = true
        val webView = CarDashboardWebView(
            context = context,
            touchController = controller,
            isMapDisplayingProvider = { mapDisplaying }
        )

        // 1. 模拟前端 runtime.js syncMapHole() 上报 CSS 坐标并按 density=2.0 转换为物理像素
        val holePx = controller.updateMapHoleRectFromCss(
            leftCss = 10f,
            topCss = 28f,
            rightCss = 540f,
            bottomCss = 506f,
            density = 2.0f
        )
        assertEquals(HoleRect(left = 20, top = 56, right = 1080, bottom = 1012), holePx)
        assertTrue("初始无弹窗时 mapPassThrough 必须开启", controller.mapPassThrough)

        // 2. 点击地图镂空区内部（x=450, y=520）且画中画正在展示地图 -> 必须返回 false 穿透给底层 Layer 0
        val mapCenterTap = obtainTapEvent(x = 450f, y = 520f)
        assertFalse(
            "地图空洞内部点击在展示地图态下必须返回 false 零延迟穿透",
            webView.onTouchEvent(mapCenterTap)
        )
        mapCenterTap.recycle()

        // 3. 当底层画中画未激活（isDisplayingMap == false）时，不穿透，保留给前端 #pip-hole 占位提示点击
        mapDisplaying = false
        val placeholderTap = obtainTapEvent(x = 450f, y = 520f)
        assertFalse(
            "画中画未展示地图时 shouldPassThroughToMap 必须为 false",
            controller.shouldPassThroughToMap(placeholderTap.x, placeholderTap.y, isMapDisplaying = false)
        )
        placeholderTap.recycle()
        mapDisplaying = true

        // 4. 前端打开设置面板或弹窗调用 setMapPassThrough(false) -> 必须立即锁死穿透！
        controller.setBasePassThrough(false)
        assertFalse("模态弹窗打开后 mapPassThrough 必须立即锁死为 false", controller.mapPassThrough)
        assertFalse(
            "设置弹窗打开期间点击原地图区域严禁穿透",
            controller.shouldPassThroughToMap(450f, 520f, isMapDisplaying = true)
        )

        // 5. 关闭前端弹窗但独立 StudioWindow 仍处于打开状态时，依旧锁死防穿透；全部关闭后恢复穿透
        controller.setModalOpen(StudioWindow.MODAL_TAG_STUDIO, true)
        controller.setBasePassThrough(true)
        assertFalse("StudioWindow 仍打开时严禁提前恢复地图穿透", controller.mapPassThrough)

        controller.setModalOpen(StudioWindow.MODAL_TAG_STUDIO, false)
        assertTrue("所有模态层关闭后应自动恢复地图穿透", controller.mapPassThrough)

        val resumedTap = obtainTapEvent(x = 450f, y = 520f)
        assertFalse(
            "所有弹窗关闭后地图空洞点击应恢复穿透",
            webView.onTouchEvent(resumedTap)
        )
        resumedTap.recycle()
    }

    private fun obtainTapEvent(x: Float, y: Float): MotionEvent {
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0)
    }
}

