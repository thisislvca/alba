package me.lvca.alba.engine.convert

import java.io.ByteArrayOutputStream

/** Tiny synthetic files of the formats iCloud refuses, written byte by byte so each test knows exactly what it reads. */
internal object FormatFixtures {
    const val SHORT = 3
    const val LONG = 4

    /**
     * A little-endian TIFF: [strips] laid out after the header, then one IFD with [tags] (tag to type and values) and the
     * strip offsets and byte counts.
     */
    fun tiff(tags: Map<Int, Pair<Int, LongArray>>, strips: List<ByteArray> = emptyList()): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0))
        val offsets = mutableListOf<Long>()
        var at = 8L
        strips.forEach { offsets += at; at += it.size }
        val ifdAt = at + (at and 1)
        out.writeInt(ifdAt)
        strips.forEach(out::write)
        if (at and 1L == 1L) out.write(0)
        val all = tags.toMutableMap()
        if (strips.isNotEmpty()) {
            all[273] = LONG to offsets.toLongArray()
            all[279] = LONG to strips.map { it.size.toLong() }.toLongArray()
        }
        val entries = all.toSortedMap()
        var extraAt = ifdAt + 2 + entries.size * 12 + 4
        val extra = ByteArrayOutputStream()
        out.writeShort(entries.size)
        entries.forEach { (tag, value) ->
            val (type, values) = value
            val size = if (type == SHORT) 2 else 4
            out.writeShort(tag)
            out.writeShort(type)
            out.writeInt(values.size.toLong())
            val bytes = ByteArrayOutputStream().apply { values.forEach { if (size == 2) writeShort(it.toInt()) else writeInt(it) } }.toByteArray()
            if (bytes.size <= 4) {
                out.write(bytes.copyOf(4))
            } else {
                out.writeInt(extraAt)
                extra.write(bytes)
                extraAt += bytes.size
            }
        }
        out.writeInt(0)
        out.write(extra.toByteArray())
        return out.toByteArray()
    }

    /** The baseline tags of an 8-bit image, uncompressed unless [compression] says otherwise. */
    fun imageTags(width: Int, height: Int, samples: Int, photometric: Int, compression: Int = 1, bits: Int = 8) = mapOf(
        256 to (SHORT to longArrayOf(width.toLong())),
        257 to (SHORT to longArrayOf(height.toLong())),
        258 to (SHORT to LongArray(samples) { bits.toLong() }),
        259 to (SHORT to longArrayOf(compression.toLong())),
        262 to (SHORT to longArrayOf(photometric.toLong())),
        277 to (SHORT to longArrayOf(samples.toLong())),
        278 to (SHORT to longArrayOf(height.toLong())),
    )

    /** A DNG: a TIFF whose first IFD carries a DNG version. */
    fun dng() = tiff(mapOf(0xc612 to (1 to longArrayOf(1, 4, 0, 0)), 0x010f to (2 to LongArray(0))))

    /** A TIFF-based camera RAW such as NEF: a camera make and sub-IFDs, no DNG version. */
    fun nef() = tiff(mapOf(0x010f to (2 to LongArray(0)), 0x014a to (LONG to longArrayOf(0))))

    /** A plain scanned TIFF: one gray pixel. */
    fun scan() = tiff(imageTags(1, 1, 1, 1), listOf(byteArrayOf(0x7f)))

    /**
     * A GIF of [frames], each a full-screen image of palette indices into black, red, green and blue, with [delays] in
     * centiseconds and [disposals]. The image data is written as plain codes, each after a clear code, as uncompressed
     * GIF encoders do.
     */
    fun gif(
        width: Int,
        height: Int,
        frames: List<IntArray>,
        delays: List<Int> = frames.map { 10 },
        disposals: List<Int> = frames.map { 1 },
        transparent: Int? = null,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GIF89a".toByteArray(Charsets.ISO_8859_1))
        out.writeShort(width)
        out.writeShort(height)
        out.write(byteArrayOf(0x91.toByte(), 0, 0))
        out.write(byteArrayOf(0, 0, 0, -1, 0, 0, 0, -1, 0, 0, 0, -1))
        frames.forEachIndexed { index, pixels ->
            out.write(byteArrayOf(0x21, 0xF9.toByte(), 4))
            out.write((disposals[index] shl 2) or (if (transparent != null) 1 else 0))
            out.writeShort(delays[index])
            out.write(transparent ?: 0)
            out.write(0)
            out.write(0x2C)
            out.writeShort(0)
            out.writeShort(0)
            out.writeShort(width)
            out.writeShort(height)
            out.write(0)
            out.write(2)
            val codes = pixels.flatMap { listOf(4, it) } + 5
            val data = ByteArrayOutputStream()
            var buffer = 0
            var bits = 0
            codes.forEach { code ->
                buffer = buffer or (code shl bits)
                bits += 3
                while (bits >= 8) { data.write(buffer and 0xff); buffer = buffer ushr 8; bits -= 8 }
            }
            if (bits > 0) data.write(buffer and 0xff)
            data.toByteArray().toList().chunked(255).forEach { chunk ->
                out.write(chunk.size)
                out.write(chunk.toByteArray())
            }
            out.write(0)
        }
        out.write(0x3B)
        return out.toByteArray()
    }

    /** A one-pixel 24-bit Windows bitmap. */
    fun bmp() = ByteArrayOutputStream().apply {
        write("BM".toByteArray())
        writeInt(58L)
        writeInt(0L)
        writeInt(54L)
        writeInt(40L)
        writeInt(1L)
        writeInt(1L)
        writeShort(1)
        writeShort(24)
        repeat(6) { writeInt(0L) }
        write(byteArrayOf(0, 0, -1, 0))
    }.toByteArray()

    /** An ISO media file with [major] and [compatible] brands in its ftyp box. */
    fun isoMedia(major: String, vararg compatible: String): ByteArray {
        val size = 16 + 4 * compatible.size
        return ByteArray(4) { (size ushr (24 - 8 * it)).toByte() } + "ftyp$major".toByteArray() + byteArrayOf(0, 0, 2, 0) +
            compatible.joinToString("").toByteArray() + ByteArray(16)
    }

    /** An EBML header naming [docType]: "webm" or "matroska". */
    fun ebml(docType: String) = byteArrayOf(0x1a, 0x45, 0xdf.toByte(), 0xa3.toByte(), 0x9f.toByte(), 0x42, 0x82.toByte(),
        (0x80 or docType.length).toByte()) + docType.toByteArray() + ByteArray(16)

    fun avi() = "RIFF".toByteArray() + byteArrayOf(0, 0, 0, 0) + "AVI LIST".toByteArray() + ByteArray(16)

    private fun ByteArrayOutputStream.writeShort(value: Int) {
        write(value and 0xff)
        write((value shr 8) and 0xff)
    }

    private fun ByteArrayOutputStream.writeInt(value: Long) {
        writeShort((value and 0xffff).toInt())
        writeShort(((value shr 16) and 0xffff).toInt())
    }
}
