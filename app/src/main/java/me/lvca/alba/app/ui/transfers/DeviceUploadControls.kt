package me.lvca.alba.app.ui.transfers

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.R
import me.lvca.alba.app.messages.localizedStoredMessage
import me.lvca.alba.app.ui.designsystem.AlbaCard
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaInfoToggle
import me.lvca.alba.app.ui.designsystem.AlbaReveal
import me.lvca.alba.app.ui.designsystem.AlbaStatusChip
import me.lvca.alba.app.ui.designsystem.AlbaTone
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.app.ui.localized
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState

@Composable
internal fun DeviceUploadControls(
    uploadTransfer: TransferView?,
    isSignedIn: Boolean,
    demo: Boolean = false,
    isWorking: Boolean,
    onRequestUpload: () -> Unit,
    onContinuePastUnresolved: () -> Unit,
    onMoveVerifiedPhotoToTrash: () -> Unit,
    onOpenAccount: () -> Unit,
    onRetry: () -> Unit = {},
) {
    if (uploadTransfer == null) {
        if (isSignedIn || demo) {
            Button(
                onClick = onRequestUpload,
                enabled = !isWorking,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (isWorking) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(AlbaIcons.CloudUpload, contentDescription = null)
                }
                Spacer(Modifier.width(8.dp))
                Text(if (isWorking) stringResource(R.string.staging_original) else stringResource(if (demo) R.string.demo_upload_title else R.string.upload_to_icloud))
            }
        } else {
            OutlinedButton(
                onClick = onOpenAccount,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(AlbaIcons.Lock, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.sign_in_to_upload))
            }
        }
        return
    }

    var why by rememberSaveable(uploadTransfer.id.value) { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
        // Verified status is already shown in the metadata card above these actions.
        if (uploadTransfer.state != TransferViewState.VERIFIED) {
            AlbaCard(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
                    // The state as a chip and the size as a figure; the stored message, a sentence, is behind the info icon.
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
                        val reason = uploadTransfer.failureReason
                        if (reason != null) ReasonChip(reason, Modifier.weight(1f, fill = false), labelTag = "upload-state")
                        else AlbaStatusChip(uploadTransfer.state.label(), uploadTransfer.state.tone(), Modifier.weight(1f, fill = false),
                            icon = uploadTransfer.state.icon(), labelModifier = Modifier.testTag("upload-state"))
                        Text(Formatter.formatShortFileSize(LocalContext.current, uploadTransfer.byteCount), Modifier.weight(1f),
                            style = MaterialTheme.typography.labelLarge)
                        val explanation = uploadTransfer.message != null || uploadTransfer.state == TransferViewState.UNRESOLVED
                        if (explanation) AlbaInfoToggle(why, { why = it }, stringResource(R.string.details), Modifier.testTag("upload-info"))
                        if (uploadTransfer.retryable && !demo) RetryIconButton(onRetry, Modifier.testTag("retry-upload"), enabled = !isWorking)
                    }
                    AlbaReveal(why) {
                        Column(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xs)) {
                            uploadTransfer.message?.let { Text(localizedStoredMessage(it).localized(), style = MaterialTheme.typography.bodyMedium) }
                            if (uploadTransfer.state == TransferViewState.UNRESOLVED) {
                                Text(stringResource(R.string.unresolved_item_explanation), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    if (uploadTransfer.state == TransferViewState.NEEDS_SIGN_IN) {
                        OutlinedButton(
                            onClick = onOpenAccount,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(AlbaIcons.Lock, contentDescription = null)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.open_icloud_account))
                        }
                    }
                    if (uploadTransfer.state == TransferViewState.UNRESOLVED) {
                        OutlinedButton(
                            onClick = onContinuePastUnresolved,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.skip_unresolved_item))
                        }
                    }
                }
            }
        }
        if (uploadTransfer.state == TransferViewState.VERIFIED) {
            // Removing the phone copy is checked again first; how, is behind the info icon.
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(
                    onClick = onMoveVerifiedPhotoToTrash,
                    enabled = !isWorking,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("move-phone-original-to-trash"),
                ) {
                    Icon(AlbaIcons.DeleteSweep, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (isWorking) stringResource(R.string.rechecking_exact_originals) else stringResource(R.string.move_phone_original_to_trash))
                }
                AlbaInfoToggle(why, { why = it }, stringResource(R.string.details), Modifier.testTag("move-to-trash-info"))
            }
            AlbaReveal(why) {
                Text(
                    stringResource(R.string.alba_rechecks_the_current_phone_and_icloud_bytes_first_android_then_asks_you_to_confi),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** An item on its way reads as under way; one that needs the user, or may be stuck, reads as a problem. */
internal fun TransferViewState.tone(): AlbaTone = when (this) {
    TransferViewState.WAITING, TransferViewState.UPLOADING, TransferViewState.CHECKING_ICLOUD -> AlbaTone.ACTIVE
    TransferViewState.VERIFIED -> AlbaTone.GOOD
    TransferViewState.SKIPPED -> AlbaTone.NEUTRAL
    TransferViewState.UNRESOLVED, TransferViewState.NEEDS_SIGN_IN, TransferViewState.NEEDS_ATTENTION,
    TransferViewState.UNSUPPORTED -> AlbaTone.PROBLEM
}
