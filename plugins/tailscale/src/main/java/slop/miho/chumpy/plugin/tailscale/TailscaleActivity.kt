package slop.miho.chumpy.plugin.tailscale

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import slop.miho.chumpy.plugin.ui.ActionRow
import slop.miho.chumpy.plugin.ui.ActionTone
import slop.miho.chumpy.plugin.ui.ErrorGroup
import slop.miho.chumpy.plugin.ui.InfoChip
import slop.miho.chumpy.plugin.ui.PluginGroup
import slop.miho.chumpy.plugin.ui.PluginScreen
import slop.miho.chumpy.plugin.ui.PluginTheme
import slop.miho.chumpy.plugin.ui.StatusChip
import slop.miho.chumpy.plugin.ui.RoutesRow
import slop.miho.chumpy.plugin.ui.R as UiR

class TailscaleActivity : ComponentActivity() {
    private var holding = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PluginTheme { TailscaleScreen() } }
    }

    override fun onDestroy() {
        if (holding) TailscaleNode.release(forTunnel = false)
        super.onDestroy()
    }

    @Composable
    private fun TailscaleScreen() {
        val scope = rememberCoroutineScope()
        var status by remember { mutableStateOf(JSONObject()) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            while (true) {
                status = withContext(Dispatchers.IO) { TailscaleNode.status() }
                delay(1_000)
            }
        }

        fun run(block: () -> Unit) {
            busy = true
            error = null
            scope.launch {
                runCatching { withContext(Dispatchers.IO) { block() } }
                    .onFailure { error = it.message ?: it.toString() }
                busy = false
            }
        }

        val state = status.optString("state")
        val authUrl = status.optString("authUrl")
        val name = status.optString("name").substringBefore('.')
        val routes = remember { TailscaleNode.routes(this) }
        var sent by remember { mutableStateOf(routes.text) }
        val ips = status.optJSONArray("ips")?.let { array -> (0 until array.length()).map(array::getString) }.orEmpty()
        PluginScreen(
            title = stringResource(R.string.tailscale_title),
            chips = {
                StatusChip(
                    text = stringResource(
                        when (state) {
                            "Running" -> R.string.tailscale_running
                            "NeedsLogin" -> R.string.tailscale_needs_login
                            "Starting", "NoState" -> R.string.tailscale_starting
                            else -> R.string.tailscale_stopped
                        },
                    ),
                    ready = state == "Running",
                )
                if (state == "Running") {
                    if (name.isNotEmpty()) InfoChip(name)
                    ips.firstOrNull { '.' in it }?.let { InfoChip(it) }
                }
            },
        ) {
            val action: @Composable () -> Unit = {
                when {
                    authUrl.isNotEmpty() -> ActionRow(
                        title = stringResource(R.string.tailscale_open_login),
                        icon = UiR.drawable.ic_arrow_forward,
                        tone = ActionTone.ACCENT,
                        onClick = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) },
                    )
                    state == "Running" -> ActionRow(
                        title = stringResource(R.string.tailscale_logout),
                        icon = UiR.drawable.ic_power,
                        tone = ActionTone.DANGER,
                        busy = busy,
                        onClick = { run { TailscaleNode.logout() } },
                    )
                    state == "NeedsLogin" -> ActionRow(
                        title = stringResource(R.string.tailscale_login),
                        icon = UiR.drawable.ic_person,
                        tone = ActionTone.ACCENT,
                        busy = busy,
                        onClick = { run { TailscaleNode.login() } },
                    )
                    else -> ActionRow(
                        title = stringResource(R.string.tailscale_start),
                        icon = UiR.drawable.ic_power,
                        tone = ActionTone.ACCENT,
                        busy = busy,
                        onClick = {
                            run {
                                TailscaleNode.hold(this@TailscaleActivity, forTunnel = false)
                                holding = true
                            }
                        },
                    )
                }
            }
            PluginGroup(action)
            PluginGroup({
                RoutesRow(stringResource(R.string.tailscale_routes), sent) {
                    sent = it
                    routes.text = it
                }
            })
            error?.let { ErrorGroup(it) }
        }
    }
}
