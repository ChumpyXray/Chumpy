package slop.miho.chumpy.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import slop.miho.chumpy.R
import slop.miho.chumpy.ui.components.focusRing

@Composable
internal fun ManualSelectionBar(
    count: Int,
    allSelected: Boolean,
    confirming: Boolean,
    willDisconnect: Boolean,
    onCancel: () -> Unit,
    onToggleAll: () -> Unit,
    onDelete: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.large,
        color = colors.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(if (confirming) R.string.config_confirm_many else R.string.config_selected, count),
                    modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.titleMedium,
                )
                IconButton(onClick = onCancel, modifier = Modifier.focusRing()) {
                    Icon(
                        painterResource(R.drawable.ic_close),
                        contentDescription = stringResource(R.string.subscription_cancel),
                    )
                }
            }
            if (confirming) {
                Text(
                    stringResource(if (willDisconnect) R.string.config_disconnect_warning else R.string.config_delete_warning),
                    modifier = Modifier.padding(end = 8.dp),
                    color = colors.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            ) {
                if (!confirming) {
                    TextButton(onClick = onToggleAll, modifier = Modifier.focusRing()) {
                        Text(stringResource(if (allSelected) R.string.config_clear_selection else R.string.config_select_all))
                    }
                }
                TextButton(
                    onClick = onDelete,
                    enabled = count > 0,
                    modifier = Modifier.focusRing(),
                    colors = ButtonDefaults.textButtonColors(contentColor = colors.error),
                ) {
                    Text(stringResource(R.string.card_menu_delete))
                }
            }
        }
    }
}
