package me.lvca.alba.app.gallery

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.testing.setAlbaContent
import me.lvca.alba.protocol.account.ICloudAccountState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneAccessTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun optionalPhoneSuggestionCanBeDismissedWithoutLosingPermissionEntry() {
        var requests = 0
        compose.setAlbaContent(GalleryState(), SessionState(accountState = ICloudAccountState.SignedIn("alex@example.com"), isRefreshing = false),
            onPhotos = { requests++ })
        compose.onNodeWithText("Not now").performClick()
        compose.onNodeWithText("Include photos from this phone").assertDoesNotExist()
        compose.onNodeWithTag("gallery-menu-button").performClick()
        compose.onNodeWithText("Choose phone photos").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }

    @Test
    fun limitedAccessNoteCountsSelectedPhotosOffersChangeAndCanBeDismissed() {
        var requests = 0
        compose.setAlbaContent(GalleryState(deviceMediaAccess = true, limitedPhotoAccess = true, deviceCount = 3),
            SessionState(accountState = ICloudAccountState.SignedIn("alex@example.com"), isRefreshing = false), onPhotos = { requests++ })
        compose.onNodeWithText("Alba can see 3 selected photos").assertIsDisplayed()
        compose.onNodeWithTag("limited-access-change").performClick()
        compose.runOnIdle { assertEquals(1, requests) }
        compose.onNodeWithContentDescription("Dismiss selected photos note").performClick()
        compose.onNodeWithTag("limited-access-note").assertDoesNotExist()
    }

    @Test
    fun fullAccessShowsNoLimitedNote() {
        compose.setAlbaContent(GalleryState(deviceMediaAccess = true, deviceCount = 3),
            SessionState(accountState = ICloudAccountState.SignedIn("alex@example.com"), isRefreshing = false))
        compose.onNodeWithTag("limited-access-note").assertDoesNotExist()
    }

    @Test
    fun offlineStatusAndLimitedPhotoReselectionStayAccessible() {
        var requests = 0
        compose.setAlbaContent(GalleryState(deviceMediaAccess = true, limitedPhotoAccess = true),
            SessionState(accountState = ICloudAccountState.SignedIn("owner@example.com", me.lvca.alba.protocol.account.SessionStatus.OFFLINE), isRefreshing = false),
            onPhotos = { requests++ })
        compose.onNodeWithTag("account-status-indicator", useUnmergedTree = true).assertIsDisplayed()
            .assertContentDescriptionEquals("Offline · saved photos available")
        compose.onNodeWithTag("gallery-menu-button").performClick()
        compose.onNodeWithText("Change selected phone photos").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }
}
