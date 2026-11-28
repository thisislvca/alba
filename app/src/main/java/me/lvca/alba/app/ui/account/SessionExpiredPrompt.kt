package me.lvca.alba.app.ui.account

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.SessionStatus

/**
 * Whether to ask to sign in again: Apple ended the saved session ([state] expired), so backup and sync have stopped.
 * Asked once per launch ([shown]), and never over the account screen or another dialog.
 */
internal fun showsExpiredPrompt(state: ICloudAccountState, shown: Boolean, accountOpen: Boolean, dialogOpen: Boolean): Boolean =
    (state as? ICloudAccountState.SignedIn)?.status == SessionStatus.EXPIRED && !shown && !accountOpen && !dialogOpen

/** Says Apple ended the session and offers sign-in, which opens with the saved Apple Account filled in. */
@Composable
internal fun SessionExpiredPrompt(onSignIn: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(AlbaIcons.CloudOff, null) },
        title = { Text(stringResource(R.string.session_expired_prompt_title)) },
        text = { Text(stringResource(R.string.session_expired_prompt_message)) },
        confirmButton = {
            TextButton(onClick = onSignIn, modifier = Modifier.testTag("session-expired-sign-in")) {
                Text(stringResource(R.string.session_expired_prompt_sign_in))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.testTag("session-expired-later")) {
                Text(stringResource(R.string.not_now))
            }
        },
        modifier = Modifier.testTag("session-expired-prompt"),
    )
}
