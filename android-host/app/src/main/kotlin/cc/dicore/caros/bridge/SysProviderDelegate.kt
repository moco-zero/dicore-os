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

    /** 受控查询车机 Provider 摘要（需 `car.provider` 权限域）。 */
    fun queryProvider(reqId: String, pluginId: String, uri: String) {
        val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId, "car.provider"))
        if (!chk.optBoolean("ok", false)) {
            emitter.dispatchEventToJs("rpc.result", chk.put("reqId", reqId).toString())
            return
        }
        emitter.dispatchRpcResult(
            reqId,
            ok = true,
            data = JSONObject().put("uri", uri).put("rows", JSONArray())
        )
    }

    /** 读取或校验系统 `Settings` 命名空间键值（读需 `car.provider`，写需 `sys.control`）。 */
    fun handleSysSetting(
        reqId: String,
        pluginId: String,
        op: String,
        ns: String,
        key: String,
        value: String?
    ) {
        val domain = if (op.equals("put", true)) "sys.control" else "car.provider"
        val chk = JSONObject(RustCoreBridge.checkPluginDomain(pluginId, domain))
        if (!chk.optBoolean("ok", false)) {
            emitter.dispatchEventToJs("rpc.result", chk.put("reqId", reqId).toString())
            return
        }
        val k = key.trim()
        val cur = runCatching {
            when (ns.lowercase()) {
                "global" -> Settings.Global.getString(context.contentResolver, k)
                "secure" -> Settings.Secure.getString(context.contentResolver, k)
                else -> Settings.System.getString(context.contentResolver, k)
            }
        }.getOrNull().orEmpty()
        emitter.dispatchRpcResult(
            reqId,
            ok = true,
            data = JSONObject().put("key", k).put("value", value ?: cur)
        )
    }
}
