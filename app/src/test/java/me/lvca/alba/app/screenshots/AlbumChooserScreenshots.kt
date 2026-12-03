package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.ui.collections.AlbumChooser
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.model.GalleryCollection
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A screenshot of the Add to album sheet from fixed state, opened inside a folder: the way up, a nested folder and the
 * albums in it. Rendered like [AppScreenshots]; the names are invented.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class AlbumChooserScreenshots {
    @get:Rule val compose = createComposeRule()

    @Test fun insideFolder() {
        compose.setContent {
            AlbaTheme(darkTheme = false) { AlbumChooser(collections, dismiss = {}, create = {}, choose = {}) }
        }
        compose.onNodeWithTag("album-chooser-folder-folder-travel").performClick()
        compose.waitForIdle()
        renderScreenshot("standard", "album-chooser-folder")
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

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
