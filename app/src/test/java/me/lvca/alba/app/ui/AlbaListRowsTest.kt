package me.lvca.alba.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import me.lvca.alba.app.ui.designsystem.ALBA_DIVIDER_TAG
import me.lvca.alba.app.ui.designsystem.AlbaListGroup
import me.lvca.alba.app.ui.designsystem.AlbaListRow
import me.lvca.alba.app.ui.designsystem.AlbaSwitchRow
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Alba's grouped-list rows are Material's segmented list items, with the semantics of what they show. */
@RunWith(AndroidJUnit4::class)
class AlbaListRowsTest {
    @get:Rule val compose = createComposeRule()

    @Test fun aSwitchRowIsOneSwitchThatTheWholeRowToggles() {
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                var on by remember { mutableStateOf(false) }
                AlbaListGroup { AlbaSwitchRow("Wi-Fi only", on, { on = it }, Modifier.testTag("switch-row"), subtitle = "Saves data") }
            }
        }
        compose.onNodeWithTag("switch-row").assert(hasRole(Role.Switch)).assertIsOff().performClick().assertIsOn()
        // The stock switch inside is drawn, not a second target.
        compose.onAllNodes(isToggleable(), useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun rowsKeepTheirRolesAndGroupsDrawNoDividers() {
        var clicks = 0
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                AlbaListGroup {
                    AlbaListRow("Open", onClick = { clicks++ }, Modifier.testTag("button-row"), subtitle = "A page")
                    AlbaListRow("Choice", onClick = {}, Modifier.testTag("radio-row"), selected = true)
                    AlbaListRow("Status", onClick = null, Modifier.testTag("plain-row"))
                }
            }
        }
        compose.onNodeWithTag("button-row").assert(hasRole(Role.Button)).performClick()
        compose.runOnIdle { assertEquals(1, clicks) }
        compose.onNodeWithTag("radio-row").assert(hasRole(Role.RadioButton)).assertIsSelected()
        compose.onNodeWithTag("plain-row").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Role))
        compose.onAllNodesWithTag(ALBA_DIVIDER_TAG, useUnmergedTree = true).assertCountEquals(0)
    }

    private fun hasRole(role: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, role)
}
