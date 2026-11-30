package me.lvca.alba.app.ui.transfers

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import me.lvca.alba.app.R
import me.lvca.alba.app.messages.localizedStoredMessage
import me.lvca.alba.app.ui.designsystem.AlbaInfoToggle
import me.lvca.alba.app.ui.designsystem.AlbaListGroup
import me.lvca.alba.app.ui.designsystem.AlbaListItem
import me.lvca.alba.app.ui.designsystem.AlbaReveal
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.app.ui.localized
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState

/**
 * What is moving, one row per item: its thumbnail and name, its status in a few words (or a coloured reason chip when
 * something holds it back), and Retry as an icon where nothing was sent. An item that may already be in iCloud offers
 * Skip, with why behind the info icon. The demo's sample rows keep their own words and Resume.
 */
@Composable
internal fun TransferQueueCard(
    transfers: List<TransferView>,
    onContinuePastUnresolved: (TransferId) -> Unit,
    demo: Boolean = false,
    onRetry: (TransferId) -> Unit = {},
    title: String? = null,
) {
    AlbaListGroup(Modifier.padding(bottom = AlbaSpacing.md).testTag("transfer-queue"),
        title = title ?: stringResource(if (demo) R.string.demo_backup_title else R.string.uploads)) {
        transfers.forEach { transfer -> QueueRow(transfer, demo, onContinuePastUnresolved, onRetry) }
    }
}

@Composable
private fun QueueRow(transfer: TransferView, demo: Boolean, onContinuePastUnresolved: (TransferId) -> Unit, onRetry: (TransferId) -> Unit) {
    val unresolved = transfer.state == TransferViewState.UNRESOLVED && !demo
    var why by rememberSaveable(transfer.id.value) { mutableStateOf(false) }
    AlbaListItem(Modifier.testTag("transfer-row-${transfer.id.value}"), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
            TransferThumbnail(transfer)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xs)) {
                Text(transfer.displayName, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                val reason = transfer.failureReason.takeUnless { demo }
                if (reason != null) ReasonChip(reason, labelTag = "transfer-reason-${transfer.id.value}")
                else Text(if (demo) demoLabel(transfer) else transfer.message?.let { localizedStoredMessage(it).localized() } ?: transfer.state.label(),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
            }
            when {
                unresolved -> AlbaInfoToggle(why, { why = it }, stringResource(R.string.details), Modifier.testTag("unresolved-info-${transfer.id.value}"))
                demo && transfer.message in setOf("demo-interrupted", "demo-wifi") ->
                    RetryIconButton({ onContinuePastUnresolved(transfer.id) }, Modifier.testTag("demo-backup-retry-${transfer.id.value}"),
                        label = stringResource(R.string.demo_backup_retry))
                transfer.retryable && !demo -> RetryIconButton({ onRetry(transfer.id) }, Modifier.testTag("retry-transfer-${transfer.id.value}"))
            }
        }
        if (unresolved) {
            // Never a blind retry: the upload may have reached iCloud, so skipping is the only choice offered.
            AlbaReveal(why) {
                Text(stringResource(R.string.unresolved_item_explanation), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = { onContinuePastUnresolved(transfer.id) }, modifier = Modifier.testTag("skip-unresolved-${transfer.id.value}")) {
                Text(stringResource(R.string.skip_unresolved_item))
            }
        }
    }
}

/** The demo's sample rows say what the simulation is doing, in its own words. */
@Composable
private fun demoLabel(transfer: TransferView): String = stringResource(when {
    transfer.message == "demo-wifi" -> R.string.demo_backup_wifi
    transfer.message == "demo-cleaned" -> R.string.demo_cleanup_complete
    transfer.state == TransferViewState.NEEDS_ATTENTION -> R.string.demo_backup_interrupted
    else -> when (transfer.state) {
        TransferViewState.WAITING -> R.string.demo_backup_waiting
        TransferViewState.UPLOADING -> R.string.demo_backup_copying
        TransferViewState.CHECKING_ICLOUD -> R.string.demo_backup_checking
        TransferViewState.VERIFIED -> R.string.demo_backup_complete
        else -> R.string.demo_backup_off
    }
})
