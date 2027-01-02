package cc.dicore.caros.ui

import android.content.Context
import android.net.Uri
import android.webkit.WebSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/**
 * L3 Android 宿主组件单元测试（v0.2.3 WebView HTTPS 虚拟域隔离与 `StudioWindow` 按需懒加载/空闲回收专项）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class VirtualAssetAndStudioLifecycleTest {

    @Test
    fun testVirtualAssetLoaderServesApkAssetsAndBlocksFileAndPathTraversalWith403() {
        val context: Context = RuntimeEnvironment.getApplication()

        // 1. 正常读取虚拟安全域桌面首页 index.html、主题数据、样式、图标与壁纸
        val indexResp = VirtualAssetLoader.interceptDashboardRequest(
            context,
            Uri.parse("https://appassets.androidplatform.net/assets/dashboard/index.html")
        )
        assertNotNull(indexResp)
        assertEquals(200, indexResp!!.statusCode)
        assertEquals("text/html", indexResp.mimeType)
        assertEquals("public, max-age=3600", indexResp.responseHeaders["Cache-Control"])
        val indexHtml = indexResp.data.bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertTrue(indexHtml.contains("<title>DiCore / 迪核 CarOS</title>"))

        // 验证 index.html 中 ../themes/*、../icons/*、runtime.js 相对路径解析后的虚拟域请求 100% 正常命中
        val themeJsResp = VirtualAssetLoader.interceptDashboardRequest(
            context,
            Uri.parse("https://appassets.androidplatform.net/assets/themes/themes_data.js")
        )
        assertEquals(200, themeJsResp?.statusCode)
        assertEquals("text/javascript", themeJsResp?.mimeType)

        val runtimeJsResp = VirtualAssetLoader.interceptDashboardRequest(
            context,
            Uri.parse("https://appassets.androidplatform.net/assets/dashboard/runtime.js")
        )
        assertEquals(200, runtimeJsResp?.statusCode)
        val runtimeJs = runtimeJsResp!!.data.bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertTrue("前端必须捕获桥接后立即删除全局 window.CarOSNative", runtimeJs.contains("delete window.CarOSNative"))

        val studioCssResp = VirtualAssetLoader.interceptStudioOfflineRequest(
            context,
            Uri.parse("https://appassets.androidplatform.net/assets/dashboard/studio.css")
        )
        assertEquals(200, studioCssResp.statusCode)
        assertEquals("text/css", studioCssResp.mimeType)

        val iconResp = VirtualAssetLoader.interceptDashboardRequest(
            context,
            Uri.parse("https://appassets.androidplatform.net/assets/icons/bar_home.png")
        )
        assertEquals(200, iconResp?.statusCode)
        assertEquals("image/png", iconResp?.mimeType)

        val wpResp = VirtualAssetLoader.interceptDashboardRequest(
            context,
            Uri.parse("https://appassets.androidplatform.net/assets/themes/wp_5.jpg")
        )
        assertEquals(200, wpResp?.statusCode)
        assertEquals("image/jpeg", wpResp?.mimeType)

        // 2. 任何 file://、content://、.. 路径穿越、URL 编码穿越或反斜杠穿越必须硬返回 403 Forbidden
        val forbiddenUrls = listOf(
            "file:///android_asset/dashboard/index.html",
            "file:///data/data/cc.dicore.caros/files/core_config.json",
            "content://com.android.providers.downloads/all_downloads/1",
            "https://appassets.androidplatform.net/assets/../AndroidManifest.xml",
            "https://appassets.androidplatform.net/assets/dashboard/../../secret.json",
            "https://appassets.androidplatform.net/assets/dashboard/%2e%2e/secret.json",
            "https://appassets.androidplatform.net/assets/dashboard\\..\\secret.json",
            "https://appassets.androidplatform.net/private/core_config.json",
            "http://appassets.androidplatform.net/assets/dashboard/index.html"
        )
        for (badUrl in forbiddenUrls) {
            val blocked = VirtualAssetLoader.interceptDashboardUrl(context, badUrl)
            assertNotNull("违规地址必须被拦截: $badUrl", blocked)
            assertEquals("违规地址必须返回 403: $badUrl", 403, blocked!!.statusCode)
        }

        // 3. 桌面允许外部专辑封面返回 null，而 StudioWindow 离线沙箱对任何外部域名一律硬返回 403
        val externalCover = Uri.parse("https://y.gtimg.cn/music/photo_new/album.jpg")
        assertNull(VirtualAssetLoader.interceptDashboardRequest(context, externalCover))
        assertEquals(403, VirtualAssetLoader.interceptStudioOfflineRequest(context, externalCover).statusCode)

        // 4. CarDashboardWebView 已彻底禁用 file / content 本地访问、多窗口弹窗与明文混合内容
        val dashboardWebView = CarDashboardWebView(context)
        assertEquals(
            "https://appassets.androidplatform.net/assets/dashboard/index.html",
            CarDashboardWebView.DASHBOARD_ASSET_URL
        )
        assertFalse(dashboardWebView.settings.allowFileAccess)
        assertFalse(dashboardWebView.settings.allowContentAccess)
        assertFalse(dashboardWebView.settings.javaScriptCanOpenWindowsAutomatically)
        assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, dashboardWebView.settings.mixedContentMode)
    }

    @Test
    fun testCarDashboardWebViewLocksTopLevelAndIframeNavigationAgainstEscape() {
        val context: Context = RuntimeEnvironment.getApplication()

        // 1. 仅允许顶层主框架导航至唯一桌面首页 dashboard/index.html（含同页 hash/query）
        assertFalse(
            CarDashboardWebView.shouldBlockNavigation(
                Uri.parse("https://appassets.androidplatform.net/assets/dashboard/index.html"),
                isForMainFrame = true
            )
        )
        assertFalse(
            CarDashboardWebView.shouldBlockNavigation(
                Uri.parse("https://appassets.androidplatform.net/assets/dashboard/index.html#settings"),
                isForMainFrame = true
            )
        )
        assertFalse(
            CarDashboardWebView.shouldBlockNavigationUrl(
                "https://appassets.androidplatform.net/assets/dashboard/index.html"
            )
        )

        // 2. 任何子框架（iframe）导航以及任何跳往外网、studio.html、intent://、javascript:、file:// 的顶层外跳必须 100% 拦截
        assertTrue(
            "子框架 iframe 即使指向 index.html 也必须被硬拦截",
            CarDashboardWebView.shouldBlockNavigation(
                Uri.parse("https://appassets.androidplatform.net/assets/dashboard/index.html"),
                isForMainFrame = false
            )
        )
        val maliciousNavTargets = listOf(
            "https://evil.attacker.example/steal_bridge",
            "http://192.168.1.1/router",
            "https://appassets.androidplatform.net/assets/dashboard/studio.html",
            "https://user@appassets.androidplatform.net/assets/dashboard/index.html",
            "intent://scan/#Intent;scheme=zxing;package=com.google.zxing.client.android;end",
            "javascript:window.CarOS&&alert(1)",
            "data:text/html,<script>alert(1)</script>",
            "file:///data/data/cc.dicore.caros/files/core_config.json",
            "content://com.android.contacts/contacts",
            "tel:10086",
            "mailto:test@example.com",
            "about:blank"
        )
        for (target in maliciousNavTargets) {
            assertTrue(
                "顶层非法外跳必须返回 true 阻断: $target",
                CarDashboardWebView.shouldBlockNavigation(Uri.parse(target), isForMainFrame = true)
            )
            assertTrue(
                "旧版字符串导航回调同样必须阻断: $target",
                CarDashboardWebView.shouldBlockNavigationUrl(target)
            )
        }

        // 3. shouldInterceptRequest 纵深防御：主框架或 iframe 请求非 index.html 地址时直接硬返回 403
        val blockedMainFrameExternal = VirtualAssetLoader.interceptDashboardRequest(
            context = context,
            uri = Uri.parse("https://evil.attacker.example/phish.html"),
            isMainFrame = true
        )
        assertEquals(403, blockedMainFrameExternal?.statusCode)

        val blockedMainFrameStudio = VirtualAssetLoader.interceptDashboardRequest(
            context = context,
            uri = Uri.parse("https://appassets.androidplatform.net/assets/dashboard/studio.html"),
            isMainFrame = true
        )
        assertEquals(403, blockedMainFrameStudio?.statusCode)

        val blockedIframeHeader = VirtualAssetLoader.interceptDashboardRequest(
            context = context,
            uri = Uri.parse("https://evil.attacker.example/embed.html"),
            isMainFrame = false,
            requestHeaders = mapOf("Sec-Fetch-Dest" to "iframe")
        )
        assertEquals(403, blockedIframeHeader?.statusCode)
    }

    @Test
    fun testStudioWindowLazyWebViewAllocationIdleReclaimAndReleaseResources() {
        val context: Context = RuntimeEnvironment.getApplication()
        val touchController = TouchPassThroughController()
        val studio = StudioWindow(
            context = context,
            touchController = touchController,
            networkDelegateProvider = { null },
            hotReloadInvoker = { _, cb -> cb("""{"ok":true}""") }
        )

        // 1. 冷启动构造与主题同步期间绝不提前创建第二个 WebView
        assertFalse("冷启动构造期不得创建 Studio WebView", studio.hasAllocatedWebView())
        studio.updateThemeJson("""{"id":5,"name":"极夜深空","dark":true}""")
        assertFalse("仅同步主题不得触发 Studio WebView 实例化", studio.hasAllocatedWebView())
        assertEquals(StudioWindow.DARK_PRELOAD_BG_COLOR, studio.lastPreloadedWebViewBgColor)

        // 2. 首次呼出 showStudio() 时按需创建并挂载 WebView
        studio.showStudio()
        assertTrue("呼出 StudioWindow 后必须已完成 WebView 按需分配", studio.hasAllocatedWebView())
        assertTrue(studio.isVisibleWindow())

        // 3. 关闭 hideStudio() 后经过 2 分钟空闲窗口自动销毁回收 WebView
        studio.hideStudio()
        assertFalse(studio.isVisibleWindow())
        ShadowLooper.idleMainLooper(StudioWindow.IDLE_RECLAIM_DELAY_MS + 100L, TimeUnit.MILLISECONDS)
        assertFalse("关闭满 2 分钟空闲后必须自动销毁 Studio WebView 归还内存", studio.hasAllocatedWebView())

        // 4. 再次呼出可重新按需创建，验证 sendToStudioJs 强制通过 JSON.parse(JSONObject.quote(...)) 安全隔离防止跨 WebView 代码拼接注入
        studio.showStudio()
        assertTrue(studio.hasAllocatedWebView())
        val injectedPayload = """{"msg":"});window.__STUDIO_PWNED=1;//"}"""
        studio.sendToStudioJs("tok_inject", injectedPayload)
        val evaluated = org.robolectric.Shadows.shadowOf(studio.peekStudioWebViewForTest()!!).lastEvaluatedJavascript.orEmpty()
        assertTrue(
            "sendToStudioJs 必须通过 JSON.parse + JSONObject.quote 转义传入，严禁裸拼 JSON 字面量，实际: $evaluated",
            evaluated.contains("JSON.parse(${org.json.JSONObject.quote(injectedPayload)})")
        )
        studio.releaseResources()
        assertFalse("releaseResources() 后必须立即彻底销毁 Studio WebView", studio.hasAllocatedWebView())
    }
}
