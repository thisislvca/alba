package me.lvca.alba.app.gallery

import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.gallery.GalleryScreen
import me.lvca.alba.app.ui.gallery.GalleryScreenHost
import me.lvca.alba.app.ui.gallery.GalleryTab
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GalleryScreenHostTest {
    @get:Rule val compose = createComposeRule()

    @Test fun navigationRetainsDestinationsWithoutFreezingSettledContent() {
        val library = GalleryScreen(GalleryTab.LIBRARY)
        val collections = GalleryScreen(GalleryTab.COLLECTIONS)
        data class Model(val screen: GalleryScreen, val libraryText: String, val collectionsText: String = "Collections")

        val model = mutableStateOf(Model(library, "First library"))
        compose.setContent {
            val current = model.value
            AlbaTheme(darkTheme = false) {
                GalleryScreenHost(current.screen, parentOf = { null }, backEnabled = false, onBack = {}) { shown ->
                    val text = if (shown.tab == GalleryTab.LIBRARY) current.libraryText else current.collectionsText
                    Text(text, Modifier.testTag("screen-${shown.tab}"))
                }
            }
        }
        compose.onNodeWithTag("screen-LIBRARY").assertTextEquals("First library")

        // A settled screen always uses the latest content, not a retained copy.
        compose.runOnIdle { model.value = model.value.copy(libraryText = "Latest library") }
        compose.onNodeWithTag("screen-LIBRARY").assertTextEquals("Latest library")

        compose.mainClock.autoAdvance = false
        try {
            // The new query belongs to Collections; it must not leak into the outgoing Library grid.
            compose.runOnIdle { model.value = Model(collections, "Wrong library query") }
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithTag("screen-LIBRARY").assertTextEquals("Latest library")
            advanceUntilIncoming("screen-COLLECTIONS")
            compose.onNodeWithTag("screen-COLLECTIONS").assertTextEquals("Collections")
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithTag("screen-LIBRARY").assertDoesNotExist()
        compose.onNodeWithTag("screen-COLLECTIONS").assertTextEquals("Collections")

        compose.mainClock.autoAdvance = false
        try {
            // Library composes only once its own query has settled; its first content must already be restored.
            compose.runOnIdle { model.value = Model(library, "Restored library") }
            advanceUntilIncoming("screen-LIBRARY")
            compose.onNodeWithTag("screen-LIBRARY").assertTextEquals("Restored library")
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()
        compose.onNodeWithTag("screen-LIBRARY").assertTextEquals("Restored library")
        compose.onNodeWithTag("screen-COLLECTIONS").assertDoesNotExist()
    }

    private fun advanceUntilIncoming(tag: String) {
        repeat(120) {
            if (compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()) return
            compose.mainClock.advanceTimeByFrame()
        }
        error("Incoming destination $tag did not appear on the fixed test clock")
    }
}
