package me.lvca.alba.app.screenshots

import android.content.Context
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.DiagnosticsConsent
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.testing.SHORT_WAIT
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.account.ConvertFormatsSheet
import me.lvca.alba.app.ui.account.ICloudAccountScreen
import me.lvca.alba.app.ui.account.ProfilePage
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.transfers.ProvideMediaLookup
import me.lvca.alba.engine.model.BackupProgress
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupView
import me.lvca.alba.engine.model.ConversionGroupKind
import me.lvca.alba.engine.model.ConversionSummary
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.model.MediaAvailability
import me.lvca.alba.engine.model.MediaKind
import me.lvca.alba.engine.model.MediaOrigin
import me.lvca.alba.engine.model.TransferFailureReason
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.fixture.FixtureMedia
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * Screenshots of the prompt to upload converted copies of files iCloud refuses, from fixed state: the sheet in light and
 * dark, the Backup page's "Format not supported" group that opens it (each file with its preview, the unreadable RAW
 * file with the fallback glyph), the backup setting with its choices, and the Motion photos dialog beside it. Rendered
 * like [AppScreenshots]; the file names are invented.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class ConvertFormatsScreenshots {
    @get:Rule val compose = createComposeRule()

    private fun capture(name: String) {
        compose.waitForIdle()
        renderScreenshot("standard", name)
    }

    @Test fun sheetLight() {
        compose.setContent { AlbaTheme(darkTheme = false) { ConvertFormatsSheet(ScreenshotFixtures.convertPrompt, convert = {}, dismiss = {}) } }
        capture("convert-formats-sheet")
    }

    @Test fun sheetDark() {
        compose.setContent { AlbaTheme(darkTheme = true) { ConvertFormatsSheet(ScreenshotFixtures.convertPrompt, convert = {}, dismiss = {}) } }
        capture("convert-formats-sheet-dark")
    }

    @Test fun backupPageGroup() {
        showBackupPage()
        compose.onNodeWithTag("backup-failure-group-format-not-supported").performScrollTo()
        awaitPreviews()
        capture("convert-formats-backup-group")
        compose.onNodeWithTag("backup-failure-convert").performClick()
        capture("convert-formats-backup-sheet")
    }

    @Test fun setting() {
        showBackupPage()
        compose.onNodeWithTag("unsupported-files-setting").performScrollTo()
        capture("convert-formats-setting")
        compose.onNodeWithTag("unsupported-files-setting").performClick()
        capture("convert-formats-setting-dialog")
    }

    @Test fun motionPhotosDialog() {
        showBackupPage()
        compose.onNodeWithTag("motion-photos-setting").performScrollTo().performClick()
        capture("backup-motion-photos-dialog")
    }

    /** Every refused file's preview has decoded, and the RAW file Android can't read shows the fallback glyph. */
    private fun awaitPreviews() {
        compose.waitUntil(SHORT_WAIT) {
            val loaded = refused.indices.count { index ->
                compose.onAllNodesWithTag("transfer-preview-refused-$index", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            val failed = compose.onAllNodesWithTag("tile-preview-problem", useUnmergedTree = true).fetchSemanticsNodes().size
            loaded == refused.size - 1 && failed == 1
        }
    }

    private fun showBackupPage() {
        val media = previews()
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                ProvideMediaLookup(media) {
                    ICloudAccountScreen(ScreenshotFixtures.signedIn.copy(requestedPage = ProfilePage.BACKUP), transfers, PhoneStorageState(),
                        mediaBusy = false, DiagnosticsConsent(), testAlbaActions())
                }
            }
        }
    }

    /**
     * The refused files as phone items with preview files: a bundled fixture photo for each, and for the ARW bytes no
     * decoder reads, so its row falls back to the glyph.
     */
    private fun previews(): List<GalleryMedia> {
        val dir = ApplicationProvider.getApplicationContext<Context>().cacheDir
        return refused.mapIndexed { index, name ->
            val file = File(dir, "convert-preview-$index")
            if (name.endsWith(".ARW")) file.writeBytes(ByteArray(UNREADABLE_BYTES) { 0x2A })
            else FixtureMedia.photo(PHOTOS[index]).use { input -> file.outputStream().use { input.copyTo(it) } }
            GalleryMedia(
                id = "device:refused-$index", fileName = name, capturedAtEpochMillis = 0, width = 4032, height = 3024,
                origin = MediaOrigin.DEVICE, availability = MediaAvailability.PREVIEW_CACHED, previewReference = file.path,
                originalReference = null, accentStartArgb = 0xFF8A9BA8, accentEndArgb = 0xFF3E4A53, kind = MediaKind.PHOTO,
                mimeType = "image/jpeg", durationMillis = null, isFavorite = false,
            )
        }
    }

    private companion object {
        const val UNREADABLE_BYTES = 512
        val PHOTOS = listOf(3, 7, 11, 5, 14, 1)
        val refused = listOf("DSC_0412.DNG", "PXL_20240611_animated.gif", "scan_0003.tiff", "IMG_0921.avif", "clip.webm", "_DSC1180.ARW")
        val queue = refused.mapIndexed { index, name ->
            TransferView(TransferId("refused-$index"), "device:refused-$index", name, TransferViewState.UNSUPPORTED, 1, 1, automatic = true,
                retryable = true, failureReason = TransferFailureReason.FORMAT_NOT_SUPPORTED)
        }
        val transfers = TransferState(
            backup = BackupView(enabled = true, destinationLabel = "alex@example.com", scope = BackupScope.CAMERA_MEDIA, includesExisting = true),
            backupProgress = BackupProgress(backedUp = 974, eligible = 980, pending = 0),
            queue = queue,
            // What the engine reads from the refused files' bytes: one of each group, and the ARW it can't convert.
            conversions = ConversionSummary(ConversionGroupKind.entries.associateWith { 1 }, unconvertible = 1),
        )
    }
}

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
