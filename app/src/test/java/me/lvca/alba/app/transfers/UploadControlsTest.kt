package me.lvca.alba.app.transfers

import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import me.lvca.alba.app.R
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.gallery.GalleryState
import me.lvca.alba.app.testing.GalleryStateActions
import me.lvca.alba.app.testing.openViewerDetails
import me.lvca.alba.app.testing.setAlbaContent
import me.lvca.alba.app.ui.ActivityClearAction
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
import java.io.File
import java.io.FileOutputStream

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
        selectActivityCategory("failed")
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
        selectActivityCategory("failed")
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
    fun activitySeparatesInProgressSuccessfulAndFailedUploads() {
        val transfers = TransferViewState.entries.map { state ->
            transfer(mediaId = null, state = state).copy(id = TransferId(state.name), displayName = state.name)
        }
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = transfers),
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithTag("activity-upload-count-in-progress", useUnmergedTree = true).assertTextEquals("3")
        listOf(TransferViewState.WAITING, TransferViewState.UPLOADING, TransferViewState.CHECKING_ICLOUD).forEach {
            compose.onNodeWithTag("transfer-row-${it.name}").performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithTag("transfer-row-${TransferViewState.VERIFIED.name}").assertDoesNotExist()

        selectActivityCategory("successful")
        compose.onNodeWithTag("activity-upload-count-successful", useUnmergedTree = true).assertTextEquals("1")
        compose.onNodeWithTag("transfer-row-${TransferViewState.VERIFIED.name}").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("transfer-row-${TransferViewState.WAITING.name}").assertDoesNotExist()

        selectActivityCategory("failed")
        compose.onNodeWithTag("activity-upload-count-failed", useUnmergedTree = true).assertTextEquals("5")
        listOf(
            TransferViewState.UNRESOLVED,
            TransferViewState.SKIPPED,
            TransferViewState.NEEDS_SIGN_IN,
            TransferViewState.NEEDS_ATTENTION,
            TransferViewState.UNSUPPORTED,
        ).forEach {
            compose.onNodeWithTag("activity-scroll").performScrollToNode(hasTestTag("transfer-row-${it.name}"))
            compose.onNodeWithTag("transfer-row-${it.name}").assertIsDisplayed()
        }
        compose.onNodeWithTag("transfer-row-${TransferViewState.VERIFIED.name}").assertDoesNotExist()
    }

    @Test
    fun activityUsesTheLatestTransferStateWithoutLeavingTheSheet() {
        val waiting = transfer(null, TransferViewState.WAITING)
        val state = mutableStateOf(TransferState(queue = listOf(waiting)))
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            state,
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithTag("activity-upload-count-in-progress", useUnmergedTree = true).assertTextEquals("1")
        compose.onNodeWithTag("activity-upload-count-successful", useUnmergedTree = true).assertTextEquals("0")
        compose.onNodeWithTag("transfer-row-${waiting.id.value}").assertIsDisplayed()

        compose.runOnIdle {
            state.value = TransferState(queue = listOf(waiting.copy(state = TransferViewState.VERIFIED)))
        }

        compose.onNodeWithTag("activity-upload-count-in-progress", useUnmergedTree = true).assertTextEquals("0")
        compose.onNodeWithTag("activity-upload-count-successful", useUnmergedTree = true).assertTextEquals("1")
        compose.onNodeWithTag("activity-upload-category-empty").performScrollTo().assertIsDisplayed()
        selectActivityCategory("successful")
        compose.onNodeWithTag("transfer-row-${waiting.id.value}").assertIsDisplayed()
    }

    @Test
    fun activityClearWithoutActiveTasksClearsEverythingImmediately() {
        var action: ActivityClearAction? = null
        val failed = transfer(null, TransferViewState.NEEDS_ATTENTION)
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(failed)),
            onClearActivity = { action = it },
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithTag("clear-activity").performScrollTo().performClick()

        compose.runOnIdle { assertEquals(ActivityClearAction.CLEAR_ALL, action) }
        compose.onNodeWithTag("clear-activity-cancel-and-clear").assertDoesNotExist()
    }

    @Test
    fun activityClearWithActiveTasksOffersCancellationAndClearingCompletedOnly() {
        val actions = mutableListOf<ActivityClearAction>()
        val queued = transfer(null, TransferViewState.UPLOADING)
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(queued)),
            onClearActivity = actions::add,
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithTag("clear-activity").performScrollTo().performClick()
        compose.onNodeWithText(context.getString(R.string.clear_activity_active_message)).assertIsDisplayed()
        compose.onNodeWithTag("clear-activity-completed-only").performClick()
        compose.runOnIdle { assertEquals(listOf(ActivityClearAction.CLEAR_COMPLETED), actions) }

        compose.onNodeWithTag("clear-activity").performScrollTo().performClick()
        compose.onNodeWithTag("clear-activity-cancel-and-clear").performClick()
        compose.runOnIdle {
            assertEquals(listOf(ActivityClearAction.CLEAR_COMPLETED, ActivityClearAction.CANCEL_AND_CLEAR), actions)
        }
    }

    @Test
    fun clearedActivityEntriesAreHiddenWithoutChangingTheTransferQueue() {
        val cleared = transfer(null, TransferViewState.VERIFIED).copy(activityDismissed = true)
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(cleared)),
        )

        compose.onNodeWithTag("activity-button").performClick()
        compose.onNodeWithTag("activity-empty").assertIsDisplayed()
        compose.onNodeWithTag("transfer-row-${cleared.id.value}").assertDoesNotExist()
    }

    @Test
    fun tappingAnActivityThumbnailOpensThatMediaAndDismissesTheSheet() {
        val media = deviceMedia()
        val queued = transfer(media.id, TransferViewState.VERIFIED)
        val gallery = GalleryStateActions(GalleryState(items = listOf(media), deviceMediaAccess = true))
        compose.setAlbaContent(
            gallery.state,
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            gallery,
            transfers = TransferState(queue = listOf(queued)),
        )

        compose.onNodeWithTag("activity-button").performClick()
        selectActivityCategory("successful")
        compose.onNodeWithTag("transfer-thumbnail-${queued.id.value}", useUnmergedTree = true)
            .performScrollTo().assertContentDescriptionEquals(context.getString(R.string.open_activity_media, media.fileName))
            .performClick()

        compose.onNodeWithTag("viewer-photo-viewport").assertIsDisplayed()
        compose.onAllNodesWithTag("activity-fast-scroll").assertCountEquals(0)
    }

    @Test
    fun tappingAPickerThumbnailOpensItsPreviewAfterTheActivitySheetCloses() {
        val preview = File(context.cacheDir, "activity-preview.png")
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
        try {
            FileOutputStream(preview).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
        val queued = transfer(mediaId = null, state = TransferViewState.VERIFIED).copy(
            previewReference = preview.absolutePath,
            mimeType = "image/png",
        )
        try {
            compose.setAlbaContent(
                GalleryState(deviceMediaAccess = true),
                SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
                TransferState(queue = listOf(queued)),
            )

            compose.onNodeWithTag("activity-button").performClick()
            selectActivityCategory("successful")
            compose.onNodeWithTag("transfer-thumbnail-${queued.id.value}", useUnmergedTree = true)
                .performScrollTo().performClick()

            compose.onNodeWithTag("transfer-preview").assertIsDisplayed()
            compose.onNodeWithTag("transfer-preview-image").assertIsDisplayed()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithContentDescription(queued.displayName).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            preview.delete()
        }
    }

    @Test
    fun activityPreviewsKeepThreeOpenedThumbnailsWhenTheirSourcesAreGone() {
        val colors = listOf(android.graphics.Color.RED, android.graphics.Color.GREEN, android.graphics.Color.BLUE)
        val sources = mutableListOf<File>()
        val mediaItems = colors.mapIndexed { index, color ->
            val preview = File(context.cacheDir, "activity-preview-$index.png")
            val original = File(context.cacheDir, "activity-original-$index.png")
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                FileOutputStream(preview).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                FileOutputStream(original).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } finally {
                bitmap.recycle()
            }
            sources += listOf(preview, original)
            deviceMedia().copy(
                id = "device:external:$index",
                fileName = "selected-$index.png",
                previewReference = preview.absolutePath,
                originalReference = original.absolutePath,
                sourceRevision = "revision-$index",
            )
        }
        val gallery = GalleryStateActions(GalleryState(items = mediaItems, deviceMediaAccess = true))
        val transfers = mediaItems.mapIndexed { index, media ->
            transfer(mediaId = null, state = TransferViewState.VERIFIED).copy(
                id = TransferId("activity-$index"),
                mediaId = media.id,
                displayName = media.fileName,
            )
        }

        fun hasColor(tag: String, color: Int): Boolean {
            val pixel = compose.onNodeWithTag(tag, useUnmergedTree = true)
                .captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
            return when (color) {
                android.graphics.Color.RED -> pixel.red > .9f && pixel.green < .1f && pixel.blue < .1f
                android.graphics.Color.GREEN -> pixel.green > .8f && pixel.red < .1f && pixel.blue < .1f
                else -> pixel.blue > .9f && pixel.red < .1f && pixel.green < .1f
            }
        }

        try {
            compose.setAlbaContent(
                gallery.state,
                SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
                gallery,
                TransferState(queue = transfers),
            )

            mediaItems.forEachIndexed { index, media ->
                val viewerTag = "viewer-image-${media.id}"
                compose.onNodeWithTag("activity-button").performClick()
                selectActivityCategory("successful")
                compose.onNodeWithTag("transfer-thumbnail-${transfers[index].id.value}", useUnmergedTree = true)
                    .performScrollTo().performClick()
                compose.onNodeWithTag(viewerTag).assertIsDisplayed()
                compose.waitUntil(5_000) { hasColor(viewerTag, colors[index]) }
                File(requireNotNull(media.previewReference)).delete()
                File(requireNotNull(media.originalReference)).delete()
                compose.onNodeWithTag("floating-viewer-back").performClick()
            }

            compose.onNodeWithTag("activity-button").performClick()
            selectActivityCategory("successful")
            transfers.forEachIndexed { index, transfer ->
                val tag = "transfer-thumbnail-${transfer.id.value}"
                compose.onNodeWithTag(tag, useUnmergedTree = true).performScrollTo()
                compose.waitUntil(5_000) { hasColor(tag, colors[index]) }
            }
        } finally {
            sources.forEach(File::delete)
        }
    }

    @Test
    fun visibleActivityRowRequestsAMissingICloudPreview() {
        val media = deviceMedia().copy(
            id = "icloud:1",
            origin = MediaOrigin.ICLOUD,
            availability = MediaAvailability.CLOUD_ONLY,
        )
        val queued = transfer(media.id, TransferViewState.VERIFIED)
        val requestedPreviews = mutableListOf<String>()
        compose.setAlbaContent(
            GalleryState(catalogItems = listOf(media), deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = listOf(queued)),
            onRequestPreview = { requestedPreviews += it },
        )

        compose.onNodeWithTag("activity-button").performClick()
        selectActivityCategory("successful")
        compose.onNodeWithTag("transfer-thumbnail-${queued.id.value}", useUnmergedTree = true).assertExists()

        compose.runOnIdle { assertTrue(media.id in requestedPreviews) }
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
        selectActivityCategory("failed")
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
        selectActivityCategory("successful")
        compose.onNodeWithText("uploaded-99.jpg").assertDoesNotExist()
        val rail = compose.onNodeWithTag("activity-fast-scroll")
        val railBounds = rail.fetchSemanticsNode().boundsInRoot
        val closeBounds = compose.onNodeWithContentDescription(context.getString(R.string.close_surface))
            .fetchSemanticsNode().boundsInRoot
        assertTrue("The fast-scroll rail must not cover the close button", railBounds.top >= closeBounds.bottom)
        val thumbBounds = compose.onNodeWithTag("activity-fast-scroll-thumb").fetchSemanticsNode().boundsInRoot
        assertTrue("The fast-scroll thumb should sit at the rail's right edge", railBounds.right - thumbBounds.right <= 1f)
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
    fun activityHasANativeHandleAndSwipesDownToDismiss() {
        val transfers = (0 until 30).map { index ->
            TransferView(TransferId("pull-$index"), null, "upload-$index.jpg", TransferViewState.VERIFIED, 1, index.toLong())
        }
        compose.setAlbaContent(
            GalleryState(deviceMediaAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com"), isRefreshing = false),
            TransferState(queue = transfers),
        )

        compose.onNodeWithTag("activity-button").performClick()
        selectActivityCategory("successful")
        compose.onNodeWithTag("activity-scroll").performTouchInput { swipeDown() }

        compose.onNodeWithTag("activity-scroll").assertDoesNotExist()
        compose.onNodeWithTag("activity-button").assertIsDisplayed()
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

    private fun selectActivityCategory(category: String) {
        compose.onNodeWithTag("activity-upload-category-$category").performScrollTo().performClick()
    }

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
