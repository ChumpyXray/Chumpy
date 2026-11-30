package slop.miho.chumpy.plugin.warp

import org.json.JSONArray
import org.json.JSONObject
import slop.miho.chumpy.plugin.ChumpyPluginService
import slop.miho.chumpy.plugin.PluginContract
import slop.miho.chumpy.plugin.PluginRoutes
import slop.miho.chumpy.plugin.PluginStatus

class WarpService : ChumpyPluginService() {
    override fun status(): PluginStatus = WarpStore.load(this)
        ?.let { PluginStatus(ready = true, summary = getString(R.string.warp_status_ready)) }
        ?: PluginStatus(ready = false, summary = getString(R.string.warp_status_missing))

    override fun outbound(): JSONObject {
        val account = WarpStore.load(this) ?: throw IllegalStateException("WARP is not registered")
        val addresses = JSONArray().put("${account.addressV4}/32")
        if (account.addressV6.isNotEmpty()) addresses.put("${account.addressV6}/128")
        val peer = JSONObject()
            .put("publicKey", account.peerPublicKey)
            .put("endpoint", account.endpoint)
            .put("keepAlive", 0)
        val settings = JSONObject()
            .put("secretKey", account.privateKey)
            .put("address", addresses)
            .put("peers", JSONArray().put(peer))
            .put("mtu", 1280)
            .put("reserved", JSONArray(account.reserved))
        return JSONObject()
            .put(PluginContract.KEY_OUTBOUND, JSONObject().put("protocol", "wireguard").put("settings", settings))
            .put(PluginContract.KEY_ROUTES, PluginRoutes(this).toJson())
    }
}
