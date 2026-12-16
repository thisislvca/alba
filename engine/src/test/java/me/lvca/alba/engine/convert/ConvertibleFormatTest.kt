package me.lvca.alba.engine.convert

import me.lvca.alba.engine.convert.FormatFixtures.ebml
import me.lvca.alba.engine.convert.FormatFixtures.gif
import me.lvca.alba.engine.convert.FormatFixtures.isoMedia
import me.lvca.alba.engine.model.ConversionGroupKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Refused files are grouped by what their bytes hold, never by their name: a GIF's frames, a TIFF's DNG version. */
class ConvertibleFormatTest {
    private fun classify(bytes: ByteArray) = ConvertibleFormat.classify(bytes.inputStream())

    private fun resource(name: String) =
        requireNotNull(javaClass.classLoader!!.getResourceAsStream("upload-formats/$name")) { name }.use { it.readBytes() }

    @Test
    fun eachRefusedFormatIsToldApartFromItsBytes() {
        val still = gif(2, 1, listOf(intArrayOf(1, 2)))
        val animated = gif(2, 1, listOf(intArrayOf(1, 2), intArrayOf(3, 0)))
        val cases = mapOf(
            FormatFixtures.dng() to ConvertibleFormat.DNG,
            FormatFixtures.nef() to ConvertibleFormat.OTHER_RAW,
            FormatFixtures.scan() to ConvertibleFormat.TIFF,
            still to ConvertibleFormat.GIF_STILL,
            animated to ConvertibleFormat.GIF_ANIMATED,
            FormatFixtures.bmp() to ConvertibleFormat.BMP,
            isoMedia("avif", "avif", "mif1") to ConvertibleFormat.AVIF,
            isoMedia("avis", "avis", "avif") to ConvertibleFormat.OTHER,
            isoMedia("crx ", "crx ") to ConvertibleFormat.OTHER_RAW,
            isoMedia("3gp4", "3gp4") to ConvertibleFormat.THREE_GP,
            ebml("webm") to ConvertibleFormat.WEBM,
            ebml("matroska") to ConvertibleFormat.MATROSKA,
            FormatFixtures.avi() to ConvertibleFormat.OTHER,
            // A JPEG MediaStore mislabelled: iCloud takes it as it is, so there is nothing to convert.
            byteArrayOf(-1, -40, -1, 0) to ConvertibleFormat.OTHER,
        )
        cases.forEach { (bytes, expected) -> assertEquals(expected, classify(bytes)) }
    }

    @Test
    fun realFilesAreGroupedLikeTheSyntheticOnes() {
        val cases = mapOf(
            "dng.dng" to ConvertibleFormat.DNG, "tiff.tif" to ConvertibleFormat.TIFF, "still.gif" to ConvertibleFormat.GIF_STILL,
            "clip.webm" to ConvertibleFormat.WEBM, "3gp-only.3gp" to ConvertibleFormat.THREE_GP, "m4v-only.m4v" to ConvertibleFormat.THREE_GP,
            "mif1-av1.heif" to ConvertibleFormat.AVIF,
        )
        cases.forEach { (name, expected) -> assertEquals(name, expected, classify(resource(name))) }
        val animated = File("src/androidTest/assets/upload-formats/animated.gif").readBytes()
        assertEquals(ConvertibleFormat.GIF_ANIMATED, classify(animated))
        var frames = 0
        val decoder = GifDecoder(animated)
        assertEquals(GifFrames.count(animated.inputStream()), decoder.decode { canvas, _ -> frames++; assertEquals(640 * 480, canvas.size) })
        assertTrue(frames > 1)
    }

    @Test
    fun groupsAreTheOnesThePromptOffersAndOtherRawIsNotConvertible() {
        assertEquals(ConversionGroupKind.RAW_DNG, ConvertibleFormat.DNG.group)
        assertEquals(ConversionGroupKind.ANIMATED_GIF, ConvertibleFormat.GIF_ANIMATED.group)
        listOf(ConvertibleFormat.GIF_STILL, ConvertibleFormat.TIFF, ConvertibleFormat.BMP)
            .forEach { assertEquals(ConversionGroupKind.STILL_IMAGES, it.group) }
        listOf(ConvertibleFormat.WEBM, ConvertibleFormat.MATROSKA, ConvertibleFormat.THREE_GP)
            .forEach { assertEquals(ConversionGroupKind.VIDEOS, it.group) }
        assertNull(ConvertibleFormat.OTHER_RAW.group)
        assertNull(ConvertibleFormat.OTHER.group)
    }

    @Test
    fun gifFramesAreCountedWithoutDecodingAndATruncatedFileCountsWhatItHas() {
        val three = gif(1, 1, listOf(intArrayOf(1), intArrayOf(2), intArrayOf(3)))
        assertEquals(3, GifFrames.count(three.inputStream()))
        assertEquals(2, GifFrames.count(three.inputStream(), limit = 2))
        assertEquals(1, GifFrames.count(three.copyOf(three.size - 30).inputStream()))
    }

    @Test
    fun anAnimatedGifDecodesFrameByFrameWithItsTimingAndDisposal() {
        val red = 0xFFFF0000.toInt()
        val green = 0xFF00FF00.toInt()
        val blue = 0xFF0000FF.toInt()
        // The second frame is transparent on its left pixel, so the first frame's red shows through; it then clears.
        val bytes = gif(
            2, 1, listOf(intArrayOf(1, 1), intArrayOf(0, 2), intArrayOf(3, 0)),
            delays = listOf(5, 0, 25), disposals = listOf(1, 2, 1), transparent = 0,
        )
        val frames = mutableListOf<Pair<List<Int>, Int>>()

        val count = GifDecoder(bytes).decode { canvas, delay -> frames += canvas.toList() to delay }

        assertEquals(3, count)
        assertEquals(listOf(red, red) to 50, frames[0])
        assertEquals("A delay under 20 ms plays as 100 ms", listOf(red, green) to 100, frames[1])
        assertEquals("Disposed to transparent before the third frame", listOf(blue, 0) to 250, frames[2])
    }
}
