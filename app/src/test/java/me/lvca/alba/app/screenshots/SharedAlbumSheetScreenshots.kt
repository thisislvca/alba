package me.lvca.alba.app.screenshots

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.ui.collections.CollectionPreview
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.shared.LocalNotificationAccess
import me.lvca.alba.app.ui.shared.NotificationAccess
import me.lvca.alba.app.ui.shared.SharedAlbumControls
import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.SharedAlbumGeneration
import me.lvca.alba.engine.model.SharedAlbumInfo
import me.lvca.alba.engine.model.SharedAlbumManagement
import me.lvca.alba.engine.model.SharedAlbumRole
import me.lvca.alba.engine.model.SharedParticipant
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Goldens of Manage shared album, from fixed state: as its owner (with the link, people to manage and Android's
 * notifications off) and as a contributor in someone else's album. Each is captured at the top and scrolled to its end.
 * Recorded and compared like [AppScreenshots]; the names are invented.
 */
@RunWith(AndroidJUnit4::class)
abstract class SharedAlbumSheetScreenshots(private val variant: String, private val darkTheme: Boolean) {
    @get:Rule val compose = createComposeRule()

    private val cover = ScreenshotFixtures.library(4)

    private fun show(album: GalleryCollection, state: SharedAlbumManagement) {
        compose.setContent {
            AlbaTheme(darkTheme = darkTheme) {
                CompositionLocalProvider(LocalNotificationAccess provides NotificationAccess(false, {}, {})) {
                    SharedAlbumControls(album, testAlbaActions(sharedManagement = { state }), dismiss = {},
                        preview = CollectionPreview(count = 248, media = cover))
                }
            }
        }
        compose.waitUntil { compose.onAllNodesWithTag("shared-section-settings").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
    }

    // One capture per test: CI's golden update expects one Roborazzi result per screenshot test.
    @Test fun owner() {
        show(owned, ownedState)
        capture("shared-album-sheet-owner")
    }

    @Test fun ownerEnd() {
        show(owned, ownedState)
        compose.onNodeWithTag("shared-delete-album").performScrollTo()
        capture("shared-album-sheet-owner-end")
    }

    @Test fun member() {
        show(joined, joinedState)
        capture("shared-album-sheet-member")
    }

    @Test fun memberEnd() {
        show(joined, joinedState)
        compose.onNodeWithTag("shared-leave").performScrollTo()
        capture("shared-album-sheet-member-end")
    }

    private companion object {
        val owned = GalleryCollection("shared:fixture:private:owner:weekend", "Weekend by the lake", coverMediaId = "photo-1",
            shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.OWNER, participantCount = 4))
        val ownedState = SharedAlbumManagement(owned, listOf(
            SharedParticipant("me", "Alex Example", SharedAlbumRole.OWNER, isCurrentUser = true),
            SharedParticipant("sam", "Sam Rivera", SharedAlbumRole.MANAGER),
            SharedParticipant("noor", "Noor Haddad", SharedAlbumRole.CONTRIBUTOR),
            SharedParticipant("jamie", "jamie@example.com", SharedAlbumRole.CONTRIBUTOR, pending = true),
        ), publicAccess = true, publicUrl = "https://www.icloud.com/sharedalbum/#fixture")

        val joined = GalleryCollection("shared:fixture:shared:owner:recital", "Spring recital", coverMediaId = "photo-2",
            shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.CONTRIBUTOR, ownerName = "Sam Rivera"))
        val joinedState = SharedAlbumManagement(joined, listOf(
            SharedParticipant("sam", "Sam Rivera", SharedAlbumRole.OWNER),
            SharedParticipant("me", "Alex Example", SharedAlbumRole.CONTRIBUTOR, isCurrentUser = true),
            SharedParticipant("noor", "Noor Haddad", SharedAlbumRole.CONTRIBUTOR),
        ), publicUrl = "https://www.icloud.com/sharedalbum/#recital")
    }
}

@Config(qualifiers = STANDARD)
class StandardSharedAlbumSheetScreenshots : SharedAlbumSheetScreenshots("standard", darkTheme = false)

@Config(qualifiers = STANDARD)
class DarkSharedAlbumSheetScreenshots : SharedAlbumSheetScreenshots("dark", darkTheme = true)

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
