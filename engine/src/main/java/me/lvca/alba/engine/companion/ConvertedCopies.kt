package me.lvca.alba.engine.companion

import kotlinx.coroutines.currentCoroutineContext
import me.lvca.alba.engine.cache.InsufficientStorageException
import me.lvca.alba.engine.cache.StorageWriteGuard
import me.lvca.alba.engine.cache.UploadStagingStore
import me.lvca.alba.engine.convert.ConversionFailedException
import me.lvca.alba.engine.convert.ConvertibleFormat
import me.lvca.alba.engine.convert.MediaConverter
import me.lvca.alba.engine.convert.TooLargeToConvertException
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.database.BackupEnrollmentEntity
import me.lvca.alba.engine.database.DiscoveryFailureEntity
import me.lvca.alba.engine.database.StagedSourceEntity
import me.lvca.alba.engine.database.TransferEntity
import me.lvca.alba.engine.model.AccountBinding
import me.lvca.alba.engine.model.BackupAttribute
import me.lvca.alba.engine.model.BackupDiagnostics
import me.lvca.alba.engine.model.BackupPhase
import me.lvca.alba.engine.model.BackupTelemetry
import me.lvca.alba.engine.model.ConversionGroupKind
import me.lvca.alba.engine.model.ConversionSummary
import me.lvca.alba.engine.model.PhotoCompanionException
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.UnsupportedFilesMode
import me.lvca.alba.engine.source.CaptureTimes
import me.lvca.alba.engine.source.ExactOriginalSource
import me.lvca.alba.engine.source.UnsupportedUploadException
import java.io.File
import kotlin.coroutines.cancellation.CancellationException

/** How a converted copy is recorded as acquired; Free up space never offers its phone item. */
internal const val ACQUISITION_CONVERTED = "CONVERTED"

/** Whether [this] staged a converted copy of its phone item rather than the item's own bytes. */
internal val StagedSourceEntity.isConverted: Boolean get() = originalAcquisition == ACQUISITION_CONVERTED

/**
 * The lineage of a phone item's converted copies. An uncertain upload suppresses its lineage, so while one converted copy
 * may be in iCloud no other copy of the same item is made: an encoder never writes the same bytes twice.
 */
internal fun convertedLineage(original: String): String = CONVERTED_LINEAGE + original.removePrefix(CONVERTED_LINEAGE)

private const val CONVERTED_LINEAGE = "converted:"

/**
 * Converted copies of files iCloud refuses. A refused file is skipped at discovery as before; this then makes a copy iCloud
 * takes, one file at a time inside the backup run, and queues it in the skipped row's place:
 *
 * - under "Convert", every skipped file of a format Alba can convert;
 * - under "Ask" (and "Keep on phone"), only the files the user chose in the prompt ([queue]).
 *
 * The original is only read: copied into a private workspace, converted there, and the copy staged once as a private
 * original, which uploads and is verified by Apple's receipt like any other. A file Alba cannot convert keeps its row
 * with that reason; a conversion that fails ends with "Couldn't convert this file" without holding up the queue; a full
 * phone is a pause, as for staging.
 */
internal class ConvertedCopies(
    database: AlbaDatabase,
    private val originals: ExactOriginalSource,
    private val staging: UploadStagingStore,
    private val converter: MediaConverter,
    private val authority: AutomaticBackupAuthority,
    private val intake: TransferIntake,
    private val now: () -> Long,
    private val diagnostics: BackupDiagnostics = BackupDiagnostics.None,
) {
    private val transferDao = database.transferDao()
    private val localAssetDao = database.localAssetDao()

    /** The skipped files Alba could convert, by group, and how many it cannot; each is read to tell its format. */
    suspend fun summary(binding: AccountBinding): ConversionSummary {
        val counts = mutableMapOf<ConversionGroupKind, Int>()
        var unconvertible = transferDao.findSkippedWith(binding.accountId, NOT_CONVERTIBLE).size
        transferDao.findSkippedWith(binding.accountId, CONVERTIBLE_SKIPS).forEach { row ->
            val group = groupOf(row)
            if (group == null) unconvertible += 1 else counts[group] = (counts[group] ?: 0) + 1
        }
        return ConversionSummary(counts, unconvertible)
    }

    /** Queues a converted copy of each skipped file in [groups]; returns how many. */
    suspend fun queue(binding: AccountBinding, groups: Set<ConversionGroupKind>): Int {
        if (groups.isEmpty()) return 0
        return transferDao.findSkippedWith(binding.accountId, CONVERTIBLE_SKIPS).count { row ->
            groupOf(row) in groups && transferDao.queueConversion(row.transferId, now(), StoredMessage.WAITING_TO_CONVERT.code) == 1
        }
    }

    /** The group [row]'s file converts in, from its bytes; null when it cannot be converted on this phone or read. */
    private suspend fun groupOf(row: TransferEntity): ConversionGroupKind? {
        val source = transferDao.findStagedSource(row.stagedSourceId) ?: return null
        val format = runSuspendCatching { originals.openMediaStoreBytes(source.contentUri)?.use(ConvertibleFormat::classify) }
            .getOrNull() ?: return null
        return format.group?.takeIf { converter.canConvert(format) }
    }

    /**
     * Converts at most one file and queues its copy: those the user asked for first, then, under "Convert", any skipped
     * file. Files tried fewer times go first, so one a run could not finish never holds up the rest. A file over
     * [maxInputBytes], or a video over a quarter of it, is queued to wait for a run that can finish it, which a foreground
     * run on an unmetered network is. Returns 1 when it queued a copy.
     */
    suspend fun convertNext(binding: AccountBinding, enrollment: BackupEnrollmentEntity, maxInputBytes: Long): Int {
        val attempts = transferDao.findDiscoveryFailures(binding.accountId).associate { it.mediaId to it.failures }
        val seen = mutableSetOf<String>()
        // Smallest size class first (any file fits, then photos fit, then files left to sort), each by tries then age.
        val sizes = listOf(maxInputBytes / BACKGROUND_VIDEO_SHARE to true, maxInputBytes to true, Long.MAX_VALUE to false)
        val candidates = sizes.flatMap { (limit, withAsked) ->
            candidates(binding, limit, withAsked).filter { seen.add(it.transferId) }.sortedBy { attempts[it.mediaId] ?: 0 }
        }
        return if (candidates.take(MAX_LOOKS_PER_PASS).any { convertOne(binding, enrollment, it, maxInputBytes) }) 1 else 0
    }

    /**
     * Whether a file is waiting that a run with [maxInputBytes] converts whatever its format. Each such file converts,
     * gets a reason or uses up a try when looked at, so asking for another pass for it always moves the queue.
     */
    suspend fun hasConvertible(binding: AccountBinding, maxInputBytes: Long): Boolean {
        val limit = maxInputBytes / BACKGROUND_VIDEO_SHARE
        return transferDao.countSkippedWith(binding.accountId, listOf(StoredMessage.WAITING_TO_CONVERT.code), limit) > 0 ||
            (convertsAutomatically() && transferDao.countSkippedWith(binding.accountId, CONVERTIBLE_SKIPS, limit) > 0)
    }

    /**
     * Files asked for ([withAsked]: one this run cannot finish is not looked at again until a run can), and under
     * "Convert" any skipped file, of [maxBytes] at most, oldest first.
     */
    private suspend fun candidates(binding: AccountBinding, maxBytes: Long, withAsked: Boolean): List<TransferEntity> {
        val asked = if (!withAsked) emptyList() else {
            transferDao.findSkippedWith(binding.accountId, listOf(StoredMessage.WAITING_TO_CONVERT.code), maxBytes)
        }
        val automatic = if (convertsAutomatically()) transferDao.findSkippedWith(binding.accountId, CONVERTIBLE_SKIPS, maxBytes) else emptyList()
        return asked + automatic
    }

    private fun convertsAutomatically() = authority.settings.unsupportedFiles == UnsupportedFilesMode.CONVERT

    /** Converts [row]'s file and queues the copy in its place; false when it did not, with the row saying why. */
    // Every failure is sorted by [failed]; each early return is a reason not to start, each throw one [failed] sorts.
    @Suppress("TooGenericExceptionCaught", "ReturnCount", "ThrowsCount")
    private suspend fun convertOne(binding: AccountBinding, enrollment: BackupEnrollmentEntity, row: TransferEntity, maxInputBytes: Long): Boolean {
        val source = transferDao.findStagedSource(row.stagedSourceId) ?: return false
        val mediaId = row.mediaId ?: return false
        // While an earlier copy of this item may be in iCloud, no other copy is made: it would not be the same bytes.
        if (transferDao.countActiveSuppressions(binding.accountId, convertedLineage(source.lineageKey), "") > 0) {
            transferDao.updateSkipReason(row.transferId, StoredMessage.A_PREVIOUS_UPLOAD_OF_THESE_BYTES_IS_UNRESOLVED_AND_WILL_NOT_BE_REPEATED.code, now())
            return false
        }
        val tried = transferDao.findDiscoveryFailure(binding.accountId, mediaId)
        val workspace = staging.conversionWorkspace()
        return try {
            // The format is told from the file's first bytes, so a file Alba cannot convert is never copied.
            val format = originals.openMediaStoreBytes(source.contentUri)?.use(ConvertibleFormat::classify)
                ?: throw IllegalStateException(StoredMessage.THIS_FILE_IS_NO_LONGER_ON_THE_PHONE.code)
            if (format.group == null || !converter.canConvert(format)) {
                transferDao.updateSkipReason(row.transferId, StoredMessage.THIS_FORMAT_CANNOT_BE_CONVERTED.code, now())
                return false
            }
            if (source.byteCount > if (format.isVideo) maxInputBytes / BACKGROUND_VIDEO_SHARE else maxInputBytes) {
                // Too long for this run to finish: it waits, as a large upload does, and counts toward a foreground run.
                if (row.message != StoredMessage.WAITING_TO_CONVERT.code) {
                    transferDao.queueConversion(row.transferId, now(), StoredMessage.WAITING_TO_CONVERT.code)
                }
                return false
            }
            // Room for the original's copy, the converted copy and its staged twin, beyond the reserve; else a pause.
            val needed = source.byteCount + 2 * estimatedOutputBytes(format, source.byteCount)
            if (staging.freeBytes() - needed < StorageWriteGuard.RESERVE_BYTES) throw InsufficientStorageException()
            // Counted before it starts: a run stopped mid-conversion still counts as a try, so no file is copied forever.
            val failures = (tried?.failures ?: 0) + 1
            if (failures > MAX_FAILURES) throw ConversionFailedException("Tried $MAX_FAILURES times")
            transferDao.upsertDiscoveryFailure(DiscoveryFailureEntity(binding.accountId, mediaId, failures, CONVERSION_STARTED, now()))
            val original = File(workspace, "original")
            val revision = readOriginal(source, original)
            val converted = File(workspace, "converted")
            val target = convertTraced(format, original, converted, workspace)
            val captureTime = CaptureTimes.read(
                original, if (format.isVideo && format != ConvertibleFormat.GIF_ANIMATED) "video/*" else "image/*",
                localAssetDao.findCapturedAt(mediaId), source.lastModifiedAtEpochMillis,
            )
            intake.queueConverted(binding, enrollment, row, source, revision, converted, target, captureTime)
            transferDao.clearDiscoveryFailure(binding.accountId, mediaId)
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            failed(binding, row, mediaId, tried, error)
            false
        } finally {
            workspace.deleteRecursively()
        }
    }

    /** Copies [source]'s phone file, as it is, into [into]; returns its revision, which must not change while it is read. */
    private suspend fun readOriginal(source: StagedSourceEntity, into: File): String {
        val before = originals.currentRevision(source.contentUri)
        val input = originals.openMediaStoreBytes(source.contentUri)
            ?: throw IllegalStateException(StoredMessage.THIS_FILE_IS_NO_LONGER_ON_THE_PHONE.code)
        val context = currentCoroutineContext()
        input.use { stream -> into.outputStream().use { stream.copyTo(StorageWriteGuard(it, context, staging::freeBytes)) } }
        val after = originals.currentRevision(source.contentUri)
        check(before == after) { StoredMessage.THIS_PHOTO_CHANGED_WHILE_IT_WAS_BEING_STAGED.code }
        return after ?: source.sourceRevision
    }

    @Suppress("TooGenericExceptionCaught") // Rethrown as it is, after the span records how it ended.
    private suspend fun convertTraced(format: ConvertibleFormat, original: File, converted: File, workspace: File) =
        diagnostics.start(
            BackupPhase.CONVERT,
            mapOf(BackupAttribute.SOURCE_FORMAT to format.id, BackupAttribute.SIZE_BUCKET to BackupTelemetry.sizeBucket(original.length())),
        ).let { trace ->
            val started = System.nanoTime()
            val took = { BackupAttribute.DURATION_MS to BackupTelemetry.elapsedMillis(started) }
            try {
                converter.convert(format, original, converted, workspace).also { target ->
                    val copy = mapOf(
                        BackupAttribute.TARGET_FORMAT to target.extension,
                        BackupAttribute.SIZE_BUCKET to BackupTelemetry.sizeBucket(converted.length()),
                    )
                    trace.finish(BackupTelemetry.SUCCESS, copy + took())
                }
            } catch (cancelled: CancellationException) {
                trace.finish(BackupTelemetry.CANCELLED, mapOf(took()))
                throw cancelled
            } catch (error: Throwable) {
                trace.finish(BackupTelemetry.FAILED, mapOf(took(), BackupAttribute.ERROR to BackupTelemetry.errorClass(error)))
                throw error
            }
        }

    /**
     * A conversion that failed: a full phone or a refusal of Alba's own goes up, as for staging, and the try is not
     * counted; a file too large to convert, or one no conversion can read or encode, keeps a reason on its row; anything
     * else (the file moved or changed while read) is tried on later passes, [MAX_FAILURES] times at most.
     */
    private suspend fun failed(binding: AccountBinding, row: TransferEntity, mediaId: String, tried: DiscoveryFailureEntity?, error: Throwable) {
        if (error is PhotoCompanionException.Refused && error.reason in PASSED_OVER) {
            // The same bytes are queued or verified already, or held back by an uncertain upload: nothing to convert.
            transferDao.updateSkipReason(row.transferId, error.reason.code, now())
            transferDao.clearDiscoveryFailure(binding.accountId, mediaId)
            return
        }
        // Whatever failed, a phone that is out of space now is a full phone (a codec reports it as its own error): a pause.
        val full = error is InsufficientStorageException || staging.freeBytes() < StorageWriteGuard.RESERVE_BYTES
        if (full || error.isFinalRefusal()) {
            if (tried == null) transferDao.clearDiscoveryFailure(binding.accountId, mediaId) else transferDao.upsertDiscoveryFailure(tried)
            throw if (full && error !is InsufficientStorageException) InsufficientStorageException() else error
        }
        val reason = when {
            error is TooLargeToConvertException -> StoredMessage.THIS_FORMAT_CANNOT_BE_CONVERTED
            error is ConversionFailedException || error is UnsupportedUploadException -> StoredMessage.COULD_NOT_CONVERT_THIS_FILE
            StoredMessage.decode(error.message) == StoredMessage.THIS_FILE_IS_NO_LONGER_ON_THE_PHONE -> StoredMessage.COULD_NOT_CONVERT_THIS_FILE
            (tried?.failures ?: 0) + 1 >= MAX_FAILURES -> StoredMessage.COULD_NOT_CONVERT_THIS_FILE
            else -> null
        }
        if (reason != null) {
            transferDao.updateSkipReason(row.transferId, reason.code, now())
            transferDao.clearDiscoveryFailure(binding.accountId, mediaId)
        } else {
            val failures = (tried?.failures ?: 0) + 1
            val code = StoredMessage.decode(error.message)?.code ?: StoredMessage.UPLOAD_STAGE_FAILED.code
            transferDao.upsertDiscoveryFailure(DiscoveryFailureEntity(binding.accountId, mediaId, failures, code, now()))
        }
    }

    /** A generous guess at the copy's size: PNG and H.264 can be larger than a compressed TIFF, a GIF or a 3GP. */
    private fun estimatedOutputBytes(format: ConvertibleFormat, inputBytes: Long): Long = inputBytes * when (format) {
        ConvertibleFormat.TIFF, ConvertibleFormat.GIF_STILL, ConvertibleFormat.GIF_ANIMATED, ConvertibleFormat.THREE_GP -> GROWTH_LARGE
        ConvertibleFormat.AVIF, ConvertibleFormat.WEBM, ConvertibleFormat.MATROSKA -> GROWTH_SMALL
        else -> 1
    }

    private companion object {
        /** Skipped files one pass looks at, at most, for one to convert. */
        const val MAX_LOOKS_PER_PASS = 20

        val PASSED_OVER = setOf(
            StoredMessage.THESE_EXACT_BYTES_ARE_ALREADY_QUEUED_OR_VERIFIED_IN_ICLOUD,
            StoredMessage.A_PREVIOUS_UPLOAD_OF_THESE_BYTES_IS_UNRESOLVED_AND_WILL_NOT_BE_REPEATED,
        )

        /** Tries, each counted as it starts, after which a file is not tried again. */
        const val MAX_FAILURES = 3

        /** What a try records while it runs; a run stopped mid-conversion leaves it. */
        const val CONVERSION_STARTED = "conversion_started"

        /** Outside a long run on an unmetered network, a video converts only below this share of the large-item size. */
        const val BACKGROUND_VIDEO_SHARE = 4
        const val GROWTH_LARGE = 4L
        const val GROWTH_SMALL = 2L

        /**
         * Skips a conversion may replace: files refused for their format. A RAW saved beside its JPEG is left out: the
         * JPEG already backs up, and a converted copy would be the same photo twice in iCloud.
         */
        val CONVERTIBLE_SKIPS = listOf(
            UnsupportedUploadException.MESSAGE, UnsupportedUploadException.ANIMATED, UnsupportedUploadException.VIDEO_CODEC,
            UnsupportedUploadException.AVIF, UnsupportedUploadException.IMAGE_SEQUENCE, UnsupportedUploadException.GIF,
            UnsupportedUploadException.RAW, UnsupportedUploadException.TIFF, UnsupportedUploadException.VIDEO_CONTAINER,
            UnsupportedUploadException.NOT_ACCEPTED,
        )

        /** Skips that stay on the phone: a format Alba cannot convert, or a conversion that failed. */
        val NOT_CONVERTIBLE = listOf(StoredMessage.THIS_FORMAT_CANNOT_BE_CONVERTED.code, StoredMessage.COULD_NOT_CONVERT_THIS_FILE.code)
    }
}
