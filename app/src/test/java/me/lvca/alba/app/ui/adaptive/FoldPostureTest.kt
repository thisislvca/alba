package me.lvca.alba.app.ui.adaptive

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.layout.HingePolicy
import androidx.compose.material3.adaptive.layout.PaneScaffoldDirective
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.ui.collections.CollectionsListDetail
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Collections' list-detail on a foldable: a hinge that separates the screen (book posture) keeps the list and the
 * detail either side of it, and a flat window lays them out as before. The fold is given through [LocalFoldPosture],
 * since Robolectric has no folding features.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w1200dp-h800dp-land-mdpi")
class FoldPostureTest {
    @get:Rule val compose = createComposeRule()

    /** A vertical hinge 8dp wide down the middle of the 1200dp window, in window pixels (mdpi: 1dp is 1px). */
    private val hinge = Rect(left = 596f, top = 0f, right = 604f, bottom = 800f)

    private fun bounds(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow

    private fun showListDetail(posture: Posture): PaneScaffoldDirective {
        lateinit var directive: PaneScaffoldDirective
        compose.setContent {
            CompositionLocalProvider(LocalFoldPosture provides FoldPosture.Fixed(posture)) {
                directive = calculatePaneScaffoldDirective(albaWindowInfo(), HingePolicy.AvoidSeparating)
                CollectionsListDetail(detailOpen = true, list = { Box(Modifier.fillMaxSize()) }) { Box(Modifier.fillMaxSize()) }
            }
        }
        compose.waitForIdle()
        return directive
    }

    @Test fun aSeparatingHingeKeepsTheListAndTheDetailEitherSideOfIt() {
        val book = Posture(isTabletop = false,
            hingeList = listOf(HingeInfo(hinge, isFlat = false, isVertical = true, isSeparating = true, isOccluding = false)))
        val directive = showListDetail(book)
        assertEquals(listOf(hinge), directive.excludedBounds)
        val list = bounds("list-pane")
        val detail = bounds("detail-pane")
        assertTrue("The list ends before the hinge, at ${list.right}", list.right <= hinge.left)
        assertTrue("The detail starts after the hinge, at ${detail.left}", detail.left >= hinge.right)
    }

    @Test fun aFlatWindowKeepsTheListAtItsPreferredWidth() {
        val directive = showListDetail(Posture())
        assertEquals(emptyList<Rect>(), directive.excludedBounds)
        val list = bounds("list-pane")
        val detail = bounds("detail-pane")
        assertEquals(directive.defaultPanePreferredWidth.value, list.width, 1f)
        assertTrue("The list is on the left", list.right <= detail.left)
        assertTrue("With no hinge the list stops well short of the middle", list.right < hinge.left)
    }
}
