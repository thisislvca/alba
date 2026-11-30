package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.DiagnosticsConsent
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.platform.NetworkStatus
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.BackupSetup
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.account.BackupDisclosure
import me.lvca.alba.app.ui.account.ICloudAccountScreen
import me.lvca.alba.app.ui.account.ProfilePage
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.model.BackupDraftId
import me.lvca.alba.engine.model.BackupLibrarySummary
import me.lvca.alba.engine.model.BackupProgress
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupView
import me.lvca.alba.engine.model.CloudStorageUsage
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.protocol.account.ICloudAccountState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Goldens of the Backup page and the backup consent dialog, from fixed state: backing up with the ring counting, waiting
 * for Wi-Fi with the reason open, the settings and "How backup works", and the dialog with its storage meter. Recorded
 * and compared like [AppScreenshots]; the account is invented.
 */
@RunWith(AndroidJUnit4::class)
abstract class BackupPageScreenshots(private val variant: String, private val darkTheme: Boolean) {
    @get:Rule val compose = createComposeRule()

    private fun show(transfers: TransferState, network: NetworkStatus = NetworkStatus(true, false)) {
        compose.setContent {
            AlbaTheme(darkTheme = darkTheme) {
                ICloudAccountScreen(
                    session = SessionState(accountState = account, network = network, requestedPage = ProfilePage.BACKUP),
                    transfers = transfers,
                    phoneStorage = PhoneStorageState(),
                    mediaBusy = false,
                    diagnostics = DiagnosticsConsent(),
                    actions = testAlbaActions(),
                )
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
    }

    // One capture per test: CI's golden update counts one Roborazzi result per screenshot test.
    @Test fun backingUp() {
        show(backingUpState)
        capture("backup-page-backing-up")
    }

    @Test fun settings() {
        show(backingUpState)
        compose.onNodeWithTag("backup-pause").performScrollTo()
        capture("backup-page-settings")
    }

    @Test fun howItWorks() {
        show(backingUpState)
        compose.onNodeWithTag("backup-how-info").performScrollTo().performClick()
        compose.onNodeWithTag("backup-how-detail").performScrollTo()
        capture("backup-page-how-it-works")
    }

    @Test fun waitingForWifi() {
        val waiting = List(3) { TransferView(TransferId("w$it"), "device:$it", "IMG_$it.jpg", TransferViewState.WAITING, 1, 1, automatic = true) }
        show(TransferState(backup = on, queue = waiting), NetworkStatus(true, metered = true))
        compose.onNodeWithTag("backup-status-info").performClick()
        capture("backup-page-waiting-wifi")
    }

    @Test fun disclosure() {
        compose.setContent {
            AlbaTheme(darkTheme = darkTheme) {
                BackupDisclosure(BackupSetup(BackupDraftId("draft"), "alex@example.com",
                    library = BackupLibrarySummary(items = 1_284, bytes = 18L * GIB)), storage = storage, accept = {}, dismiss = {})
            }
        }
        capture("backup-disclosure")
    }

    private companion object {
        const val GIB = 1024L * 1024 * 1024
        val account = ICloudAccountState.SignedIn("alex@example.com")
        val on = BackupView(enabled = true, destinationLabel = "alex@example.com", scope = BackupScope.CAMERA_MEDIA, includesExisting = true)
        val backingUpState = TransferState(backup = on, backupProgress = BackupProgress(backedUp = 412, eligible = 980, pending = 568))
        val storage = CloudStorageUsage(usedBytes = 112L * GIB, totalBytes = 200L * GIB, categories = emptyList(), checkedAtEpochMillis = 0)
    }
}

@Config(qualifiers = STANDARD)
class StandardBackupPageScreenshots : BackupPageScreenshots("standard", darkTheme = false)

@Config(qualifiers = STANDARD)
class DarkBackupPageScreenshots : BackupPageScreenshots("dark", darkTheme = true)

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
