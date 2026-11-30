package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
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
 * Goldens of a shared album's details sheet, from fixed state: a new shared album you contribute to, and a legacy one
 * you view with its notes open. One capture per test, as CI's golden update counts them; the names are invented.
 */
@RunWith(AndroidJUnit4::class)
abstract class SharedAlbumDetailsScreenshots(private val variant: String, private val darkTheme: Boolean) {
    @get:Rule val compose = createComposeRule()

    private fun show(album: GalleryCollection) {
        compose.setContent { AlbaTheme(darkTheme = darkTheme) { SharedAlbumDetails(album) {} } }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
    }

    @Test fun modern() {
        show(GalleryCollection("shared:fixture:shared:owner:recital", "Spring recital", shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN,
            SharedAlbumRole.CONTRIBUTOR, ownerName = "Sam Rivera", participantCount = 4, webUrl = "https://www.icloud.com/photos/#fixture")))
        capture("shared-album-details-modern")
    }

    @Test fun legacyWithNotes() {
        show(GalleryCollection("shared:fixture:legacy:owner:archive", "Family archive", shared = SharedAlbumInfo(SharedAlbumGeneration.LEGACY,
            SharedAlbumRole.VIEWER, ownerName = "Noor Haddad", participantCount = 12)))
        compose.onNodeWithTag("shared-details-info").performScrollTo().performClick()
        capture("shared-album-details-legacy")
    }
}

@Config(qualifiers = STANDARD)
class StandardSharedAlbumDetailsScreenshots : SharedAlbumDetailsScreenshots("standard", darkTheme = false)

@Config(qualifiers = STANDARD)
class DarkSharedAlbumDetailsScreenshots : SharedAlbumDetailsScreenshots("dark", darkTheme = true)

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
