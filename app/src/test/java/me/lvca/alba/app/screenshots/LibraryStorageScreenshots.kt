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
import me.lvca.alba.app.gallery.LibraryPreparing
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.FreeUpSpaceState
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.account.DeviceFoldersPage
import me.lvca.alba.app.ui.account.FreeUpSpacePage
import me.lvca.alba.app.ui.account.PhoneStorageDetails
import me.lvca.alba.app.ui.designsystem.AlbaPageScaffold
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.gallery.LibraryPreparingCard
import me.lvca.alba.engine.model.BackupSettings
import me.lvca.alba.engine.model.DeviceFolder
import me.lvca.alba.engine.model.FreeUpSpaceCandidates
import me.lvca.alba.engine.model.LocalMediaStorage
import me.lvca.alba.engine.model.OfflineThumbnailProgress
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Goldens of the library's storage and progress surfaces, from fixed state: phone storage with offline photos waiting,
 * device folders, Free up space, and the iCloud library still being prepared. One capture per test, as CI's golden
 * update counts them; the folder names are generic.
 */
@RunWith(AndroidJUnit4::class)
abstract class LibraryStorageScreenshots(private val variant: String, private val darkTheme: Boolean) {
    @get:Rule val compose = createComposeRule()

    private fun page(title: Int, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            AlbaTheme(darkTheme = darkTheme) {
                AlbaPageScaffold(androidx.compose.ui.res.stringResource(title), onBack = {}) { Column { content() } }
            }
        }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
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

    @Test fun deviceFolders() {
        val folders = listOf(
            DeviceFolder("device-folder:external_primary:1", "Camera", "DCIM/Camera/", 1_210, isCamera = true),
            DeviceFolder("device-folder:external_primary:2", "Screenshots", "Pictures/Screenshots/", 40, isCamera = false, isScreenshots = true),
            DeviceFolder("device-folder:external_primary:3", "Downloads", "Download/", 7, isCamera = false),
        )
        page(R.string.backup_device_folders) {
            DeviceFoldersPage(TransferState(backupSettings = BackupSettings(deviceFolders = setOf(DeviceFolder.SCREENSHOTS)), deviceFolders = folders),
                testAlbaActions())
        }
        capture("device-folders")
    }

    @Test fun freeUpSpace() {
        page(R.string.free_up_space_title) {
            FreeUpSpacePage(TransferState(freeUpSpace = FreeUpSpaceState(FreeUpSpaceCandidates(List(312) { "device:$it" }, 4_200L * MB))),
                testAlbaActions())
        }
        capture("free-up-space")
    }

    @Test fun libraryPreparing() {
        page(R.string.library) { LibraryPreparingCard(LibraryPreparing(progress = 42), checking = false, checkNow = {}) }
        capture("library-preparing")
    }

    private companion object {
        const val MB = 1_000_000L
    }
}

@Config(qualifiers = STANDARD)
class StandardLibraryStorageScreenshots : LibraryStorageScreenshots("standard", darkTheme = false)

@Config(qualifiers = STANDARD)
class DarkLibraryStorageScreenshots : LibraryStorageScreenshots("dark", darkTheme = true)

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
