package cc.dicore.caros.bridge

import android.content.Context
import android.provider.Settings
import cc.dicore.caros.ffi.RustCoreBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * 车机系统属性（`SystemProperties`）、`ContentProvider` 与 `Settings` 命名空间受控查询委托器。
 *
 * 严格经过微内核 `car.provider` / `sys.control` 能力域校验后再访问 Android 系统接口。
 */
class SysProviderDelegate(
    private val context: Context,
    private val emitter: HostEventEmitter
) {

    /** 读取只读系统属性（需 `car.provider` 权限域）。 */
    fun getSystemProp(pluginId: String, key: String): String {
        val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId, "car.provider"))
        if (!chk.optBoolean("ok", false)) return chk.toString()
        val propKey = key.trim()
        val value = runCatching {
            val sp = Class.forName("android.os.SystemProperties")
            sp.getMethod("get", String::class.java).invoke(null, propKey) as? String
        }.getOrNull().orEmpty()
        return JSONObject().put("ok", true).put("key", propKey).put("value", value).toString()
    }

    /**
     * 受控查询车机 Provider 摘要（需 `car.provider` 权限域）。
     *
     * 风险与测试边界（详见 `docs/RISK_AND_TEST_BOUNDARIES.md` P3-3）：
     * v0.2.x 处于只读安全沙箱占位态，不向插件开放任意 `content://` URI 游标遍历，固定返回空行集并标注 `placeholder = true`。
     */
    fun queryProvider(reqId: String, pluginId: String, uri: String) {
        val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId, "car.provider"))
        if (!chk.optBoolean("ok", false)) {
            emitter.dispatchEventToJs("rpc.result", chk.put("reqId", reqId).toString())
            return
        }
        emitter.dispatchRpcResult(
            reqId,
            ok = true,
            data = JSONObject()
                .put("uri", uri)
                .put("rows", JSONArray())
                .put("placeholder", true)
        )
    }

    /**
     * 读取或校验系统 `Settings` 命名空间键值（读需 `car.provider`，写需 `sys.control`）。
     *
     * 风险与测试边界（详见 `docs/RISK_AND_TEST_BOUNDARIES.md` P3-3）：
     * - `op == "get"`：真实读取 `Settings.Global` / `Secure` / `System` 当前字符串值（忽略前端 `runtime.js` 传入的空串 `value`）；
     * - `op == "put"`：经 `sys.control` 权限域鉴权后执行只读沙箱占位回显（`persisted = false`, `placeholder = true`），不直接篡改车机系统设置表。
     */
    fun handleSysSetting(
        reqId: String,
        pluginId: String,
        op: String,
        ns: String,
        key: String,
        value: String?
    ) {
        val isPut = op.trim().equals("put", ignoreCase = true)
        val domain = if (isPut) "sys.control" else "car.provider"
        val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId, domain))
        if (!chk.optBoolean("ok", false)) {
            emitter.dispatchEventToJs("rpc.result", chk.put("reqId", reqId).toString())
            return
        }
        val k = key.trim()
        val cur = runCatching {
            when (ns.trim().lowercase()) {
                "global" -> Settings.Global.getString(context.contentResolver, k)
                "secure" -> Settings.Secure.getString(context.contentResolver, k)
                else -> Settings.System.getString(context.contentResolver, k)
            }
        }.getOrNull().orEmpty()
        val outData = if (isPut) {
            JSONObject()
                .put("key", k)
                .put("value", value ?: cur)
                .put("persisted", false)
                .put("placeholder", true)
        } else {
            JSONObject()
                .put("key", k)
                .put("value", cur)
                .put("placeholder", false)
        }
        emitter.dispatchRpcResult(
            reqId,
            ok = true,
            data = outData
        )
    }
}
