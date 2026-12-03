package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.DiagnosticsConsent
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.platform.NetworkStatus
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.account.ICloudAccountScreen
import me.lvca.alba.app.ui.account.ProfilePage
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.SessionStatus
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.TimeZone

/**
 * Goldens of the account's status pages, from fixed state: the Permissions page as dots and words with one row open,
 * and iCloud Photos not active as numbered steps. Recorded and compared like [AppScreenshots]; the account is invented.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class AccountStatusScreenshots {
    @get:Rule val compose = createComposeRule()

    @Before fun fixTimeZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    private fun show(session: SessionState) {
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                ICloudAccountScreen(session, TransferState(), PhoneStorageState(), mediaBusy = false, DiagnosticsConsent(), testAlbaActions())
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/standard/$name.png", roborazziOptions = strict)
    }

    @Test fun permissions() {
        show(SessionState(accountState = ICloudAccountState.SignedIn("alex@example.com"), network = online, requestedPage = ProfilePage.PERMISSIONS))
        compose.onNodeWithTag("permission-location").performClick()
        capture("account-permissions")
    }

    @Test fun photosNotActive() {
        show(SessionState(accountState = ICloudAccountState.SignedIn("alex@example.com", SessionStatus.PHOTOS_NOT_ENABLED), network = online,
            requestedPage = ProfilePage.ACTIVATION))
        capture("account-photos-not-active")
    }

    private companion object {
        val online = NetworkStatus(true, false)
    }
}

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
