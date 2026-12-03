package me.lvca.alba.app.ui

import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.ui.designsystem.AlbaListGroup
import me.lvca.alba.app.ui.designsystem.AlbaListRow
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** A row's trailing button sits beside its text at normal sizes and moves under it when large text would squeeze it. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "it-rIT-w411dp-h914dp-port-hdpi")
class AlbaListRowLargeTextTest {
    @get:Rule val compose = createComposeRule()

    private fun showRow(fontScale: Float) {
        compose.setContent {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                AlbaTheme(darkTheme = false) {
                    AlbaListGroup {
                        AlbaListRow("Notifiche", onClick = {}, subtitle = "Non consentito", modifier = Modifier.testTag("row"),
                            subtitleModifier = Modifier.testTag("status"),
                            trailing = { FilledTonalButton({}, Modifier.testTag("action")) { Text("Apri impostazioni") } })
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()

    @Test fun theButtonSitsBesideTheTextAtNormalSize() {
        showRow(fontScale = 1f)
        assertTrue("button beside the status", bounds("action").left >= bounds("status").right)
    }

    @Test fun theButtonMovesUnderTheTextAtTheLargestSize() {
        showRow(fontScale = 2f)
        assertTrue("button under the status", bounds("action").top >= bounds("status").bottom)
        assertTrue("button start-aligned with the text", bounds("action").left <= bounds("status").right)
    }
}
