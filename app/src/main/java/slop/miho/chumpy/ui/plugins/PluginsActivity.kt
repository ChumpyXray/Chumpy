package slop.miho.chumpy.ui.plugins

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import slop.miho.chumpy.R
import slop.miho.chumpy.data.ConnectionStore
import slop.miho.chumpy.data.PluginSetting
import slop.miho.chumpy.data.SettingsStore
import slop.miho.chumpy.plugins.InstalledPlugin
import slop.miho.chumpy.plugins.PluginCalls
import slop.miho.chumpy.plugins.PluginState
import slop.miho.chumpy.plugins.Plugins
import slop.miho.chumpy.ui.components.ControllerActivity
import slop.miho.chumpy.ui.components.InfoChip
import slop.miho.chumpy.ui.components.PreferenceEditor
import slop.miho.chumpy.ui.components.SettingsGroup
import slop.miho.chumpy.ui.components.SquareIconButton
import slop.miho.chumpy.ui.theme.ChumpyTheme

class PluginsActivity : ControllerActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val ui by SettingsStore.settings(this).collectAsStateWithLifecycle()
            val connection by ConnectionStore.settings(this).collectAsStateWithLifecycle()
            val scope = rememberCoroutineScope()
            ChumpyTheme(settings = ui) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    PluginsScreen(
                        settings = connection.plugins,
                        onChange = { plugins ->
                            scope.launch(Dispatchers.IO) {
                                ConnectionStore.update(this@PluginsActivity) { it.copy(plugins = plugins) }
                            }
                        },
                        onBack = ::finish,
                    )
                }
            }
        }
    }
}

@Composable
private fun PluginsScreen(
    settings: List<PluginSetting>,
    onChange: (List<PluginSetting>) -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var installed by remember { mutableStateOf<List<InstalledPlugin>?>(null) }
    var states by remember { mutableStateOf<Map<String, PluginState>>(emptyMap()) }
    var approving by remember { mutableStateOf<InstalledPlugin?>(null) }
    LifecycleResumeEffect(Unit) {
        val job = scope.launch {
            val found = withContext(Dispatchers.IO) { Plugins.installed(context) }
            installed = found
            // a plugin set up in its own screen meanwhile shows its new state on return
            states = withContext(Dispatchers.IO) {
                found.mapNotNull { plugin -> PluginCalls.status(context, plugin)?.let { plugin.packageName to it } }.toMap()
            }
        }
        onPauseOrDispose { job.cancel() }
    }

    fun setEnabled(plugin: InstalledPlugin, enabled: Boolean) {
        val others = settings.filterNot { it.packageName == plugin.packageName }
        onChange(others + PluginSetting(plugin.packageName, enabled, plugin.certSha256))
    }

    PreferenceEditor(R.string.plugins_title, onBack = onBack) {
        val list = installed ?: return@PreferenceEditor
        if (list.isEmpty()) {
            Text(
                text = stringResource(R.string.plugins_empty),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            return@PreferenceEditor
        }
        SettingsGroup(
            *list.map { plugin ->
                val row: @Composable () -> Unit = {
                    val setting = settings.firstOrNull { it.packageName == plugin.packageName }
                    val signerChanged = setting?.enabled == true && setting.certSha256 != plugin.certSha256
                    PluginRow(
                        plugin = plugin,
                        state = states[plugin.packageName],
                        signerChanged = signerChanged,
                        enabled = setting?.enabled == true && !signerChanged,
                        onToggle = { on ->
                            when {
                                !on -> setEnabled(plugin, false)
                                plugin.official -> setEnabled(plugin, true)
                                else -> approving = plugin
                            }
                        },
                    )
                }
                row
            }.toTypedArray(),
        )
        Text(
            text = stringResource(R.string.plugins_long_press_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }

    approving?.let { plugin ->
        AlertDialog(
            onDismissRequest = { approving = null },
            icon = {
                Icon(
                    painter = painterResource(R.drawable.ic_error),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                )
            },
            title = { Text(stringResource(R.string.plugin_external_title)) },
            text = {
                Text(stringResource(R.string.plugin_external_text, plugin.label, plugin.packageName, plugin.certSha256))
            },
            confirmButton = {
                TextButton(onClick = {
                    approving = null
                    setEnabled(plugin, true)
                }) {
                    Text(stringResource(R.string.plugin_external_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { approving = null }) {
                    Text(stringResource(R.string.plugin_external_cancel))
                }
            },
        )
    }
}

@Composable
private fun PluginRow(
    plugin: InstalledPlugin,
    state: PluginState?,
    signerChanged: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val glyph = remember(plugin.packageName) {
        runCatching {
            context.packageManager.getResourcesForApplication(plugin.packageName)
                .getDrawable(plugin.glyph, null)
                .toBitmap(96, 96)
                .asImageBitmap()
        }.getOrNull()
    }
    val settingsIntent = remember(plugin.packageName) { Plugins.settingsIntent(context, plugin.packageName) }
    Row(
        modifier = Modifier.fillMaxWidth().padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SquareIconButton(
            label = stringResource(R.string.plugin_enabled, plugin.label),
            selected = enabled,
            onClick = { onToggle(!enabled) },
            onLongClick = settingsIntent?.let { intent -> { context.startActivity(intent) } },
        ) {
            // the plugin's own logo, tinted like the happ and incy tiles
            if (glyph != null) {
                Icon(glyph, contentDescription = null, modifier = Modifier.size(24.dp))
            } else {
                Icon(painterResource(R.drawable.ic_extension), contentDescription = null, modifier = Modifier.size(24.dp))
            }
        }
        Column(Modifier.weight(1f)) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = plugin.label,
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                InfoChip(
                    value = stringResource(if (plugin.official) R.string.plugin_official else R.string.plugin_external),
                    compact = true,
                    container = if (plugin.official) colors.secondaryContainer else colors.errorContainer,
                    content = if (plugin.official) colors.onSecondaryContainer else colors.onErrorContainer,
                )
            }
            val line = if (signerChanged) stringResource(R.string.plugin_signer_changed) else state?.summary.orEmpty()
            if (line.isNotBlank()) {
                Text(
                    text = line,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (signerChanged || state?.ready == false) colors.error else colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
