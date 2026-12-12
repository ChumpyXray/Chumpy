package slop.miho.chumpy.plugins

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import org.json.JSONObject
import slop.miho.chumpy.plugin.IChumpyPlugin
import slop.miho.chumpy.plugin.PluginContract
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** what a plugin says about itself, [ready] false means chumpy skips it until it is set up */
data class PluginState(val ready: Boolean, val summary: String)

/** blocking binder plumbing shared by the tunnel and the plugins screen, keep it off the main thread */
internal object PluginCalls {
    /** [onLost] runs when a plugin that was connected dies later, its state went with it */
    fun connect(
        context: Context,
        plugin: InstalledPlugin,
        onLost: (() -> Unit)? = null,
    ): Pair<ServiceConnection, IChumpyPlugin> {
        val ready = CompletableFuture<IChumpyPlugin>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                ready.complete(IChumpyPlugin.Stub.asInterface(binder))
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (!ready.completeExceptionally(IllegalStateException("plugin died"))) onLost?.invoke()
            }

            override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)

            override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
        }
        val intent = Intent(PluginContract.ACTION_PLUGIN).setComponent(plugin.service)
        if (!context.bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            runCatching { context.unbindService(connection) }
            throw IllegalStateException("plugin refused the binding")
        }
        return try {
            connection to ready.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            runCatching { context.unbindService(connection) }
            throw e
        }
    }

    // a hung plugin must not hold the tunnel start hostage
    fun <T> call(block: () -> T): T =
        CompletableFuture.supplyAsync(block).get(TIMEOUT_SECONDS, TimeUnit.SECONDS)

    fun status(context: Context, plugin: InstalledPlugin): PluginState? = runCatching {
        val (connection, service) = connect(context, plugin)
        try {
            val json = JSONObject(call { service.status() })
            PluginState(json.optBoolean(PluginContract.KEY_READY, true), json.optString(PluginContract.KEY_SUMMARY))
        } finally {
            context.unbindService(connection)
        }
    }.getOrNull()

    private const val TIMEOUT_SECONDS = 8L
}
