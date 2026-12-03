package me.lvca.alba.app.albums

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.AlbaViewModel
import me.lvca.alba.app.R
import me.lvca.alba.app.screenshots.ScreenshotFixtures
import me.lvca.alba.app.testing.GalleryStateActions
import me.lvca.alba.app.testing.OnboardingRule
import me.lvca.alba.app.testing.SHORT_WAIT
import me.lvca.alba.app.testing.UI_WAIT
import me.lvca.alba.app.testing.pressBack
import me.lvca.alba.app.testing.runBlockingWithMainLooper
import me.lvca.alba.app.testing.setAlbaContent
import me.lvca.alba.app.testing.testDependencies
import me.lvca.alba.app.ui.collections.AlbumChooser
import me.lvca.alba.app.ui.collections.CollectionPreview
import me.lvca.alba.app.ui.collections.rememberCollectionPreviews
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class AlbumComponentsTest {
    @get:Rule(order = 0) val onboarding = OnboardingRule()
    @get:Rule(order = 1) val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<AlbaApplication>()
    private fun text(id: Int) = app.getString(id)

    @Test fun previewsCreatedAgainOverTheSameLibraryAreThereFromTheFirstFrame() {
        // The grid is created again when it comes back from the viewer; empty counts on its first frame hid the Shared
        // Albums strip until they were recounted, pushing every photo up and back down.
        val shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.OWNER)
        val collections = listOf(GalleryCollection("shared:a", "Family", shared = shared))
        fun media(id: String) = GalleryMedia(id, "$id.jpg", 5, 1, 1, MediaOrigin.ICLOUD, MediaAvailability.CLOUD_ONLY,
            null, null, 0, 0, collectionIds = setOf("shared:a"))
        var shown by mutableStateOf(true)
        var counted = false
        val firstFrames = mutableListOf<Map<String, CollectionPreview>>()
        compose.setContent {
            if (shown) {
                // Fresh lists each time, as a screen created again builds them.
                val previews = rememberCollectionPreviews(listOf(media("1"), media("2")), collections.toList())
                remember { firstFrames.add(previews) }
                SideEffect { if (previews.isNotEmpty()) counted = true }
            }
        }
        compose.waitUntil(SHORT_WAIT) { counted }
        shown = false
        compose.waitForIdle()
        shown = true
        compose.waitForIdle()
        assertEquals("the first creation counts in the background", emptyMap<String, CollectionPreview>(), firstFrames.first())
        assertEquals(2, firstFrames.last()["shared:a"]?.count)
    }

    @Test fun albumPickerOffersOnlyPersonalAlbumsAndCreatesOneWithoutLeavingSelection() {
        var created: String? = null
        compose.setContent { AlbaTheme(darkTheme = false) {
            AlbumChooser(listOf(GalleryCollection("device-folder:external:1", "Camera"),
                GalleryCollection("smart:videos", "Videos"), GalleryCollection("folder", "Trips", isFolder = true),
                GalleryCollection("album", "Summer"), GalleryCollection("shared:test:x:y:z", "Shared",
                    shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.OWNER))),
                dismiss = {}, create = { created = it }, choose = {})
        } }
        compose.onNodeWithText("Camera").assertDoesNotExist()
        compose.onNodeWithText("Trips").assertDoesNotExist()
        compose.onNodeWithText("Shared").assertDoesNotExist()
        compose.onNodeWithText("Summer").assertIsDisplayed()
        compose.onNodeWithText(text(R.string.new_album)).performClick()
        compose.onNode(hasSetTextAction()).performTextInput("Family weekend")
        compose.onNodeWithText(text(R.string.save)).performClick()
        compose.runOnIdle { assertEquals("Family weekend", created) }
    }

    @Test fun albumPickerOpensFoldersAndGoesBackUp() {
        var chosen: String? = null
        compose.setContent { AlbaTheme(darkTheme = false) {
            AlbumChooser(listOf(GalleryCollection("folder", "Trips", isFolder = true), GalleryCollection("beach", "Beach", parentId = "folder"),
                GalleryCollection("album", "Summer")), dismiss = {}, create = {}, choose = { chosen = it })
        } }
        compose.onNodeWithText("Beach").assertDoesNotExist()
        compose.onNodeWithTag("album-chooser-folder-folder").performClick()
        compose.onNodeWithText("Summer").assertDoesNotExist()
        compose.onNodeWithTag("album-chooser-up").performClick()
        compose.onNodeWithTag("album-chooser-folder-folder").performClick()
        compose.onNodeWithText("Beach").performClick()
        compose.runOnIdle { assertEquals("beach", chosen) }
    }

    @Test fun backInsideAFolderGoesUpAndKeepsTheChooserOpen() {
        var dismissed = 0
        compose.setContent { AlbaTheme(darkTheme = false) {
            AlbumChooser(listOf(GalleryCollection("folder", "Trips", isFolder = true),
                GalleryCollection("inner", "Italy", isFolder = true, parentId = "folder"),
                GalleryCollection("rome", "Rome", parentId = "inner"), GalleryCollection("album", "Summer")),
                dismiss = { dismissed++ }, create = {}, choose = {})
        } }
        compose.onNodeWithTag("album-chooser-folder-folder").performClick()
        compose.onNodeWithTag("album-chooser-folder-inner").performClick()
        compose.onNodeWithText("Rome").assertIsDisplayed()
        // Back leaves one folder at a time, as the heading's arrow does, and the sheet stays open.
        compose.pressBack()
        compose.onNodeWithTag("album-chooser-folder-inner").assertIsDisplayed()
        compose.onNodeWithText("Rome").assertDoesNotExist()
        compose.pressBack()
        compose.onNodeWithText("Summer").assertIsDisplayed()
        compose.onNodeWithTag("album-chooser-up").assertDoesNotExist()
        compose.runOnIdle { assertEquals(0, dismissed) }
        // At the top level, back closes the chooser.
        compose.pressBack()
        compose.waitUntil(UI_WAIT) { dismissed == 1 }
    }

    @Test fun deletingAnAlbumNeedsConfirmation() {
        val deleted = mutableListOf<String>()
        val actions = object : GalleryStateActions(ScreenshotFixtures.gallery()) {
            override fun deleteAlbum(albumId: String) { deleted += albumId }
        }
        compose.setAlbaContent(actions.state, ScreenshotFixtures.signedIn, actions)
        compose.onNodeWithTag("tab-COLLECTIONS").performClick()
        compose.onNodeWithTag("collection-albums").performClick()
        compose.onNodeWithText("Trips").performClick()
        compose.onNodeWithContentDescription(text(R.string.album_options)).performClick()
        compose.onNodeWithText(text(R.string.delete_album)).performClick()
        compose.onNodeWithText(text(R.string.cancel)).performClick()
        compose.runOnIdle { assertEquals(emptyList<String>(), deleted) }
        compose.onNodeWithContentDescription(text(R.string.album_options)).performClick()
        compose.onNodeWithText(text(R.string.delete_album)).performClick()
        compose.onNode(hasText(text(R.string.delete_album)) and hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(listOf("album-trips"), deleted) }
    }

    @Test fun albumCreationIsNotRepeatedWhenAddingPhotosHasAnUncertainResult() = runBlockingWithMainLooper<Unit> {
        val graph = app.graph
        check(graph.accountManager.authorizedSession != null) { "Requires the signed-in fixture account" }
        val creates = AtomicInteger()
        val additions = AtomicInteger()
        val repository = object : GalleryRepository by graph.galleryRepository {
            override suspend fun refresh(includeDeviceMedia: Boolean) = RefreshSummary(0, 0, 0)
            override suspend fun createAlbum(name: String): GalleryCollection {
                creates.incrementAndGet(); return GalleryCollection("created-album", name)
            }
            override suspend fun addToAlbum(id: String, mediaIds: List<String>) {
                assertEquals("created-album", id); assertEquals(listOf("fixture:photo"), mediaIds)
                additions.incrementAndGet(); throw java.io.IOException("Response lost")
            }
        }
        val store = ViewModelStore()
        val vm = withContext(Dispatchers.Main) { AlbaViewModel(testDependencies(graph).copy(repository = repository),
            SavedStateHandle()).also { store.put("album", it) } }
        val observing = launch { vm.account.state.collect() }
        try {
            withTimeout(SHORT_WAIT) { vm.account.state.first { !it.isRefreshing } }
            withContext(Dispatchers.Main) { vm.edits.createAlbumWithPhotos("Weekend", listOf("fixture:photo")) }
            val message = withTimeout(SHORT_WAIT) { vm.message.first { it?.resolve(app)?.contains("Weekend") == true } }
            assertEquals(app.getString(R.string.album_created_membership_uncertain, "Weekend"), message!!.resolve(app))
            assertEquals(1, creates.get()); assertEquals(1, additions.get())
        } finally { observing.cancelAndJoin(); withContext(Dispatchers.Main) { store.clear() } }
    }
}
