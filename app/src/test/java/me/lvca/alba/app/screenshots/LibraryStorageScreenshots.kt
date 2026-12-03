package me.lvca.alba.app.screenshots

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.R
import me.lvca.alba.app.account.OfflinePhotosStatus
import me.lvca.alba.app.account.OfflinePhotosWait
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.FreeUpSpaceState
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.account.FreeUpSpacePage
import me.lvca.alba.app.ui.account.PhoneStorageDetails
import me.lvca.alba.app.ui.designsystem.AlbaPageScaffold
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.model.FreeUpSpaceCandidates
import me.lvca.alba.engine.model.LocalMediaStorage
import me.lvca.alba.engine.model.OfflineThumbnailProgress
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Goldens of the library's storage pages, from fixed state: phone storage with offline photos waiting, and Free up
 * space. Recorded and compared like [AppScreenshots].
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class LibraryStorageScreenshots {
    @get:Rule val compose = createComposeRule()

    private fun page(title: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                AlbaPageScaffold(androidx.compose.ui.res.stringResource(title), onBack = {}) { Column { content() } }
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/standard/$name.png", roborazziOptions = strict)
    }

    @Test fun phoneStorage() {
        page(R.string.phone_storage_title) {
            PhoneStorageDetails(PhoneStorageState(
                usage = LocalMediaStorage(previewBytes = 820L * MB, viewerBytes = 240L * MB, originalBytes = 1_300L * MB, availableBytes = 18_000L * MB),
                offlinePhotos = OfflinePhotosStatus(OfflineThumbnailProgress(libraryCount = 12_606, setSize = 12_606, savedCount = 8_400),
                    wait = OfflinePhotosWait.WIFI_AND_CHARGING),
            ), busy = false, testAlbaActions())
        }
        compose.onNodeWithTag("offline-photos-status").performScrollTo()
        capture("phone-storage")
    }

    @Test fun freeUpSpace() {
        page(R.string.free_up_space_title) {
            FreeUpSpacePage(TransferState(freeUpSpace = FreeUpSpaceState(FreeUpSpaceCandidates(List(312) { "device:$it" }, 4_200L * MB))),
                testAlbaActions())
        }
        capture("free-up-space")
    }

    private companion object {
        const val MB = 1_000_000L
    }
}

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
