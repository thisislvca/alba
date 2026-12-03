package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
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
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.TimeZone

/**
 * Settings rows at Android's largest text size (2×), where a row's button can leave its title almost no room. Italian
 * is captured too: its labels ("Apri impostazioni") are the longest. Rendered like [AppScreenshots].
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "en-rUS-w411dp-h914dp-port-hdpi")
class LargeTextScreenshots {
    @get:Rule val compose = createComposeRule()

    @Before fun fixEnvironment() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        RuntimeEnvironment.setFontScale(LARGEST_FONT_SCALE)
    }

    private fun showPermissions() {
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                ICloudAccountScreen(SessionState(accountState = ICloudAccountState.SignedIn("alex@example.com"),
                    network = NetworkStatus(true, false), requestedPage = ProfilePage.PERMISSIONS),
                    TransferState(), PhoneStorageState(), mediaBusy = false, DiagnosticsConsent(), testAlbaActions())
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        renderScreenshot("font-2.0", name)
    }

    @Test fun permissions() {
        showPermissions()
        capture("account-permissions")
    }

    @Test @Config(qualifiers = "it-rIT-w411dp-h914dp-port-hdpi")
    fun permissionsInItalian() {
        showPermissions()
        // The battery row, whose "Apri impostazioni" is the widest action on the page.
        compose.onNodeWithTag("permission-battery").performScrollTo()
        capture("account-permissions-it")
    }

    private companion object {
        /** Android 14's largest font size. */
        const val LARGEST_FONT_SCALE = 2f
    }
}
