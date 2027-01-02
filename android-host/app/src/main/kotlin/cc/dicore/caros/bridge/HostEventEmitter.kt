package cc.dicore.caros.bridge

import org.json.JSONObject

/**
 * 宿主双层容器向桥接委托层（`CarOSNative` / `Studio` / 后台广播）暴露的统一 UI 与 JS 事件出口接口。
 */
interface HostEventEmitter {

    /** 向顶层桌面 WebView 推送 `window.__carosEvent(type, payload)` 全局事件。 */
    fun dispatchEventToJs(type: String, payloadJson: String)

    /** 向顶层桌面 WebView 回传 `rpc.result` 异步 RPC 结果信封。 */
    fun dispatchRpcResult(
        reqId: String,
        ok: Boolean,
        data: Any? = null,
        error: String? = null
    ) {
        val obj = JSONObject().apply {
            put("reqId", reqId)
            put("ok", ok)
            if (data != null) put("data", data)
            if (!error.isNullOrBlank()) put("error", error)
        }
        dispatchEventToJs("rpc.result", obj.toString())
    }

    /** 在主线程弹出短时系统 Toast 提示。 */
    fun showToast(message: String)

    /** 接收前端 `#pip-hole` CSS 逻辑像素并同步定位底层 Layer 0 `PipDisplayHost` 物理像素矩形。 */
    fun updateMapHoleCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float)

    /** 接收画中画悬浮操作按钮（如右上角「全屏 ↗」）CSS 逻辑像素，确保点击按钮时不穿透至底层地图（默认空实现兼容单测替身）。 */
    fun updatePipActionButtonCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}

    /** 接收画中画第二悬浮操作按钮（如左下角「🗺️ 选择高德/地图」）CSS 逻辑像素，确保点击时不穿透至底层地图（默认空实现兼容单测替身）。 */
    fun updatePipSecondaryActionButtonCss(leftCss: Float, topCss: Float, rightCss: Float, bottomCss: Float) {}

    /** 更新顶层透明 WebView 地图镂空触摸穿透锁（模态弹窗开启时置为 `false` 锁死穿透）。 */
    fun updateMapPassThrough(enabled: Boolean)

    /** 切换沉浸式系统虚拟导航栏隐藏状态。 */
    fun updateImmersiveNavHidden(hidden: Boolean)

    /** 执行系统级导航或横竖屏策略刷新动作（`"back"|"home"|"recents"|"orientation"`）。 */
    fun performSystemNav(action: String)

    /** 呼出独立受信的插件工作室窗口（`StudioWindow`）。 */
    fun openStudioWindow()

    /** 将当前桌面激活的主题调色板同步推送至插件工作室窗口。 */
    fun syncStudioTheme(themeJson: String)

    /** 重启桌面宿主进程。 */
    fun rebootHostApp()

    /** 真车车控指令成功下发后的高频轮询唤醒钩子（默认空实现以保持既有单测替身 100% 兼容）。 */
    fun onVehicleControlDispatched() {}

    /** 查询宿主当前是否处于前台活跃遥测派发期（`onStop` 进入后台或 STR 待机后返回 `false`，阻断后台延迟补采样继续注入 WebView）。 */
    fun isTelemetryDispatchActive(): Boolean = true
}
