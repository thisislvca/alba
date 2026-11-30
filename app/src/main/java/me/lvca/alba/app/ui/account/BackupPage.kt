package me.lvca.alba.app.ui.account

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.R
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.demo.DemoTransferMode
import me.lvca.alba.app.messages.localizedStoredMessage
import me.lvca.alba.app.platform.FREE_UP_SPACE_ENABLED
import me.lvca.alba.app.platform.PHONE_TRASH_LIMIT
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.AccountScreenActions
import me.lvca.alba.app.ui.countLabel
import me.lvca.alba.app.ui.designsystem.AlbaBigNumber
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaInfoToggle
import me.lvca.alba.app.ui.designsystem.AlbaListGroup
import me.lvca.alba.app.ui.designsystem.AlbaListItem
import me.lvca.alba.app.ui.designsystem.AlbaListRow
import me.lvca.alba.app.ui.designsystem.AlbaProgressRing
import me.lvca.alba.app.ui.designsystem.AlbaReveal
import me.lvca.alba.app.ui.designsystem.AlbaStatusChip
import me.lvca.alba.app.ui.designsystem.AlbaStep
import me.lvca.alba.app.ui.designsystem.AlbaStepStrip
import me.lvca.alba.app.ui.designsystem.AlbaSwitchRow
import me.lvca.alba.app.ui.designsystem.AlbaTone
import me.lvca.alba.app.ui.designsystem.color
import me.lvca.alba.app.ui.designsystem.theme.AlbaIconSize
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.localized
import me.lvca.alba.app.ui.timestampLabel
import me.lvca.alba.app.ui.transfers.FailureGroups
import me.lvca.alba.app.ui.transfers.TransferQueueCard
import me.lvca.alba.app.ui.transfers.backupFraction
import me.lvca.alba.app.ui.transfers.failureGroups
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupView
import me.lvca.alba.engine.model.DeviceFolder
import me.lvca.alba.engine.model.MotionPhotoMode
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.SessionStatus
import java.time.Instant

/** How many failed or skipped items the Backup page lists before "Retry all" covers the rest. */
private const val FAILED_ROWS = 50

/**
 * The Backup page: on or off, what is backed up and what waits and why, failed and skipped items with Retry, the
 * queue, settings, "Free up space" and iCloud storage. Google Photos' backup page is the reference.
 */
@Composable
internal fun BackupPage(
    session: SessionState,
    transfers: TransferState,
    actions: AccountScreenActions,
    onNavigate: (ProfilePage) -> Unit,
) {
    val state = session.accountState
    val demo = state == ICloudAccountState.Demo
    val signedIn = state as? ICloudAccountState.SignedIn
    val connected = signedIn?.status == SessionStatus.VERIFIED
    val backup = transfers.backup
    val status = backupStatus(transfers, state, session.network, session.charging)
    val verified = backupItems(transfers, demo).count { it.state == TransferViewState.VERIFIED }
    LaunchedEffect(backup.enabled, verified) { actions.refreshBackupStatus() }

    if (demo) {
        Text(stringResource(R.string.demo_backup_disclosure), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(18.dp))
    }
    BackupStatusCard(session, transfers, status, actions, onNavigate)
    if (!demo && backup.offersExisting) {
        Spacer(Modifier.height(AlbaSpacing.xl))
        IncludeExistingCard(backup.destinationLabel ?: signedIn?.appleId.orEmpty(), actions::includeExistingInBackup)
    }
    if (!demo) {
        // Under the status, so "Backup paused: allow access" leads straight to what to allow.
        Spacer(Modifier.height(AlbaSpacing.xl))
        AlbaListGroup {
            BackupRow(stringResource(R.string.permissions_title), permissionsSummary(rememberAppPermissions().value),
                AlbaIcons.Lock, "backup-permissions") { onNavigate(ProfilePage.PERMISSIONS) }
        }
    }

    Spacer(Modifier.height(AlbaSpacing.xl))
    ProfileStorage(session, demo = demo, hasAccount = connected, check = actions::checkConnection, labelRes = R.string.cloud_storage)
    if (backup.enabled) {
        Spacer(Modifier.height(AlbaSpacing.xl))
        FailedItems(transfers, session, demo, actions)
        val inFlight = transfers.queue.filter { it.state in PendingTransferStates }
        if (inFlight.isNotEmpty() || (demo && transfers.queue.isNotEmpty())) {
            TransferQueueCard(if (demo) transfers.queue else inFlight, actions::demoBackupAction, demo = demo,
                onRetry = actions::retryTransfer, title = stringResource(R.string.backup_queue_title))
            if (!demo && inFlight.any { !it.automatic }) {
                OutlinedButton(onClick = actions::cancelUploads, modifier = Modifier.fillMaxWidth().testTag("backup-cancel-uploads")) {
                    Text(stringResource(R.string.cancel_uploads))
                }
            }
        }
    }

    if (!demo) {
        Spacer(Modifier.height(AlbaSpacing.xl))
        if (FREE_UP_SPACE_ENABLED) {
            AlbaListGroup {
                BackupRow(stringResource(R.string.free_up_space_title), stringResource(R.string.free_up_space_row), AlbaIcons.DeleteSweep,
                    "backup-free-up-space") { onNavigate(ProfilePage.FREE_UP_SPACE) }
            }
            Spacer(Modifier.height(AlbaSpacing.xl))
        }
        BackupSettingsCard(transfers, backup.enabled && backup.scope == BackupScope.CAMERA_MEDIA, actions, onNavigate)
    }

    if (!demo) {
        Spacer(Modifier.height(AlbaSpacing.xl))
        HowBackupWorks()
    }

    if (backup.enabled) {
        Spacer(Modifier.height(AlbaSpacing.lg))
        OutlinedButton(onClick = actions::disableAutomaticBackup, modifier = Modifier.fillMaxWidth().testTag("backup-turn-off")) {
            Text(stringResource(R.string.turn_off_automatic_backup))
        }
    }
    if (demo) DemoControls(session, transfers, actions)
}

/**
 * What "Backed up" means, as three steps: on the phone, confirmed in iCloud, then safe to free up. The byte check
 * before a phone copy is removed is behind the info icon; docs/backup.md has the details.
 */
@Composable
private fun HowBackupWorks() {
    var more by rememberSaveable { mutableStateOf(false) }
    AlbaListGroup(Modifier.testTag("backup-how-it-works"), title = stringResource(R.string.backup_how_title)) {
        AlbaListItem(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.md)) {
            Row(verticalAlignment = Alignment.Top) {
                AlbaStepStrip(listOf(
                    AlbaStep(AlbaIcons.PhoneAndroid, stringResource(R.string.backup_how_step_phone)),
                    AlbaStep(AlbaIcons.CloudDone, stringResource(R.string.backup_how_step_icloud)),
                    AlbaStep(AlbaIcons.VerifiedUser, stringResource(R.string.backup_how_step_free)),
                ), Modifier.weight(1f).testTag("backup-how-steps"))
                AlbaInfoToggle(more, { more = it }, stringResource(R.string.backup_how_more), Modifier.testTag("backup-how-info"))
            }
            AlbaReveal(more) {
                Text(stringResource(R.string.backup_how_body), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("backup-how-detail"))
            }
        }
    }
}

/**
 * On or off, and when on: a ring of what is backed up ("412 of 980"), the status as a coloured chip, the last backup,
 * and the one action that helps. Why backup waits is behind the info icon beside the chip.
 */
@Composable
private fun BackupStatusCard(
    session: SessionState,
    transfers: TransferState,
    status: BackupStatus,
    actions: AccountScreenActions,
    onNavigate: (ProfilePage) -> Unit,
) {
    val demo = session.accountState == ICloudAccountState.Demo
    val signedIn = session.accountState as? ICloudAccountState.SignedIn
    val connected = signedIn?.status == SessionStatus.VERIFIED
    val backup = transfers.backup
    val items = backupItems(transfers, demo)
    AlbaListGroup(Modifier.testTag("backup-status")) {
        val offDetail = if (demo) R.string.demo_backup_off else R.string.off_you_can_still_upload_one_photo_at_a_time_from_the_system_photo_picker
        AlbaSwitchRow(
            stringResource(if (demo) R.string.demo_backup_title else R.string.backup_title),
            checked = backup.enabled,
            onCheckedChange = { on -> if (on) actions.enableAutomaticBackup() else actions.disableAutomaticBackup() },
            modifier = Modifier.testTag("backup-switch"),
            subtitle = if (backup.enabled) backup.destinationLabel ?: signedIn?.appleId.orEmpty() else stringResource(offDetail),
            enabled = connected || demo || backup.enabled,
        )
        AlbaListItem(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.lg)) {
            if (!backup.enabled) {
                backup.message?.let { Text(localizedStoredMessage(it).localized(), style = MaterialTheme.typography.bodyMedium) }
                Button(enabled = connected || demo, onClick = actions::enableAutomaticBackup, modifier = Modifier.fillMaxWidth().testTag("backup-start")) {
                    Text(stringResource(if (demo) R.string.demo_backup_start else R.string.set_up_automatic_backup))
                }
            } else {
                var why by rememberSaveable { mutableStateOf(false) }
                val detail = statusDetail(status)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.xl)) {
                    BackupRing(status, transfers, demo)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            AlbaStatusChip(status.headline(), status.tone(), Modifier.weight(1f, fill = false), icon = status.icon(),
                                labelModifier = Modifier.testTag("backup-headline"))
                            if (detail != null) AlbaInfoToggle(why, { why = it }, stringResource(R.string.backup_status_more),
                                Modifier.testTag("backup-status-info"))
                        }
                        items.mapNotNull { it.verifiedAtEpochMillis }.maxOrNull()?.let { last ->
                            Text(stringResource(R.string.backup_last_backed_up, timestampLabel(Instant.ofEpochMilli(last))),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                if (detail != null) AlbaReveal(why) {
                    Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("backup-status-detail"))
                }
                StatusAction(status, actions, onNavigate)
            }
        }
    }
}

/**
 * The ring: what is backed up of everything backup covers once that is counted, or of the queue until then, with the
 * count in its middle. With nothing to count it is full or empty, with the status glyph in its middle.
 */
@Composable
private fun BackupRing(status: BackupStatus, transfers: TransferState, demo: Boolean) {
    val counted = transfers.backupProgress?.takeIf { it.eligible > 0 && !demo }
    val items = backupItems(transfers, demo)
    val verified = items.count { it.state == TransferViewState.VERIFIED }
    val done = counted?.backedUp ?: verified
    val total = counted?.eligible ?: (verified + items.count { it.state in PendingTransferStates })
    val fraction = backupFraction(transfers, demo) ?: if (status == BackupStatus.UpToDate) 1f else 0f
    val description = if (total > 0) stringResource(R.string.backup_progress, done, total) else status.headline()
    AlbaProgressRing(fraction, status.tone(), Modifier.testTag("backup-progress").clearAndSetSemantics { contentDescription = description }) {
        if (total > 0) Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val number = "%,d".format(LocalConfiguration.current.locales[0], done)
            Text(number, style = if (number.length > RING_DIGITS) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.backup_ring_of, total), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else Icon(status.icon(), null, Modifier.size(AlbaIconSize.large), tint = status.tone().color())
    }
}

/** Longer counts drop to a smaller style, so "12,345" still fits inside the ring. */
private const val RING_DIGITS = 5

/** How the status reads at a glance: done, under way, waiting on something outside Alba, or needing the user. */
internal fun BackupStatus.tone(): AlbaTone = when (this) {
    BackupStatus.UpToDate -> AlbaTone.GOOD
    is BackupStatus.BackingUp, BackupStatus.NeedsConsent -> AlbaTone.ACTIVE
    is BackupStatus.WaitingForWifi, is BackupStatus.WaitingToCharge, BackupStatus.Offline, BackupStatus.Paused,
    is BackupStatus.PausedForICloudChange -> AlbaTone.WAITING
    is BackupStatus.Failed, BackupStatus.SignInNeeded, BackupStatus.StorageFull, BackupStatus.NeedsPermission -> AlbaTone.PROBLEM
    BackupStatus.Off -> AlbaTone.NEUTRAL
}

/** The glyph that names what the status waits on, if anything: Wi-Fi, the charger, access, the account. */
internal fun BackupStatus.icon(): ImageVector = when (this) {
    BackupStatus.UpToDate -> AlbaIcons.CloudDone
    is BackupStatus.BackingUp -> AlbaIcons.CloudUpload
    is BackupStatus.WaitingForWifi -> AlbaIcons.Wifi
    is BackupStatus.WaitingToCharge -> AlbaIcons.BatteryCharging
    BackupStatus.Paused, is BackupStatus.PausedForICloudChange -> AlbaIcons.Pause
    BackupStatus.NeedsPermission -> AlbaIcons.Lock
    BackupStatus.SignInNeeded -> AlbaIcons.Key
    BackupStatus.NeedsConsent -> AlbaIcons.Info
    is BackupStatus.Failed -> AlbaIcons.ErrorOutline
    BackupStatus.Offline, BackupStatus.StorageFull, BackupStatus.Off -> AlbaIcons.CloudOff
}

/** Why backup waits, in plain words, when the headline alone does not say it. */
@Composable
internal fun statusDetail(status: BackupStatus): String? = when (status) {
    is BackupStatus.WaitingForWifi -> pluralStringResource(R.plurals.backup_detail_wifi, status.remaining, status.remaining)
    is BackupStatus.WaitingToCharge -> pluralStringResource(R.plurals.backup_detail_charging, status.remaining, status.remaining)
    BackupStatus.SignInNeeded -> stringResource(R.string.backup_paused_sign_in_body)
    BackupStatus.StorageFull -> stringResource(R.string.backup_paused_storage_body)
    BackupStatus.NeedsPermission -> stringResource(R.string.message_backup_paused_allow_full_photo_and_media_location_access)
    BackupStatus.NeedsConsent -> stringResource(R.string.backup_review_detail)
    BackupStatus.Paused -> stringResource(R.string.backup_paused_detail)
    is BackupStatus.PausedForICloudChange -> status.pause.message(LocalConfiguration.current.locales[0].language)
        ?: stringResource(R.string.backup_paused_icloud_change_detail)
    else -> null
}

/** The one thing the user can do about the current status, if any. */
@Composable
private fun StatusAction(status: BackupStatus, actions: AccountScreenActions, onNavigate: (ProfilePage) -> Unit) {
    when (status) {
        BackupStatus.SignInNeeded -> Button(onClick = { onNavigate(ProfilePage.SIGN_IN) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.sign_in_to_icloud))
        }
        BackupStatus.StorageFull -> Button(onClick = actions::retryAfterStorageFull, modifier = Modifier.fillMaxWidth().testTag("backup-storage-retry")) {
            Text(stringResource(R.string.backup_storage_try_again))
        }
        BackupStatus.NeedsConsent -> Button(onClick = actions::enableAutomaticBackup, modifier = Modifier.fillMaxWidth().testTag("backup-review")) {
            Text(stringResource(R.string.backup_review_button))
        }
        else -> Unit
    }
}

/** Backup of the current scope is on for new items only, so backing up what was already there can be offered. */
private val BackupView.offersExisting: Boolean get() = enabled && scope == BackupScope.CAMERA_MEDIA && !includesExisting

/**
 * Offered to someone who turned backup on for new items only: back up what was already on the phone too, after asking
 * once, since it uploads the whole existing library.
 */
@Composable
private fun IncludeExistingCard(destination: String, include: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    AlbaListGroup {
        BackupRow(stringResource(R.string.backup_existing_row_title), stringResource(R.string.backup_existing_row_detail),
            AlbaIcons.CloudUpload, "backup-include-existing") { confirm = true }
    }
    if (confirm) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text(stringResource(R.string.backup_existing_row_title)) },
        text = {
            Text(stringResource(R.string.backup_existing_confirm_body, destination))
        },
        confirmButton = {
            TextButton(onClick = { confirm = false; include() }, modifier = Modifier.testTag("backup-include-existing-confirm")) {
                Text(stringResource(R.string.backup_existing_confirm_button))
            }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.not_now)) } },
    )
}

/**
 * Items that have not gone through, grouped by why, each group with the one action that fixes it; each item with its
 * reason, its next try time while it waits to retry, and Retry where nothing was sent. Retry all covers the rest.
 */
@Composable
private fun FailedItems(transfers: TransferState, session: SessionState, demo: Boolean, actions: AccountScreenActions) {
    val groups = failureGroups(transfers, session.network, demo)
    if (groups.isEmpty()) return
    val failed = groups.flatMap { it.items }
    FailureGroups(groups, actions, actions::enableAutomaticBackup, showItems = true, itemLimit = FAILED_ROWS)
    Spacer(Modifier.height(AlbaSpacing.lg))
    if (failed.any { it.retryable }) {
        Button(onClick = actions::retryAllTransfers, modifier = Modifier.fillMaxWidth().testTag("backup-retry-all")) {
            Text(stringResource(R.string.retry_all))
        }
        Spacer(Modifier.height(AlbaSpacing.md))
    }
}

@Composable
private fun BackupSettingsCard(transfers: TransferState, folders: Boolean, actions: AccountScreenActions, onNavigate: (ProfilePage) -> Unit) {
    val settings = transfers.backupSettings
    AlbaListGroup(title = stringResource(R.string.backup_settings_section)) {
        SettingSwitch(stringResource(R.string.backup_photos_mobile_data), AlbaIcons.SignalCellular,
            settings.photosOnMobileData, "backup-photos-mobile") { actions.setBackupSettings(settings.copy(photosOnMobileData = it)) }
        SettingSwitch(stringResource(R.string.backup_videos_mobile_data), AlbaIcons.Videocam,
            settings.videosOnMobileData, "backup-videos-mobile") { actions.setBackupSettings(settings.copy(videosOnMobileData = it)) }
        SettingSwitch(stringResource(R.string.backup_while_roaming), AlbaIcons.Public,
            settings.whileRoaming, "backup-roaming", enabled = settings.usesMobileData) { actions.setBackupSettings(settings.copy(whileRoaming = it)) }
        SettingSwitch(stringResource(R.string.backup_only_while_charging), AlbaIcons.BatteryCharging,
            settings.onlyWhileCharging, "backup-only-while-charging") { actions.setBackupSettings(settings.copy(onlyWhileCharging = it)) }
        SettingSwitch(stringResource(R.string.backup_pause), AlbaIcons.Pause,
            settings.paused, "backup-pause") { actions.setBackupSettings(settings.copy(paused = it)) }
        MotionPhotosSetting(settings.motionPhotos) { actions.setBackupSettings(settings.copy(motionPhotos = it)) }
        if (folders) {
            LaunchedEffect(Unit) { actions.loadDeviceFolders() }
            val names = backedUpFolderNames(settings.deviceFolders, transfers.deviceFolders, stringResource(R.string.backup_screenshots_folder))
            val extra = settings.deviceFolders.size
            BackupRow(stringResource(R.string.backup_device_folders),
                names?.joinToString(", ") ?: pluralStringResource(R.plurals.backup_device_folders_detail, extra, extra),
                AlbaIcons.PhotoLibrary, "backup-device-folders") { onNavigate(ProfilePage.BACKUP_FOLDERS) }
        }
    }
}

/**
 * "Motion photos": how backup treats a photo with a short video inside. A single choice in a dialog; "As Live Photo",
 * the default, says what it does in one line.
 */
@Composable
internal fun MotionPhotosSetting(current: MotionPhotoMode, choose: (MotionPhotoMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    AlbaListRow(stringResource(R.string.backup_motion_photos), { open = true }, Modifier.testTag("motion-photos-setting"),
        subtitle = current.label(), leading = { Icon(AlbaIcons.MotionPhotos, null, tint = MaterialTheme.colorScheme.primary) })
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.backup_motion_photos_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.backup_motion_photos_intro))
                Column(Modifier.selectableGroup().testTag("motion-photos-options")) {
                    MotionPhotoMode.entries.forEach { option ->
                        AlbaListRow(
                            title = option.label(),
                            subtitle = option.detail(),
                            selected = option == current,
                            onClick = { open = false; if (option != current) choose(option) },
                            leading = { RadioButton(selected = option == current, onClick = null) },
                            leadingSize = null,
                            contentPadding = PaddingValues(vertical = 4.dp),
                            minHeight = 48.dp,
                            modifier = Modifier.testTag("motion-photos-option-${option.tagId}"),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

/** The option's id in test tags: photo-only, photo-and-video, live-photo. */
internal val MotionPhotoMode.tagId: String get() = name.lowercase().replace('_', '-')

@Composable
private fun MotionPhotoMode.label(): String = stringResource(
    when (this) {
        MotionPhotoMode.PHOTO_ONLY -> R.string.backup_motion_photos_photo_only
        MotionPhotoMode.PHOTO_AND_VIDEO -> R.string.backup_motion_photos_separately
        MotionPhotoMode.LIVE_PHOTO -> R.string.backup_motion_photos_live
    },
)

@Composable
private fun MotionPhotoMode.detail(): String = stringResource(
    when (this) {
        MotionPhotoMode.PHOTO_ONLY -> R.string.backup_motion_photos_photo_only_detail
        MotionPhotoMode.PHOTO_AND_VIDEO -> R.string.backup_motion_photos_separately_detail
        MotionPhotoMode.LIVE_PHOTO -> R.string.backup_motion_photos_live_detail
    },
)

/**
 * The folders backup covers, by name: the camera, the screenshots folders when chosen (named [screenshots] if the phone
 * has none yet), then the other chosen folders. Null until the phone's folders are known.
 */
internal fun backedUpFolderNames(chosen: Set<String>, folders: List<DeviceFolder>?, screenshots: String): List<String>? {
    if (folders == null) return null
    val camera = folders.filter { it.isCamera }.map { it.name }.distinct()
    val shots = if (DeviceFolder.SCREENSHOTS in chosen) listOf(screenshots) else emptyList()
    val others = folders.filter { !it.isCamera && it.id in chosen && !(it.isScreenshots && DeviceFolder.SCREENSHOTS in chosen) }
        .map { it.name }
    return (camera + shots + others).distinct()
}

/** A backup setting: its glyph and title, with nothing under it; the device folder list passes an item count. */
@Composable
private fun SettingSwitch(title: String, icon: ImageVector?, checked: Boolean, tag: String, enabled: Boolean = true,
    detail: String? = null, change: (Boolean) -> Unit) {
    AlbaSwitchRow(title, checked, change, Modifier.testTag(tag), subtitle = detail, enabled = enabled, icon = icon)
}

@Composable
private fun BackupRow(title: String, subtitle: String, icon: ImageVector, tag: String, onClick: () -> Unit) {
    AlbaListRow(title, onClick, Modifier.testTag(tag), subtitle = subtitle,
        leading = { Icon(icon, null, tint = MaterialTheme.colorScheme.primary) })
}

/** Google Photos' "Back up device folders": the camera always, and any other folder the user turns on. */
@Composable
internal fun DeviceFoldersPage(transfers: TransferState, actions: AccountScreenActions) {
    LaunchedEffect(Unit) { actions.loadDeviceFolders() }
    val settings = transfers.backupSettings
    val folders = transfers.deviceFolders
    if (folders == null) {
        Text(stringResource(R.string.checking), style = MaterialTheme.typography.bodyMedium)
        return
    }
    if (folders.isEmpty()) {
        Text(stringResource(R.string.backup_device_folders_intro), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(AlbaSpacing.lg))
        Text(stringResource(R.string.backup_device_folders_empty), style = MaterialTheme.typography.bodyMedium)
        return
    }
    FoldersSummary(folders, settings.deviceFolders)
    Spacer(Modifier.height(AlbaSpacing.lg))
    AlbaListGroup(Modifier.testTag("backup-folder-list")) {
        folders.forEach { folder ->
            // Screenshots folders are chosen together, by path, so one made later is covered too.
            val screenshots = folder.isScreenshots && DeviceFolder.SCREENSHOTS in settings.deviceFolders
            val chosen = folder.isCamera || folder.id in settings.deviceFolders || screenshots
            SettingSwitch(
                title = if (folder.isCamera) stringResource(R.string.backup_camera_folder, folder.name) else folder.name,
                icon = null,
                detail = pluralStringResource(R.plurals.backup_folder_items, folder.itemCount, folder.itemCount),
                checked = chosen,
                tag = "backup-folder-${folder.name}",
                enabled = !folder.isCamera,
            ) { on ->
                val ids = if (folder.isScreenshots) setOf(folder.id, DeviceFolder.SCREENSHOTS) else setOf(folder.id)
                val next = if (on) settings.deviceFolders + (if (folder.isScreenshots) setOf(DeviceFolder.SCREENSHOTS) else ids)
                else settings.deviceFolders - ids
                actions.setBackupSettings(settings.copy(deviceFolders = next))
            }
        }
    }
}

/** Whether [folder] backs up: the camera always, and the folders the user chose; screenshots folders go together. */
private fun DeviceFolder.backsUp(chosen: Set<String>): Boolean =
    isCamera || id in chosen || (isScreenshots && DeviceFolder.SCREENSHOTS in chosen)

/**
 * What the folder choices add up to, as a big number: how many photos and videos back up, from how many folders. Which
 * folders always back up, and why, is behind the info icon.
 */
@Composable
private fun FoldersSummary(folders: List<DeviceFolder>, chosen: Set<String>) {
    var more by rememberSaveable { mutableStateOf(false) }
    val backingUp = folders.filter { it.backsUp(chosen) }
    val items = backingUp.sumOf { it.itemCount }
    AlbaListGroup(Modifier.testTag("backup-folders-summary")) {
        AlbaListItem {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AlbaBigNumber(countLabel(items), stringResource(R.string.label_with_detail,
                    pluralStringResource(R.plurals.backup_folders_back_up, items),
                    pluralStringResource(R.plurals.backup_folders_count, backingUp.size, backingUp.size)),
                    Modifier.weight(1f), valueModifier = Modifier.testTag("backup-folders-items"))
                AlbaInfoToggle(more, { more = it }, stringResource(R.string.details), Modifier.testTag("backup-folders-info"))
            }
            AlbaReveal(more) {
                Text(stringResource(R.string.backup_device_folders_intro), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * "Free up space": how many backed-up phone items and how much space can go, a batch re-check with progress, then
 * Android's own trash request. Nothing leaves the phone without that request, and items stay in Android's trash.
 */
@Composable
internal fun FreeUpSpacePage(transfers: TransferState, actions: AccountScreenActions) {
    LaunchedEffect(Unit) { if (FREE_UP_SPACE_ENABLED) actions.loadFreeUpSpace() }
    val context = LocalContext.current
    val state = transfers.freeUpSpace
    val candidates = state.candidates
    var more by rememberSaveable { mutableStateOf(false) }
    AlbaListGroup(Modifier.testTag("free-up-space")) {
        // That every item has an exact copy in iCloud, checked again first, in one line; how, behind the info icon.
        AlbaListRow(stringResource(R.string.free_up_space_checked), onClick = null,
            leading = { Icon(AlbaIcons.VerifiedUser, null, tint = AlbaTheme.colors.success) },
            trailing = { AlbaInfoToggle(more, { more = it }, stringResource(R.string.details), Modifier.testTag("free-up-space-info")) },
            contentPadding = PaddingValues(start = AlbaSpacing.lg, end = AlbaSpacing.xs, top = AlbaSpacing.xs, bottom = AlbaSpacing.xs))
        AlbaReveal(more) {
            AlbaListItem {
                Text(stringResource(R.string.free_up_space_intro), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        AlbaListItem(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when {
                candidates == null -> Text(stringResource(R.string.checking), style = MaterialTheme.typography.bodyMedium)
                candidates.mediaIds.isEmpty() -> Text(stringResource(R.string.free_up_space_nothing), style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.testTag("free-up-space-empty"))
                else -> {
                    // One run frees at most PHONE_TRASH_LIMIT items: show what this run frees, and say when more remain.
                    val now = candidates.mediaIds.size.coerceAtMost(PHONE_TRASH_LIMIT)
                    val bytes = Formatter.formatShortFileSize(context,
                        candidates.byteCounts.take(now).sum().takeIf { candidates.byteCounts.isNotEmpty() } ?: candidates.byteCount)
                    AlbaBigNumber(bytes, pluralStringResource(R.plurals.free_up_space_big_label, now, now),
                        Modifier.testTag("free-up-space-summary"), color = MaterialTheme.colorScheme.primary)
                    val more = candidates.mediaIds.size - now
                    if (more > 0) {
                        Text(pluralStringResource(R.plurals.free_up_space_more_remain, more, more), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("free-up-space-more"))
                    }
                    if (!state.checking) {
                        var confirm by remember { mutableStateOf(false) }
                        Button(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth().testTag("free-up-space-start")) {
                            Text(stringResource(R.string.free_up_space_button, bytes))
                        }
                        if (confirm) AlertDialog(
                            onDismissRequest = { confirm = false },
                            title = { Text(stringResource(R.string.free_up_space_title)) },
                            text = { Text(stringResource(R.string.free_up_space_confirm)) },
                            confirmButton = { TextButton(onClick = { confirm = false; actions.freeUpSpace(candidates.mediaIds) },
                                modifier = Modifier.testTag("free-up-space-confirm")) { Text(stringResource(R.string.welcome_continue)) } },
                            dismissButton = { TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) } },
                        )
                    }
                }
            }
        }
    }
}

/** The demo's scenario controls, so reviewers can see an interruption, a Wi-Fi wait and the clean-up preview. */
@Composable
private fun DemoControls(session: SessionState, transfers: TransferState, actions: AccountScreenActions) {
    val backup = transfers.backup
    Spacer(Modifier.height(18.dp))
    Text(stringResource(R.string.demo_sync_description), style = MaterialTheme.typography.bodyMedium)
    session.lastRefreshedAt?.let {
        Text(stringResource(R.string.library_refreshed_at, timestampLabel(it)), style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = actions::checkConnection, enabled = !session.isRefreshing, modifier = Modifier.fillMaxWidth().testTag("demo-sync-refresh")) {
        Text(stringResource(R.string.demo_sync_refresh))
    }
    if (!backup.enabled) return
    var confirmCleanup by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { actions.demoBackupAction(TransferId(DemoTransferMode.CONTROL_INTERRUPT)) },
        modifier = Modifier.fillMaxWidth().testTag("demo-backup-interrupt")) {
        Text(stringResource(R.string.demo_backup_interrupt))
    }
    OutlinedButton(onClick = { actions.demoBackupAction(TransferId(DemoTransferMode.CONTROL_WIFI)) },
        modifier = Modifier.fillMaxWidth().testTag("demo-backup-pause-wifi")) {
        Text(stringResource(R.string.demo_backup_pause_wifi))
    }
    if (FREE_UP_SPACE_ENABLED) OutlinedButton(onClick = { confirmCleanup = true }, modifier = Modifier.fillMaxWidth().testTag("demo-cleanup-preview"),
        enabled = transfers.queue.isNotEmpty() && transfers.queue.all { row -> row.state == TransferViewState.VERIFIED }) {
        Text(stringResource(R.string.demo_cleanup_preview))
    }
    if (FREE_UP_SPACE_ENABLED && confirmCleanup) AlertDialog(onDismissRequest = { confirmCleanup = false },
        title = { Text(stringResource(R.string.demo_cleanup_preview)) },
        text = { Text(stringResource(R.string.demo_cleanup_disclosure)) },
        confirmButton = {
            TextButton(onClick = { confirmCleanup = false; actions.demoBackupAction(TransferId(DemoTransferMode.CONTROL_CLEANUP)) },
                modifier = Modifier.testTag("demo-cleanup-confirm")) {
                Text(stringResource(R.string.welcome_continue))
            }
        },
        dismissButton = { TextButton(onClick = { confirmCleanup = false }) { Text(stringResource(R.string.not_now)) } })
}
