package me.lvca.alba.engine.convert

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** The GIF decoder holds no more than a phone can, and plays a file cut short up to its last whole frame. */
class GifDecoderTest {
    @Test
    fun aCanvasOverTheSizeCapIsRefusedBeforeAnythingIsAllocated() {
        val huge = FormatFixtures.gif(1, 1, listOf(intArrayOf(1))).apply {
            // A 5000 x 5000 logical screen: 25 MP.
            this[6] = 0x88.toByte(); this[7] = 0x13; this[8] = 0x88.toByte(); this[9] = 0x13
        }
        assertThrows(TooLargeToConvertException::class.java) { GifDecoder.checkSize(huge.copyOf(GifDecoder.HEADER_BYTES)) }
        assertThrows(TooLargeToConvertException::class.java) { GifDecoder(huge) }
    }

    @Test
    fun aTruncatedFileEndsAfterItsLastWholeFrame() {
        val whole = FormatFixtures.gif(1, 1, listOf(intArrayOf(1), intArrayOf(2), intArrayOf(3)))
        // The header and colour table, then frames of the same size, then the trailer.
        val frame = FormatFixtures.gif(1, 1, listOf(intArrayOf(1))).size - HEAD - 1
        // Cut inside the third frame's image data: its control block (8) and descriptor (10), code size, block size, a byte.
        val cut = whole.copyOf(HEAD + 2 * frame + 21)
        val frames = mutableListOf<Int>()

        assertEquals(2, GifDecoder(cut).decode { canvas, _ -> frames += canvas[0] })
        assertEquals(2, frames.size)
    }

    private companion object {
        const val HEAD = 13 + 12
    }
}
