package slop.miho.chumpy.ui.main

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.dp
import slop.miho.chumpy.R
import slop.miho.chumpy.ui.components.InputMode
import slop.miho.chumpy.ui.components.LocalInputMode
import slop.miho.chumpy.ui.components.focusRing

@Composable
internal fun ManualSelectionBar(
    count: Int,
    allSelected: Boolean,
    confirming: Boolean,
    willDisconnect: Boolean,
    canPing: Boolean,
    onPing: () -> Unit,
    onCancel: () -> Unit,
    onToggleAll: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val selectedLabel = stringResource(if (confirming) R.string.config_confirm_many else R.string.config_selected, count)
    val cancelFocus = remember { FocusRequester() }
    val controller = LocalInputMode.current == InputMode.CONTROLLER
    LaunchedEffect(confirming) {
        if (controller) cancelFocus.requestFocus()
    }
    Surface(
        shape = if (confirming) MaterialTheme.shapes.extraLarge else CircleShape,
        color = colors.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onCancel,
                    modifier = Modifier.focusRequester(cancelFocus).focusRing(circular = true, inset = true),
                ) {
                    Icon(painterResource(R.drawable.ic_close), stringResource(R.string.subscription_cancel))
                }
                Text(
                    text = if (confirming) selectedLabel else count.toString(),
                    modifier = Modifier.weight(1f).clearAndSetSemantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = selectedLabel
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                if (!confirming) {
                    IconButton(onClick = onToggleAll, modifier = Modifier.focusRing(circular = true, inset = true)) {
                        Icon(
                            painterResource(if (allSelected) R.drawable.ic_clear_selection else R.drawable.ic_select_all),
                            stringResource(if (allSelected) R.string.config_clear_selection else R.string.config_select_all),
                        )
                    }
                    IconButton(onClick = onPing, enabled = canPing, modifier = Modifier.focusRing(circular = true, inset = true)) {
                        Icon(painterResource(R.drawable.ic_speed_normal), stringResource(R.string.card_menu_ping))
                    }
                }
                FilledTonalIconButton(
                    onClick = onDelete,
                    enabled = count > 0,
                    modifier = Modifier.focusRing(circular = true, inset = true),
                    colors = IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor = colors.errorContainer, contentColor = colors.onErrorContainer,
                    ),
                ) {
                    Icon(
                        painterResource(if (confirming) R.drawable.ic_check else R.drawable.ic_delete),
                        stringResource(if (confirming) R.string.card_menu_yes else R.string.card_menu_delete),
                    )
                }
            }
            if (confirming) {
                Text(
                    stringResource(if (willDisconnect) R.string.config_disconnect_warning else R.string.config_delete_warning),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}
