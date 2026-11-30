package slop.miho.chumpy.plugin

object PluginContract {
    const val API_VERSION = 1

    const val ACTION_PLUGIN = "slop.miho.chumpy.PLUGIN"
    const val ACTION_SETTINGS = "slop.miho.chumpy.PLUGIN_SETTINGS"

    // signature level and held only by chumpy so no other app can bind a plugin
    const val PERMISSION_HOST = "slop.miho.chumpy.permission.HOST"

    // a white monochrome logo chumpy tints with its theme like its own tiles
    const val META_ICON = "slop.miho.chumpy.plugin.ICON"

    // true makes the plugin the final hop for all proxied traffic and its KEY_ROUTES skip it
    const val META_EXIT = "slop.miho.chumpy.plugin.EXIT"

    const val KEY_OUTBOUND = "outbound"
    const val KEY_DNS = "dns"
    const val KEY_ROUTES = "routes"

    const val KEY_READY = "ready"
    const val KEY_SUMMARY = "summary"
}
