package me.lvca.alba.benchmark

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The first sync of a large library: the fixture account with [LIBRARY_SIZE] generated photos, its data cleared before
 * each launch so every iteration reads the whole library. Time to full display is when the first photos show (the
 * gallery reports it); the frames are the grid scrolled while the older years still load.
 */
@RunWith(AndroidJUnit4::class)
class FirstSyncBenchmark {
    @get:Rule val benchmark = MacrobenchmarkRule()
    private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    @After fun smallLibraryAgain() {
        device.executeShellCommand("setprop $GENERATED_ITEMS_PROPERTY 0")
    }

    @Test fun firstSyncOfALargeLibrary() = benchmark.measureRepeated(
        packageName = TARGET, metrics = listOf(StartupTimingMetric(), FrameTimingMetric()), iterations = 3,
        compilationMode = CompilationMode.Partial(BaselineProfileMode.Require), startupMode = StartupMode.COLD,
        setupBlock = {
            device.executeShellCommand("setprop $GENERATED_ITEMS_PROPERTY $LIBRARY_SIZE")
            device.executeShellCommand("pm clear $TARGET")
        },
    ) {
        startActivityAndWait()
        waitForGallery()
        val grid = requireNotNull(device.findObject(By.res("gallery-grid")))
        grid.setGestureMargin(device.displayWidth / 5)
        repeat(SCROLLS) { grid.fling(Direction.DOWN); device.waitForIdle() }
    }

    private companion object {
        /** BenchmarkAlbaApplication.GENERATED_ITEMS_PROPERTY, in the app under test. */
        const val GENERATED_ITEMS_PROPERTY = "debug.alba.fixture.items"
        const val LIBRARY_SIZE = 20_000
        const val SCROLLS = 6
    }
}
