package slop.miho.chumpy.plugin.tailscale

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Build
import org.json.JSONObject
import slop.miho.chumpy.plugin.PluginRoutes
import slop.miho.chumpy.plugin.tailscale.go.tsbridge.InterfaceSource
import slop.miho.chumpy.plugin.tailscale.go.tsbridge.Tsbridge
import java.io.File
import java.net.NetworkInterface

/** one node shared by the tunnel and the login screen, it stops once neither holds it */
object TailscaleNode {
    private var tunnel = false
    private var screen = false
    private var watching = false

    @Synchronized
    fun listenSocks(user: String, pass: String): Int = Tsbridge.listenSocks(user, pass).toInt()

    @Synchronized
    fun hold(context: Context, forTunnel: Boolean) {
        if (!watching) {
            Tsbridge.setInterfaceSource(AndroidInterfaces)
            watchDefaultRoute(context.applicationContext)
            watching = true
        }
        Tsbridge.start(File(context.filesDir, "tailscale").absolutePath, hostname())
        if (forTunnel) tunnel = true else screen = true
    }

    @Synchronized
    fun release(forTunnel: Boolean) {
        if (forTunnel) tunnel = false else screen = false
        if (!tunnel && !screen) Tsbridge.stop()
    }

    fun routes(context: Context) = PluginRoutes(context, listOf("100.64.0.0/10", "fd7a:115c:a1e0::/48", "domain:ts.net"))

    fun login() = Tsbridge.login()

    fun logout() = Tsbridge.logout()

    fun status(): JSONObject = JSONObject(Tsbridge.status())

    // inside chumpy's tunnel this is the vpn interface so tailscale rides the selected server
    private fun watchDefaultRoute(context: Context) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        connectivity.getLinkProperties(connectivity.activeNetwork)?.interfaceName?.let(Tsbridge::setDefaultRoute)
        connectivity.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                Tsbridge.setDefaultRoute(properties.interfaceName.orEmpty())
            }

            override fun onLost(network: Network) = Tsbridge.setDefaultRoute("")
        })
    }

    private fun hostname(): String =
        Build.MODEL.lowercase().replace(Regex("[^a-z0-9-]+"), "-").trim('-').ifEmpty { "android" }

    // go cannot read interfaces itself on android 11 and up
    private object AndroidInterfaces : InterfaceSource {
        override fun interfaces(): String = NetworkInterface.getNetworkInterfaces().toList().joinToString("\n") { ni ->
            var flags = 0
            if (ni.isUp) flags = flags or 1
            if (ni.isLoopback) flags = flags or 4
            if (ni.isPointToPoint) flags = flags or 8
            if (ni.supportsMulticast()) flags = flags or 16
            val addresses = ni.interfaceAddresses.joinToString(",") {
                "${it.address.hostAddress?.substringBefore('%')}/${it.networkPrefixLength}"
            }
            "${ni.name}\t${ni.index}\t${ni.mtu}\t$flags\t$addresses"
        }
    }
}
