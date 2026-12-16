package me.lvca.alba.engine.companion

import kotlinx.coroutines.currentCoroutineContext
import me.lvca.alba.engine.cache.InsufficientStorageException
import me.lvca.alba.engine.cache.StorageWriteGuard
import me.lvca.alba.engine.cache.UploadStagingStore
import me.lvca.alba.engine.convert.ConversionFailedException
import me.lvca.alba.engine.convert.ConvertibleFormat
import me.lvca.alba.engine.convert.MediaConverter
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
     * file. Returns 1 when it queued a copy.
     */
    suspend fun convertNext(binding: AccountBinding, enrollment: BackupEnrollmentEntity): Int {
        val asked = transferDao.findSkippedWith(binding.accountId, listOf(StoredMessage.WAITING_TO_CONVERT.code))
        val automatic = if (authority.settings.unsupportedFiles == UnsupportedFilesMode.CONVERT) {
            transferDao.findSkippedWith(binding.accountId, CONVERTIBLE_SKIPS)
        } else emptyList()
        return if ((asked + automatic).take(MAX_LOOKS_PER_PASS).any { convertOne(binding, enrollment, it) }) 1 else 0
    }

    /** Converts [row]'s file and queues the copy in its place; false when it did not, with the row saying why. */
    @Suppress("TooGenericExceptionCaught") // Every failure is sorted by [failed]: a pause, a reason on the row, or a later try.
    private suspend fun convertOne(binding: AccountBinding, enrollment: BackupEnrollmentEntity, row: TransferEntity): Boolean {
        val source = transferDao.findStagedSource(row.stagedSourceId) ?: return false
        val mediaId = row.mediaId ?: return false
        // While an earlier copy of this item may be in iCloud, no other copy is made: it would not be the same bytes.
        if (transferDao.countActiveSuppressions(binding.accountId, convertedLineage(source.lineageKey), "") > 0) {
            transferDao.updateSkipReason(row.transferId, StoredMessage.A_PREVIOUS_UPLOAD_OF_THESE_BYTES_IS_UNRESOLVED_AND_WILL_NOT_BE_REPEATED.code, now())
            return false
        }
        val workspace = staging.conversionWorkspace()
        return try {
            val original = File(workspace, "original")
            val revision = readOriginal(source, original)
            val format = original.inputStream().use(ConvertibleFormat::classify)
            if (format.group == null || !converter.canConvert(format)) {
                transferDao.updateSkipReason(row.transferId, StoredMessage.THIS_FORMAT_CANNOT_BE_CONVERTED.code, now())
                return false
            }
            // Room for the copy and its staged twin, beyond the reserve; otherwise this is a full phone, a pause.
            if (staging.freeBytes() - 2 * original.length() < StorageWriteGuard.RESERVE_BYTES) throw InsufficientStorageException()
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
            failed(binding, row, mediaId, error)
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
     * A conversion that failed: a full phone or a refusal of Alba's own goes up, as for staging; a file no conversion can
     * read or encode ends with "Couldn't convert this file"; anything else (the file moved or changed while read) is tried
     * on later passes, [MAX_FAILURES] times at most.
     */
    private suspend fun failed(binding: AccountBinding, row: TransferEntity, mediaId: String, error: Throwable) {
        if (error is PhotoCompanionException.Refused && error.reason in PASSED_OVER) {
            // The same bytes are queued or verified already, or held back by an uncertain upload: nothing to convert.
            transferDao.updateSkipReason(row.transferId, error.reason.code, now())
            return
        }
        if (error is InsufficientStorageException || error.isFinalRefusal()) throw error
        val final = error is ConversionFailedException || error is UnsupportedUploadException ||
            StoredMessage.decode(error.message) == StoredMessage.THIS_FILE_IS_NO_LONGER_ON_THE_PHONE
        val failures = (transferDao.findDiscoveryFailure(binding.accountId, mediaId)?.failures ?: 0) + 1
        if (final || failures >= MAX_FAILURES) {
            transferDao.updateSkipReason(row.transferId, StoredMessage.COULD_NOT_CONVERT_THIS_FILE.code, now())
            transferDao.clearDiscoveryFailure(binding.accountId, mediaId)
        } else {
            val reason = StoredMessage.decode(error.message)?.code ?: StoredMessage.UPLOAD_STAGE_FAILED.code
            transferDao.upsertDiscoveryFailure(DiscoveryFailureEntity(binding.accountId, mediaId, failures, reason, now()))
        }
    }

    private companion object {
        /** Skipped files one pass looks at, at most, for one to convert. */
        const val MAX_LOOKS_PER_PASS = 20

        val PASSED_OVER = setOf(
            StoredMessage.THESE_EXACT_BYTES_ARE_ALREADY_QUEUED_OR_VERIFIED_IN_ICLOUD,
            StoredMessage.A_PREVIOUS_UPLOAD_OF_THESE_BYTES_IS_UNRESOLVED_AND_WILL_NOT_BE_REPEATED,
        )

        /** Passing failures after which a file is not tried again. */
        const val MAX_FAILURES = 3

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
