package me.lvca.alba.app.screenshots

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.R
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.gallery.GalleryState
import me.lvca.alba.app.gallery.LibraryPreparing
import me.lvca.alba.app.testing.openViewerDetails
import me.lvca.alba.app.testing.setAlbaContent
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.account.TwoFactorDelivery
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.TimeZone

/**
 * Screenshot goldens of the app's main states, rendered from fixed state through `AlbaApp` (no repository, clock or
 * network). Each subclass is one variant: a window size, a theme or a font scale. The goldens live in
 * `src/test/screenshots/<variant>/`; CI verifies them on Linux and re-records them on request (README "Testing").
 *
 * Every golden costs a re-record whenever its screen changes, so keep one per distinct screen or surface: a state that
 * differs only in data or a row's text is a Robolectric assertion, not a golden. The other variants capture a state
 * only where their layout differs from [StandardScreenshots]; dark theme keeps one surface of each kind.
 *
 * Without a Roborazzi mode (`-Proborazzi.test.verify=true`, `...record=true`) the captures are skipped, so an ordinary
 * `testDebugUnitTest` run only checks that each state renders.
 */
@RunWith(AndroidJUnit4::class)
abstract class AppScreenshots(
    private val variant: String,
    private val darkTheme: Boolean = false,
    private val fontScale: Float = 1f,
    /** The states this variant captures; every state is captured in [StandardScreenshots]. */
    private val states: Set<String>? = null,
) {
    @get:Rule val compose = createComposeRule()

    @Before fun fixEnvironment() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        if (fontScale != 1f) RuntimeEnvironment.setFontScale(fontScale)
    }

    private val context get() = ApplicationProvider.getApplicationContext<AlbaApplication>()

    private fun state(name: String) = assumeTrue("$variant does not capture $name", states == null || name in states)

    private fun show(gallery: GalleryState = ScreenshotFixtures.gallery(), session: SessionState = ScreenshotFixtures.signedIn) =
        compose.setAlbaContent(gallery, session, TransferState(), darkTheme = darkTheme)

    private fun capture(name: String) {
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/$variant/$name.png", roborazziOptions = strict)
    }

    @Test fun gallery() {
        state("gallery")
        show()
        capture("gallery")
    }

    @Test fun gallerySelection() {
        state("gallery-selection")
        val gallery = ScreenshotFixtures.gallery()
        show(gallery.copy(selection = gallery.items.take(3).map { it.id }.toSet()))
        capture("gallery-selection")
    }

    @Test fun galleryPreparing() {
        state("gallery-preparing")
        // Apple is still indexing the iCloud library: the phone's own photos show under a calm note with Apple's progress.
        val phone = ScreenshotFixtures.library(6).map { it.copy(origin = me.lvca.alba.engine.model.MediaOrigin.DEVICE) }
        show(GalleryState(items = phone, deviceCount = phone.size, deviceMediaAccess = true),
            ScreenshotFixtures.signedIn.copy(libraryPreparing = LibraryPreparing(progress = 42)))
        capture("gallery-preparing")
    }

    @Test fun emptySignedOut() {
        state("empty-signed-out")
        show(GalleryState(), ScreenshotFixtures.signedOut)
        capture("empty-signed-out")
    }

    @Test fun collections() {
        state("collections")
        show()
        compose.onNodeWithTag("tab-COLLECTIONS").performClick()
        capture("collections")
    }

    @Test fun search() {
        state("search")
        show()
        compose.onNodeWithTag("tab-SEARCH").performClick()
        capture("search")
    }

    @Test fun viewer() {
        state("viewer")
        val gallery = ScreenshotFixtures.gallery()
        show(gallery.copy(selectedMedia = gallery.items[0]))
        capture("viewer")
    }

    @Test fun viewerDetails() {
        state("viewer-details")
        val gallery = ScreenshotFixtures.gallery()
        show(gallery.copy(selectedMedia = gallery.items[0]))
        compose.openViewerDetails()
        capture("viewer-details")
    }

    @Test fun filterSheet() {
        state("filter-sheet")
        show()
        compose.onNodeWithContentDescription(context.getString(R.string.filter_and_sort)).performClick()
        capture("filter-sheet")
    }

    @Test fun profile() {
        state("profile")
        // The account button asks the view model to open the account; here that state is set directly.
        show(session = ScreenshotFixtures.signedIn.copy(isAccountOpen = true))
        compose.onNodeWithTag("alba-page-scroll").assertExists()
        capture("profile")
    }

    @Test fun signIn() {
        state("sign-in")
        // The account screen opens from state, as the view model opens it for sign-in.
        show(GalleryState(), ScreenshotFixtures.signedOut.copy(isAccountOpen = true))
        capture("sign-in")
    }

    @Test fun signInCode() {
        state("sign-in-code")
        show(GalleryState(), ScreenshotFixtures.signedOut.copy(isAccountOpen = true, accountState = CodeChallenge))
        capture("sign-in-code")
    }
}

/** A Pixel 9 class phone, light theme: every state. */
@Config(qualifiers = STANDARD)
class StandardScreenshots : AppScreenshots("standard")

/** A small phone (360 × 640 dp), where the grid, the floating navigation and the selection toolbar fit themselves to the width. */
@Config(qualifiers = "w360dp-h640dp-port-hdpi")
class CompactScreenshots : AppScreenshots("compact", states = setOf("gallery", "gallery-selection"))

/**
 * A tablet or unfolded window in landscape: navigation moves to a rail, Collections shows list and detail side by side,
 * a photo's Info opens as a side pane and sign-in splits into two panes.
 */
@Config(qualifiers = "w900dp-h600dp-land-hdpi")
class WideScreenshots : AppScreenshots("wide", states = setOf("gallery", "collections", "viewer-details", "sign-in"))

/** Dark theme on one of each kind of surface: the grid, the viewer's chrome, a sheet, a settings page and a form. */
@Config(qualifiers = STANDARD)
class DarkScreenshots : AppScreenshots("dark", darkTheme = true,
    states = setOf("gallery", "viewer", "filter-sheet", "profile", "sign-in"))

/**
 * The largest common accessibility text size short of the system maximum, on the gallery, whose header and floating
 * navigation size themselves to their labels. Settings rows at the maximum are in [LargeTextScreenshots].
 */
@Config(qualifiers = STANDARD)
class LargeFontScreenshots : AppScreenshots("font-1.3", fontScale = 1.3f, states = setOf("gallery"))

/**
 * Any changed pixel fails verification. Roborazzi's default tolerates 1% of the image, enough to miss a recoloured icon;
 * recording the goldens twice on CI's Linux runner gave identical images, so no tolerance is needed.
 */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

/** Apple asked for a code by text message, and can resend it. */
private val CodeChallenge = ICloudAccountState.AwaitingTwoFactor("alex@example.com", TwoFactorDelivery.SMS, "+39 ••• ••• ••12")

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
