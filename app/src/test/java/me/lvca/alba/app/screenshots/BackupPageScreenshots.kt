package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import me.lvca.alba.protocol.account.ICloudAccountState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Goldens of the Backup page and the backup consent dialog, from fixed state: backing up with the ring counting, and the
 * dialog with its storage meter. The page's other states are checked in `BackupPageTest`. Recorded and compared like
 * [AppScreenshots]; the account is invented.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class BackupPageScreenshots {
    @get:Rule val compose = createComposeRule()

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/standard/$name.png", roborazziOptions = strict)
    }

    @Test fun backingUp() {
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                ICloudAccountScreen(
                    session = SessionState(accountState = account, network = NetworkStatus(true, false), requestedPage = ProfilePage.BACKUP),
                    transfers = backingUpState,
                    phoneStorage = PhoneStorageState(),
                    mediaBusy = false,
                    diagnostics = DiagnosticsConsent(),
                    actions = testAlbaActions(),
                )
            }
        }
        capture("backup-page-backing-up")
    }

    @Test fun disclosure() {
        compose.setContent {
            AlbaTheme(darkTheme = false) {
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

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
