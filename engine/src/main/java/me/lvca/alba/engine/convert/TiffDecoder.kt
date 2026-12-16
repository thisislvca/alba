package me.lvca.alba.engine.convert

import java.io.ByteArrayOutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Reads [length] bytes at [at]; fewer at the end of the file. */
fun interface ByteSource {
    fun read(at: Long, length: Int): ByteArray
}

/** A TIFF this reader cannot decode: a compression, layout or sample format it does not handle, or broken data. */
class UnsupportedTiffException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)

/** A decoded TIFF's size, and its EXIF orientation (1 to 8), which the pixels have not been turned by. */
data class TiffImage(val width: Int, val height: Int, val orientation: Int)

/** Takes a run of ARGB pixels: [width] x [height] at ([x], [y]), one row or one column, [pixels] holding exactly those. */
fun interface PixelSink {
    fun put(x: Int, y: Int, width: Int, height: Int, pixels: IntArray)
}

/**
 * A small baseline TIFF reader, since Android has no TIFF decoder: the first image of the file, in strips, with 1, 4, 8 or
 * 16 bits per sample (gray, gray and alpha, RGB, RGBA or a palette), chunky planar layout, no compression, PackBits, LZW
 * or Deflate, and the horizontal predictor. Anything else (tiles, JPEG or fax compression, separate planes, CMYK,
 * floating point) throws [UnsupportedTiffException], and the file is not converted.
 */
object TiffDecoder {
    /** The largest image decoded: 24 MP is 96 MB as ARGB, about what a phone should hold for one conversion. */
    const val MAX_PIXELS = 24_000_000L

    /** The largest compressed strip held at once; uncompressed strips are read a row at a time. */
    const val MAX_STRIP_BYTES = 32 * 1024 * 1024

    /**
     * Decodes [source] row by row, top to bottom, each row as ARGB pixels in [rows] (the array is reused between rows).
     * Returns the image's size and orientation.
     */
    fun decode(source: ByteSource, rows: (y: Int, argb: IntArray) -> Unit): TiffImage {
        val layout = layout(source)
        val row = IntArray(layout.width)
        var y = 0
        layout.stripOffsets.forEachIndexed { strip, offset ->
            if (y >= layout.height) return@forEachIndexed
            val stripRows = minOf(layout.rowsPerStrip, layout.height - y)
            val expected = stripRows.toLong() * layout.rowBytes
            val rawBytes = layout.stripByteCounts.getOrElse(strip) { expected }
            if (layout.compression == NO_COMPRESSION) {
                if (rawBytes < expected) unsupported("Strip $strip is short")
                // Read a row at a time: a scan is often one uncompressed strip of hundreds of megabytes.
                for (r in 0 until stripRows) {
                    val data = source.read(offset + r.toLong() * layout.rowBytes, layout.rowBytes)
                    if (data.size < layout.rowBytes) unsupported("Strip $strip is short")
                    emitRow(layout, data, 0, row) { rows(y, it) }
                    y += 1
                }
                return@forEachIndexed
            }
            if (expected > MAX_STRIP_BYTES || rawBytes > MAX_STRIP_BYTES) throw TooLargeToConvertException("Strip $strip of $expected bytes")
            val data = decompress(layout.compression, source.read(offset, rawBytes.toInt()), expected.toInt())
            if (data.size < expected) unsupported("Strip $strip is short")
            for (r in 0 until stripRows) {
                emitRow(layout, data, r * layout.rowBytes, row) { rows(y, it) }
                y += 1
            }
        }
        if (y < layout.height) unsupported("Missing strips")
        return TiffImage(layout.width, layout.height, layout.orientation)
    }

    private inline fun emitRow(layout: Layout, data: ByteArray, start: Int, row: IntArray, emit: (IntArray) -> Unit) {
        if (layout.predictor == PREDICTOR_HORIZONTAL) undoPredictor(data, start, layout)
        layout.toArgb(data, start, row)
        emit(row)
    }

    /** Reads the first image's size and orientation without decoding it. */
    fun size(source: ByteSource): TiffImage = layout(source).let { TiffImage(it.width, it.height, it.orientation) }

    /** The size [decodeUpright] gives: width and height swapped for orientations 5 to 8. */
    fun uprightSize(source: ByteSource): TiffImage = size(source).let { image ->
        if (image.orientation >= FIRST_TRANSPOSED) TiffImage(image.height, image.width, 1) else image.copy(orientation = 1)
    }

    /**
     * Decodes [source] turned upright by its orientation, into [sink] a row or a column at a time; the copy can then say
     * orientation 1, as a PNG must for viewers that ignore its EXIF. Returns the upright size, with orientation 1.
     */
    fun decodeUpright(source: ByteSource, sink: PixelSink): TiffImage {
        val stored = size(source)
        val w = stored.width
        val h = stored.height
        val reversed = IntArray(w)
        decode(source) { y, row ->
            val line = if (stored.orientation in MIRRORED) row.reversedInto(reversed) else row
            when (stored.orientation) {
                // Stored row y becomes upright row y, h - 1 - y, or upright column y, h - 1 - y.
                MIRROR, NORMAL -> sink.put(0, y, w, 1, line)
                ROTATE_180, FLIP -> sink.put(0, h - 1 - y, w, 1, line)
                TRANSPOSE, ROTATE_270 -> sink.put(y, 0, 1, w, line)
                else -> sink.put(h - 1 - y, 0, 1, w, line)
            }
        }
        return uprightSize(source)
    }

    private fun IntArray.reversedInto(into: IntArray): IntArray {
        for (i in indices) into[size - 1 - i] = this[i]
        return into
    }

    @Suppress("LongParameterList") // One value per TIFF tag the reader needs.
    private class Layout(
        val width: Int,
        val height: Int,
        val bits: Int,
        val samples: Int,
        val photometric: Int,
        val compression: Int,
        val predictor: Int,
        val rowsPerStrip: Int,
        val stripOffsets: LongArray,
        val stripByteCounts: LongArray,
        val alpha: Int,
        val colorMap: IntArray?,
        val orientation: Int,
        val bigEndian: Boolean,
    ) {
        val rowBytes = ((width.toLong() * samples * bits + BITS_PER_BYTE - 1) / BITS_PER_BYTE).toIntChecked()

        /** An extra sample is alpha only when ExtraSamples says so (1, associated; 2, unassociated); else it is ignored. */
        val hasAlpha = alpha == ASSOCIATED_ALPHA || alpha == UNASSOCIATED_ALPHA

        /** Sample [index] of the row starting at [start], scaled to 0..255 (a palette index stays as it is). */
        fun sample(data: ByteArray, start: Int, index: Int): Int = when (bits) {
            BITS_8 -> data[start + index].toInt() and BYTE_MASK
            BITS_16 -> {
                val at = start + index * 2
                // The high byte: 16 bits scaled to 8.
                (if (bigEndian) data[at] else data[at + 1]).toInt() and BYTE_MASK
            }
            else -> {
                val bit = index * bits
                val value = (data[start + bit / BITS_PER_BYTE].toInt() shr (BITS_PER_BYTE - bits - bit % BITS_PER_BYTE)) and ((1 shl bits) - 1)
                if (photometric == PALETTE) value else value * BYTE_MASK / ((1 shl bits) - 1)
            }
        }

        fun toArgb(data: ByteArray, start: Int, row: IntArray) {
            for (x in 0 until width) {
                val base = x * samples
                row[x] = when (photometric) {
                    PALETTE -> requireNotNull(colorMap)[sample(data, start, base)]
                    WHITE_IS_ZERO, BLACK_IS_ZERO -> {
                        val raw = sample(data, start, base)
                        val gray = if (photometric == WHITE_IS_ZERO) BYTE_MASK - raw else raw
                        argb(if (samples > 1 && hasAlpha) sample(data, start, base + 1) else OPAQUE, gray, gray, gray)
                    }
                    else -> argb(
                        if (samples > RGB_SAMPLES && hasAlpha) sample(data, start, base + RGB_SAMPLES) else OPAQUE,
                        sample(data, start, base), sample(data, start, base + 1), sample(data, start, base + 2),
                    )
                }
            }
        }

        private fun argb(a: Int, r: Int, g: Int, b: Int): Int {
            // Associated (premultiplied) alpha is undone, so the colour is what the file shows.
            if (alpha == ASSOCIATED_ALPHA && a in 1 until OPAQUE) {
                return (a shl ALPHA_SHIFT) or (unpremultiply(r, a) shl RED_SHIFT) or (unpremultiply(g, a) shl GREEN_SHIFT) or unpremultiply(b, a)
            }
            return (a shl ALPHA_SHIFT) or (r shl RED_SHIFT) or (g shl GREEN_SHIFT) or b
        }

        private fun unpremultiply(value: Int, a: Int) = minOf(BYTE_MASK, value * BYTE_MASK / a)
    }

    private fun unsupported(reason: String): Nothing = throw UnsupportedTiffException(reason)

    private fun layout(source: ByteSource): Layout {
        val (tags, bigEndian) = firstIfd(source)
        fun one(tag: Int, default: Long? = null): Long = tags[tag]?.firstOrNull() ?: default ?: unsupported("Tag $tag missing")
        if (TILE_WIDTH in tags) unsupported("Tiled")
        val width = one(IMAGE_WIDTH).toIntChecked()
        val height = one(IMAGE_LENGTH).toIntChecked()
        if (width <= 0 || height <= 0) unsupported("Size $width x $height")
        if (width.toLong() * height > MAX_PIXELS) throw TooLargeToConvertException("TIFF of $width x $height")
        val samples = one(SAMPLES_PER_PIXEL, 1).toIntChecked()
        val bitsPerSample = tags[BITS_PER_SAMPLE] ?: longArrayOf(1)
        val bits = bitsPerSample.first().toIntChecked()
        if (bitsPerSample.any { it != bits.toLong() }) unsupported("Mixed sample sizes")
        val photometric = one(PHOTOMETRIC).toIntChecked()
        val compression = one(COMPRESSION, NO_COMPRESSION.toLong()).toIntChecked()
        val predictor = one(PREDICTOR, 1).toIntChecked()
        val planar = one(PLANAR_CONFIGURATION, 1).toIntChecked()
        if (!isSupported(photometric, samples, bits, compression, predictor, planar)) {
            unsupported("photometric $photometric, $samples x $bits bits, compression $compression, planar $planar")
        }
        return Layout(
            width = width, height = height, bits = bits, samples = samples, photometric = photometric,
            compression = compression, predictor = predictor,
            rowsPerStrip = one(ROWS_PER_STRIP, height.toLong()).coerceIn(1, height.toLong()).toInt(),
            stripOffsets = tags[STRIP_OFFSETS] ?: unsupported("No strips"), stripByteCounts = tags[STRIP_BYTE_COUNTS] ?: LongArray(0),
            alpha = tags[EXTRA_SAMPLES]?.firstOrNull()?.toInt() ?: 0,
            colorMap = if (photometric == PALETTE) colorMap(tags[COLOR_MAP], bits) else null,
            orientation = one(ORIENTATION, 1).toInt().takeIf { it in 1..ORIENTATIONS } ?: 1,
            bigEndian = bigEndian,
        )
    }

    /** The first IFD's tags, and whether the file is big-endian. */
    private fun firstIfd(source: ByteSource): Pair<Map<Int, LongArray>, Boolean> {
        val head = source.read(0, HEADER_BYTES)
        if (head.size < HEADER_BYTES || head[0] != head[1] || head[0].toInt().toChar() !in "IM") unsupported("Not a TIFF")
        val bigEndian = head[0] == 'M'.code.toByte()
        val reader = Reader(source, bigEndian)
        if (reader.u16(head, 2) != TIFF_MAGIC) unsupported("Not a classic TIFF")
        return reader.ifd(reader.u32(head, IFD_OFFSET_AT)) to bigEndian
    }

    private fun isSupported(photometric: Int, samples: Int, bits: Int, compression: Int, predictor: Int, planar: Int): Boolean {
        val samplesAndBits = when (photometric) {
            WHITE_IS_ZERO, BLACK_IS_ZERO -> samples in 1..2 && bits in setOf(1, BITS_4, BITS_8, BITS_16)
            RGB -> samples in RGB_SAMPLES..RGB_SAMPLES + 1 && bits in setOf(BITS_8, BITS_16)
            PALETTE -> samples == 1 && bits in setOf(1, BITS_4, BITS_8)
            else -> false
        }
        val prediction = predictor == 1 || (predictor == PREDICTOR_HORIZONTAL && bits >= BITS_8)
        return samplesAndBits && prediction && planar == 1 && compression in COMPRESSIONS
    }

    /** A palette's colours as ARGB, from the colour map's 16-bit red, green and blue tables. */
    private fun colorMap(map: LongArray?, bits: Int): IntArray {
        val entries = 1 shl bits
        if (map == null || map.size < entries * RGB_SAMPLES) unsupported("Missing or short colour map")
        return IntArray(entries) { i ->
            val r = (map[i] shr BITS_PER_BYTE).toInt()
            val g = (map[entries + i] shr BITS_PER_BYTE).toInt()
            val b = (map[2 * entries + i] shr BITS_PER_BYTE).toInt()
            (OPAQUE shl ALPHA_SHIFT) or (r shl RED_SHIFT) or (g shl GREEN_SHIFT) or b
        }
    }

    private class Reader(private val source: ByteSource, private val bigEndian: Boolean) {
        fun u16(bytes: ByteArray, at: Int): Int {
            val a = bytes[at].toInt() and BYTE_MASK
            val b = bytes[at + 1].toInt() and BYTE_MASK
            return if (bigEndian) (a shl BITS_PER_BYTE) or b else (b shl BITS_PER_BYTE) or a
        }

        fun u32(bytes: ByteArray, at: Int): Long {
            val a = u16(bytes, at).toLong()
            val b = u16(bytes, at + SHORT_BYTES).toLong()
            return if (bigEndian) (a shl SHORT_BITS) or b else (b shl SHORT_BITS) or a
        }

        /** The first IFD's tags with their values, as numbers; only BYTE, SHORT and LONG values are read. */
        fun ifd(offset: Long): Map<Int, LongArray> {
            val countBytes = source.read(offset, 2)
            if (countBytes.size < 2) throw UnsupportedTiffException("No IFD")
            val count = u16(countBytes, 0)
            val entries = source.read(offset + 2, count * ENTRY_BYTES)
            if (entries.size < count * ENTRY_BYTES) throw UnsupportedTiffException("Short IFD")
            return (0 until count).associate { index ->
                val at = index * ENTRY_BYTES
                val tag = u16(entries, at)
                val type = u16(entries, at + TYPE_AT)
                val n = u32(entries, at + COUNT_AT).toIntChecked()
                tag to values(type, n, entries, at + VALUE_AT)
            }
        }

        private fun values(type: Int, count: Int, entries: ByteArray, valueAt: Int): LongArray {
            val size = when (type) {
                TYPE_BYTE -> 1
                TYPE_SHORT -> SHORT_BYTES
                TYPE_LONG -> LONG_BYTES
                else -> return LongArray(0)
            }
            val total = count * size
            // Values that fit in the entry's four bytes are held there; longer ones are at the offset those bytes give.
            val bytes = if (total <= LONG_BYTES) entries.copyOfRange(valueAt, valueAt + LONG_BYTES) else source.read(u32(entries, valueAt), total)
            if (bytes.size < total) throw UnsupportedTiffException("Short tag values")
            return LongArray(count) { i ->
                when (size) {
                    1 -> (bytes[i].toInt() and BYTE_MASK).toLong()
                    SHORT_BYTES -> u16(bytes, i * SHORT_BYTES).toLong()
                    else -> u32(bytes, i * LONG_BYTES)
                }
            }
        }
    }

    private fun decompress(compression: Int, raw: ByteArray, expected: Int): ByteArray = when (compression) {
        NO_COMPRESSION -> raw
        PACKBITS -> packBits(raw, expected)
        LZW -> lzw(raw, expected)
        DEFLATE, ADOBE_DEFLATE -> inflate(raw, expected)
        else -> throw UnsupportedTiffException("Compression $compression")
    }

    internal fun packBits(input: ByteArray, expected: Int): ByteArray {
        val out = ByteArrayOutputStream(expected)
        var i = 0
        while (i < input.size && out.size() < expected) {
            val n = input[i++].toInt()
            when {
                n >= 0 -> {
                    val end = minOf(i + n + 1, input.size)
                    out.write(input, i, end - i)
                    i = end
                }
                n != PACKBITS_NOOP -> if (i < input.size) {
                    val value = input[i++].toInt()
                    repeat(1 - n) { out.write(value) }
                }
            }
        }
        return out.toByteArray()
    }

    /** TIFF's LZW: codes read most significant bit first, 9 to 12 bits wide, widened one code early. */
    internal fun lzw(input: ByteArray, expected: Int): ByteArray {
        if (input.size >= 2 && input[0] == 0.toByte() && (input[1].toInt() and 1) == 1) throw UnsupportedTiffException("Old-style LZW")
        val out = ByteArrayOutputStream(expected)
        val table = arrayOfNulls<ByteArray>(LZW_TABLE)
        for (i in 0 until LZW_CLEAR) table[i] = byteArrayOf(i.toByte())
        var next = LZW_FIRST
        var width = LZW_MIN_WIDTH
        var previous: ByteArray? = null
        var bitPosition = 0L
        val totalBits = input.size.toLong() * BITS_PER_BYTE
        while (bitPosition + width <= totalBits && out.size() < expected) {
            var code = 0
            for (b in 0 until width) {
                val bit = bitPosition + b
                code = (code shl 1) or ((input[(bit / BITS_PER_BYTE).toInt()].toInt() shr (BITS_PER_BYTE - 1 - (bit % BITS_PER_BYTE).toInt())) and 1)
            }
            bitPosition += width
            when {
                code == LZW_END -> break
                code == LZW_CLEAR -> { next = LZW_FIRST; width = LZW_MIN_WIDTH; previous = null }
                else -> {
                    val entry = when {
                        code < next && table[code] != null -> requireNotNull(table[code])
                        code == next && previous != null -> previous + previous[0]
                        else -> throw UnsupportedTiffException("Broken LZW data")
                    }
                    out.write(entry)
                    if (previous != null && next < LZW_TABLE) table[next++] = previous + entry[0]
                    previous = entry
                    if (next + 1 >= (1 shl width) && width < LZW_MAX_WIDTH) width += 1
                }
            }
        }
        return out.toByteArray()
    }

    private fun inflate(input: ByteArray, expected: Int): ByteArray {
        val inflater = Inflater()
        return try {
            inflater.setInput(input)
            val out = ByteArray(expected)
            var written = 0
            while (written < expected && !inflater.finished()) {
                val n = inflater.inflate(out, written, expected - written)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                written += n
            }
            out.copyOf(written)
        } catch (broken: DataFormatException) {
            throw UnsupportedTiffException("Broken Deflate data", broken)
        } finally {
            inflater.end()
        }
    }

    private fun undoPredictor(data: ByteArray, start: Int, layout: Layout) {
        val samples = layout.samples
        if (layout.bits == BITS_8) {
            for (i in samples until layout.width * samples) {
                data[start + i] = (data[start + i] + data[start + i - samples]).toByte()
            }
        } else {
            for (i in samples until layout.width * samples) {
                val at = start + i * 2
                val before = start + (i - samples) * 2
                val sum = (word(data, at, layout.bigEndian) + word(data, before, layout.bigEndian)) and WORD_MASK
                val high = (sum shr BITS_PER_BYTE).toByte()
                val low = sum.toByte()
                if (layout.bigEndian) { data[at] = high; data[at + 1] = low } else { data[at] = low; data[at + 1] = high }
            }
        }
    }

    private fun word(data: ByteArray, at: Int, bigEndian: Boolean): Int {
        val a = data[at].toInt() and BYTE_MASK
        val b = data[at + 1].toInt() and BYTE_MASK
        return if (bigEndian) (a shl BITS_PER_BYTE) or b else (b shl BITS_PER_BYTE) or a
    }

    private fun Long.toIntChecked(): Int = if (this in 0..Int.MAX_VALUE) toInt() else throw UnsupportedTiffException("Value out of range")

    private const val HEADER_BYTES = 8
    private const val IFD_OFFSET_AT = 4
    private const val TYPE_AT = 2
    private const val COUNT_AT = 4
    private const val SHORT_BYTES = 2
    private const val LONG_BYTES = 4
    private const val TIFF_MAGIC = 42
    private const val ENTRY_BYTES = 12
    private const val VALUE_AT = 8
    private const val TYPE_BYTE = 1
    private const val TYPE_SHORT = 3
    private const val TYPE_LONG = 4

    private const val IMAGE_WIDTH = 256
    private const val IMAGE_LENGTH = 257
    private const val BITS_PER_SAMPLE = 258
    private const val COMPRESSION = 259
    private const val PHOTOMETRIC = 262
    private const val STRIP_OFFSETS = 273
    private const val ORIENTATION = 274
    private const val SAMPLES_PER_PIXEL = 277
    private const val ROWS_PER_STRIP = 278
    private const val STRIP_BYTE_COUNTS = 279
    private const val PLANAR_CONFIGURATION = 284
    private const val PREDICTOR = 317
    private const val COLOR_MAP = 320
    private const val TILE_WIDTH = 322
    private const val EXTRA_SAMPLES = 338

    private const val NO_COMPRESSION = 1
    private const val LZW = 5
    private const val ADOBE_DEFLATE = 8
    private const val PACKBITS = 32773
    private const val DEFLATE = 32946
    private val COMPRESSIONS = setOf(NO_COMPRESSION, LZW, ADOBE_DEFLATE, PACKBITS, DEFLATE)
    private const val PACKBITS_NOOP = -128

    private const val WHITE_IS_ZERO = 0
    private const val BLACK_IS_ZERO = 1
    private const val RGB = 2
    private const val PALETTE = 3
    private const val RGB_SAMPLES = 3
    private const val ASSOCIATED_ALPHA = 1
    private const val UNASSOCIATED_ALPHA = 2
    private const val PREDICTOR_HORIZONTAL = 2
    private const val ORIENTATIONS = 8
    private const val NORMAL = 1
    private const val MIRROR = 2
    private const val ROTATE_180 = 3
    private const val FLIP = 4
    private const val TRANSPOSE = 5
    private const val TRANSVERSE = 7
    private const val ROTATE_270 = 8
    private const val FIRST_TRANSPOSED = 5

    /** Orientations whose stored rows run right to left once upright: mirror, 180°, transverse and 270°. */
    private val MIRRORED = setOf(MIRROR, ROTATE_180, TRANSVERSE, ROTATE_270)

    private const val BITS_4 = 4
    private const val BITS_8 = 8
    private const val BITS_16 = 16
    private const val BITS_PER_BYTE = 8
    private const val SHORT_BITS = 16
    private const val BYTE_MASK = 0xff
    private const val WORD_MASK = 0xffff
    private const val OPAQUE = 0xff
    private const val ALPHA_SHIFT = 24
    private const val RED_SHIFT = 16
    private const val GREEN_SHIFT = 8

    private const val LZW_CLEAR = 256
    private const val LZW_END = 257
    private const val LZW_FIRST = 258
    private const val LZW_TABLE = 4096
    private const val LZW_MIN_WIDTH = 9
    private const val LZW_MAX_WIDTH = 12
}
