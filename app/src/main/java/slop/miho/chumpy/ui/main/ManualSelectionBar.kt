package slop.miho.chumpy.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import slop.miho.chumpy.db.ProfileEntity
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import slop.miho.chumpy.R
import slop.miho.chumpy.ui.components.focusRing

@Composable
internal fun ManualSelectionBar(
    single: ProfileEntity?,
    onPing: (ProfileEntity) -> Unit,
    onPin: (ProfileEntity) -> Unit,
    onHide: (ProfileEntity) -> Unit,
    onCopy: (ProfileEntity) -> Unit,
    count: Int,
    allSelected: Boolean,
    confirming: Boolean,
    willDisconnect: Boolean,
    onCancel: () -> Unit,
    onToggleAll: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val selectedLabel = stringResource(if (confirming) R.string.config_confirm_many else R.string.config_selected, count)
    var expanded by remember(single?.id) { mutableStateOf(false) }
    Surface(
        shape = if (confirming) MaterialTheme.shapes.extraLarge else CircleShape,
        color = colors.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onCancel, modifier = Modifier.focusRing()) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.subscription_cancel))
                }
                Text(
                    text = if (confirming) selectedLabel else count.toString(),
                    modifier = Modifier.weight(1f).semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = selectedLabel
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!confirming) {
                    TextButton(onClick = onToggleAll, modifier = Modifier.focusRing()) {
                        Text(stringResource(if (allSelected) R.string.config_clear_selection else R.string.config_select_all))
                    }
                    if (single != null) {
                        val label = stringResource(R.string.config_actions)
                        IconButton(
                            onClick = { expanded = true },
                            modifier = Modifier.focusRing().semantics { contentDescription = label },
                        ) {
                            Canvas(Modifier.size(24.dp)) {
                                for (i in -1..1) drawCircle(colors.onSurface, 2.dp.toPx(),
                                    Offset(center.x, center.y + i * 7.dp.toPx()))
                            }
                        }
                    }
                    FilledTonalIconButton(
                        onClick = onDelete,
                        enabled = count > 0,
                        modifier = Modifier.focusRing(),
                        colors = androidx.compose.material3.IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = colors.errorContainer, contentColor = colors.onErrorContainer,
                        ),
                    ) {
                        Icon(painterResource(R.drawable.ic_delete), stringResource(R.string.card_menu_delete))
                    }
                }
            }
            if (confirming) {
                Text(
                    stringResource(if (willDisconnect) R.string.config_disconnect_warning else R.string.config_delete_warning),
                    modifier = Modifier.padding(horizontal = 16.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel, modifier = Modifier.focusRing()) {
                        Text(stringResource(R.string.subscription_cancel))
                    }
                    TextButton(
                        onClick = onDelete,
                        enabled = count > 0,
                        modifier = Modifier.focusRing(),
                        colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                    ) { Text(stringResource(R.string.card_menu_delete)) }
                }
            }
            if (single != null && !confirming) {
                CardActionsMenu(
                    expanded = expanded,
                    onClose = { expanded = false },
                    askingDelete = false, onAskingDeleteChange = {}, deleteQuestion = "",
                    canDelete = false, onDelete = {},
                    canCopy = true, copyEnabled = single.sourceLink != null, onCopy = { onCopy(single) },
                    pinned = single.pinned, onTogglePinned = { onPin(single) },
                    canHide = true, concealed = single.concealed, onToggleConcealed = { onHide(single) },
                    canPing = !single.concealed, onPing = { onPing(single) },
                )
            }
        }
    }
}
