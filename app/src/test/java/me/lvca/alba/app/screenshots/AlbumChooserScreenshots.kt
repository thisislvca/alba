package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.ui.collections.AlbumChooser
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.model.GalleryCollection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Goldens of the Add to album sheet from fixed state, opened inside a folder: the way up, a nested folder and the
 * albums in it. Recorded and compared like [AppScreenshots]; the names are invented.
 */
@RunWith(AndroidJUnit4::class)
abstract class AlbumChooserScreenshots(private val variant: String, private val darkTheme: Boolean) {
    @get:Rule val compose = createComposeRule()

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
    }

    // One capture per test: CI's golden update counts one Roborazzi result per screenshot test.
    @Test fun insideFolder() {
        compose.setContent {
            AlbaTheme(darkTheme = darkTheme) { AlbumChooser(collections, dismiss = {}, create = {}, choose = {}) }
        }
        compose.onNodeWithTag("album-chooser-folder-folder-travel").performClick()
        capture("album-chooser-folder")
    }

    private companion object {
        val collections = listOf(
            GalleryCollection("folder-travel", "Travel", isFolder = true),
            GalleryCollection("folder-italy", "Italy", isFolder = true, parentId = "folder-travel"),
            GalleryCollection("album-rome", "Rome", parentId = "folder-italy"),
            GalleryCollection("album-lisbon", "Lisbon", parentId = "folder-travel"),
            GalleryCollection("album-kyoto", "Kyoto", parentId = "folder-travel"),
            GalleryCollection("album-family", "Family"),
        )
    }
}

@Config(qualifiers = STANDARD)
class StandardAlbumChooserScreenshots : AlbumChooserScreenshots("standard", darkTheme = false)

@Config(qualifiers = STANDARD)
class DarkAlbumChooserScreenshots : AlbumChooserScreenshots("dark", darkTheme = true)

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
