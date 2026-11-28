package me.lvca.alba.app.account

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.account.SessionExpiredPrompt
import me.lvca.alba.app.ui.account.showsExpiredPrompt
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.SessionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** When Apple ends the saved session, Alba asks once to sign in again instead of only marking the avatar. */
@RunWith(AndroidJUnit4::class)
class SessionExpiredPromptTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<AlbaApplication>()
    private val expired = ICloudAccountState.SignedIn("alex@example.com", SessionStatus.EXPIRED)

    @Test fun onlyAnExpiredSessionAsksAndOnlyOncePerLaunch() {
        assertTrue(showsExpiredPrompt(expired, shown = false, accountOpen = false, dialogOpen = false))
        assertFalse(showsExpiredPrompt(expired, shown = true, accountOpen = false, dialogOpen = false))
        assertFalse(showsExpiredPrompt(expired, shown = false, accountOpen = true, dialogOpen = false))
        assertFalse(showsExpiredPrompt(expired, shown = false, accountOpen = false, dialogOpen = true))
        assertFalse(showsExpiredPrompt(ICloudAccountState.SignedIn("alex@example.com", SessionStatus.VERIFIED), false, false, false))
        assertFalse(showsExpiredPrompt(ICloudAccountState.SignedIn("alex@example.com", SessionStatus.PHOTOS_NOT_ENABLED), false, false, false))
        assertFalse(showsExpiredPrompt(ICloudAccountState.SignedOut, false, false, false))
        assertFalse(showsExpiredPrompt(ICloudAccountState.Demo, false, false, false))
    }

    @Test fun thePromptSaysBackupIsPausedAndOffersSignIn() {
        var signIns = 0
        var dismissals = 0
        compose.setContent { AlbaTheme(darkTheme = false) { SessionExpiredPrompt(onSignIn = { signIns++ }, onDismiss = { dismissals++ }) } }

        compose.onNodeWithTag("session-expired-prompt").assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.session_expired_prompt_title)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.session_expired_prompt_message)).assertIsDisplayed()
        compose.onNodeWithTag("session-expired-sign-in").performClick()
        assertEquals(1, signIns)
        compose.onNodeWithTag("session-expired-later").performClick()
        assertEquals(1, dismissals)
    }
}
