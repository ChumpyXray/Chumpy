package com.example.chumpyplugin

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import slop.miho.chumpy.plugin.PluginRoutes
import slop.miho.chumpy.plugin.ui.PluginGroup
import slop.miho.chumpy.plugin.ui.PluginScreen
import slop.miho.chumpy.plugin.ui.PluginTheme
import slop.miho.chumpy.plugin.ui.RoutesRow
import slop.miho.chumpy.plugin.ui.StatusChip

class TemplateActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val routes = PluginRoutes(this, listOf("domain:example.com"))
        setContent {
            PluginTheme {
                var text by remember { mutableStateOf(routes.text) }
                PluginScreen(
                    title = stringResource(R.string.plugin_name),
                    chips = { StatusChip(stringResource(R.string.status_ready), ready = true) },
                ) {
                    PluginGroup({
                        RoutesRow(stringResource(R.string.routes_label), text) {
                            text = it
                            routes.text = it
                        }
                    })
                }
            }
        }
    }
}
