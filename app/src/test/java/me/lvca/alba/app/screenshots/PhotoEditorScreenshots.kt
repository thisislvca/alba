package me.lvca.alba.app.screenshots

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.R
import me.lvca.alba.app.testing.UI_WAIT
import me.lvca.alba.app.ui.editor.PhotoEditorScreen
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.model.MediaAvailability
import me.lvca.alba.engine.model.MediaOrigin
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * Goldens of the photo editor from a fixed two-tone photo: the top bar's undo and redo after one crop step, and the
 * crop panel with its per-edge nudge buttons. The editor is always dark, so there is no light or dark variant.
 * Recorded and compared like [AppScreenshots].
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class PhotoEditorScreenshots {
    @get:Rule val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val media = GalleryMedia("fixture:edit", "IMG_0412.HEIC", 1, 120, 80, MediaOrigin.ICLOUD, MediaAvailability.ORIGINAL_CACHED,
        null, null, 0, 0)
    private val photo: File by lazy { File.createTempFile("editor-photo", ".png", context.cacheDir) }

    private fun drawPhoto() = photo.also { photo ->
        val bitmap = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
        for (x in 0 until 120) for (y in 0 until 80) bitmap.setPixel(x, y, if (y < 50) Color.rgb(91, 141, 184) else Color.rgb(127, 176, 105))
        photo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @After fun deletePhoto() { photo.delete() }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/standard/$name.png", roborazziOptions = strict)
    }

    private fun showCrop() {
        drawPhoto()
        compose.setContent {
            // The editor deletes the copy it is given when it closes, as it does with the repository's copy.
            PhotoEditorScreen(media, source = { File.createTempFile("editor-copy", ".png", context.cacheDir).also { photo.copyTo(it, true) } },
                close = {}, saved = { _, _ -> })
        }
        compose.waitUntil(UI_WAIT) { compose.onAllNodesWithTag("editor-image").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("editor-tab-crop").performClick()
    }

    // One capture per test: CI's golden update counts one Roborazzi result per screenshot test.
    @Test fun undoAndRedo() {
        showCrop()
        // One crop step, so Undo is enabled and Redo is not.
        val nudge = compose.onNodeWithTag("photo-crop").fetchSemanticsNode().config[SemanticsActions.CustomActions][1]
        compose.runOnIdle { assertTrue(nudge.action()) }
        capture("photo-editor")
    }

    @Test fun cropNudges() {
        showCrop()
        compose.onNodeWithText(context.getString(R.string.adjust_crop)).performClick()
        capture("photo-editor-crop")
    }
}

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
