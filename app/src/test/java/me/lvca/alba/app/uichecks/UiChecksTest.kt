package me.lvca.alba.app.uichecks

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * [UiChecks] finds what it is for and passes what is fine: a checker that silently passes everything, as Accessibility
 * Test Framework does under Robolectric, would make [UiCheckTests] prove nothing.
 */
@RunWith(AndroidJUnit4::class)
class UiChecksTest {
    @get:Rule val compose = createComposeRule()

    private fun problems(content: @Composable () -> Unit): List<String> {
        compose.setContent { Box(Modifier.fillMaxSize().background(Color.White)) { content() } }
        return UiChecks(compose).problems()
    }

    /** Rows in a list with a floating bar over its bottom, like the Collections tab's tab bar. */
    @Composable
    private fun ListUnderFloatingBar(bottomPadding: Int) = Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = bottomPadding.dp)) {
            items(30) { Text("Row $it", Modifier.fillMaxWidth().height(72.dp).clickable {}.testTag("row-$it")) }
        }
        Text("Tab", Modifier.align(Alignment.BottomCenter).size(120.dp, 64.dp).clickable {}.testTag("tab"))
    }

    @Test fun aButtonLeftUnderAFloatingBarAtTheEndOfItsListOverlapsIt() {
        val problems = problems { ListUnderFloatingBar(bottomPadding = 0) }
        assertTrue(problems.toString(), problems.any { it.startsWith("overlap: [row-29]") && it.contains("[tab]") && it.endsWith("(scrolled to the end)") })
    }

    @Test fun contentScrollingUnderAFloatingBarIsFineWhileTheListCanScrollItClear() {
        assertEquals(emptyList<String>(), problems { ListUnderFloatingBar(bottomPadding = 80) })
    }

    @Test fun aWordBrokenAcrossLinesIsSqueezed() {
        val problems = problems { Text("Notifications", Modifier.width(40.dp).testTag("title")) }
        assertTrue(problems.toString(), problems.any { it.startsWith("squeezed: [title]") })
    }

    @Test fun textThatDoesNotFitWithoutAnEllipsisOverflows() {
        val problems = problems { Text("Open settings", Modifier.width(40.dp).testTag("label"), maxLines = 1) }
        assertTrue(problems.toString(), problems.any { it.startsWith("overflow: [label]") })
    }

    @Test fun paleTextLacksContrast() {
        val problems = problems { Text("Hint", Modifier.testTag("hint"), color = Color(0xFFBBBBBB)) }
        assertTrue(problems.toString(), problems.any { it.startsWith("contrast: [hint]") })
    }

    @Test fun tinyOrUnlabelledTargetsAreReported() {
        val problems = problems {
            Column {
                Box(Modifier.size(16.dp).clickable {}.semantics { contentDescription = "Close" }.testTag("tiny"))
                Box(Modifier.size(48.dp).clickable {}.testTag("silent"))
            }
        }
        assertTrue(problems.toString(), problems.any { it.startsWith("touch target: [tiny]") })
        assertTrue(problems.toString(), problems.any { it.startsWith("no label: [silent]") })
    }
}
