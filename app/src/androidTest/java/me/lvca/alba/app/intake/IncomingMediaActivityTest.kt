package me.lvca.alba.app.intake

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.MainActivity
import me.lvca.alba.app.R
import me.lvca.alba.app.testing.FailureCapture
import me.lvca.alba.app.testing.MediaStoreFixtures
import me.lvca.alba.app.testing.OnboardingRule
import me.lvca.alba.app.testing.SHORT_WAIT
import me.lvca.alba.app.testing.Smoke
import me.lvca.alba.app.testing.UI_WAIT
import me.lvca.alba.app.testing.waitUntilDisplayed
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class IncomingMediaActivityTest {
    @get:Rule(order = 0) val onboarding = OnboardingRule()
    @get:Rule(order = 1) val compose = createEmptyComposeRule()
    @get:Rule(order = 2) val failureCapture = FailureCapture { compose }
    private val context get() = ApplicationProvider.getApplicationContext<android.content.Context>()
    private fun image(): Uri = MediaStoreFixtures.insertJpeg("alba-incoming-test-${System.nanoTime()}.jpg")
    private fun intent(action: String) = Intent(action).setPackage(context.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)

    @Smoke @Test fun openWithUsesRealIntentResolutionAndRestoresThePhotoAfterRecreation() {
        val uri = image()
        try {
            ActivityScenario.launch<MainActivity>(intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")).use { scenario ->
                compose.waitUntil(UI_WAIT) {
                    compose.onNodeWithText(context.getString(R.string.incoming_upload_explanation)).isDisplayed()
                }
                compose.onNodeWithText(context.getString(R.string.incoming_upload_explanation)).assertIsDisplayed()
                scenario.recreate()
                compose.onNodeWithTag("incoming-media").assertIsDisplayed()
            }
        } finally { context.contentResolver.delete(uri, null, null) }
    }
    @Smoke @Test fun multipleShareIsPreviewedAndNothingIsQueuedBeforeConfirmation() {
        val one = image(); val two = image()
        try {
            ActivityScenario.launch<MainActivity>(intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/jpeg"; putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(one, two))
            }).use {
                compose.waitUntil(UI_WAIT) { compose.onAllNodesWithText(context.getString(R.string.incoming_position, 1, 2)).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(context.getString(R.string.upload_phone_jpegs)).assertIsDisplayed()
                compose.onNodeWithTag("incoming-image-0").performTouchInput { swipeLeft() }
                compose.waitUntil(SHORT_WAIT) { compose.onAllNodesWithText(context.getString(R.string.incoming_position, 2, 2)).fetchSemanticsNodes().isNotEmpty() }
                // Nothing is queued for upload until it is confirmed.
                val graph = (context as AlbaApplication).graph
                compose.onNodeWithTag("queue-incoming-upload").performClick()
                compose.waitUntilDisplayed(hasTestTag("confirm-incoming-upload"))
                compose.onNodeWithText(context.getString(R.string.cancel)).performClick()
                compose.waitForIdle()
                assertTrue(kotlinx.coroutines.runBlocking { graph.batches.observe().first() }.isEmpty())
                compose.onNodeWithTag("queue-incoming-upload").assertIsEnabled()
            }
        } finally { context.contentResolver.delete(one, null, null); context.contentResolver.delete(two, null, null) }
    }

    // File paths and network URLs are refused before any screen opens: IncomingRequestTest.filePathsAndNetworkUrls....
    @Test fun aSharedPhotoDeletedBeforeItOpensSaysItIsMissingAndOffersNothing() {
        val uri = image(); context.contentResolver.delete(uri, null, null)
        ActivityScenario.launch<MainActivity>(intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg").apply { removeFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }).use {
            compose.waitUntil(UI_WAIT) { compose.onAllNodesWithText(context.getString(R.string.incoming_file_missing)).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(context.getString(R.string.incoming_unsupported)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.incoming_access_lost)).assertDoesNotExist()
            compose.onNodeWithContentDescription(context.getString(R.string.share)).assertDoesNotExist()
            compose.onNodeWithText(context.getString(R.string.incoming_connect)).assertDoesNotExist()
        }
    }
}
