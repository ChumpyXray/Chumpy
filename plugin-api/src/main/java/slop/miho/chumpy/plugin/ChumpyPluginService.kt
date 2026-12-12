package slop.miho.chumpy.plugin

import android.app.Service
import android.content.Intent
import android.os.IBinder
import org.json.JSONObject

data class PluginStatus(val ready: Boolean, val summary: String = "")

abstract class ChumpyPluginService : Service() {
    /** an xray outbound without a tag and an optional dns server, see [PluginContract] */
    protected abstract fun outbound(): JSONObject

    /** called once chumpy's tunnel is up so the plugin's own sockets ride it */
    protected open fun onTunnelUp() {}

    /** whether the plugin can run now and one short line chumpy shows under its name */
    protected open fun status(): PluginStatus = PluginStatus(ready = true)

    private val binder = object : IChumpyPlugin.Stub() {
        override fun apiVersion(): Int = PluginContract.API_VERSION

        override fun outbound(): String {
            enforceHost()
            return this@ChumpyPluginService.outbound().toString()
        }

        override fun start() {
            enforceHost()
            onTunnelUp()
        }

        override fun status(): String {
            enforceHost()
            val status = this@ChumpyPluginService.status()
            return JSONObject()
                .put(PluginContract.KEY_READY, status.ready)
                .put(PluginContract.KEY_SUMMARY, status.summary)
                .toString()
        }
    }

    override fun onBind(intent: Intent): IBinder = binder

    // the manifest permission guards binding and this guards a leaked binder
    private fun enforceHost() = enforceCallingPermission(PluginContract.PERMISSION_HOST, null)
}
