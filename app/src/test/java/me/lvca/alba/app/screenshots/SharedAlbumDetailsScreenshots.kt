package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.shared.SharedAlbumDetails
import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.SharedAlbumGeneration
import me.lvca.alba.engine.model.SharedAlbumInfo
import me.lvca.alba.engine.model.SharedAlbumRole
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * A screenshot of a shared album's details sheet, from fixed state: a new shared album you contribute to. A legacy album's
 * notes are checked in `SharedAlbumDetailsTest`. Rendered like [AppScreenshots]; the names are invented.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class SharedAlbumDetailsScreenshots {
    @get:Rule val compose = createComposeRule()

    @Test fun modern() {
        val album = GalleryCollection("shared:fixture:shared:owner:recital", "Spring recital", shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN,
            SharedAlbumRole.CONTRIBUTOR, ownerName = "Sam Rivera", participantCount = 4, webUrl = "https://www.icloud.com/photos/#fixture"))
        compose.setContent { AlbaTheme(darkTheme = false) { SharedAlbumDetails(album) {} } }
        compose.waitForIdle()
        renderScreenshot("standard", "shared-album-details-modern")
    }
}

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
