package slop.miho.chumpy.plugins

import android.content.Context
import android.content.ServiceConnection
import slop.miho.chumpy.core.XrayCore
import slop.miho.chumpy.data.PluginSetting
import slop.miho.chumpy.plugin.IChumpyPlugin
import slop.miho.chumpy.plugin.PluginContract
import slop.miho.chumpy.xray.PluginOutbound
import slop.miho.chumpy.xray.PluginMerge

/** holds the tunnel's plugin bindings, every call blocks so keep it off the main thread */
internal class PluginBinder(private val context: Context, private val onLost: () -> Unit) {
    private val bound = mutableListOf<Pair<ServiceConnection, IChumpyPlugin>>()

    val packages = mutableListOf<String>()

    fun bind(settings: List<PluginSetting>): List<PluginOutbound> {
        unbind()
        var exitTaken = false
        return Plugins.runnable(context, settings).mapIndexedNotNull { index, (_, plugin) ->
            if (plugin.exit && exitTaken) {
                XrayCore.recordWarning("Plugin ${plugin.packageName} skipped: another exit plugin is on")
                return@mapIndexedNotNull null
            }
            val (connection, service) = try {
                PluginCalls.connect(context, plugin, onLost)
            } catch (e: Exception) {
                XrayCore.recordWarning("Plugin ${plugin.packageName} skipped", e)
                return@mapIndexedNotNull null
            }
            try {
                require(service.apiVersion() == PluginContract.API_VERSION) { "unsupported plugin api" }
                PluginMerge.accept(PluginCalls.call { service.outbound() }, index, plugin.exit).also {
                    bound += connection to service
                    packages += plugin.packageName
                    exitTaken = exitTaken || plugin.exit
                }
            } catch (e: Exception) {
                runCatching { context.unbindService(connection) }
                XrayCore.recordWarning("Plugin ${plugin.packageName} skipped", e)
                null
            }
        }
    }

    fun start() {
        bound.forEach { (_, service) ->
            runCatching { PluginCalls.call { service.start() } }
                .onFailure { XrayCore.recordWarning("Plugin start failed", it as? Exception) }
        }
    }

    fun unbind() {
        bound.forEach { (connection, _) -> runCatching { context.unbindService(connection) } }
        bound.clear()
        packages.clear()
    }
}
