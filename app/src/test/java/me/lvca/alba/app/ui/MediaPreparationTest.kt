package me.lvca.alba.app.ui

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.DiagnosticsConsent
import me.lvca.alba.app.R
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.actions.MediaWork
import me.lvca.alba.app.gallery.GalleryState
import me.lvca.alba.app.screenshots.ScreenshotFixtures
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Preparing copies for the share sheet or another app shows as progress with Cancel in the snackbar slot, not in a
 * dialog: the screen stays usable, Cancel stops the work, and the progress goes once the work ends.
 */
@RunWith(AndroidJUnit4::class)
class MediaPreparationTest {
    @get:Rule
    val compose = createComposeRule()

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val library = ScreenshotFixtures.gallery()
    private val selecting = library.copy(selection = library.items.take(3).map { it.id }.toSet())
    private val viewing = library.copy(selectedMedia = library.items[0])
    private val work = mutableStateOf(MediaWork())
    private var cancels = 0

    private fun show(gallery: GalleryState, mediaWork: MediaWork) {
        work.value = mediaWork
        // Cancelling ends the work, as the view model's runner does.
        val actions = testAlbaActions(cancelShare = { cancels++; work.value = MediaWork() })
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                AlbaApp(gallery = gallery, session = ScreenshotFixtures.signedIn, transfers = TransferState(),
                    phoneStorage = PhoneStorageState(), mediaWork = work.value, previewRetryVersion = 0, message = null,
                    diagnostics = DiagnosticsConsent(), actions = actions)
            }
        }
    }

    private fun selectionShare() =
        compose.onNode(hasContentDescription(context.getString(R.string.share)) and hasAnyAncestor(hasTestTag("selection-toolbar")))

    @Test
    fun sharingASelectionShowsProgressWithoutADialogAndLeavesTheScreenUsable() {
        show(selecting, MediaWork(busy = true, sharing = true))

        compose.onNodeWithTag("share-preparing").assertIsDisplayed()
        compose.onNode(hasText(context.getString(R.string.preparing_to_share)) and hasAnyAncestor(hasTestTag("share-preparing")))
            .assertIsDisplayed()
        compose.onNodeWithTag("preparing-cancel").assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        // Share cannot start again while it runs; the rest of the toolbar still answers.
        selectionShare().assertIsNotEnabled()
        compose.onNodeWithTag("selection-more").performClick()
        compose.onNodeWithTag("selection-more-menu").assertIsDisplayed()
    }

    @Test
    fun cancelStopsTheWorkAndHidesTheProgress() {
        show(selecting, MediaWork(busy = true, sharing = true))

        compose.onNodeWithTag("preparing-cancel").performClick()

        assertEquals(1, cancels)
        compose.onNodeWithTag("share-preparing").assertDoesNotExist()
        selectionShare().assertIsEnabled()
    }

    @Test
    fun theProgressGoesWhenTheWorkEnds() {
        show(selecting, MediaWork(busy = true, sharing = true))
        compose.onNodeWithTag("share-preparing").assertIsDisplayed()

        work.value = MediaWork()

        compose.onNodeWithTag("share-preparing").assertDoesNotExist()
        compose.onNodeWithTag("preparing-cancel").assertDoesNotExist()
        assertEquals(0, cancels)
        selectionShare().assertIsEnabled()
    }

    @Test
    fun gettingAnOriginalShowsProgressInTheViewerWithoutADialog() {
        show(viewing, MediaWork(busy = true, preparingOriginal = true))

        compose.onNodeWithTag("original-preparing").assertIsDisplayed()
        compose.onNode(hasText(context.getString(R.string.viewer_preparing_original)) and hasAnyAncestor(hasTestTag("original-preparing")))
            .assertIsDisplayed()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithTag("viewer-share").assertIsNotEnabled()
        // The viewer's menu still opens; using the original elsewhere waits for this one.
        compose.onNodeWithTag("viewer-more").performClick()
        compose.onNodeWithTag("viewer-use-open_with").assertIsNotEnabled()
    }
}
