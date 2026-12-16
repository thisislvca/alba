package me.lvca.alba.engine.convert

import me.lvca.alba.engine.source.UploadMediaFormat
import java.io.File

/** A conversion did not produce a copy iCloud takes, and trying the same file again would not change that. */
open class ConversionFailedException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** A file larger than a conversion may hold in memory; refused before its pixels are allocated, and not tried again. */
class TooLargeToConvertException(message: String) : ConversionFailedException(message)

/**
 * Makes a copy iCloud takes of a file it refuses. The original is only read; the copy is written to a new file, and
 * backup stages and uploads it in the original's place. Conversions are CPU heavy and run one at a time, cancellable.
 */
interface MediaConverter {
    /** Whether this phone can convert [format]: a decoder for it and an encoder for its copy. */
    fun canConvert(format: ConvertibleFormat): Boolean

    /**
     * Converts [input], a private copy of the original holding [format], into [output]. [workspace] is a private folder
     * for scratch files. Returns the copy's format. Throws [ConversionFailedException] when the file cannot be converted.
     */
    suspend fun convert(format: ConvertibleFormat, input: File, output: File, workspace: File): UploadMediaFormat

    /** No conversions: every refused file stays on the phone. */
    object None : MediaConverter {
        override fun canConvert(format: ConvertibleFormat) = false

        override suspend fun convert(format: ConvertibleFormat, input: File, output: File, workspace: File): UploadMediaFormat =
            throw ConversionFailedException("No converter")
    }
}
