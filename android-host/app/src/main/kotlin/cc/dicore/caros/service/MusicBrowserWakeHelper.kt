package cc.dicore.caros.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.browse.MediaBrowser
import android.media.session.MediaSession
import android.os.Handler
import android.os.Looper
import android.service.media.MediaBrowserService
import android.view.KeyEvent

/**
 * 车载音乐纯后台零跳转唤醒第一层与第二层辅助器：
 * 1. **第一层（`MediaBrowser` 标准后台服务绑定）**：探测目标音乐包声明的 [MediaBrowserService.SERVICE_INTERFACE]，
 *    在主线程通过系统 `bindService` 静默建立连接（0 界面切换），连接成功后回调 `sessionToken` 并在开播成功或 `8s` 有界超时后自动 `disconnect()` 释放；
 * 2. **第二层（显式 `ComponentName` 定向 `ACTION_MEDIA_BUTTON` 唤醒广播）**：枚举目标包静态注册的媒体按键接收器，
 *    附加 `FLAG_INCLUDE_STOPPED_PACKAGES or FLAG_RECEIVER_FOREGROUND` 发送显式 `DOWN/UP` 按键广播穿透 Android 10 隐式广播冻结。
 */
internal object MusicBrowserWakeHelper {

    /** `MediaBrowser` 后台连接有界最长存活时间（毫秒，到期自动 `disconnect()` 防 ServiceConnection 泄漏）。 */
    const val BROWSER_CONNECT_TIMEOUT_MS: Long = 8_000L

    /** 可注入的底层 `MediaBrowser` 连接桥（生产走系统 `android.media.browse.MediaBrowser`，L3 单测可注入会话桩）。 */
    internal interface BrowserSessionBridge {
        fun connect(
            appCtx: Context,
            serviceComponent: ComponentName,
            onConnected: (MediaSession.Token) -> Unit,
            onFailedOrSuspended: () -> Unit
        ): () -> Unit
    }

    private object RealBrowserSessionBridge : BrowserSessionBridge {
        override fun connect(
            appCtx: Context,
            serviceComponent: ComponentName,
            onConnected: (MediaSession.Token) -> Unit,
            onFailedOrSuspended: () -> Unit
        ): () -> Unit {
            var browserRef: MediaBrowser? = null
            val callback = object : MediaBrowser.ConnectionCallback() {
                override fun onConnected() {
                    val token = runCatching { browserRef?.sessionToken }.getOrNull()
                    if (token != null) {
                        onConnected(token)
                    } else {
                        onFailedOrSuspended()
                    }
                }

                override fun onConnectionFailed() {
                    onFailedOrSuspended()
                }

                override fun onConnectionSuspended() {
                    onFailedOrSuspended()
                }
            }
            val browser = MediaBrowser(appCtx, serviceComponent, callback, null)
            browserRef = browser
            browser.connect()
            return {
                runCatching { browser.disconnect() }
            }
        }
    }

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    internal var browserBridgeOverrideForTest: BrowserSessionBridge? = null

    private var activeDisconnector: (() -> Unit)? = null
    private var timeoutRunnable: Runnable? = null

    @Volatile
    internal var activeBrowserBindCountForTest: Int = 0
        private set

    /**
     * 检索目标音乐应用包在清单中声明的 [MediaBrowserService] 组件名（未声明时返回 `null`）。
     */
    fun findMediaBrowserServiceComponent(pm: PackageManager?, targetPkg: String): ComponentName? {
        val cleanPkg = targetPkg.trim()
        if (pm == null || cleanPkg.isEmpty()) return null
        val probe = Intent(MediaBrowserService.SERVICE_INTERFACE).setPackage(cleanPkg)
        val services = runCatching { pm.queryIntentServices(probe, 0) }.getOrNull().orEmpty()
        for (ri in services) {
            val si = ri.serviceInfo ?: continue
            val pkg = si.packageName?.trim().orEmpty()
            val cls = si.name?.trim().orEmpty()
            if (pkg.isNotEmpty() && cls.isNotEmpty()) {
                return ComponentName(pkg, cls)
            }
        }
        return null
    }

    /**
     * 在主线程创建 [MediaBrowser] 并执行 `connect()` 纯后台绑定音乐播放服务，连接成功后回传 [MediaSession.Token]。
     */
    fun connectAndWakeViaMediaBrowser(
        context: Context,
        serviceComponent: ComponentName,
        onTokenConnected: (MediaSession.Token) -> Unit
    ): Boolean {
        val appCtx = context.applicationContext ?: context
        disconnectActiveBrowser()

        val startConnect = Runnable {
            disconnectActiveBrowser()
            val bridge = browserBridgeOverrideForTest ?: RealBrowserSessionBridge
            var connectionToken = Any()
            val timeoutTask = Runnable {
                disconnectIfMatchingToken(connectionToken)
            }
            val disconnector = try {
                synchronized(lock) {
                    timeoutRunnable = timeoutTask
                    activeBrowserBindCountForTest++
                }
                mainHandler.postDelayed(timeoutTask, BROWSER_CONNECT_TIMEOUT_MS)
                bridge.connect(
                    appCtx = appCtx,
                    serviceComponent = serviceComponent,
                    onConnected = { sessionToken ->
                        onTokenConnected(sessionToken)
                    },
                    onFailedOrSuspended = {
                        disconnectIfMatchingToken(connectionToken)
                    }
                )
            } catch (_: Throwable) {
                mainHandler.removeCallbacks(timeoutTask)
                synchronized(lock) {
                    if (timeoutRunnable === timeoutTask) timeoutRunnable = null
                    activeBrowserBindCountForTest = (activeBrowserBindCountForTest - 1).coerceAtLeast(0)
                }
                null
            }
            if (disconnector != null) {
                synchronized(lock) {
                    // 若连接回调已在同步 connect 期间主动触发了 disconnectActiveBrowser，则立即断开当前句柄
                    if (timeoutRunnable === timeoutTask) {
                        activeDisconnector = disconnector
                    } else {
                        runCatching { disconnector.invoke() }
                    }
                }
            } else {
                connectionToken = Unit
            }
        }

        if (Looper.myLooper() == Looper.getMainLooper()) {
            startConnect.run()
        } else {
            mainHandler.post(startConnect)
        }
        return true
    }

    private fun disconnectIfMatchingToken(@Suppress("UNUSED_PARAMETER") token: Any) {
        disconnectActiveBrowser()
    }

    /**
     * 立即断开并释放当前活跃的 [MediaBrowser] 连接（开播成功、8s 超时、用户取消或宿主销毁时调用）。
     */
    fun disconnectActiveBrowser() {
        val oldDisconnector: (() -> Unit)?
        val oldTimeout: Runnable?
        synchronized(lock) {
            oldDisconnector = activeDisconnector
            oldTimeout = timeoutRunnable
            if (activeDisconnector != null || timeoutRunnable != null) {
                activeBrowserBindCountForTest = 0
            }
            activeDisconnector = null
            timeoutRunnable = null
        }
        if (oldTimeout != null) {
            mainHandler.removeCallbacks(oldTimeout)
        }
        if (oldDisconnector != null) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                runCatching { oldDisconnector.invoke() }
            } else {
                mainHandler.post { runCatching { oldDisconnector.invoke() } }
            }
        }
    }

    /**
     * 第二层纯后台唤醒：枚举目标包静态注册的 `ACTION_MEDIA_BUTTON` 广播接收器，
     * 显式指定 [ComponentName] 并附加 `FLAG_INCLUDE_STOPPED_PACKAGES or FLAG_RECEIVER_FOREGROUND` 发送 `DOWN/UP` 按键事件。
     *
     * @return 成功发送的目标接收器数量（无静态接收器时退化为包名定向广播并返回 `1`）。
     */
    fun sendExplicitMediaButtonBroadcast(context: Context, targetPkg: String, keyCode: Int): Int {
        val cleanPkg = targetPkg.trim()
        if (cleanPkg.isEmpty()) return 0
        val pm = context.packageManager
        val flags = Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND
        val explicitComponents = LinkedHashSet<ComponentName>()

        if (pm != null) {
            val probe = Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(cleanPkg)
            val receivers = runCatching { pm.queryBroadcastReceivers(probe, 0) }.getOrNull().orEmpty()
            for (ri in receivers) {
                val ai = ri.activityInfo ?: continue
                val rPkg = ai.packageName?.trim().orEmpty()
                val rCls = ai.name?.trim().orEmpty()
                if (rPkg.isNotEmpty() && rCls.isNotEmpty()) {
                    explicitComponents.add(ComponentName(rPkg, rCls))
                }
            }
        }

        if (explicitComponents.isNotEmpty()) {
            var sent = 0
            for (comp in explicitComponents) {
                val ok = runCatching {
                    val down = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                        component = comp
                        addFlags(flags)
                        putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
                    }
                    val up = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                        component = comp
                        addFlags(flags)
                        putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_UP, keyCode))
                    }
                    context.sendBroadcast(down)
                    context.sendBroadcast(up)
                    true
                }.getOrDefault(false)
                if (ok) sent++
            }
            return sent
        }

        return runCatching {
            val down = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                setPackage(cleanPkg)
                addFlags(flags)
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            }
            val up = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                setPackage(cleanPkg)
                addFlags(flags)
                putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(KeyEvent.ACTION_UP, keyCode))
            }
            context.sendBroadcast(down)
            context.sendBroadcast(up)
            1
        }.getOrDefault(0)
    }

    internal fun resetForTest() {
        disconnectActiveBrowser()
        browserBridgeOverrideForTest = null
        activeBrowserBindCountForTest = 0
    }
}
