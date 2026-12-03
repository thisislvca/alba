package me.lvca.alba.app.screenshots

import android.content.Context
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureScreenRoboImage
import me.lvca.alba.app.R
import me.lvca.alba.app.testing.LONG_WAIT
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.viewer.VideoPlayer
import me.lvca.alba.engine.source.MediaRead
import me.lvca.alba.fixture.FixtureMedia
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream

/**
 * A golden of the video player's Playback speed sheet, opened over a paused clip once it is ready, at the normal speed.
 * Recorded and compared like [AppScreenshots].
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = STANDARD)
class PlaybackSpeedScreenshots {
    @get:Rule val compose = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun speedSheet() {
        val bytes = FixtureMedia.video().use { it.readBytes() }
        val options = mutableStateOf(false)
        compose.setContent {
            AlbaTheme(darkTheme = false) {
                VideoPlayer("speed-clip", reader = { _, position, count ->
                    val byteCount = if (count < 0) bytes.size - position.toInt() else minOf(count.toInt(), bytes.size - position.toInt())
                    object : MediaRead {
                        override val length = byteCount.toLong()
                        override val input = ByteArrayInputStream(bytes, position.toInt(), byteCount)
                        override fun close() = input.close()
                    }
                }, modifier = Modifier.fillMaxSize(), optionsOpen = options.value, onDismissOptions = { options.value = false })
            }
        }
        // Open the sheet once the clip is ready, so the controls behind it no longer change.
        val ready = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.ready))
        compose.waitUntil(LONG_WAIT) { compose.onAllNodes(ready).fetchSemanticsNodes().isNotEmpty() }
        options.value = true
        val title = context.getString(R.string.playback_speed)
        compose.waitUntil(LONG_WAIT) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        captureScreenRoboImage("src/test/screenshots/standard/playback-speed-sheet.png", roborazziOptions = strict)
    }
}

/** Any changed pixel fails verification, as in [AppScreenshots]. */
private val strict = RoborazziOptions(compareOptions = RoborazziOptions.CompareOptions(changeThreshold = 0f))

private const val STANDARD = "en-rUS-w411dp-h914dp-port-hdpi"
