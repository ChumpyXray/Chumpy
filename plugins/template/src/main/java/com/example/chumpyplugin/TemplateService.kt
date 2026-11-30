package com.example.chumpyplugin

import org.json.JSONArray
import org.json.JSONObject
import slop.miho.chumpy.plugin.ChumpyPluginService
import slop.miho.chumpy.plugin.PluginContract
import slop.miho.chumpy.plugin.PluginRoutes
import slop.miho.chumpy.plugin.PluginStatus

class TemplateService : ChumpyPluginService() {
    // chumpy only accepts socks on loopback or wireguard, and dials wireguard through the user's server
    override fun outbound(): JSONObject {
        val server = JSONObject()
            .put("address", "127.0.0.1")
            .put("port", PROXY_PORT)
        return JSONObject()
            .put(
                PluginContract.KEY_OUTBOUND,
                JSONObject()
                    .put("protocol", "socks")
                    .put("settings", JSONObject().put("servers", JSONArray().put(server))),
            )
            .put(PluginContract.KEY_ROUTES, routes().toJson())
    }

    // runs once chumpy's tunnel is up so anything opened here goes through the user's server
    override fun onTunnelUp() {}

    override fun status(): PluginStatus = PluginStatus(ready = true, summary = getString(R.string.status_ready))

    private fun routes() = PluginRoutes(this, listOf("domain:example.com"))

    private companion object {
        const val PROXY_PORT = 1080
    }
}
