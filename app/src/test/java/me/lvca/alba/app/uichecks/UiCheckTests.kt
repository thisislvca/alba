package me.lvca.alba.app.uichecks

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.DiagnosticsConsent
import me.lvca.alba.app.R
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.gallery.GalleryState
import me.lvca.alba.app.screenshots.ScreenshotFixtures
import me.lvca.alba.app.testing.openViewerDetails
import me.lvca.alba.app.testing.setAlbaContent
import me.lvca.alba.app.testing.testAlbaActions
import me.lvca.alba.app.transfers.BackupSetup
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.account.BackupDisclosure
import me.lvca.alba.app.ui.account.ConvertFormatsSheet
import me.lvca.alba.app.ui.account.ICloudAccountScreen
import me.lvca.alba.app.ui.account.ProfilePage
import me.lvca.alba.app.ui.collections.AlbumChooser
import me.lvca.alba.app.ui.collections.CollectionPreview
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.shared.LocalNotificationAccess
import me.lvca.alba.app.ui.shared.NotificationAccess
import me.lvca.alba.app.ui.shared.SharedAlbumControls
import me.lvca.alba.engine.model.BackupDraftId
import me.lvca.alba.engine.model.BackupLibrarySummary
import me.lvca.alba.engine.model.BackupProgress
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupView
import me.lvca.alba.engine.model.CloudStorageUsage
import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.SharedAlbumGeneration
import me.lvca.alba.engine.model.SharedAlbumInfo
import me.lvca.alba.engine.model.SharedAlbumManagement
import me.lvca.alba.engine.model.SharedAlbumRole
import me.lvca.alba.engine.model.SharedParticipant
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.TwoFactorDelivery
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.TimeZone

/**
 * [UiChecks] on the app's main screens, sheets and empty states, from the same fixed state as the screenshot tests. Each
 * subclass runs every screen in one stress configuration: the largest font, a compact phone, a wide window, dark, Italian.
 */
@RunWith(AndroidJUnit4::class)
abstract class UiCheckTests(private val darkTheme: Boolean = false, private val fontScale: Float = 1f) {
    @get:Rule val compose = createComposeRule()

    private val checks by lazy { UiChecks(compose, allowed) }

    @Before fun fixEnvironment() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        if (fontScale != 1f) RuntimeEnvironment.setFontScale(fontScale)
    }

    private fun string(id: Int) = ApplicationProvider.getApplicationContext<AlbaApplication>().getString(id)

    private fun showApp(gallery: GalleryState = ScreenshotFixtures.gallery(), session: SessionState = ScreenshotFixtures.signedIn) =
        compose.setAlbaContent(gallery, session, darkTheme = darkTheme)

    private fun showAccount(page: ProfilePage, transfers: TransferState = TransferState()) = show {
        ICloudAccountScreen(ScreenshotFixtures.signedIn.copy(requestedPage = page), transfers, PhoneStorageState(), mediaBusy = false,
            DiagnosticsConsent(), testAlbaActions())
    }

    private fun show(content: @Composable () -> Unit) = compose.setContent { AlbaTheme(darkTheme = darkTheme, content = content) }

    private fun check(screen: String) = checks.assertUiSound(screen)

    @Test fun gallery() {
        showApp()
        check("Gallery")
    }

    @Test fun gallerySelection() {
        val gallery = ScreenshotFixtures.gallery()
        showApp(gallery.copy(selection = gallery.items.take(3).map { it.id }.toSet()))
        check("Gallery selection")
        compose.onNodeWithTag("selection-more").performClick()
        check("Gallery selection menu")
    }

    @Test fun emptySignedOut() {
        showApp(GalleryState(), ScreenshotFixtures.signedOut)
        check("Empty library, signed out")
    }

    @Test fun collections() {
        showApp()
        compose.onNodeWithTag("tab-COLLECTIONS").performClick()
        check("Collections")
    }

    @Test fun sharedAlbums() {
        showApp()
        compose.onNodeWithTag("tab-COLLECTIONS").performClick()
        compose.onNodeWithTag("collection-shared").performClick()
        check("Shared albums")
    }

    @Test fun search() {
        showApp()
        compose.onNodeWithTag("tab-SEARCH").performClick()
        check("Search")
    }

    @Test fun viewer() {
        val gallery = ScreenshotFixtures.gallery()
        showApp(gallery.copy(selectedMedia = gallery.items[0]))
        check("Viewer")
        compose.onNodeWithTag("viewer-more").performClick()
        check("Viewer menu")
    }

    @Test fun viewerDetails() {
        val gallery = ScreenshotFixtures.gallery()
        showApp(gallery.copy(selectedMedia = gallery.items[0]))
        compose.openViewerDetails()
        check("Viewer details")
    }

    @Test fun filterSheet() {
        showApp()
        compose.onNodeWithContentDescription(string(R.string.filter_and_sort)).performClick()
        check("Filter sheet")
    }

    @Test fun activitySheet() {
        showApp()
        compose.onNodeWithTag("activity-button").performClick()
        check("Activity sheet")
    }

    @Test fun profile() {
        showApp(session = ScreenshotFixtures.signedIn.copy(isAccountOpen = true))
        check("Profile")
    }

    @Test fun permissions() {
        showAccount(ProfilePage.PERMISSIONS)
        check("Permissions")
    }

    @Test fun backup() {
        showAccount(ProfilePage.BACKUP, TransferState(backup = backupOn, backupProgress = BackupProgress(backedUp = 412, eligible = 980, pending = 568)))
        check("Backup")
    }

    @Test fun phoneStorage() {
        showAccount(ProfilePage.PHONE)
        check("Phone storage")
    }

    @Test fun about() {
        showAccount(ProfilePage.ABOUT)
        check("About")
    }

    @Test fun signIn() {
        showApp(GalleryState(), ScreenshotFixtures.signedOut.copy(isAccountOpen = true))
        check("Sign-in")
    }

    @Test fun signInCode() {
        showApp(GalleryState(), ScreenshotFixtures.signedOut.copy(isAccountOpen = true, accountState = codeChallenge))
        check("Sign-in code")
    }

    @Test fun backupDisclosure() {
        show {
            BackupDisclosure(BackupSetup(BackupDraftId("draft"), "alex@example.com", library = BackupLibrarySummary(items = 1_284, bytes = 18L * GIB)),
                storage = CloudStorageUsage(112L * GIB, 200L * GIB, emptyList(), 0), accept = {}, dismiss = {})
        }
        check("Backup consent")
    }

    @Test fun sharedAlbumSheet() {
        show {
            CompositionLocalProvider(LocalNotificationAccess provides NotificationAccess(false, {}, {})) {
                SharedAlbumControls(sharedAlbum, testAlbaActions(sharedManagement = { sharedAlbumState }), dismiss = {},
                    preview = CollectionPreview(count = 248, media = ScreenshotFixtures.library(4)))
            }
        }
        compose.waitUntil { compose.onAllNodesWithTag("shared-section-settings").fetchSemanticsNodes().isNotEmpty() }
        check("Manage shared album")
    }

    @Test fun convertFormatsSheet() {
        show { ConvertFormatsSheet(ScreenshotFixtures.convertPrompt, convert = {}, dismiss = {}) }
        check("Upload converted copies")
    }

    @Test fun albumChooser() {
        show { AlbumChooser(ScreenshotFixtures.collections, dismiss = {}, create = {}, choose = {}) }
        check("Album chooser")
    }

    private companion object {
        const val GIB = 1024L * 1024 * 1024
        val codeChallenge = ICloudAccountState.AwaitingTwoFactor("alex@example.com", TwoFactorDelivery.SMS, "+39 ••• ••• ••12")
        val backupOn = BackupView(enabled = true, destinationLabel = "alex@example.com", scope = BackupScope.CAMERA_MEDIA, includesExisting = true)
        val sharedAlbum = GalleryCollection("shared:fixture:private:owner:weekend", "Weekend by the lake", coverMediaId = "photo-1",
            shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.OWNER, participantCount = 3))
        val sharedAlbumState = SharedAlbumManagement(sharedAlbum, listOf(
            SharedParticipant("me", "Alex Example", SharedAlbumRole.OWNER, isCurrentUser = true),
            SharedParticipant("sam", "Sam Rivera", SharedAlbumRole.MANAGER),
            SharedParticipant("jamie", "jamie@example.com", SharedAlbumRole.CONTRIBUTOR, pending = true),
        ), publicAccess = true, publicUrl = "https://www.icloud.com/sharedalbum/#fixture")

        /** Known findings that are not bugs, each with its reason. */
        val allowed = listOf(
            UiChecks.Allowed(UiChecks.CONTRAST, "[avatar-monogram]",
                "Apple's white initials on a muted gradient are the avatar picture, shown beside the name they stand for"),
            UiChecks.Allowed(UiChecks.OVERLAP, "[header-select]",
                "a date header's 48 dp select circle overhangs its row on purpose, so starting selection never moves the grid"),
        ) + listOf("viewer-share", "viewer-edit", "viewer-add-to-album", "viewer-actions").map {
            UiChecks.Allowed(UiChecks.CUT_OFF, "[$it]",
                "the viewer's actions sit 5 dp into the navigation bar's inset, which Robolectric gives no height")
        }
    }
}

@Config(qualifiers = STANDARD)
class DefaultUiChecks : UiCheckTests()

/** Android 14's largest font size. */
@Config(qualifiers = STANDARD)
class LargestFontUiChecks : UiCheckTests(fontScale = 2f)

@Config(qualifiers = "en-rUS-w360dp-h640dp-port-hdpi")
class CompactUiChecks : UiCheckTests()

/** An unfolded foldable: navigation moves to a rail and lists sit beside their details. */
@Config(qualifiers = "en-rUS-w840dp-h900dp-hdpi")
class WideUiChecks : UiCheckTests()

@Config(qualifiers = STANDARD)
class DarkUiChecks : UiCheckTests(darkTheme = true)

/** Italian has the app's longest strings. */
@Config(qualifiers = "it-rIT-w411dp-h914dp-port-hdpi")
class ItalianUiChecks : UiCheckTests()

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
