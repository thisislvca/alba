package me.lvca.alba.engine.convert

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.exifinterface.media.ExifInterface
import androidx.heifwriter.HeifWriter
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.lvca.alba.engine.source.UploadMediaFormat
import java.io.File
import java.io.RandomAccessFile
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Converts on the phone with Android's own codecs:
 *
 * - DNG and AVIF are decoded by [ImageDecoder] and written as HEIC with [HeifWriter] where the phone has an HEVC encoder,
 *   else as a JPEG at quality 95. AVIF needs Android 12.
 * - Still GIF and BMP are decoded by [ImageDecoder], TIFF by [TiffDecoder], and written as PNG, without loss.
 * - An animated GIF is decoded by [GifDecoder] and encoded as H.264 in an MP4, each frame at its own time.
 * - WebM, Matroska and 3GP are transcoded to H.264 and AAC in an MP4 with Media3 Transformer.
 *
 * Photos keep their EXIF (capture time, GPS, camera); a decoder that turned the pixels upright leaves orientation 1.
 */
class AndroidMediaConverter(context: Context) : MediaConverter {
    private val context = context.applicationContext

    private val hasHevcEncoder: Boolean by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) }
        }
    }

    override fun canConvert(format: ConvertibleFormat): Boolean = when (format) {
        ConvertibleFormat.AVIF -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        ConvertibleFormat.OTHER_RAW, ConvertibleFormat.OTHER -> false
        else -> true
    }

    // Any codec failure, whatever its type, means this file cannot be converted; it becomes ConversionFailedException.
    @Suppress("TooGenericExceptionCaught")
    override suspend fun convert(format: ConvertibleFormat, input: File, output: File, workspace: File): UploadMediaFormat {
        if (!canConvert(format)) throw ConversionFailedException("Cannot convert ${format.id} on this phone")
        output.delete()
        return try {
            when (format) {
                ConvertibleFormat.DNG, ConvertibleFormat.AVIF -> withContext(Dispatchers.Default) { toHeic(input, output, workspace) }
                ConvertibleFormat.GIF_STILL, ConvertibleFormat.BMP -> withContext(Dispatchers.Default) {
                    writePng(decode(input), output)
                    UploadMediaFormat.PNG
                }
                ConvertibleFormat.TIFF -> withContext(Dispatchers.Default) { tiffToPng(input, output) }
                ConvertibleFormat.GIF_ANIMATED -> withContext(Dispatchers.Default) { GifVideoEncoder(input, output).encode() }
                ConvertibleFormat.WEBM, ConvertibleFormat.MATROSKA, ConvertibleFormat.THREE_GP -> transcode(input, output)
                ConvertibleFormat.OTHER_RAW, ConvertibleFormat.OTHER -> throw ConversionFailedException("Not convertible")
            }
        } catch (cancelled: CancellationException) {
            output.delete()
            throw cancelled
        } catch (failed: ConversionFailedException) {
            output.delete()
            throw failed
        } catch (error: Exception) {
            output.delete()
            throw ConversionFailedException("${format.id} conversion failed", error)
        } catch (memory: OutOfMemoryError) {
            output.delete()
            throw ConversionFailedException("${format.id} is too large to convert", memory)
        }
    }

    /** Decodes a photo upright, in sRGB, into memory Alba can read. */
    private fun decode(input: File): Bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(input)) { decoder, _, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
    }

    /** DNG or AVIF to HEIC, high quality, or to a JPEG at quality 95 when the phone cannot encode HEVC. */
    private suspend fun toHeic(input: File, output: File, workspace: File): UploadMediaFormat {
        val bitmap = decode(input)
        currentCoroutineContext().ensureActive()
        val exif = readExif(input)
        if (hasHevcEncoder) {
            val written = runCatching {
                HeifWriter.Builder(output.absolutePath, bitmap.width, bitmap.height, HeifWriter.INPUT_MODE_BITMAP)
                    .setQuality(HEIC_QUALITY)
                    .setMaxImages(1)
                    .build()
                    .use { writer ->
                        writer.start()
                        writer.addBitmap(bitmap)
                        exif?.let { exifBlock(it, ExifInterface.ORIENTATION_NORMAL, workspace) }?.let { block ->
                            // A copy without EXIF still keeps the original's capture time in iCloud: the upload sends it.
                            runCatching { writer.addExifData(0, block, 0, block.size) }
                        }
                        writer.stop(HEIC_TIMEOUT_MILLIS)
                    }
            }
            if (written.isSuccess && output.length() > 0) return UploadMediaFormat.HEIC
            output.delete()
        }
        output.outputStream().use { stream ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)) throw ConversionFailedException("JPEG encoder refused")
        }
        exif?.let { copyExif(it, output, ExifInterface.ORIENTATION_NORMAL) }
        return UploadMediaFormat.JPEG
    }

    private fun tiffToPng(input: File, output: File): UploadMediaFormat {
        RandomAccessFile(input, "r").use { file ->
            val source = ByteSource { at, length ->
                val available = (file.length() - at).coerceAtLeast(0).coerceAtMost(length.toLong()).toInt()
                ByteArray(available).also { file.seek(at); file.readFully(it) }
            }
            val size = try {
                TiffDecoder.uprightSize(source)
            } catch (unsupported: UnsupportedTiffException) {
                throw ConversionFailedException("TIFF not readable", unsupported)
            }
            // Not premultiplied: the pixels go into the PNG exactly as decoded, translucent ones included.
            val bitmap = createBitmap(size.width, size.height).apply { isPremultiplied = false }
            try {
                TiffDecoder.decodeUpright(source) { x, y, width, height, pixels -> bitmap.setPixels(pixels, 0, width, x, y, width, height) }
            } catch (unsupported: UnsupportedTiffException) {
                throw ConversionFailedException("TIFF not readable", unsupported)
            }
            writePng(bitmap, output)
            bitmap.recycle()
            // The pixels are turned upright, since iCloud ignores a PNG's orientation; the copy says orientation 1.
            readExif(input)?.let { copyExif(it, output, ExifInterface.ORIENTATION_NORMAL) }
        }
        return UploadMediaFormat.PNG
    }

    private fun writePng(bitmap: Bitmap, output: File) {
        output.outputStream().use { stream ->
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, PNG_QUALITY, stream)) throw ConversionFailedException("PNG encoder refused")
        }
    }

    private fun readExif(input: File): ExifInterface? = runCatching { ExifInterface(input) }.getOrNull()
        ?.takeIf { exif -> EXIF_TAGS.any { exif.getAttribute(it) != null } }

    /** Copies the EXIF that matters into a JPEG or PNG [output], with [orientation]. A failure leaves the copy without it. */
    private fun copyExif(from: ExifInterface, output: File, orientation: Int) {
        runCatching {
            val to = ExifInterface(output)
            EXIF_TAGS.forEach { tag -> from.getAttribute(tag)?.let { to.setAttribute(tag, it) } }
            to.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            to.saveAttributes()
        }
    }

    /**
     * The EXIF block [HeifWriter.addExifData] takes ("Exif\0\0" and a TIFF structure), made by writing the tags into a
     * one-pixel JPEG and reading its APP1 segment back. Null when that fails.
     */
    private fun exifBlock(from: ExifInterface, orientation: Int, workspace: File): ByteArray? = runCatching {
        val carrier = File(workspace, "exif-carrier.jpg")
        carrier.outputStream().use { createBitmap(1, 1).compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        copyExif(from, carrier, orientation)
        exifSegment(carrier.readBytes()).also { carrier.delete() }
    }.getOrNull()

    /** Transcodes a video to H.264 and AAC in an MP4 with Media3 Transformer, which runs on the main thread's looper. */
    @OptIn(UnstableApi::class)
    private suspend fun transcode(input: File, output: File): UploadMediaFormat = withTimeoutOrNull(TRANSCODE_TIMEOUT_MILLIS) {
        transcodeOnMain(input, output)
    } ?: throw ConversionFailedException("Transcode did not finish in ${TRANSCODE_TIMEOUT_MILLIS / MILLIS_PER_MINUTE} minutes")

    /** Runs Transformer until it ends; cancelling the coroutine cancels it, on the main thread it runs on. */
    @OptIn(UnstableApi::class)
    private suspend fun transcodeOnMain(input: File, output: File): UploadMediaFormat = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (continuation.isActive) continuation.resume(UploadMediaFormat.MP4)
                    }

                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(ConversionFailedException("Transcode failed: ${exportException.errorCodeName}", exportException))
                        }
                    }
                })
                .build()
            transformer.start(MediaItem.fromUri(Uri.fromFile(input)), output.absolutePath)
            val main = Handler(Looper.getMainLooper())
            continuation.invokeOnCancellation { main.post { transformer.cancel() } }
        }
    }

    /**
     * An animated GIF as an H.264 MP4: each composited frame scaled to an even size the encoder takes, over black, at its
     * own presentation time, so the timing of the animation is kept. The last frame is repeated at the end so it is shown
     * for its whole delay.
     */
    private class GifVideoEncoder(private val input: File, private val output: File) {
        suspend fun encode(): UploadMediaFormat {
            val gif = readGif()
            val context = currentCoroutineContext()
            val (codecName, width, height) = encoderFor(gif.width, gif.height)
            val format = videoFormat(width, height)
            val codec = MediaCodec.createByCodecName(codecName)
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val frame = createBitmap(gif.width, gif.height)
            val scaled = createBitmap(width, height)
            val canvas = Canvas(scaled)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val target = Rect(0, 0, width, height)
            val pixels = IntArray(width * height)
            val state = EncoderOutput(codec, muxer, context)
            try {
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                var timeUs = 0L
                var lastFrameUs = 0L
                gif.decode { composited, delayMillis ->
                    context.ensureActive()
                    frame.setPixels(composited, 0, gif.width, 0, 0, gif.width, gif.height)
                    canvas.drawColor(Color.BLACK)
                    canvas.drawBitmap(frame, null, target, paint)
                    scaled.getPixels(pixels, 0, width, 0, 0, width, height)
                    queueFrame(codec, state, pixels, width, height, timeUs)
                    lastFrameUs = timeUs
                    timeUs += delayMillis * MICROS_PER_MILLI
                }
                // The last frame again just before the end, so the video lasts as long as the animation.
                val endUs = timeUs - MICROS_PER_MILLI
                if (endUs > lastFrameUs) queueFrame(codec, state, pixels, width, height, endUs)
                endOfStream(codec, state, endUs.coerceAtLeast(lastFrameUs))
                if (!state.started) throw ConversionFailedException("Encoder produced nothing")
            } finally {
                runCatching { codec.stop() }
                codec.release()
                if (state.started) runCatching { muxer.stop() }
                runCatching { muxer.release() }
                frame.recycle()
                scaled.recycle()
            }
            return UploadMediaFormat.MP4
        }

        /** The GIF, held whole while it decodes: its size and its canvas's size are checked before it is read. */
        private fun readGif(): GifDecoder {
            if (input.length() > GifDecoder.MAX_FILE_BYTES) throw TooLargeToConvertException("GIF of ${input.length()} bytes")
            return try {
                GifDecoder.checkSize(input.inputStream().use { it.readUpTo(GifDecoder.HEADER_BYTES) })
                GifDecoder(input.readBytes())
            } catch (unsupported: UnsupportedGifException) {
                throw ConversionFailedException("GIF not readable", unsupported)
            }
        }

        /** An AVC encoder and the even size it takes for a [width] x [height] animation: at most 1920 on its long side. */
        private fun encoderFor(width: Int, height: Int): Triple<String, Int, Int> {
            val longest = MAX_VIDEO_SIDE.toDouble() / maxOf(width, height)
            val down = minOf(1.0, longest)
            // Tiny animations are scaled up a little: hardware encoders often refuse very small frames.
            val scale = if (minOf(width, height) * down < MIN_VIDEO_SIDE) minOf(MIN_VIDEO_SIDE.toDouble() / minOf(width, height), longest) else down
            val even = { value: Double -> (value.toInt() / 2 * 2).coerceAtLeast(2) }
            val sizes = listOf(even(width * scale) to even(height * scale)).let { first ->
                first + first.map { (w, h) -> align(w) to align(h) }
            }
            val codecs = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) } }
            for ((w, h) in sizes) {
                val codec = codecs.firstOrNull { info ->
                    val capabilities = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    capabilities.videoCapabilities?.isSizeSupported(w, h) == true &&
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible in capabilities.colorFormats
                }
                if (codec != null) return Triple(codec.name, w, h)
            }
            throw ConversionFailedException("No H.264 encoder for ${width}x$height")
        }

        private fun align(value: Int) = (value + ALIGNMENT - 1) / ALIGNMENT * ALIGNMENT

        private fun videoFormat(width: Int, height: Int) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, (width.toLong() * height * BITS_PER_PIXEL_SECOND).coerceIn(MIN_BIT_RATE, MAX_BIT_RATE).toInt())
            setInteger(MediaFormat.KEY_FRAME_RATE, NOMINAL_FRAME_RATE)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            // What [Yuv] writes: BT.601, limited range, SDR. Without these a player may guess BT.709 and shift colours.
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_PAL)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }

        private class EncoderOutput(val codec: MediaCodec, val muxer: MediaMuxer, val context: CoroutineContext) {
            var started = false
            var track = -1
            private val info = MediaCodec.BufferInfo()

            /** Fails a wait on the encoder that went on past [STALL_NANOS], and stops at once when the run is cancelled. */
            fun deadline(): () -> Unit {
                val until = System.nanoTime() + STALL_NANOS
                return {
                    context.ensureActive()
                    if (System.nanoTime() > until) throw ConversionFailedException("The encoder stopped responding")
                }
            }

            /** Writes what the encoder has ready; with [untilEnd], waits for its end of stream. */
            fun drain(untilEnd: Boolean) {
                val check = deadline()
                while (true) {
                    check()
                    val index = codec.dequeueOutputBuffer(info, if (untilEnd) TIMEOUT_US else 0)
                    when {
                        index == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEnd) return
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            track = muxer.addTrack(codec.outputFormat)
                            muxer.start()
                            started = true
                        }
                        index >= 0 -> {
                            val buffer = requireNotNull(codec.getOutputBuffer(index))
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                            if (info.size > 0 && started) {
                                buffer.position(info.offset).limit(info.offset + info.size)
                                muxer.writeSampleData(track, buffer, info)
                            }
                            codec.releaseOutputBuffer(index, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                        }
                    }
                }
            }
        }

        private fun inputIndex(codec: MediaCodec, state: EncoderOutput): Int {
            val check = state.deadline()
            while (true) {
                check()
                val index = codec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) return index
                state.drain(untilEnd = false)
            }
        }

        private fun queueFrame(codec: MediaCodec, state: EncoderOutput, argb: IntArray, width: Int, height: Int, timeUs: Long) {
            val index = inputIndex(codec, state)
            val image = requireNotNull(codec.getInputImage(index)) { "Encoder has no input image" }
            Yuv.write(image, argb, width, height)
            codec.queueInputBuffer(index, 0, width * height * YUV_BYTES_NUMERATOR / YUV_BYTES_DENOMINATOR, timeUs, 0)
            state.drain(untilEnd = false)
        }

        private fun endOfStream(codec: MediaCodec, state: EncoderOutput, timeUs: Long) {
            val index = inputIndex(codec, state)
            codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            state.drain(untilEnd = true)
        }
    }

    /** ARGB to the encoder's YUV 4:2:0 planes, BT.601 limited range, whatever their strides. */
    @Suppress("MagicNumber") // The BT.601 coefficients and offsets, as the standard gives them.
    private object Yuv {
        fun write(image: android.media.Image, argb: IntArray, width: Int, height: Int) {
            val (yPlane, uPlane, vPlane) = image.planes
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val pixel = argb[y * width + x]
                    val r = (pixel shr 16) and 0xff
                    val g = (pixel shr 8) and 0xff
                    val b = pixel and 0xff
                    yPlane.buffer.put(y * yPlane.rowStride + x * yPlane.pixelStride, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                    if (y % 2 == 0 && x % 2 == 0) {
                        val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                        val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                        uPlane.buffer.put((y / 2) * uPlane.rowStride + (x / 2) * uPlane.pixelStride, u.toByte())
                        vPlane.buffer.put((y / 2) * vPlane.rowStride + (x / 2) * vPlane.pixelStride, v.toByte())
                    }
                }
            }
        }
    }

    private companion object {
        const val HEIC_QUALITY = 95
        const val JPEG_QUALITY = 95
        const val PNG_QUALITY = 100
        const val HEIC_TIMEOUT_MILLIS = 60_000L
        const val MAX_VIDEO_SIDE = 1920
        const val MIN_VIDEO_SIDE = 144
        const val ALIGNMENT = 16
        const val NOMINAL_FRAME_RATE = 30
        const val BITS_PER_PIXEL_SECOND = 4L
        const val MIN_BIT_RATE = 1_000_000L
        const val MAX_BIT_RATE = 16_000_000L
        const val TIMEOUT_US = 10_000L

        /** How long the encoder may take to give a buffer back before the conversion is given up. */
        const val STALL_NANOS = 10_000_000_000L

        /** A transcode that has not finished by then is stuck, or longer than any run should spend on one file. */
        const val TRANSCODE_TIMEOUT_MILLIS = 30 * 60_000L
        const val MILLIS_PER_MINUTE = 60_000L
        const val MICROS_PER_MILLI = 1_000L
        const val YUV_BYTES_NUMERATOR = 3
        const val YUV_BYTES_DENOMINATOR = 2

        /** What is copied from the original's EXIF: when and where it was taken, and with what. */
        val EXIF_TAGS = listOf(
            ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME, ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_SUBSEC_TIME, ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_SUBSEC_TIME_DIGITIZED,
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_LENS_MAKE, ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_FLASH, ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_IMAGE_DESCRIPTION, ExifInterface.TAG_ARTIST, ExifInterface.TAG_COPYRIGHT,
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
            ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
            ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_IMG_DIRECTION,
            ExifInterface.TAG_GPS_IMG_DIRECTION_REF, ExifInterface.TAG_GPS_SPEED, ExifInterface.TAG_GPS_SPEED_REF,
        )
    }
}

/** The EXIF payload of a JPEG's APP1 segment ("Exif\0\0" and the TIFF structure), or null when it has none. */
internal fun exifSegment(jpeg: ByteArray): ByteArray? {
    fun u8(at: Int) = jpeg[at].toInt() and BYTE_MASK
    var at = JPEG_FIRST_SEGMENT
    while (at + SEGMENT_HEADER <= jpeg.size && u8(at) == MARKER_PREFIX) {
        val marker = u8(at + 1)
        val length = (u8(at + 2) shl Byte.SIZE_BITS) or u8(at + SEGMENT_HEADER - 1)
        if (marker == START_OF_SCAN || length < 2) return null
        val start = at + SEGMENT_HEADER
        val end = at + 2 + length
        val exif = end <= jpeg.size && end - start >= EXIF_HEADER.length &&
            String(jpeg, start, EXIF_HEADER.length, Charsets.ISO_8859_1) == EXIF_HEADER
        if (marker == APP1 && exif) return jpeg.copyOfRange(start, end)
        at = end
    }
    return null
}

private const val BYTE_MASK = 0xff
private const val JPEG_FIRST_SEGMENT = 2
private const val SEGMENT_HEADER = 4
private const val MARKER_PREFIX = 0xff
private const val START_OF_SCAN = 0xDA
private const val APP1 = 0xE1
private const val EXIF_HEADER = "Exif\u0000\u0000"
