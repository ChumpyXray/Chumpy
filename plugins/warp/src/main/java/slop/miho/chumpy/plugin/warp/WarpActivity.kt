package slop.miho.chumpy.plugin.warp

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slop.miho.chumpy.plugin.ui.ActionRow
import slop.miho.chumpy.plugin.ui.ActionTone
import slop.miho.chumpy.plugin.ui.ErrorGroup
import slop.miho.chumpy.plugin.ui.InfoChip
import slop.miho.chumpy.plugin.ui.PluginGroup
import slop.miho.chumpy.plugin.ui.PluginScreen
import slop.miho.chumpy.plugin.ui.PluginTheme
import slop.miho.chumpy.plugin.ui.StatusChip
import slop.miho.chumpy.plugin.ui.RoutesRow
import slop.miho.chumpy.plugin.PluginRoutes
import java.io.IOException
import slop.miho.chumpy.plugin.ui.R as UiR

class WarpActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { PluginTheme { WarpScreen() } }
    }

    @Composable
    private fun WarpScreen() {
        val scope = rememberCoroutineScope()
        var account by remember { mutableStateOf(WarpStore.load(this)) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }

        fun run(block: suspend () -> Unit) {
            busy = true
            error = null
            scope.launch {
                runCatching { block() }.onFailure { error = it.message ?: it.toString() }
                busy = false
            }
        }

        val registered = account
        val routes = remember { PluginRoutes(this) }
        var skip by remember { mutableStateOf(routes.text) }
        PluginScreen(
            title = stringResource(R.string.warp_title),
            chips = {
                StatusChip(
                    text = stringResource(if (registered != null) R.string.warp_registered else R.string.warp_not_registered),
                    ready = registered != null,
                )
                registered?.let { InfoChip(it.addressV4) }
            },
        ) {
            if (registered == null) {
                PluginGroup(
                    {
                        ActionRow(
                            title = stringResource(R.string.warp_register),
                            supporting = stringResource(R.string.warp_register_hint),
                            icon = UiR.drawable.ic_check,
                            tone = ActionTone.ACCENT,
                            busy = busy,
                            onClick = {
                                run {
                                    val created = withContext(Dispatchers.IO) {
                                        try {
                                            WarpApi.register()
                                        } catch (e: IOException) {
                                            throw IOException(getString(R.string.warp_unreachable, e.message.orEmpty()), e)
                                        }
                                    }
                                    WarpStore.save(this@WarpActivity, created)
                                    account = created
                                }
                            },
                        )
                    },
                    {
                        ActionRow(
                            title = stringResource(R.string.warp_terms_link),
                            icon = UiR.drawable.ic_arrow_forward,
                            onClick = { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TERMS_URL))) },
                        )
                    },
                )
            } else {
                PluginGroup({
                    RoutesRow(stringResource(R.string.warp_skip), skip) {
                        skip = it
                        routes.text = it
                    }
                })
                PluginGroup(
                    {
                        ActionRow(
                            title = stringResource(R.string.warp_reset),
                            icon = UiR.drawable.ic_delete,
                            tone = ActionTone.DANGER,
                            busy = busy,
                            onClick = {
                                run {
                                    // the local copy goes even when cloudflare is unreachable
                                    withContext(Dispatchers.IO) { runCatching { WarpApi.delete(registered) } }
                                    WarpStore.clear(this@WarpActivity)
                                    account = null
                                }
                            },
                        )
                    },
                )
            }
            error?.let { ErrorGroup(it) }
        }
    }

    private companion object {
        const val TERMS_URL = "https://www.cloudflare.com/application/terms/"
    }
}
