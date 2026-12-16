package me.lvca.alba.engine.convert

import me.lvca.alba.engine.convert.FormatFixtures.LONG
import me.lvca.alba.engine.convert.FormatFixtures.SHORT
import me.lvca.alba.engine.convert.FormatFixtures.imageTags
import me.lvca.alba.engine.convert.FormatFixtures.tiff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater

/** The baseline TIFF reader decodes the layouts scanners and editors write, and refuses the rest rather than guess. */
class TiffDecoderTest {
    private fun decode(bytes: ByteArray): Pair<TiffImage, List<Int>> {
        val pixels = mutableListOf<Int>()
        val source = ByteSource { at, length -> bytes.copyOfRange(at.toInt().coerceAtMost(bytes.size), minOf(bytes.size, (at + length).toInt())) }
        val image = TiffDecoder.decode(source) { _, row -> pixels += row.toList() }
        return image to pixels
    }

    @Test
    fun uncompressedRgbInTwoStripsWithItsOrientation() {
        val tags = imageTags(2, 2, 3, PHOTOMETRIC_RGB) + (278 to (SHORT to longArrayOf(1))) + (274 to (SHORT to longArrayOf(6)))
        val rows = listOf(bytes(255, 0, 0, 0, 255, 0), bytes(0, 0, 255, 10, 20, 30))

        val (image, pixels) = decode(tiff(tags, rows))

        assertEquals(TiffImage(2, 2, orientation = 6), image)
        assertEquals(listOf(RED, GREEN, BLUE, argb(10, 20, 30)), pixels)
    }

    @Test
    fun packBitsGrayWhereWhiteIsZero() {
        // A run of three 0x00 bytes, then one literal 0xFF: white, white, white, black.
        val tags = imageTags(4, 1, 1, PHOTOMETRIC_WHITE_IS_ZERO, compression = PACKBITS)
        val (_, pixels) = decode(tiff(tags, listOf(bytes(0xFE, 0x00, 0x00, 0xFF))))
        assertEquals(listOf(WHITE, WHITE, WHITE, BLACK), pixels)
    }

    @Test
    fun lzwPaletteImage() {
        val map = LongArray(3 * 256) { 0 }.apply {
            this[1] = 0xFFFF
            this[256 + 2] = 0xFFFF
        }
        val tags = imageTags(3, 1, 1, PHOTOMETRIC_PALETTE, compression = LZW) + (320 to (SHORT to map))
        val (_, pixels) = decode(tiff(tags, listOf(lzw(bytes(1, 2, 0)))))
        assertEquals(listOf(RED, GREEN, BLACK), pixels)
    }

    @Test
    fun deflateRgbaWithTheHorizontalPredictor() {
        val raw = bytes(10, 20, 30, 255, 5, 5, 5, 0)
        val tags = imageTags(2, 1, 4, PHOTOMETRIC_RGB, compression = DEFLATE) +
            (317 to (SHORT to longArrayOf(2))) + (338 to (SHORT to longArrayOf(2)))
        val (_, pixels) = decode(tiff(tags, listOf(deflate(raw))))
        assertEquals(listOf(argb(10, 20, 30), argb(15, 25, 35, alpha = 255)), pixels)
    }

    @Test
    fun oneBitBilevelScan() {
        val tags = imageTags(10, 1, 1, PHOTOMETRIC_BLACK_IS_ZERO, bits = 1)
        val (_, pixels) = decode(tiff(tags, listOf(bytes(0b10100000, 0b01000000))))
        assertEquals(listOf(WHITE, BLACK, WHITE, BLACK, BLACK, BLACK, BLACK, BLACK, BLACK, WHITE), pixels)
    }

    @Test
    fun tiffsARealEncoderWroteDecodeToTheSamePixelsAsItsPng() {
        // ffmpeg's test pattern, written as PackBits RGB, LZW RGB and Deflate RGBA TIFFs and as a PNG.
        val reference = javax.imageio.ImageIO.read(resource("reference.png").inputStream())
        val expected = (0 until reference.height).flatMap { y -> (0 until reference.width).map { x -> reference.getRGB(x, y) } }
        listOf("packbits.tiff", "lzw.tiff", "deflate-rgba.tiff").forEach { name ->
            val (image, pixels) = decode(resource(name))
            assertEquals(name, TiffImage(64, 48, orientation = 1), image)
            assertEquals(name, expected, pixels)
        }
    }

    @Test
    fun layoutsItCannotReadAreRefused() {
        val tiled = imageTags(1, 1, 3, PHOTOMETRIC_RGB) + (322 to (SHORT to longArrayOf(16)))
        val jpeg = imageTags(1, 1, 3, PHOTOMETRIC_RGB, compression = 7)
        val cmyk = imageTags(1, 1, 4, 5)
        val huge = imageTags(1, 1, 3, PHOTOMETRIC_RGB) + (256 to (LONG to longArrayOf(100_000))) + (257 to (LONG to longArrayOf(100_000)))
        listOf(tiled, jpeg, cmyk, huge).forEach { tags ->
            assertThrows(UnsupportedTiffException::class.java) { decode(tiff(tags, listOf(bytes(1, 2, 3, 4)))) }
        }
        assertThrows("A strip shorter than its rows", UnsupportedTiffException::class.java) {
            decode(tiff(imageTags(2, 2, 3, PHOTOMETRIC_RGB), listOf(bytes(1, 2, 3))))
        }
    }

    /** TIFF LZW as the simplest encoders write it: a clear code before each byte, codes 9 bits wide, high bit first. */
    private fun lzw(data: ByteArray): ByteArray {
        val codes = data.flatMap { listOf(256, it.toInt() and 0xff) } + 257
        val out = ByteArrayOutputStream()
        var buffer = 0L
        var bits = 0
        codes.forEach { code ->
            buffer = (buffer shl 9) or code.toLong()
            bits += 9
            while (bits >= 8) { out.write(((buffer shr (bits - 8)) and 0xff).toInt()); bits -= 8 }
        }
        if (bits > 0) out.write(((buffer shl (8 - bits)) and 0xff).toInt())
        return out.toByteArray()
    }

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater().apply { setInput(data); finish() }
        val out = ByteArray(256)
        return out.copyOf(deflater.deflate(out)).also { deflater.end() }
    }

    private fun resource(name: String) = requireNotNull(javaClass.getResourceAsStream("/tiff/$name")).use { it.readBytes() }

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun argb(r: Int, g: Int, b: Int, alpha: Int = 255) = (alpha shl 24) or (r shl 16) or (g shl 8) or b

    private companion object {
        const val PHOTOMETRIC_WHITE_IS_ZERO = 0
        const val PHOTOMETRIC_BLACK_IS_ZERO = 1
        const val PHOTOMETRIC_RGB = 2
        const val PHOTOMETRIC_PALETTE = 3
        const val LZW = 5
        const val DEFLATE = 8
        const val PACKBITS = 32773
        val RED = 0xFFFF0000.toInt()
        val GREEN = 0xFF00FF00.toInt()
        val BLUE = 0xFF0000FF.toInt()
        val WHITE = 0xFFFFFFFF.toInt()
        val BLACK = 0xFF000000.toInt()
    }
}
