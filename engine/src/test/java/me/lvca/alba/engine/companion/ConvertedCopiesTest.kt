package me.lvca.alba.engine.companion

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.cache.InsufficientStorageException
import me.lvca.alba.engine.cache.StorageWriteGuard
import me.lvca.alba.engine.cache.UploadStagingStore
import me.lvca.alba.engine.convert.ConversionFailedException
import me.lvca.alba.engine.convert.ConvertibleFormat
import me.lvca.alba.engine.convert.FormatFixtures
import me.lvca.alba.engine.convert.MediaConverter
import me.lvca.alba.engine.database.TransferState
import me.lvca.alba.engine.model.AutomaticBackupPolicy
import me.lvca.alba.engine.model.BackupSettings
import me.lvca.alba.engine.model.CloudLibraryIndex
import me.lvca.alba.engine.model.ConversionGroupKind
import me.lvca.alba.engine.model.ConversionSummary
import me.lvca.alba.engine.model.LARGE_ITEM_BYTES
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.engine.model.UnsupportedFilesMode
import me.lvca.alba.engine.model.WakeReason
import me.lvca.alba.engine.source.DeviceMediaRecord
import me.lvca.alba.engine.source.UploadMediaFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

/**
 * Files iCloud refuses back up as converted copies: under "Convert" as backup finds them, under "Ask" only the groups the
 * user picks, under "Keep on phone" never. The original stays on the phone, its copy keeps its item and capture time, a
 * copy that may be in iCloud is never made again, and Free up space never offers an original whose copy is a conversion.
 */
class ConvertedCopiesTest : BackupHarness() {
    private var settings = BackupSettings()
    private val converter = FakeConverter()
    private val library = TestLibrary(icloud)

    /** Only the healing test reads a synced library; elsewhere items upload without looking first. */
    private var withLibrary = false

    init {
        policy = object : AutomaticBackupPolicy {
            override fun isUnmetered() = true
            override fun settings() = settings
        }
    }

    /** The phone's free space, as staging and conversions read it. */
    private var free = Long.MAX_VALUE / 4
    private var largeItemBytes = LARGE_ITEM_BYTES

    override fun companion() = companion(
        converter = converter, cloudLibrary = if (withLibrary) library else CloudLibraryIndex.NONE, largeItemBytes = largeItemBytes,
    )

    @Before
    fun freeSpace() {
        staging = UploadStagingStore(context, availableBytes = { free })
    }

    @Test
    fun askAndKeepOnPhoneLeaveRefusedFilesSkippedUntilTheUserPicksGroups() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.KEEP_ON_PHONE)
        val scan = refused(1, "scan.tif", FormatFixtures.scan())
        val raw = refused(2, "IMG_2.dng", FormatFixtures.dng())
        val party = refused(3, "party.gif", FormatFixtures.gif(1, 1, listOf(intArrayOf(1), intArrayOf(2))))
        val nef = refused(4, "DSC_4.nef", FormatFixtures.nef())
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("Keep on phone converts nothing", 0, converter.conversions)

        assertEquals(
            "Grouped by what the bytes hold; RAW other than DNG can't be converted",
            ConversionSummary(mapOf(ConversionGroupKind.STILL_IMAGES to 1, ConversionGroupKind.RAW_DNG to 1, ConversionGroupKind.ANIMATED_GIF to 1), 1),
            photos.backup.conversionSummary(),
        )
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.ASK)
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("Ask converts nothing on its own", 0, converter.conversions)

        assertEquals(2, photos.backup.convertSkipped(setOf(ConversionGroupKind.RAW_DNG, ConversionGroupKind.STILL_IMAGES)))
        assertEquals(TransferViewState.WAITING, rows().getValue(scan.id).state)
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }

        val rows = rows()
        assertEquals(2, converter.conversions)
        assertEquals(TransferViewState.VERIFIED, rows.getValue(scan.id).state)
        assertEquals(TransferViewState.VERIFIED, rows.getValue(raw.id).state)
        assertEquals(setOf("scan.jpg", "IMG_2.jpg"), icloud.uploadedNames.toSet())
        assertEquals("A group left off stays skipped", TransferViewState.UNSUPPORTED, rows.getValue(party.id).state)
        assertEquals(TransferViewState.UNSUPPORTED, rows.getValue(nef.id).state)
        assertArrayEquals("The original is never changed", FormatFixtures.scan(), phone.bytes.getValue(scan.contentUri))
    }

    @Test
    fun convertModeConvertsAsBackupFindsFilesAndTheCopyKeepsItsOriginalsItemAndDate() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.CONVERT)
        val scan = refused(1, "scan.tif", FormatFixtures.scan(), capturedAt = CAPTURED_AT)
        val broken = refused(2, "broken.bmp", FormatFixtures.bmp())
        val nef = refused(3, "DSC_3.nef", FormatFixtures.nef())
        converter.failOn = ConvertibleFormat.BMP
        val photos = enrolled()

        repeat(3) { photos.wake(WakeReason.USER_REQUESTED) }

        val rows = rows()
        val copy = rows.getValue(scan.id)
        assertEquals("The copy is the phone item's backup", TransferViewState.VERIFIED, copy.state)
        assertEquals("scan.jpg", copy.displayName)
        assertEquals("iCloud gets the original's capture time, not the conversion's", Triple("scan.jpg", CAPTURED_AT, null),
            icloud.preparedDates.single())
        assertEquals("A failed conversion is a clear, permanent reason", StoredMessage.COULD_NOT_CONVERT_THIS_FILE.code, rows.getValue(broken.id).message)
        assertEquals(TransferViewState.UNSUPPORTED, rows.getValue(broken.id).state)
        assertEquals(StoredMessage.THIS_FORMAT_CANNOT_BE_CONVERTED.code, rows.getValue(nef.id).message)
        assertEquals("Each file is converted once", 2, converter.conversions)
        assertEquals(ConversionSummary(emptyMap(), unconvertible = 2), photos.backup.conversionSummary())
    }

    @Test
    fun freeUpSpaceNeverOffersAnOriginalWhoseICloudCopyIsAConversion() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.CONVERT)
        val scan = refused(1, "scan.tif", FormatFixtures.scan())
        val camera = phone.add(2)
        val photos = enrolled()
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals(listOf("RECEIPT", "RECEIPT"), proofMethods())
        listOf(scan, camera).forEach { database.catalogDao().upsertItems(listOf(deviceRow(it))) }

        assertEquals(listOf(camera.id), photos.backup.freeUpSpaceCandidates().mediaIds)
        val proposal = photos.prepareTrash(setOf(scan.id), allowPartial = true)

        assertTrue(proposal.eligibleMediaIds.isEmpty())
        assertEquals(StoredMessage.ICLOUD_HAS_A_CONVERTED_COPY_THE_ORIGINAL_STAYS.code, proposal.refusals[scan.id])
        assertEquals("Not even downloaded: the bytes could never match", 0, icloud.downloads)
        assertEquals("Its proof stands: the copy is backed up", 0, count("SELECT COUNT(*) FROM verification_proofs WHERE invalidatedAtEpochMillis IS NOT NULL"))
    }

    @Test
    fun aConvertedCopyThatMayHaveReachedICloudIsNeverConvertedAgainAndIsResentAsTheSameBytes() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.CONVERT)
        refused(1, "scan.tif", FormatFixtures.scan())
        withLibrary = true
        icloud.feedLags = true
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        clock += RECONCILIATION_DEADLINE_MILLIS
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferState.NOT_OBSERVED, state())

        assertEquals("Nothing is queued for conversion again", 0, photos.backup.convertSkipped(ConversionGroupKind.entries.toSet()))
        repeat(3) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals(1, converter.conversions)
        assertEquals("Its staged copy is kept while it may be in iCloud", 1,
            count("SELECT COUNT(*) FROM staged_sources WHERE originalAcquisition = 'CONVERTED' AND releasedAtEpochMillis IS NULL"))
        val retried = runCatching { photos.backup.retryTransfer(rows().values.single().id) }
        assertTrue("An uncertain copy is never retried", retried.isFailure)

        // No copy ever appeared: after the healing window it is sent again, as the same staged bytes.
        icloud.registered.clear()
        icloud.feedLags = false
        val since = clock
        while (clock < since + HealSchedule.WINDOW_MILLIS + DAY) {
            clock += DAY
            library.refreshedAt = clock++
            photos.wake(WakeReason.USER_REQUESTED)
        }

        assertEquals(TransferState.VERIFIED, state())
        assertEquals(2, icloud.registrations)
        assertEquals(1, converter.conversions)
        val sent = icloud.sentBytes.values.toList()
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0], sent[1])
    }

    @Test
    fun aConversionARunCannotFinishNeitherHoldsUpTheNextFileNorIsTriedForever() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.CONVERT)
        val party = refused(1, "party.gif", FormatFixtures.gif(1, 1, listOf(intArrayOf(1), intArrayOf(2))))
        converter.cancelOn = ConvertibleFormat.GIF_ANIMATED
        val photos = enrolled()
        repeat(3) { if (converter.tries(ConvertibleFormat.GIF_ANIMATED) == 0) runCatching { photos.wake(WakeReason.USER_REQUESTED) } }
        assertEquals("The run was stopped mid-conversion", 1, converter.tries(ConvertibleFormat.GIF_ANIMATED))

        val scan = refused(2, "scan.tif", FormatFixtures.scan())
        runCatching { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals("A file not tried yet goes before the one a run could not finish", 1, converter.tries(ConvertibleFormat.TIFF))
        assertEquals(1, converter.tries(ConvertibleFormat.GIF_ANIMATED))

        repeat(6) { runCatching { photos.wake(WakeReason.USER_REQUESTED) } }
        val rows = rows()
        assertEquals(TransferViewState.VERIFIED, rows.getValue(scan.id).state)
        assertEquals("Each stopped try counts: three, then it stays on the phone", 3, converter.tries(ConvertibleFormat.GIF_ANIMATED))
        assertEquals(StoredMessage.COULD_NOT_CONVERT_THIS_FILE.code, rows.getValue(party.id).message)
    }

    @Test
    fun aFileTooLargeForABackgroundRunWaitsForALongRunOnAnUnmeteredNetwork() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.CONVERT)
        val scan = refused(1, "scan.tif", FormatFixtures.scan())
        largeItemBytes = FormatFixtures.scan().size - 1L
        val photos = enrolled()

        repeat(2) { photos.wake(WakeReason.BACKGROUND) }
        assertEquals(0, converter.conversions)
        assertEquals("It waits, and counts toward a foreground run", TransferViewState.WAITING, rows().getValue(scan.id).state)

        photos.wake(WakeReason.LONG_RUNNING)
        assertEquals(1, converter.conversions)
    }

    @Test
    fun aFileAlbaCannotConvertIsNeverCopiedAndALowPhonePausesBeforeCopying() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.CONVERT)
        free = StorageWriteGuard.RESERVE_BYTES
        val nef = refused(1, "DSC_1.nef", FormatFixtures.nef())
        val photos = enrolled()
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals("Told from its first bytes, with no room for a copy", StoredMessage.THIS_FORMAT_CANNOT_BE_CONVERTED.code, rows().getValue(nef.id).message)

        val scan = refused(2, "scan.tif", FormatFixtures.scan())
        val paused = runCatching { repeat(2) { photos.wake(WakeReason.USER_REQUESTED) } }.exceptionOrNull()
        assertTrue("A full phone is a pause, as for staging: $paused", paused is InsufficientStorageException)
        assertEquals(0, converter.conversions)
        assertEquals("A pause is not a try", 0, count("SELECT COUNT(*) FROM discovery_failures"))

        free = Long.MAX_VALUE / 4
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals(TransferViewState.VERIFIED, rows().getValue(scan.id).state)
    }

    @Test
    fun anEncoderThatFailsOnAFullPhonePausesInsteadOfGivingUpOnTheFile() = runBlocking {
        settings = settings.copy(unsupportedFiles = UnsupportedFilesMode.CONVERT)
        val scan = refused(1, "scan.tif", FormatFixtures.scan())
        converter.onConvert = {
            converter.onConvert = {}
            free = StorageWriteGuard.RESERVE_BYTES - 1
            // How a codec reports a full disk: its own failure, caused by the write that ran out of space.
            throw ConversionFailedException("PNG encoder refused", IOException("ENOSPC"))
        }
        val photos = enrolled()

        val paused = runCatching { repeat(2) { photos.wake(WakeReason.USER_REQUESTED) } }.exceptionOrNull()
        assertTrue("$paused", paused is InsufficientStorageException)
        assertEquals(TransferViewState.UNSUPPORTED, rows().getValue(scan.id).state)
        assertTrue(rows().getValue(scan.id).message != StoredMessage.COULD_NOT_CONVERT_THIS_FILE.code)
        assertEquals("A pause is not a try", 0, count("SELECT COUNT(*) FROM discovery_failures"))

        free = Long.MAX_VALUE / 4
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals(TransferViewState.VERIFIED, rows().getValue(scan.id).state)
        assertEquals(2, converter.conversions)
    }

    private suspend fun rows(): Map<String, TransferView> = companion().observeTransfers().first().associateBy { requireNotNull(it.mediaId) }

    private fun refused(id: Long, name: String, content: ByteArray, capturedAt: Long = 1_000L + id): DeviceMediaRecord =
        phone.record(id, name, content, capturedAt, mimeType = MIME_TYPES.getValue(name.substringAfterLast('.'))).also { phone.items += it }

    /** Converts every format with a group into a JPEG whose bytes differ on every call, as real encoders' output does. */
    private class FakeConverter : MediaConverter {
        var conversions = 0
        var failOn: ConvertibleFormat? = null

        /** A format whose conversion the run is stopped in, as a budget running out stops it. */
        var cancelOn: ConvertibleFormat? = null
        var onConvert: () -> Unit = {}
        private val tried = mutableListOf<ConvertibleFormat>()

        fun tries(format: ConvertibleFormat) = tried.count { it == format }

        override fun canConvert(format: ConvertibleFormat) = format.group != null

        override suspend fun convert(format: ConvertibleFormat, input: File, output: File, workspace: File): UploadMediaFormat {
            conversions += 1
            tried += format
            if (format == cancelOn) throw CancellationException("The run's time is up")
            onConvert()
            if (format == failOn) throw ConversionFailedException("broken")
            output.writeBytes(TestPhone.jpeg(ENCODER_SEED + conversions, size = 12))
            return UploadMediaFormat.JPEG
        }
    }

    private companion object {
        const val CAPTURED_AT = 1_650_000_000_000L
        const val ENCODER_SEED = 900L
        val MIME_TYPES = mapOf("tif" to "image/tiff", "dng" to "image/x-adobe-dng", "gif" to "image/gif", "nef" to "image/x-nikon-nef",
            "bmp" to "image/bmp")
    }
}
