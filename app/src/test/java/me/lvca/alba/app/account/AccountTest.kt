package me.lvca.alba.app.account

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import me.lvca.alba.app.R
import me.lvca.alba.app.testing.AlbaAppRule
import me.lvca.alba.app.testing.pressBack
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AccountTest {
    @get:Rule val app = AlbaAppRule()
    private val compose get() = app.compose

    /** Sign-in from the profile, as for an account whose session Apple no longer accepts. */
    private fun openSignIn() {
        app.application.fixtureAccount.transport.sessionAccepted = false
        runBlocking { app.application.graph.accountManager.restore(force = true) }
        compose.onNodeWithTag("account-button").performClick()
        compose.onNodeWithTag("profile-sign-in").performClick()
    }

    @Test fun signInStartsDisabledAndExplainsCompatibility() {
        openSignIn()
        compose.onNodeWithText(app.string(R.string.sign_in_heading)).assertIsDisplayed()
        compose.onNodeWithTag("sign-in-submit").assertIsNotEnabled()
        compose.onNodeWithTag("sign-in-compatibility").performScrollTo().performClick()
        compose.onNodeWithTag("sign-in-compatibility-dialog").assertIsDisplayed()
        compose.onNodeWithText(app.string(R.string.supported_in_v1_normal_two_factor_authentication_and_the_personal_library_security_ke))
            .performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("sign-in-compatibility-close").performClick()
        compose.onNodeWithTag("sign-in-compatibility-dialog").assertDoesNotExist()
        compose.onNodeWithText(app.string(R.string.apple_account)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(app.string(R.string.password)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("sign-in-submit").assertIsDisplayed()
    }

    /** Sign-in opened from the profile has no back button and no demo link; the system's back returns. */
    @Test fun signInFromTheProfileLeavesByTheBackGesture() {
        openSignIn()
        compose.onNodeWithTag("sign-in-page").assertIsDisplayed()
        compose.onNodeWithContentDescription(app.string(R.string.back_action)).assertDoesNotExist()
        compose.onNodeWithTag("sign-in-demo").assertDoesNotExist()
        compose.pressBack()
        compose.onNodeWithTag("sign-in-page").assertDoesNotExist()
        compose.onNodeWithTag("profile-sign-in").assertIsDisplayed()
    }

    /**
     * Rotation keeps both fields. The password survives only because the view model holds it in memory
     * ([SignInDraft]); it is never written to saved state, so process death still forgets it.
     */
    @Test fun accountDraftAndPasswordSurviveRotation() {
        openSignIn()
        compose.onNodeWithText(app.string(R.string.apple_account)).performTextReplacement("local-restoration@example.invalid")
        compose.onNodeWithText(app.string(R.string.password)).performTextInput("never-persist-this")
        // The field masks the password in its semantics, so its text cannot be searched for; its length and the
        // sign-in button, which needs both fields, show whether it survived.
        fun passwordLength() = compose.onNodeWithText(app.string(R.string.password)).fetchSemanticsNode()
            .config[SemanticsProperties.EditableText].length
        assertEquals("never-persist-this".length, passwordLength())
        compose.onNodeWithTag("sign-in-submit").assertIsEnabled()
        app.recreate()
        compose.onNodeWithText("local-restoration@example.invalid").assertIsDisplayed()
        assertEquals("never-persist-this".length, passwordLength())
        compose.onNodeWithTag("sign-in-submit").assertIsEnabled()
    }
}

@RunWith(AndroidJUnit4::class)
class DemoProfileTest {
    @get:Rule val app = AlbaAppRule(demo = true)
    private val compose get() = app.compose

    @Test fun demoProfileShowsTheDemoBadgeAndStorageAcrossRecreation() {
        compose.onNodeWithTag("account-button").performClick()
        compose.onNodeWithText(app.string(R.string.demo_badge)).assertIsDisplayed()
        compose.onNodeWithText(app.string(R.string.icloud_storage)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(app.string(R.string.check_connection_and_storage)).performScrollTo().assertIsDisplayed()
        app.recreate()
        compose.onNodeWithText(app.string(R.string.icloud_storage)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(app.string(R.string.no_apple_account_connected)).performScrollTo().assertIsDisplayed()
    }
}
