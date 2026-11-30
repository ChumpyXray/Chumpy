package slop.miho.chumpy.plugins

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import slop.miho.chumpy.data.PluginSetting
import slop.miho.chumpy.plugin.PluginContract
import java.security.MessageDigest

data class InstalledPlugin(
    val packageName: String,
    val label: String,
    /** signed with the same certificate as this chumpy build */
    val official: Boolean,
    val certSha256: String,
    /** carries all proxied traffic and the routes skip it */
    val exit: Boolean,
    /** the plugin's monochrome logo in its own resources, 0 when it has none */
    val glyph: Int,
    val service: ComponentName,
)

object Plugins {
    fun installed(context: Context): List<InstalledPlugin> {
        val pm = context.packageManager
        return pm.queryIntentServices(Intent(PluginContract.ACTION_PLUGIN), PackageManager.GET_META_DATA)
            .mapNotNull { it.serviceInfo }
            // a plugin service anyone could bind would hand its secrets to any app
            .filter { it.exported && it.permission == PluginContract.PERMISSION_HOST }
            .distinctBy { it.packageName }
            .mapNotNull { service -> runCatching { describe(context, service) }.getOrNull() }
            .sortedBy { it.label.lowercase() }
    }

    /** the plugins that may run now, each still signed by the certificate the user approved */
    fun runnable(context: Context, settings: List<PluginSetting>): List<Pair<PluginSetting, InstalledPlugin>> {
        val installed = installed(context).associateBy { it.packageName }
        return settings.filter { it.enabled }.mapNotNull { setting ->
            installed[setting.packageName]
                ?.takeIf { it.certSha256 == setting.certSha256 }
                ?.let { setting to it }
        }
    }

    fun settingsIntent(context: Context, packageName: String): Intent? =
        Intent(PluginContract.ACTION_SETTINGS).setPackage(packageName)
            .takeIf { context.packageManager.resolveActivity(it, 0) != null }

    private fun describe(context: Context, service: ServiceInfo): InstalledPlugin {
        val pm = context.packageManager
        val app = service.applicationInfo
        return InstalledPlugin(
            packageName = service.packageName,
            // the service names the plugin on its own, the app label may carry a suffix
            label = service.loadLabel(pm).toString(),
            official = pm.checkSignatures(context.packageName, service.packageName) == PackageManager.SIGNATURE_MATCH,
            certSha256 = certSha256(context, service.packageName),
            exit = service.metaData?.getBoolean(PluginContract.META_EXIT) == true,
            glyph = service.metaData?.getInt(PluginContract.META_ICON) ?: 0,
            service = ComponentName(service.packageName, service.name),
        )
    }

    @Suppress("DEPRECATION")
    private fun certSha256(context: Context, packageName: String): String {
        val pm = context.packageManager
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                .signingInfo?.apkContentsSigners
        } else {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
        }.orEmpty()
        require(signatures.isNotEmpty()) { "$packageName is not signed" }
        val digest = MessageDigest.getInstance("SHA-256")
        return signatures
            .map { signature -> digest.digest(signature.toByteArray()).joinToString(":") { "%02X".format(it) } }
            .sorted()
            .joinToString(",")
    }
}
