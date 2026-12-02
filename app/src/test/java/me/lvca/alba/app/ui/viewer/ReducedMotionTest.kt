package me.lvca.alba.app.ui.viewer

import android.content.Context
import android.provider.Settings
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReducedMotionTest {
    @get:Rule val compose = createComposeRule()
    private val resolver get() = ApplicationProvider.getApplicationContext<Context>().contentResolver

    private fun setScale(scale: Float) {
        Settings.Global.putFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, scale)
        resolver.notifyChange(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), null)
    }

    @After fun restore() = setScale(1f)

    @Test fun followsTheAnimationSettingWhileOpen() {
        setScale(1f)
        compose.setContent { Text(reduceGalleryMotion().toString(), Modifier.testTag("reduce")) }
        compose.onNodeWithTag("reduce").assertTextEquals("false")

        // Turning animations off (or back on) while Alba is open takes effect without reopening the screen.
        setScale(0f)
        compose.waitForIdle()
        compose.onNodeWithTag("reduce").assertTextEquals("true")
        setScale(1f)
        compose.waitForIdle()
        compose.onNodeWithTag("reduce").assertTextEquals("false")
    }
}
