package slop.miho.chumpy.plugin.tailscale

import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import slop.miho.chumpy.plugin.ChumpyPluginService
import slop.miho.chumpy.plugin.PluginContract
import slop.miho.chumpy.plugin.PluginStatus
import java.security.SecureRandom

class TailscaleService : ChumpyPluginService() {
    // loopback is open to every app so the proxy needs fresh credentials each session
    override fun outbound(): JSONObject {
        val user = secret()
        val pass = secret()
        val port = TailscaleNode.listenSocks(user, pass)
        val server = JSONObject()
            .put("address", "127.0.0.1")
            .put("port", port)
            .put("users", JSONArray().put(JSONObject().put("user", user).put("pass", pass)))
        return JSONObject()
            .put(
                PluginContract.KEY_OUTBOUND,
                JSONObject()
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("servers", JSONArray().put(server))),
            )
            .put(PluginContract.KEY_DNS, "tcp://100.100.100.100")
            .put(PluginContract.KEY_ROUTES, TailscaleNode.routes(this).toJson())
    }

    override fun status(): PluginStatus {
        val node = TailscaleNode.status()
        return when (node.optString("state")) {
            "Running" -> PluginStatus(
                ready = true,
                summary = getString(R.string.tailscale_status_running, node.optString("name").substringBefore('.')),
            )
            "NeedsLogin" -> PluginStatus(ready = false, summary = getString(R.string.tailscale_status_login))
            else -> PluginStatus(ready = true)
        }
    }

    override fun onTunnelUp() = TailscaleNode.hold(this, forTunnel = true)

    // true keeps onUnbind coming after a rebind or the node would outlive the next tunnel
    override fun onUnbind(intent: Intent): Boolean {
        TailscaleNode.release(forTunnel = true)
        return true
    }

    override fun onDestroy() {
        TailscaleNode.release(forTunnel = true)
        super.onDestroy()
    }

    private fun secret(): String =
        ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
}
