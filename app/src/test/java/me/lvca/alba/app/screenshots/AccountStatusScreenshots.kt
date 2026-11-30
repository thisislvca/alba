package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.DiagnosticsConsent
import me.lvca.alba.app.account.AccountInfo
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.platform.NetworkStatus
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.account.ICloudAccountScreen
import me.lvca.alba.app.ui.account.ProfilePage
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.model.CloudStorageUsage
import me.lvca.alba.engine.model.StorageCategory
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.SessionStatus
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.TimeZone

/**
 * Goldens of the account's status surfaces, from fixed state: iCloud storage when full, with its check time and refresh;
 * the Permissions page as dots and words with one row open; web access off and iCloud Photos not active as numbered
 * steps. Recorded and compared like [AppScreenshots]; the account is invented.
 */
@RunWith(AndroidJUnit4::class)
abstract class AccountStatusScreenshots(private val variant: String, private val darkTheme: Boolean) {
    @get:Rule val compose = createComposeRule()

    @Before fun fixTimeZone() = TimeZone.setDefault(TimeZone.getTimeZone("UTC"))

    private fun show(session: SessionState) {
        compose.setContent {
            AlbaTheme(darkTheme = darkTheme) {
                ICloudAccountScreen(session, TransferState(), PhoneStorageState(), mediaBusy = false, DiagnosticsConsent(), testAlbaActions())
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
    }

    @Test fun storageFull() {
        show(SessionState(accountState = account, network = online, accountInfo = AccountInfo(storage = full)))
        compose.onNodeWithTag("profile-storage").performScrollTo()
        capture("account-storage-full")
    }

    @Test fun permissions() {
        show(SessionState(accountState = account, network = online, requestedPage = ProfilePage.PERMISSIONS))
        compose.onNodeWithTag("permission-location").performClick()
        capture("account-permissions")
    }

    @Test fun webAccessOff() {
        show(SessionState(accountState = account, network = online, webAccessOff = true))
        compose.onNodeWithTag("web-access-off").performScrollTo()
        capture("account-web-access-off")
    }

    @Test fun photosNotActive() {
        show(SessionState(accountState = ICloudAccountState.SignedIn("alex@example.com", SessionStatus.PHOTOS_NOT_ENABLED), network = online,
            requestedPage = ProfilePage.ACTIVATION))
        capture("account-photos-not-active")
    }

    private companion object {
        val account = ICloudAccountState.SignedIn("alex@example.com")
        val online = NetworkStatus(true, false)
        val full = CloudStorageUsage(usedBytes = 50L shl 30, totalBytes = 50L shl 30,
            categories = listOf(StorageCategory("Photos", 41L shl 30), StorageCategory("Backup", 6L shl 30), StorageCategory("Mail", 3L shl 30)),
            checkedAtEpochMillis = 1_790_000_000_000)
    }
}

@Config(qualifiers = STANDARD)
class StandardAccountStatusScreenshots : AccountStatusScreenshots("standard", darkTheme = false)

@Config(qualifiers = STANDARD)
class DarkAccountStatusScreenshots : AccountStatusScreenshots("dark", darkTheme = true)

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
