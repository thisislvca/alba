package me.lvca.alba.engine.convert

import me.lvca.alba.engine.model.ConversionGroupKind
import me.lvca.alba.engine.source.ByteWindow
import me.lvca.alba.engine.source.TiffHeader
import me.lvca.alba.engine.source.UnsupportedUploadException
import me.lvca.alba.engine.source.UploadMediaFormat
import java.io.InputStream

/**
 * What a file iCloud refuses holds, told from its bytes as [UploadMediaFormat] tells what it takes. [id] is the short
 * identifier diagnostics may carry; [group] is the group it converts in, or null when Alba cannot convert it.
 */
enum class ConvertibleFormat(val id: String, val group: ConversionGroupKind?) {
    DNG("dng", ConversionGroupKind.RAW_DNG),

    /** CR2, CR3, NEF, ARW, RAF, ORF, RW2…: Android has no decoder for these. */
    OTHER_RAW("raw_other", null),
    GIF_STILL("gif_still", ConversionGroupKind.STILL_IMAGES),
    GIF_ANIMATED("gif_animated", ConversionGroupKind.ANIMATED_GIF),
    BMP("bmp", ConversionGroupKind.STILL_IMAGES),
    TIFF("tiff", ConversionGroupKind.STILL_IMAGES),
    AVIF("avif", ConversionGroupKind.AVIF),
    WEBM("webm", ConversionGroupKind.VIDEOS),
    MATROSKA("matroska", ConversionGroupKind.VIDEOS),

    /** 3GP, 3G2 and M4V: MPEG-4 relatives iCloud's library uploader does not list. */
    THREE_GP("three_gp", ConversionGroupKind.VIDEOS),

    /** Anything else: AVI, image sequences, animated AVIF, or bytes no rule recognises. */
    OTHER("other", null),
    ;

    val isVideo: Boolean get() = this in setOf(GIF_ANIMATED, WEBM, MATROSKA, THREE_GP)

    companion object {
        /** Enough of a file's start to tell its format, as discovery reads it. */
        const val PREFIX_BYTES = 4096

        private const val BMP_DIB_SIZE_AT = 14

        /** BITMAPCOREHEADER, BITMAPINFOHEADER and its V2 to V5 successors, and OS/2's. */
        @Suppress("MagicNumber")
        private val BMP_DIB_SIZES = setOf(12L, 40L, 52L, 56L, 64L, 108L, 124L)
        private const val EBML_DOCTYPE_SCAN = 64
        private const val BRAND_AT = 8
        private const val BRAND_LENGTH = 4

        /** The format of the file starting with [prefix]. [gifFrames] counts a GIF's frames, up to two, when asked. */
        fun classify(prefix: ByteArray, gifFrames: () -> Int): ConvertibleFormat {
            val window = ByteWindow(prefix)
            val reason = try {
                UploadMediaFormat.detect(prefix)
                // iCloud takes these bytes as they are; whatever skipped it, there is nothing to convert.
                return OTHER
            } catch (refused: UnsupportedUploadException) {
                refused.message
            }
            return when (reason) {
                UnsupportedUploadException.GIF -> if (gifFrames() > 1) GIF_ANIMATED else GIF_STILL
                UnsupportedUploadException.TIFF -> TIFF
                UnsupportedUploadException.RAW -> if (TiffHeader.isDng(prefix)) DNG else OTHER_RAW
                UnsupportedUploadException.AVIF -> if (window.text(BRAND_AT, BRAND_LENGTH) == "avis") OTHER else AVIF
                UnsupportedUploadException.VIDEO_CONTAINER -> when {
                    window.startsWith(EBML) -> if (window.text(0, minOf(EBML_DOCTYPE_SCAN, prefix.size)).contains("webm")) WEBM else MATROSKA
                    window.text(BRAND_LENGTH, BRAND_LENGTH) == "ftyp" -> THREE_GP
                    else -> OTHER
                }
                else -> if (isBmp(prefix)) BMP else OTHER
            }
        }

        /** [classify] over a stream, read from its start; frames are counted only for a GIF. */
        fun classify(input: InputStream): ConvertibleFormat {
            val prefix = input.readUpTo(PREFIX_BYTES)
            return classify(prefix) { GifFrames.count(java.io.SequenceInputStream(prefix.inputStream(), input), limit = 2) }
        }

        /** A Windows bitmap: "BM", then a DIB header of one of the sizes Windows and OS/2 write. */
        private fun isBmp(prefix: ByteArray): Boolean {
            val window = ByteWindow(prefix, littleEndian = true)
            return window.startsWith("BM") && window.u32(BMP_DIB_SIZE_AT) in BMP_DIB_SIZES
        }

        /** Matroska and WebM share the EBML magic; the DocType near the start tells them apart. */
        private const val EBML = "\u001aEß£"
    }
}

/** Counts a GIF's frames by walking its blocks, without decoding a pixel. */
object GifFrames {
    private const val HEADER = 6
    private const val SCREEN_DESCRIPTOR = 7
    private const val IMAGE_DESCRIPTOR = 9
    private const val TABLE_FLAG = 0x80
    private const val TABLE_SIZE_MASK = 0x07
    private const val EXTENSION = 0x21
    private const val IMAGE = 0x2C
    private const val SCREEN_PACKED_AT = 4
    private const val IMAGE_PACKED_AT = 8
    private const val RGB_BYTES = 3

    /** Frames in the GIF [input] holds, counting no further than [limit]; a truncated file counts its whole frames. */
    fun count(input: InputStream, limit: Int = Int.MAX_VALUE): Int {
        val stream = input.buffered()
        val screen = stream.readUpTo(HEADER + SCREEN_DESCRIPTOR)
        if (screen.size < HEADER + SCREEN_DESCRIPTOR) return 0
        skipTable(stream, screen[HEADER + SCREEN_PACKED_AT].toInt())
        var frames = 0
        var more = true
        while (more && frames < limit) {
            more = when (stream.read()) {
                EXTENSION -> stream.read() >= 0 && skipSubBlocks(stream)
                IMAGE -> skipImage(stream).also { whole -> if (whole) frames += 1 }
                else -> false
            }
        }
        return frames
    }

    /** Skips one image; false when the file ends before it does. */
    private fun skipImage(stream: InputStream): Boolean {
        val descriptor = stream.readUpTo(IMAGE_DESCRIPTOR)
        if (descriptor.size < IMAGE_DESCRIPTOR) return false
        skipTable(stream, descriptor[IMAGE_PACKED_AT].toInt())
        return stream.read() >= 0 && skipSubBlocks(stream)
    }

    private fun skipTable(stream: InputStream, packed: Int) {
        // A truncated table reads short; the next read then finds the end of the file.
        if (packed and TABLE_FLAG != 0) stream.readUpTo(RGB_BYTES * (2 shl (packed and TABLE_SIZE_MASK)))
    }

    /** Skips data sub-blocks up to their terminator; false when the file ends first. */
    private fun skipSubBlocks(stream: InputStream): Boolean {
        while (true) {
            val size = stream.read()
            if (size <= 0) return size == 0
            if (stream.readUpTo(size).size < size) return false
        }
    }
}

/** Reads up to [count] bytes, fewer only at the end of the stream. (`InputStream.readNBytes` needs Android 13.) */
internal fun InputStream.readUpTo(count: Int): ByteArray {
    val bytes = ByteArray(count)
    var read = 0
    while (read < count) {
        val n = read(bytes, read, count - read)
        if (n < 0) break
        read += n
    }
    return if (read == count) bytes else bytes.copyOf(read)
}
