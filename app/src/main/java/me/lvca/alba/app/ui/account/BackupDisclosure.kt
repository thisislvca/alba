package me.lvca.alba.app.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import me.lvca.alba.app.R
import me.lvca.alba.app.transfers.BackupSetup
import me.lvca.alba.app.ui.designsystem.AlbaIconLine
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaMeter
import me.lvca.alba.app.ui.designsystem.AlbaMeterSegment
import me.lvca.alba.app.ui.designsystem.AlbaStatusChip
import me.lvca.alba.app.ui.designsystem.AlbaTone
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.engine.model.BackupLibrarySummary
import me.lvca.alba.engine.model.CloudStorageUsage

/**
 * What turning on backup does, as a short icon checklist; how full iCloud is, and how much backing up everything would
 * add; and whether it covers what is already on the phone. "Everything" is chosen by default, as in Google Photos;
 * "New only" is the narrower choice. [storage] is the account's iCloud usage, or null when it is not known.
 */
@Composable
internal fun BackupDisclosure(
    setup: BackupSetup,
    storage: CloudStorageUsage?,
    accept: (includeExisting: Boolean) -> Unit,
    dismiss: () -> Unit,
) {
    var includeExisting by rememberSaveable(setup.draftId.value) { mutableStateOf(setup.includeExisting) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(if (setup.demo) R.string.back_up_new_photos else R.string.backup_disclosure_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xl)) {
                if (setup.demo) {
                    Text(stringResource(R.string.demo_backup_disclosure))
                } else {
                    Column(Modifier.testTag("backup-checklist"), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
                        AlbaIconLine(AlbaIcons.CloudUpload, stringResource(R.string.backup_check_destination, setup.destinationLabel))
                        AlbaIconLine(AlbaIcons.Wifi, stringResource(R.string.backup_check_wifi))
                        AlbaIconLine(AlbaIcons.Pause, stringResource(R.string.backup_check_pauses))
                        AlbaIconLine(AlbaIcons.Notifications, stringResource(R.string.backup_check_notifications))
                    }
                    storage?.let { StorageMeter(it, setup.library?.bytes?.takeIf { includeExisting }) }
                    ScopeChoice(setup.library, includeExisting) { includeExisting = it }
                }
            }
        },
        confirmButton = {
            Button(onClick = { accept(includeExisting) }, modifier = Modifier.testTag("backup-disclosure-accept")) {
                Text(stringResource(R.string.welcome_continue))
            }
        },
        dismissButton = {
            OutlinedButton(onClick = dismiss, modifier = Modifier.testTag("backup-disclosure-dismiss")) { Text(stringResource(R.string.not_now)) }
        },
    )
}

/**
 * iCloud's usage as a bar, with what backing up everything would add drawn after it in a lighter tint. A full iCloud
 * turns the bar red and says so in a chip, before the user commits: nothing can back up until there is space.
 */
@Composable
private fun StorageMeter(storage: CloudStorageUsage, adds: Long?) {
    val full = storage.usedBytes >= storage.totalBytes
    val total = storage.totalBytes.coerceAtLeast(1).toFloat()
    val used = stringResource(R.string.storage_used, icloudSize(storage.usedBytes), icloudSize(storage.totalBytes))
    val ink = if (full) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
    Column(Modifier.testTag("backup-storage-meter"), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.icloud_storage), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            if (full) AlbaStatusChip(stringResource(R.string.backup_chip_storage_full), AlbaTone.PROBLEM,
                Modifier.testTag("backup-storage-full-warning"), icon = AlbaIcons.CloudOff)
        }
        AlbaMeter(listOfNotNull(
            AlbaMeterSegment(storage.usedBytes / total, ink),
            adds?.takeIf { it > 0 && !full }?.let { AlbaMeterSegment(it / total, ink.copy(alpha = ADDED_ALPHA)) },
        ), used)
        Text(used, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        adds?.takeIf { it > 0 && !full }?.let {
            Text(stringResource(R.string.backup_storage_adds, icloudSize(it)), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium, modifier = Modifier.testTag("backup-storage-adds"))
        }
    }
}

private const val ADDED_ALPHA = .4f

/** "Everything" or "New only" as a stock segmented button, with what the choice covers under it. */
@Composable
private fun ScopeChoice(library: BackupLibrarySummary?, includeExisting: Boolean, choose: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(includeExisting, { choose(true) }, SegmentedButtonDefaults.itemShape(0, 2),
                Modifier.testTag("backup-choice-existing")) { Text(stringResource(R.string.backup_choice_everything)) }
            SegmentedButton(!includeExisting, { choose(false) }, SegmentedButtonDefaults.itemShape(1, 2),
                Modifier.testTag("backup-choice-new-only")) { Text(stringResource(R.string.backup_choice_new_only)) }
        }
        Text(if (includeExisting) everythingLabel(library) else stringResource(R.string.backup_choice_new_only_detail),
            Modifier.padding(horizontal = AlbaSpacing.xs).testTag("backup-choice-detail"), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** "1,234 photos and videos · 5.2 GB" once counted; until then, or without full access to count, no number. */
@Composable
private fun everythingLabel(library: BackupLibrarySummary?): String {
    if (library == null || library.items == 0) return stringResource(R.string.backup_choice_everything_uncounted)
    // In iCloud's units, as the storage meter above it counts.
    return pluralStringResource(R.plurals.backup_choice_everything_count, library.items, library.items, icloudSize(library.bytes))
}
