package me.lvca.alba.app.transfers

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.lvca.alba.app.R
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.gallery.GalleryState
import me.lvca.alba.app.testing.openViewerDetails
import me.lvca.alba.app.testing.setAlbaContent
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.model.MediaAvailability
import me.lvca.alba.engine.model.MediaOrigin
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.TransferFailureReason
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.protocol.account.ICloudAccountState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UploadControlsTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun verifiedPhonePhotoOffersSystemTrashOnlyAfterProof() {
        var trashRequested = false
        val media = deviceMedia()
        val transfer = transfer(media.id, TransferViewState.VERIFIED)

        compose.setAlbaContent(
            GalleryState(items = listOf(media), selectedMedia = media, deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(transfer), uploadsByMediaId = mapOf(media.id to transfer)),
            onTrash = { trashRequested = true },
        )

        compose.openViewerDetails()
        compose.onNodeWithText("Backed up to iCloud").assertIsDisplayed()
        compose.onNodeWithTag("move-phone-original-to-trash").performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertTrue(trashRequested) }
    }

    @Test
    fun pickerTransferAndSafeQueueReleaseAreVisible() {
        var pickerRequested = false
        var continued: TransferId? = null
        val unresolved = transfer(mediaId = null, state = TransferViewState.UNRESOLVED)

        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(unresolved)),
            onPick = { pickerRequested = true },
            onContinue = { continued = it },
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithTag("upload-picker-button").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("transfer-queue").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("selected.jpg").assertIsDisplayed()
        compose.onNodeWithText("Skip this item").performClick()
        compose.runOnIdle {
            assertTrue(pickerRequested)
            assertEquals(unresolved.id, continued)
        }
    }

    @Test
    fun queueRowsShowAThumbnailAReasonChipAndAnIconRetryWithNoSentence() {
        var retried: TransferId? = null
        val media = deviceMedia()
        val waiting = transfer(media.id, TransferViewState.NEEDS_ATTENTION).copy(retryable = true,
            message = StoredMessage.THIS_FILE_IS_NO_LONGER_ON_THE_PHONE.code, failureReason = TransferFailureReason.STOPPED)
        compose.setAlbaContent(
            GalleryState(items = listOf(media), deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(waiting)),
            onRetry = { retried = it },
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithTag("transfer-queue").performScrollTo()
        compose.onNodeWithTag("transfer-thumbnail-${waiting.id.value}", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("transfer-reason-${waiting.id.value}", useUnmergedTree = true)
            .assertTextEquals(context.getString(R.string.backup_failure_stopped))
        compose.onAllNodesWithText(context.getString(R.string.message_this_file_is_no_longer_on_the_phone)).assertCountEquals(0)
        compose.onNodeWithTag("retry-transfer-${waiting.id.value}").performScrollTo()
            .assertContentDescriptionEquals(context.getString(R.string.retry)).performClick()
        compose.runOnIdle { assertEquals(waiting.id, retried) }
    }

    @Test
    fun whyAnItemMayAlreadyBeInICloudIsBehindItsInfoIcon() {
        val unresolved = transfer(mediaId = null, state = TransferViewState.UNRESOLVED)
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(unresolved)),
        )

        compose.onNodeWithTag("activity-button").performClick()
        val why = context.getString(R.string.unresolved_item_explanation)
        compose.onNodeWithText(why).assertDoesNotExist()
        compose.onNodeWithTag("unresolved-info-${unresolved.id.value}").performScrollTo().performClick()
        compose.onNodeWithText(why).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun activityQueueIsLazyAndItsThumbDragsToTheEnd() {
        val transfers = (0 until 100).map { index ->
            TransferView(TransferId("bulk-$index"), null, "uploaded-$index.jpg", TransferViewState.VERIFIED, 1, index.toLong())
        }
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = transfers),
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithText("uploaded-99.jpg").assertDoesNotExist()
        val rail = compose.onNodeWithTag("activity-fast-scroll")
        val railBounds = rail.fetchSemanticsNode().boundsInRoot
        val closeBounds = compose.onNodeWithContentDescription(context.getString(R.string.close_surface))
            .fetchSemanticsNode().boundsInRoot
        assertTrue("The fast-scroll rail must not cover the close button", railBounds.top >= closeBounds.bottom)
        val thumbBounds = compose.onNodeWithTag("activity-fast-scroll-thumb").fetchSemanticsNode().boundsInRoot
        val grip = thumbBounds.center - railBounds.topLeft
        rail.performTouchInput {
            down(grip)
            moveBy(Offset(0f, height.toFloat()), 1_000)
            up()
        }
        compose.waitForIdle()
        compose.onNodeWithText("uploaded-99.jpg").assertIsDisplayed()
    }

    @Test
    fun theViewerShowsAnUploadsStateAsAChipWithItsMessageBehindTheInfoIcon() {
        val media = deviceMedia()
        val waiting = transfer(media.id, TransferViewState.WAITING).copy(message = StoredMessage.UPLOAD_INTERRUPTED_TRYING_AGAIN.code)
        compose.setAlbaContent(
            GalleryState(items = listOf(media), selectedMedia = media, deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(waiting), uploadsByMediaId = mapOf(media.id to waiting)),
        )

        compose.openViewerDetails()
        compose.onNodeWithTag("upload-state", useUnmergedTree = true).performScrollTo()
            .assertTextEquals(context.getString(R.string.waiting_to_upload))
        val message = context.getString(R.string.upload_interrupted_trying_again)
        compose.onNodeWithText(message).assertDoesNotExist()
        compose.onNodeWithTag("upload-info").performScrollTo().performClick()
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
    }

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun deviceMedia() = GalleryMedia(
        id = "device:external:1",
        fileName = "camera.jpg",
        capturedAtEpochMillis = 1_000L,
        width = 20,
        height = 30,
        origin = MediaOrigin.DEVICE,
        availability = MediaAvailability.DEVICE_ORIGINAL,
        previewReference = null,
        originalReference = null,
        accentStartArgb = 0xff335533,
        accentEndArgb = 0xff112211,
    )

    private fun transfer(mediaId: String?, state: TransferViewState) = TransferView(
        id = TransferId("transfer-${mediaId ?: "picker"}"),
        mediaId = mediaId,
        displayName = if (mediaId == null) "selected.jpg" else "camera.jpg",
        state = state,
        byteCount = 8,
        updatedAtEpochMillis = 1_000L,
        message = state.name,
    )
}
