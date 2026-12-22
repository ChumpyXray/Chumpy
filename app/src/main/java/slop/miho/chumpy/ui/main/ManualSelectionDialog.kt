package slop.miho.chumpy.ui.main

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import slop.miho.chumpy.R
import slop.miho.chumpy.db.ProfileEntity
import slop.miho.chumpy.db.displayLabel
import slop.miho.chumpy.ui.theme.LocalUiSettings

@Composable
internal fun ManualSelectionDialog(
    rows: List<ProfileEntity>,
    selectedId: String?,
    tunnelUp: Boolean,
    onDismiss: () -> Unit,
    onDelete: (Set<String>) -> Unit,
) {
    val masked = LocalUiSettings.current.maskAddresses
    var selection by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    val ids = remember(rows) { rows.mapTo(linkedSetOf()) { it.id } }
    val selected = remember(selection, ids) { selection.intersect(ids) }
    val all = selected.size == ids.size
    val cancel = { if (confirming) confirming = false else onDismiss() }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(stringResource(if (confirming) R.string.config_confirm_many else R.string.config_selected, selected.size)) },
        text = {
            if (confirming) {
                Text(stringResource(if (tunnelUp && selectedId in selected) R.string.config_disconnect_warning
                    else R.string.config_delete_warning))
            } else {
                Column {
                    TextButton(onClick = { selection = if (all) emptyList() else ids.toList() }) {
                        Text(stringResource(if (all) R.string.config_clear_selection else R.string.config_select_all))
                    }
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        items(rows, key = { it.id }) { row ->
                            val checked = row.id in selected
                            Row(
                                Modifier.fillMaxWidth().toggleable(checked, role = Role.Checkbox) {
                                    selection = if (it) selected.toList() + row.id else selected.toList() - row.id
                                }.padding(vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(checked, onCheckedChange = null)
                                Column(Modifier.weight(1f)) {
                                    val name = row.displayLabel(masked)
                                    Text(name.ifBlank { row.type.name }, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (!masked && row.server.isNotBlank()) {
                                        Text("${row.type.name} · ${row.server}:${row.serverPort}",
                                            style = MaterialTheme.typography.bodySmall, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = cancel) { Text(stringResource(R.string.subscription_cancel)) } },
        confirmButton = {
            TextButton(
                enabled = selected.isNotEmpty(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = { if (confirming) onDelete(selected) else confirming = true },
            ) { Text(stringResource(R.string.card_menu_delete)) }
        },
    )
}
