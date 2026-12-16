package me.lvca.alba.engine.convert

/** A GIF Alba cannot read: truncated before its first frame, or not a GIF. */
class UnsupportedGifException(message: String) : IllegalArgumentException(message)

/**
 * Decodes an animated GIF frame by frame, composited as a browser shows it: each frame drawn over the last, with its
 * disposal (leave, clear to transparent, or restore) and transparency honoured. Frame delays are in milliseconds, with
 * the browsers' rule that a delay under 20 ms plays as 100 ms.
 */
class GifDecoder(private val bytes: ByteArray) {
    val width: Int
    val height: Int
    private val globalTable: IntArray?
    private val firstBlock: Int

    init {
        checkSize(bytes)
        width = u16(WIDTH_AT)
        height = u16(WIDTH_AT + 2)
        val packed = u8(PACKED_AT)
        globalTable = if (packed and TABLE_FLAG != 0) table(SCREEN_END, packed) else null
        firstBlock = SCREEN_END + (globalTable?.size?.times(RGB_BYTES) ?: 0)
    }

    /**
     * Calls [frame] with the composited canvas (ARGB, [width] x [height], reused between calls) and each frame's delay.
     * Returns how many frames it decoded. A file cut short ends after its last whole frame.
     */
    fun decode(frame: (canvas: IntArray, delayMillis: Int) -> Unit): Int {
        val canvas = IntArray(width * height)
        var saved: IntArray? = null
        var at = firstBlock
        var delay = 0
        var disposal = 0
        var transparent = -1
        var frames = 0
        var previous: Previous? = null
        while (at < bytes.size) {
            at = when {
                u8(at) == EXTENSION -> {
                    if (u8(at + 1) == GRAPHIC_CONTROL && u8(at + 2) == GRAPHIC_CONTROL_SIZE) {
                        val packed = u8(at + GCE_PACKED_AT)
                        disposal = (packed shr 2) and DISPOSAL_MASK
                        delay = u16(at + GCE_DELAY_AT) * CENTISECOND
                        transparent = if (packed and 1 != 0) u8(at + GCE_TRANSPARENT_AT) else -1
                    }
                    skipSubBlocks(at + 2)
                }
                u8(at) == IMAGE && at + IMAGE_HEADER <= bytes.size -> {
                    val image = Image(at)
                    // A frame cut short, or with no colours to draw it in, ends the animation after the last whole one.
                    val pixels = readImage(image) ?: break
                    // The previous frame's disposal applies before this one is drawn.
                    when (previous?.disposal) {
                        DISPOSE_BACKGROUND -> clear(canvas, requireNotNull(previous))
                        DISPOSE_PREVIOUS -> saved?.copyInto(canvas)
                    }
                    // One buffer for every frame that restores what was under it.
                    if (disposal == DISPOSE_PREVIOUS) saved = canvas.copyInto(saved ?: IntArray(canvas.size))
                    draw(canvas, pixels.indices, pixels.colors, image, interlaced = image.packed and INTERLACE_FLAG != 0, transparent)
                    frame(canvas, if (delay < MIN_DELAY_MILLIS) DEFAULT_DELAY_MILLIS else delay)
                    frames += 1
                    previous = Previous(image.left, image.top, image.width, image.height, disposal)
                    delay = 0
                    disposal = 0
                    transparent = -1
                    pixels.end
                }
                // The trailer, or anything this reader does not know: the animation ends here.
                else -> bytes.size
            }
        }
        if (frames == 0) throw UnsupportedGifException("No frames")
        return frames
    }

    private class Previous(val left: Int, val top: Int, val width: Int, val height: Int, val disposal: Int)

    /** An image descriptor at [at]: where the image goes, and its flags. */
    private inner class Image(val at: Int) {
        val left = u16(at + 1)
        val top = u16(at + IMAGE_TOP_AT)
        val width = u16(at + IMAGE_WIDTH_AT)
        val height = u16(at + IMAGE_HEIGHT_AT)
        val packed = u8(at + IMAGE_PACKED_AT)
    }

    /** A frame's colour indices and colours, and the offset after it. */
    private class Pixels(val indices: ByteArray, val colors: IntArray, val end: Int)

    /** Decodes [image]; null when the file ends inside it or it has no colour table. */
    private fun readImage(image: Image): Pixels? {
        var data = image.at + IMAGE_HEADER
        val local = image.packed and TABLE_FLAG != 0
        if (local && data + tableSize(image.packed) * RGB_BYTES > bytes.size) return null
        val colors = (if (local) table(data, image.packed).also { data += it.size * RGB_BYTES } else globalTable) ?: return null
        val minCodeSize = u8(data)
        val end = wholeSubBlocks(data + 1) ?: return null
        return Pixels(lzw(subBlocks(data + 1, end), minCodeSize, image.width * image.height), colors, end)
    }

    private fun clear(canvas: IntArray, area: Previous) {
        for (y in area.top until minOf(area.top + area.height, height)) {
            for (x in area.left until minOf(area.left + area.width, width)) canvas[y * width + x] = 0
        }
    }

    private fun draw(canvas: IntArray, indices: ByteArray, colors: IntArray, image: Image, interlaced: Boolean, transparent: Int) {
        val rows = if (interlaced) interlacedRows(image.height) else IntArray(image.height) { it }
        for (source in 0 until image.height) {
            val y = image.top + rows[source]
            for (x in 0 until image.width) {
                val canvasX = image.left + x
                val index = indices[source * image.width + x].toInt() and BYTE_MASK
                val visible = y < height && canvasX < width && index != transparent && index < colors.size
                if (visible) canvas[y * width + canvasX] = colors[index]
            }
        }
    }

    /** Where each stored row of an interlaced image goes: every 8th from 0, every 8th from 4, every 4th from 2, then odd rows. */
    @Suppress("MagicNumber") // The four passes GIF89a defines.
    private fun interlacedRows(h: Int): IntArray {
        val order = (0 until h step 8) + (4 until h step 8) + (2 until h step 4) + (1 until h step 2)
        return order.toIntArray()
    }

    private fun tableSize(packed: Int) = 2 shl (packed and TABLE_SIZE_MASK)

    private fun table(at: Int, packed: Int): IntArray {
        val size = tableSize(packed)
        if (at + size * RGB_BYTES > bytes.size) throw UnsupportedGifException("Short colour table")
        return IntArray(size) { i ->
            val entry = at + i * RGB_BYTES
            OPAQUE or (u8(entry) shl RED_SHIFT) or (u8(entry + 1) shl GREEN_SHIFT) or u8(entry + 2)
        }
    }

    /** The offset after the data sub-blocks starting at [from], or the end of the file. */
    private fun skipSubBlocks(from: Int): Int = wholeSubBlocks(from) ?: bytes.size

    /** The offset after the data sub-blocks starting at [from] and their terminator; null when the file ends first. */
    private fun wholeSubBlocks(from: Int): Int? {
        var at = from
        while (at < bytes.size) {
            val size = u8(at)
            at += 1 + size
            if (size == 0) return at
        }
        return null
    }

    private fun subBlocks(from: Int, end: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        var at = from
        while (at < end) {
            val size = u8(at)
            if (size == 0) break
            out.write(bytes, at + 1, minOf(size, bytes.size - at - 1))
            at += 1 + size
        }
        return out.toByteArray()
    }

    /** GIF's LZW: codes read least significant bit first, from [minCodeSize] + 1 bits up to 12. */
    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements") // The textbook decoder loop, kept in one piece.
    private fun lzw(data: ByteArray, minCodeSize: Int, pixels: Int): ByteArray {
        if (minCodeSize !in 1..MAX_MIN_CODE_SIZE) throw UnsupportedGifException("Code size $minCodeSize")
        val out = ByteArray(pixels)
        val prefix = IntArray(LZW_TABLE)
        val suffix = ByteArray(LZW_TABLE)
        val stack = ByteArray(LZW_TABLE + 1)
        val clear = 1 shl minCodeSize
        val end = clear + 1
        var size = minCodeSize + 1
        var next = clear + 2
        var old = -1
        var first = 0
        var written = 0
        var bits = 0
        var buffer = 0
        var index = 0
        for (i in 0 until clear) suffix[i] = i.toByte()
        while (written < pixels) {
            while (bits < size && index < data.size) {
                buffer = buffer or ((data[index++].toInt() and BYTE_MASK) shl bits)
                bits += BITS_PER_BYTE
            }
            if (bits < size) break
            val code = buffer and ((1 shl size) - 1)
            buffer = buffer ushr size
            bits -= size
            if (code == clear) {
                size = minCodeSize + 1
                next = clear + 2
                old = -1
                continue
            }
            if (code == end) break
            if (old == -1) {
                if (code >= clear) break
                out[written++] = suffix[code]
                old = code
                first = code
                continue
            }
            var top = 0
            var current = code
            if (code >= next) {
                stack[top++] = first.toByte()
                current = old
            }
            while (current >= clear && top < LZW_TABLE) {
                stack[top++] = suffix[current]
                current = prefix[current]
            }
            first = suffix[current].toInt() and BYTE_MASK
            stack[top++] = first.toByte()
            if (next < LZW_TABLE) {
                prefix[next] = old
                suffix[next] = first.toByte()
                next += 1
                if (next == 1 shl size && size < MAX_CODE_SIZE) size += 1
            }
            old = code
            while (top > 0 && written < pixels) out[written++] = stack[--top]
        }
        return out
    }

    private fun u8(at: Int): Int = if (at in bytes.indices) bytes[at].toInt() and BYTE_MASK else 0

    private fun u16(at: Int): Int = u8(at) or (u8(at + 1) shl BITS_PER_BYTE)

    companion object {
        /** 16 MP: the canvas, its saved copy and the encoder's frames fit in a phone's memory at this size. */
        const val MAX_PIXELS = 16_000_000L

        /** The largest GIF read, which is held whole while it decodes. */
        const val MAX_FILE_BYTES = 64L * 1024 * 1024

        /** Bytes [checkSize] reads: the header and the logical screen descriptor. */
        const val HEADER_BYTES = 13

        /**
         * Checks the GIF starting with [header] before anything is allocated for it: [UnsupportedGifException] when it is
         * not a GIF, [TooLargeToConvertException] when its canvas is over [MAX_PIXELS].
         */
        fun checkSize(header: ByteArray) {
            val gif = header.size >= HEADER_BYTES && String(header, 0, SIGNATURE.length, Charsets.ISO_8859_1) == SIGNATURE
            fun u16(at: Int) = if (gif) (header[at].toInt() and BYTE_MASK) or ((header[at + 1].toInt() and BYTE_MASK) shl BITS_PER_BYTE) else 0
            val width = u16(WIDTH_AT)
            val height = u16(WIDTH_AT + 2)
            if (width <= 0 || height <= 0) throw UnsupportedGifException(if (gif) "Size $width x $height" else "Not a GIF")
            if (width.toLong() * height > MAX_PIXELS) throw TooLargeToConvertException("GIF of $width x $height")
        }

        private const val SIGNATURE = "GIF"
        private const val RGB_BYTES = 3
        private const val GCE_PACKED_AT = 3
        private const val GCE_DELAY_AT = 4
        private const val GCE_TRANSPARENT_AT = 6
        private const val IMAGE_TOP_AT = 3
        private const val IMAGE_WIDTH_AT = 5
        private const val IMAGE_HEIGHT_AT = 7
        private const val IMAGE_PACKED_AT = 9
        private const val WIDTH_AT = 6
        private const val PACKED_AT = 10
        private const val SCREEN_END = HEADER_BYTES
        private const val IMAGE_HEADER = 10
        private const val TABLE_FLAG = 0x80
        private const val INTERLACE_FLAG = 0x40
        private const val TABLE_SIZE_MASK = 0x07
        private const val EXTENSION = 0x21
        private const val IMAGE = 0x2C
        private const val GRAPHIC_CONTROL = 0xF9
        private const val GRAPHIC_CONTROL_SIZE = 4
        private const val DISPOSAL_MASK = 0x07
        private const val DISPOSE_BACKGROUND = 2
        private const val DISPOSE_PREVIOUS = 3
        private const val CENTISECOND = 10
        private const val MIN_DELAY_MILLIS = 20
        private const val DEFAULT_DELAY_MILLIS = 100
        private const val LZW_TABLE = 4096
        private const val MAX_CODE_SIZE = 12
        private const val MAX_MIN_CODE_SIZE = 11
        private const val BYTE_MASK = 0xff
        private const val BITS_PER_BYTE = 8
        private const val OPAQUE = 0xff shl 24
        private const val RED_SHIFT = 16
        private const val GREEN_SHIFT = 8
    }
}
