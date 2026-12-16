package me.lvca.alba.engine.convert

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.source.UploadMediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/**
 * The codec paths of converted copies, on the phone's own decoders and encoders: each copy is a format iCloud takes, the
 * video copies are H.264 (and AAC) with the animation's timing, and a photo keeps its EXIF. Tiny fixtures only.
 */
class AndroidMediaConverterTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val converter by lazy { AndroidMediaConverter(context) }
    private val workspace by lazy { File(context.cacheDir, "convert-test").apply { deleteRecursively(); mkdirs() } }

    private fun asset(name: String): File = File(workspace, name).apply {
        InstrumentationRegistry.getInstrumentation().context.assets.open("upload-formats/$name").use { input -> outputStream().use(input::copyTo) }
    }

    private fun convert(format: ConvertibleFormat, input: File): Pair<UploadMediaFormat, File> = runBlocking {
        val output = File(workspace, "out-${input.name}")
        val target = converter.convert(format, input, output, workspace)
        assertEquals("The copy is what it says it is", target, UploadMediaFormat.detect(output.readBytes().copyOf(4096)))
        target to output
    }

    private fun tracks(file: File): List<MediaFormat> {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            (0 until extractor.trackCount).map(extractor::getTrackFormat)
        } finally {
            extractor.release()
        }
    }

    @Test fun anAnimatedGifBecomesAnH264Mp4ThatLastsAsLongAsTheAnimation() {
        val gif = asset("animated.gif")
        var expectedMillis = 0L
        GifDecoder(gif.readBytes()).decode { _, delay -> expectedMillis += delay }

        val (target, mp4) = convert(ConvertibleFormat.GIF_ANIMATED, gif)

        assertEquals(UploadMediaFormat.MP4, target)
        val video = tracks(mp4).single()
        assertEquals(MediaFormat.MIMETYPE_VIDEO_AVC, video.getString(MediaFormat.KEY_MIME))
        assertEquals(0, video.getInteger(MediaFormat.KEY_WIDTH) % 2)
        assertEquals(0, video.getInteger(MediaFormat.KEY_HEIGHT) % 2)
        val durationMillis = video.getLong(MediaFormat.KEY_DURATION) / 1_000
        assertTrue("$durationMillis ms for a $expectedMillis ms animation", abs(durationMillis - expectedMillis) <= 150)
    }

    @Test fun aWebmBecomesAnH264AndAacMp4() {
        val (target, mp4) = convert(ConvertibleFormat.WEBM, asset("vp8-opus.webm"))

        assertEquals(UploadMediaFormat.MP4, target)
        val mimes = tracks(mp4).map { it.getString(MediaFormat.KEY_MIME) }.toSet()
        assertEquals(setOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_AUDIO_AAC), mimes)
    }

    @Test fun aTiffBecomesALosslessPng() {
        val (target, png) = convert(ConvertibleFormat.TIFF, asset("tiny.tiff"))

        assertEquals(UploadMediaFormat.PNG, target)
        val bitmap = requireNotNull(BitmapFactory.decodeFile(png.absolutePath))
        assertEquals(64 to 48, bitmap.width to bitmap.height)
    }

    @Test fun aPhotoBecomesHeicOrAJpegAndKeepsItsCaptureTimeAndPlace() {
        // The HEIC path decodes with ImageDecoder, as it does a DNG or an AVIF; a JPEG stands in as the input.
        val input = asset("jpeg.jpg")
        ExifInterface(input).apply {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2024:05:01 10:10:10")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+02:00")
            setLatLong(45.4642, 9.19)
            saveAttributes()
        }

        val (target, copy) = convert(ConvertibleFormat.DNG, input)

        assertTrue(target == UploadMediaFormat.HEIC || target == UploadMediaFormat.JPEG)
        val exif = ExifInterface(copy)
        assertEquals("2024:05:01 10:10:10", exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        assertEquals("+02:00", exif.getAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL))
        assertEquals(45.4642, requireNotNull(exif.latLong)[0], 0.001)
        assertEquals(ExifInterface.ORIENTATION_NORMAL, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 0))
        assertTrue(requireNotNull(BitmapFactory.decodeFile(copy.absolutePath)).width > 0)
    }
}
