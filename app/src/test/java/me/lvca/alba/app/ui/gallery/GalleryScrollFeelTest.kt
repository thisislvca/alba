package me.lvca.alba.app.ui.gallery

import org.junit.Assert.*
import org.junit.Test

class GalleryScrollFeelTest {
    @Test fun scrubberNeedsAHundredItemsLikeGooglePhotos() {
        assertFalse(GalleryFeel.scrubberAvailable(0))
        assertFalse(GalleryFeel.scrubberAvailable(99))
        assertTrue(GalleryFeel.scrubberAvailable(100))
        assertTrue(GalleryFeel.scrubberAvailable(5_000))
    }

    @Test fun dragAutoscrollRampsToItsCapInsideTheEdgeBands() {
        val speed = { y: Float -> dragAutoscrollSpeed(y, top = 0f, bottom = 1000f, edge = 56f, maxSpeed = 600f) }
        assertEquals(0f, speed(500f), 0f)
        assertEquals(0f, speed(56f), 0f)
        assertEquals(-300f, speed(28f), 1e-3f)
        assertEquals(-600f, speed(-40f), 1e-3f)
        assertEquals(300f, speed(972f), 1e-3f)
        assertEquals(600f, speed(1200f), 1e-3f)
    }

    @Test fun everyMonthGetsAnEqualShareOfTheScrubber() {
        // Four months of very different lengths; the grid can scroll to 1000px.
        val buckets = MonthBuckets(listOf(0f, 100f, 900f, 950f), maxScroll = 1000f)
        assertEquals(0, buckets.monthAt(0f))
        assertEquals(1, buckets.monthAt(.3f))
        assertEquals(2, buckets.monthAt(.5f))
        assertEquals(3, buckets.monthAt(1f))
        assertEquals(.25f, buckets.fractionOf(1), 0f)
        assertEquals(.25f, buckets.fractionAt(100f), 1e-5f)
        assertEquals(.125f, buckets.fractionAt(50f), 1e-5f)
        assertEquals(.5f, buckets.fractionAt(900f), 1e-5f)
        assertEquals(1f, buckets.fractionAt(1000f), 0f)
    }

    @Test fun monthsPastTheEndShareTheLastStretch() {
        val buckets = MonthBuckets(listOf(50f, 400f, 1200f), maxScroll = 500f)
        assertEquals(0f, buckets.fractionAt(20f), 0f)
        assertEquals(1f / 3f, buckets.fractionAt(400f), 1e-5f)
        assertTrue(buckets.fractionAt(450f) in (1f / 3f)..1f)
        assertEquals(0f, MonthBuckets(emptyList(), 500f).fractionAt(100f), 0f)
    }

    @Test fun floatingDateStepsAsideForAMonthHeaderNearTheTop() {
        assertFalse(monthHeaderNearTop(emptyList(), 150f))
        assertTrue(monthHeaderNearTop(listOf(-20 to 30), 150f))
        assertTrue(monthHeaderNearTop(listOf(120 to 170), 150f))
        assertFalse(monthHeaderNearTop(listOf(-60 to 0), 150f))
        assertFalse(monthHeaderNearTop(listOf(150 to 200, 900 to 950), 150f))
    }
}
