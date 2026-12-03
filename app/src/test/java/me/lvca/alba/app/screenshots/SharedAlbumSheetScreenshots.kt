package me.lvca.alba.app.screenshots

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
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
 * A golden of Manage shared album, from fixed state, as its owner: the link, people to manage and Android's
 * notifications off. A member's controls and the sheet's end are checked in `SharedAlbumControlsTest`. Recorded and
 * compared like [AppScreenshots]; the names are invented.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class SharedAlbumSheetScreenshots {
    @get:Rule val compose = createComposeRule()

    @Test fun owner() {
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                CompositionLocalProvider(LocalNotificationAccess provides NotificationAccess(false, {}, {})) {
                    SharedAlbumControls(owned, testAlbaActions(sharedManagement = { ownedState }), dismiss = {},
                        preview = CollectionPreview(count = 248, media = ScreenshotFixtures.library(4)))
                }
            }
        }
        compose.waitUntil { compose.onAllNodesWithTag("shared-section-settings").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/standard/shared-album-sheet-owner.png", roborazziOptions = strict)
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
    }
}

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
