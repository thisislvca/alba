package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.gallery.GalleryState
import me.lvca.alba.app.platform.NetworkStatus
import me.lvca.alba.app.testing.setAlbaContent
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupView
import me.lvca.alba.engine.model.LARGE_ITEM_BYTES
import me.lvca.alba.engine.model.TransferFailureReason
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Goldens of the Activity sheet from fixed state: backup with items held back for different reasons, each group a
 * coloured chip with its fix, then the queue's rows with thumbnails, reason chips and icon-only Retry. Recorded and
 * compared like [AppScreenshots]; the file names are invented.
 */
@RunWith(AndroidJUnit4::class)
abstract class ActivitySheetScreenshots(private val variant: String, private val darkTheme: Boolean) {
    @get:Rule val compose = createComposeRule()

    private val library = ScreenshotFixtures.library(6)

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
    }

    // One capture per test: CI's golden update counts one Roborazzi result per screenshot test.
    @Test fun heldBack() {
        show()
        capture("activity-sheet-held-back")
    }

    @Test fun queue() {
        show()
        compose.onNodeWithTag("activity-scroll").performScrollToNode(hasTestTag("transfer-row-picked"))
        capture("activity-sheet-held-back-queue")
    }

    private fun show() {
        val queue = listOf(
            TransferView(TransferId("video"), library[0].id, "IMG_0412.MOV", TransferViewState.WAITING, LARGE_ITEM_BYTES + 1, 1, automatic = true),
            TransferView(TransferId("access"), library[1].id, "IMG_0413.HEIC", TransferViewState.NEEDS_ATTENTION, 1, 1, automatic = true,
                retryable = true, failureReason = TransferFailureReason.PHOTO_ACCESS),
            TransferView(TransferId("stopped"), library[2].id, "IMG_0414.HEIC", TransferViewState.NEEDS_ATTENTION, 1, 1, automatic = true,
                retryable = true, failureReason = TransferFailureReason.STOPPED),
            TransferView(TransferId("upload"), library[3].id, "IMG_0415.HEIC", TransferViewState.UPLOADING, 1, 1, automatic = true),
            TransferView(TransferId("picked"), null, "scan.jpg", TransferViewState.UNRESOLVED, 1, 1),
        )
        compose.setAlbaContent(GalleryState(items = library, deviceMediaAccess = true),
            ScreenshotFixtures.signedIn.copy(network = NetworkStatus(true, metered = true)),
            TransferState(backup = BackupView(enabled = true, destinationLabel = "alex@example.com", scope = BackupScope.CAMERA_MEDIA,
                includesExisting = true), queue = queue),
            darkTheme = darkTheme)
        compose.onNodeWithTag("activity-button").performClick()
    }
}

@Config(qualifiers = STANDARD)
class StandardActivitySheetScreenshots : ActivitySheetScreenshots("standard", darkTheme = false)

@Config(qualifiers = STANDARD)
class DarkActivitySheetScreenshots : ActivitySheetScreenshots("dark", darkTheme = true)

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
