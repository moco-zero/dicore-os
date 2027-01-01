package cc.dicore.caros.service

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import cc.dicore.caros.ffi.RustCoreBridge

/**
 * 比亚迪方向盘实体自定义按键（如模式键、全景影像键、语音键）无障碍捕获与重映射服务。
 *
 * 仅监听硬件按键事件并通过 [RustCoreBridge] 交由微内核权限网关处理，绝不抓取屏幕敏感隐私内容。
 */
class CarAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 无需消费窗口文本事件，保持零额外内存与 CPU 开销
    }

    override fun onInterrupt() {
        // 无障碍连接中断时无需额外清理
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val keyEvent = event ?: return false
        if (keyEvent.action == KeyEvent.ACTION_DOWN) {
            // 示例：捕获车机自定义媒体/全景辅助按键（KEYCODE_CAMERA / KEYCODE_MEDIA_NEXT）上报微内核记录
            if (keyEvent.keyCode == KeyEvent.KEYCODE_CAMERA) {
                val cmdJson = """{"plugin_id":"cc.dicore.dock.climate","command":{"WriteBydFeature":{"feature_code":537001985,"target_value":1}}}"""
                RustCoreBridge.executePluginCommand(cmdJson)
                return true
            }
        }
        return super.onKeyEvent(event)
    }
}
