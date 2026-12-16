package me.lvca.alba.engine.companion

import androidx.room.withTransaction
import me.lvca.alba.engine.cache.InsufficientStorageException
import me.lvca.alba.engine.cache.StagedExactOriginal
import me.lvca.alba.engine.cache.UploadStagingStore
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.database.BackupEnrollmentEntity
import me.lvca.alba.engine.database.DiscoveryFailureEntity
import me.lvca.alba.engine.database.LocalAssetEntity
import me.lvca.alba.engine.database.MediaStoreCheckpointEntity
import me.lvca.alba.engine.database.StagedSourceEntity
import me.lvca.alba.engine.database.TransferEntity
import me.lvca.alba.engine.database.TransferState
import me.lvca.alba.engine.model.AccountBinding
import me.lvca.alba.engine.model.BackupAttribute
import me.lvca.alba.engine.model.BackupDiagnostics
import me.lvca.alba.engine.model.BackupPhase
import me.lvca.alba.engine.model.BackupProgress
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupTelemetry.traced
import me.lvca.alba.engine.model.PhotoCompanionException
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.UploadTicket
import me.lvca.alba.engine.model.UserSelectedPhoto
import me.lvca.alba.engine.model.WakeupScheduler
import me.lvca.alba.engine.source.BackupFolders
import me.lvca.alba.engine.source.CaptureTime
import me.lvca.alba.engine.source.DeviceMediaRecord
import me.lvca.alba.engine.source.ExactOriginalEvidence
import me.lvca.alba.engine.source.ExactOriginalSource
import me.lvca.alba.engine.source.ExistingMediaCursor
import me.lvca.alba.engine.source.LocalDiscoveryCheckpoint
import me.lvca.alba.engine.source.MotionPhotoVideo
import me.lvca.alba.engine.source.RawJpegPairs
import me.lvca.alba.engine.source.UnsupportedUploadException
import me.lvca.alba.engine.source.UploadMediaFormat
import me.lvca.alba.engine.toHex
import java.io.File
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Queues exact originals as READY transfers bound to the active account. A MediaStore item is read in place when it can
 * be ([InPlaceOriginals]); anything else, such as a photo the user picked, is staged as a private copy.
 */
internal class TransferIntake(
    private val database: AlbaDatabase,
    private val originals: ExactOriginalSource,
    private val staging: UploadStagingStore,
    private val scheduler: WakeupScheduler,
    private val accounts: AccountBindingSync,
    private val authority: AutomaticBackupAuthority,
    private val now: () -> Long,
    private val diagnostics: BackupDiagnostics = BackupDiagnostics.None,
) {
    private val inPlace = InPlaceOriginals(originals)
    private val accountDao = database.accountDao()
    private val backupDao = database.backupDao()
    private val localAssetDao = database.localAssetDao()
    private val transferDao = database.transferDao()
    private val motionDao = database.motionPhotoDao()

    /**
     * Queues a motion photo's [video], read out of [still]'s file, as its own backup item ("Photo and video separately").
     * It is staged as a private MP4 and uploads like any video; it has no phone item of its own, so it is never offered
     * to Free up space. Returns its transfer id.
     */
    suspend fun queueMotionVideo(binding: AccountBinding, still: TransferEntity, source: StagedSourceEntity, video: MotionPhotoVideo): String {
        val enrollment = refuseIfNull(authority.currentEnrollment(binding), StoredMessage.AUTOMATIC_BACKUP_PERMISSION_OR_CONSENT_CHANGED)
        val name = source.displayName.substringBeforeLast('.').ifBlank { "motion" } + ".mp4"
        val evidence = ExactOriginalEvidence(
            contentUri = MOTION_VIDEO_PREFIX + still.transferId, displayName = name, mimeType = "video/mp4",
            lineageKey = "motion:${source.lineageKey}", sourceRevision = source.sourceRevision,
            acquisitionMethod = "MOTION_PHOTO_VIDEO", originalFormatRequested = source.originalFormatRequested,
            unredacted = source.unredacted, formatValidated = true, byteCount = video.byteCount, sha256Hex = video.sha256Hex,
            lastModifiedAtEpochMillis = source.lastModifiedAtEpochMillis, dateTakenEpochMillis = source.capturedAtEpochMillis,
        )
        return createTransfer(
            binding = binding,
            authorityType = AUTHORITY_AUTOMATIC,
            authorityId = "enrollment:${enrollment.enrollmentId}:${enrollment.revision}",
            enrollment = enrollment,
            mediaId = null,
            contentUri = evidence.contentUri,
        ) { output ->
            output.write(video.bytes)
            evidence
        }.id.value
    }

    suspend fun uploadSelected(photo: UserSelectedPhoto): UploadTicket {
        val binding = accounts.requireActive()
        return createTransfer(
            binding = binding,
            authorityType = AUTHORITY_MANUAL,
            authorityId = "selection:${UUID.randomUUID()}",
            enrollment = null,
            mediaId = null,
            contentUri = photo.contentUri,
        ) { output ->
            originals.copySelected(photo.contentUri, photo.displayName, output)
        }
    }

    suspend fun uploadDeviceMedia(mediaId: String): UploadTicket {
        val item = refuseIfNull(database.catalogDao().findById(mediaId), StoredMessage.UNKNOWN_DEVICE_PHOTO)
        refuseUnless(item.origin == "DEVICE", StoredMessage.ONLY_PHOTOS_ON_THIS_PHONE_CAN_BE_UPLOADED)
        val contentUri = refuseIfNull(item.localUri, StoredMessage.THIS_PHOTO_IS_NO_LONGER_AVAILABLE_ON_THE_PHONE)
        val binding = accounts.requireActive()
        return createTransfer(
            binding = binding,
            authorityType = AUTHORITY_MANUAL,
            authorityId = "device-selection:${UUID.randomUUID()}",
            enrollment = null,
            mediaId = mediaId,
            contentUri = contentUri,
            readInPlace = { inPlace.inspect(contentUri, item.sourceRevision) },
        ) { output ->
            originals.copyMediaStoreItem(contentUri, item.sourceRevision, output)
        }
    }

    /**
     * Stages at most one discovered item for automatic backup: first what was added since enrollment, then, when the
     * user chose it, what was already on the phone, newest first. Items already in the journal are passed over, and
     * items the uploader refuses are recorded as skipped with their reason, so none silently disappears and none
     * blocks the items after it. Returns how many transfers it queued.
     */
    suspend fun discoverAndStageAutomatic(binding: AccountBinding): Int {
        if (!authority.mayBackUp()) return 0
        val enrollment = authority.currentEnrollment(binding) ?: return 0
        val permissionFingerprint = enrollment.permissionFingerprint
        val scope = BackupScope.valueOf(enrollment.scope)
        val folders = BackupFolders.extraFolders(scope, authority.settings.deviceFolders)

        val checkpointId = discoveryCheckpointId(binding, enrollment, scope, folders)
        val checkpoint = localAssetDao.findMediaStoreCheckpoint(checkpointId)
            ?.takeIf { it.permissionFingerprint == permissionFingerprint }
            ?.let {
            LocalDiscoveryCheckpoint(
                it.volumeName, it.volumeVersion, it.generationModified, it.mediaStoreId,
            )
        }
        val page = originals.discoverEligibleMedia(
            checkpoint, AUTO_DISCOVERY_PAGE_SIZE, scope, folders, enrollment.consentedAtEpochMillis,
            enrollment.baseline(),
        )
        val scannedAt = now()
        rememberLocalAssets(binding, enrollment, page.items, scannedAt)
        suspend fun saveCheckpoint(at: LocalDiscoveryCheckpoint) {
            localAssetDao.upsertMediaStoreCheckpoint(
                MediaStoreCheckpointEntity(
                    checkpointId, at.volumeName, at.volumeVersion,
                    permissionFingerprint, at.generationModified, at.mediaStoreId, scannedAt,
                ),
            )
        }
        // Cached rows can belong to an older enrollment; use only the scoped page.
        for (item in page.items) {
            val queued = stageOrSkip(binding, enrollment, item)
            // A failure that may still pass throws before this line, so it never advances past the item.
            saveCheckpoint(LocalDiscoveryCheckpoint(page.checkpoint.volumeName, page.checkpoint.volumeVersion,
                item.generationModified, item.mediaStoreId))
            if (queued) {
                if (page.moreComing || item != page.items.last() || enrollment.includeExisting) {
                    runSuspendCatching { scheduler.scheduleSoon() }
                }
                return 1
            }
        }
        saveCheckpoint(page.checkpoint)
        if (page.moreComing) {
            runSuspendCatching { scheduler.scheduleSoon() }
            return 0
        }
        // New items come first; the existing library is read once nothing new is waiting.
        return if (enrollment.includeExisting) stageExisting(binding, enrollment, scope, folders, "$checkpointId:existing") else 0
    }

    /**
     * Stages at most one item of what was on the phone at enrollment, newest first. It reads at most
     * [EXISTING_PAGES_PER_PASS] pages a pass, so a library mostly backed up already is passed over quickly without
     * holding the wake for long. Where it got to is saved after every item, so nothing is read twice or skipped.
     */
    private suspend fun stageExisting(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        scope: BackupScope,
        folders: Set<String>,
        checkpointId: String,
    ): Int {
        val permissionFingerprint = enrollment.permissionFingerprint
        val sweepId = "$checkpointId:sweep"
        val sweep = localAssetDao.findMediaStoreCheckpoint(sweepId)
        if (sweep?.generationModified == SCAN_COMPLETE) return 0
        var cursor = localAssetDao.findMediaStoreCheckpoint(checkpointId)
            ?.takeIf { it.permissionFingerprint == permissionFingerprint }
            ?.let { ExistingMediaCursor(it.volumeVersion, it.generationModified, it.mediaStoreId) }
        repeat(EXISTING_PAGES_PER_PASS) {
            val page = originals.discoverExistingMedia(
                cursor, AUTO_DISCOVERY_PAGE_SIZE, scope, folders, enrollment.consentedAtEpochMillis, enrollment.baseline(),
            )
            val scannedAt = now()
            rememberLocalAssets(binding, enrollment, page.items.map { it.record }, scannedAt)
            for (item in page.items) {
                val queued = stageOrSkip(binding, enrollment, item.record)
                localAssetDao.upsertMediaStoreCheckpoint(
                    MediaStoreCheckpointEntity(
                        checkpointId, item.record.volumeName, item.cursor.volumeVersion, permissionFingerprint,
                        item.cursor.sortKeyEpochMillis, item.cursor.mediaStoreId, scannedAt,
                    ),
                )
                cursor = item.cursor
                if (queued) {
                    runSuspendCatching { scheduler.scheduleSoon() }
                    return 1
                }
            }
            if (!page.moreComing) {
                finishExistingScan(binding, enrollment, scope, folders, checkpointId, sweepId, sweeps = sweep?.mediaStoreId ?: 0L)
                return 0
            }
        }
        runSuspendCatching { scheduler.scheduleSoon() }
        return 0
    }

    /**
     * The newest-first read reached the end. An item whose capture time was edited to after the cursor while the read
     * was going is behind it, so it compares what the existing library holds with the journal: when something has no
     * row yet, the read starts again from the newest item, at most [MAX_EXISTING_SWEEPS] times, and otherwise the
     * scan is marked complete, so later passes skip it without reading MediaStore.
     */
    private suspend fun finishExistingScan(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        scope: BackupScope,
        folders: Set<String>,
        checkpointId: String,
        sweepId: String,
        sweeps: Long,
    ) {
        val all = originals.eligibleMediaIds(scope, folders, enrollment.consentedAtEpochMillis, enrollment.baseline(), includeExisting = true)
        val added = originals.eligibleMediaIds(scope, folders, enrollment.consentedAtEpochMillis, enrollment.baseline())
        val journaled = transferDao.findJournaledMediaIds(binding.accountId).toSet()
        val missed = all.any { it !in added && it !in journaled }
        val again = missed && sweeps < MAX_EXISTING_SWEEPS
        localAssetDao.upsertMediaStoreCheckpoint(
            MediaStoreCheckpointEntity(
                sweepId, "external", "", enrollment.permissionFingerprint,
                if (again) SCAN_SWEEPING else SCAN_COMPLETE, sweeps + if (again) 1 else 0, now(),
            ),
        )
        if (again) {
            localAssetDao.deleteMediaStoreCheckpoint(checkpointId)
            runSuspendCatching { scheduler.scheduleSoon() }
        }
    }

    /** Records what discovery saw, under the enrollment that is still current. */
    private suspend fun rememberLocalAssets(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        items: List<DeviceMediaRecord>,
        scannedAt: Long,
    ) {
        if (items.isEmpty()) return
        database.withTransaction {
            val current = requireNotNull(backupDao.findBackupEnrollment(binding.accountId))
            require(current == enrollment) { "Backup enrollment changed during discovery" }
            localAssetDao.upsertLocalAssets(items.map { item ->
                LocalAssetEntity(
                    localAssetId = item.id,
                    volumeName = item.volumeName,
                    volumeVersion = item.volumeVersion,
                    mediaStoreId = item.mediaStoreId,
                    generationModified = item.generationModified,
                    contentUri = item.contentUri,
                    lineageKey = "${item.volumeName}:${item.mediaStoreId}",
                    displayName = item.fileName,
                    mimeType = item.mimeType,
                    byteCount = item.byteCount,
                    capturedAtEpochMillis = item.capturedAtEpochMillis,
                    permissionFingerprint = enrollment.permissionFingerprint,
                    lastSeenAtEpochMillis = scannedAt,
                )
            })
        }
    }

    /** Stages [item], or records it as skipped once it has failed [MAX_ITEM_FAILURES] times. Returns whether it queued. */
    private suspend fun stageOrSkip(binding: AccountBinding, enrollment: BackupEnrollmentEntity, item: DeviceMediaRecord): Boolean {
        val queued = runSuspendCatching { stageDiscovered(binding, enrollment, item) }
            .getOrElse { error -> skipAfterRepeatedFailures(binding, enrollment, item, error) }
        transferDao.clearDiscoveryFailure(binding.accountId, item.id)
        return queued
    }

    /**
     * Queues one discovered item, or passes over it: already in the journal, the same bytes already queued, or refused
     * by the uploader, which is recorded as skipped with its reason. Returns true when it queued a transfer.
     */
    private suspend fun stageDiscovered(binding: AccountBinding, enrollment: BackupEnrollmentEntity, item: DeviceMediaRecord): Boolean {
        val recorded = transferDao.findTransfersForMedia(binding.accountId, item.id)
        if (recorded.isNotEmpty()) {
            val formatSkip = recorded.singleOrNull()?.takeIf { it.isFormatSkip() } ?: return false
            return reconsiderFormatSkip(binding, enrollment, item, formatSkip)
        }
        if (!UploadMediaFormat.isCandidate(item.mimeType)) {
            recordSkipped(binding, enrollment, item, skipReason(enrollment, item))
            return false
        }
        return try {
            stageAutomatic(binding, enrollment, item)
            true
        } catch (refused: UnsupportedUploadException) {
            recordSkipped(binding, enrollment, item, refused.message ?: UnsupportedUploadException.MESSAGE)
            false
        } catch (refused: PhotoCompanionException.Refused) {
            // The same bytes are already queued or verified, or held back by an unresolved upload that shows itself.
            if (refused.reason !in PASSED_OVER) throw refused
            false
        }
    }

    private fun TransferEntity.isFormatSkip() = state == TransferState.UNSUPPORTED &&
        authorityType == AUTHORITY_AUTOMATIC && activeAttemptId == null && message in FORMAT_SKIPS

    /**
     * Looks again at an item an earlier version skipped for its format, with today's rules: it is staged when the
     * uploader now takes it, or keeps its row with the current reason. Any other failure leaves the row as it was, so a
     * passing problem never turns a skip into a failure. Returns true when it queued a transfer.
     */
    private suspend fun reconsiderFormatSkip(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        item: DeviceMediaRecord,
        skipped: TransferEntity,
    ): Boolean {
        suspend fun keep(reason: String): Boolean {
            if (reason != skipped.message) transferDao.updateSkipReason(skipped.transferId, reason, now())
            return false
        }
        if (!UploadMediaFormat.isCandidate(item.mimeType)) return keep(skipReason(enrollment, item))
        val staged = runSuspendCatching { stageAutomatic(binding, enrollment, item, replaces = skipped) }
        val error = staged.exceptionOrNull() ?: return true
        return when {
            error is UnsupportedUploadException -> keep(error.message ?: UnsupportedUploadException.MESSAGE)
            // The same bytes are already queued or verified: the skipped row stays, as discovery would pass it over.
            error is PhotoCompanionException.Refused && error.reason in PASSED_OVER -> false
            error is InsufficientStorageException || error.isFinalRefusal() -> throw error
            else -> false
        }
    }

    private suspend fun stageAutomatic(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        item: DeviceMediaRecord,
        replaces: TransferEntity? = null,
    ): UploadTicket = createTransfer(
        binding = binding,
        authorityType = AUTHORITY_AUTOMATIC,
        authorityId = "enrollment:${enrollment.enrollmentId}:${enrollment.revision}",
        enrollment = enrollment,
        mediaId = item.id,
        contentUri = item.contentUri,
        replaces = replaces,
        readInPlace = { inPlace.inspect(item.contentUri, item.sourceRevision) },
    ) { output ->
        originals.copyMediaStoreItem(item.contentUri, item.sourceRevision, output)
    }

    /**
     * Counts a staging failure for [item]. Below [MAX_ITEM_FAILURES] it rethrows, so the next pass tries the same item
     * again; at the limit it records the item as skipped with its reason, so one unreadable file cannot stall backup.
     * A full phone, an account change or another refusal of Alba's own is never the item's fault and always rethrows.
     */
    private suspend fun skipAfterRepeatedFailures(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        item: DeviceMediaRecord,
        error: Throwable,
    ): Boolean {
        if (error is InsufficientStorageException || error.isFinalRefusal()) throw error
        val reason = StoredMessage.decode(error.message)?.code ?: StoredMessage.UPLOAD_STAGE_FAILED.code
        val failures = (transferDao.findDiscoveryFailure(binding.accountId, item.id)?.failures ?: 0) + 1
        transferDao.upsertDiscoveryFailure(DiscoveryFailureEntity(binding.accountId, item.id, failures, reason, now()))
        if (failures < MAX_ITEM_FAILURES) throw error
        recordSkipped(binding, enrollment, item, reason)
        return false
    }

    /** Ids of everything automatic backup covers on the phone, and how many of them are verified in iCloud. */
    suspend fun backupProgress(binding: AccountBinding, notYet: Set<String> = emptySet()): BackupProgress {
        val enrollment = backupDao.findEnabledBackupEnrollment(binding.accountId) ?: return BackupProgress(0, 0)
        val scope = BackupScope.valueOf(enrollment.scope)
        val eligible = originals.eligibleMediaIds(
            scope, BackupFolders.extraFolders(scope, authority.settings.deviceFolders),
            enrollment.consentedAtEpochMillis, enrollment.baseline(), includeExisting = enrollment.includeExisting,
        )
        // A Live Photo whose motion is still being attached is not backed up as the user asked yet.
        val verified = transferDao.findVerifiedMediaIds(binding.accountId).toSet() - notYet
        val journaled = transferDao.findJournaledMediaIds(binding.accountId).toSet()
        return BackupProgress(
            backedUp = eligible.count { it in verified },
            eligible = eligible.size,
            // Skipped, failed and unresolved items are not work a run can do on its own, so they are not pending.
            pending = eligible.count { it !in journaled } + transferDao.countActiveAutomatic(binding.accountId),
        )
    }

    /** Automatic backups verified at or after [sinceEpochMillis]: a cheap count for a run's progress. */
    suspend fun verifiedSince(binding: AccountBinding, sinceEpochMillis: Long): Int =
        transferDao.countVerifiedAutomaticSince(binding.accountId, sinceEpochMillis)

    /**
     * Stages again an item that stopped before any attempt was armed, so nothing of it reached Apple. It becomes the
     * user's own upload, which replaces the old row in the same transaction.
     */
    suspend fun retry(transferId: String): UploadTicket {
        val row = refuseIfNull(transferDao.findTransfer(transferId), StoredMessage.THIS_ITEM_IS_NO_LONGER_IN_THE_QUEUE)
        refuseUnless(
            row.state in RETRYABLE_STATES && row.activeAttemptId == null,
            StoredMessage.ONLY_ITEMS_THAT_SENT_NOTHING_CAN_BE_RETRIED,
        )
        val source = refuseIfNull(transferDao.findStagedSource(row.stagedSourceId), StoredMessage.THIS_ITEM_IS_NO_LONGER_IN_THE_QUEUE)
        val binding = accounts.requireActive()
        refuseUnless(
            row.accountId == binding.accountId,
            StoredMessage.THE_ICLOUD_ACCOUNT_CHANGED_BEFORE_UPLOAD_SELECT_THIS_PHOTO_AGAIN_FOR_THE_NEW_ACCOUNT,
        )
        if (source.isConverted || row.message == StoredMessage.COULD_NOT_CONVERT_THIS_FILE.code) return retryConversion(binding, row, source)
        val fromMediaStore = source.contentUri.startsWith(MEDIA_STORE_PREFIX)
        // A backup item stays a backup item, so the user's network settings still apply; it needs a current consent.
        val enrollment = if (row.authorityType == AUTHORITY_AUTOMATIC) {
            refuseIfNull(authority.currentEnrollment(binding), StoredMessage.AUTOMATIC_BACKUP_PERMISSION_OR_CONSENT_CHANGED)
        } else null
        return createTransfer(
            binding = binding,
            authorityType = if (enrollment != null) AUTHORITY_AUTOMATIC else AUTHORITY_MANUAL,
            authorityId = enrollment?.let { "enrollment:${it.enrollmentId}:${it.revision}" } ?: "retry:${UUID.randomUUID()}",
            enrollment = enrollment,
            mediaId = row.mediaId,
            contentUri = source.contentUri,
            replaces = row,
            readInPlace = if (fromMediaStore) ({ inPlace.inspect(source.contentUri, "") }) else null,
        ) { output ->
            when {
                fromMediaStore -> originals.copyMediaStoreItem(source.contentUri, "", output)
                // A motion photo's video has no phone file of its own: it is staged again from its private copy.
                source.contentUri.startsWith(MOTION_VIDEO_PREFIX) -> copyStaged(source, output)
                else -> originals.copySelected(source.contentUri, source.displayName, output)
            }
        }
    }

    /**
     * Tries a converted copy again. Nothing of its last attempt is in iCloud ([retry] takes only rows with no active
     * attempt), but an encoder never writes the same bytes twice, so the staged copy is sent again while Alba still has
     * it; only when it is gone is the original converted afresh, by queueing it as backup does. A failed conversion is
     * queued again the same way.
     */
    private suspend fun retryConversion(binding: AccountBinding, row: TransferEntity, source: StagedSourceEntity): UploadTicket {
        val enrollment = refuseIfNull(authority.currentEnrollment(binding), StoredMessage.AUTOMATIC_BACKUP_PERMISSION_OR_CONSENT_CHANGED)
        if (source.isConverted && source.releasedAtEpochMillis == null) {
            val again = runSuspendCatching {
                createTransfer(
                    binding = binding,
                    authorityType = AUTHORITY_AUTOMATIC,
                    authorityId = "enrollment:${enrollment.enrollmentId}:${enrollment.revision}",
                    enrollment = enrollment,
                    mediaId = row.mediaId,
                    contentUri = source.contentUri,
                    replaces = row,
                    captureTime = source.capturedAtEpochMillis?.let { CaptureTime(it, source.captureOffsetMinutes) },
                    converted = true,
                ) { output -> copyStaged(source, output) }
            }
            again.getOrNull()?.let { return it }
            val error = again.exceptionOrNull()
            if (error !is PhotoCompanionException.Refused ||
                error.reason != StoredMessage.THE_STAGED_ORIGINAL_CHANGED_OR_IS_MISSING_SELECT_THE_PHOTO_AGAIN
            ) throw requireNotNull(error)
        }
        refuseUnless(
            transferDao.queueConversion(row.transferId, now(), StoredMessage.WAITING_TO_CONVERT.code) == 1,
            StoredMessage.THIS_ITEM_IS_NO_LONGER_IN_THE_QUEUE,
        )
        runSuspendCatching { scheduler.scheduleSoon() }
        return UploadTicket(TransferId(row.transferId))
    }

    /**
     * Queues the converted copy in [file], of [format], in place of [skipped]: the phone item [source] describes, which
     * stays on the phone unchanged. It is staged once as a private copy and uploads like any staged original; it keeps
     * the original's phone item, so it shows as that item's backup, and [captureTime], the original's capture time.
     */
    @Suppress("LongParameterList")
    suspend fun queueConverted(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        skipped: TransferEntity,
        source: StagedSourceEntity,
        revision: String,
        file: File,
        format: UploadMediaFormat,
        captureTime: CaptureTime?,
    ): UploadTicket = createTransfer(
        binding = binding,
        authorityType = AUTHORITY_AUTOMATIC,
        authorityId = "enrollment:${enrollment.enrollmentId}:${enrollment.revision}",
        enrollment = enrollment,
        mediaId = skipped.mediaId,
        contentUri = source.contentUri,
        replaces = skipped,
        captureTime = captureTime,
        converted = true,
    ) { output ->
        val digest = MessageDigest.getInstance("SHA-256")
        var byteCount = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                byteCount += read
            }
        }
        ExactOriginalEvidence(
            contentUri = source.contentUri, displayName = format.fileName(source.displayName), mimeType = format.mimeType,
            lineageKey = convertedLineage(source.lineageKey), sourceRevision = revision, acquisitionMethod = ACQUISITION_CONVERTED,
            originalFormatRequested = source.originalFormatRequested, unredacted = source.unredacted, formatValidated = true,
            byteCount = byteCount, sha256Hex = digest.digest().toHex(), lastModifiedAtEpochMillis = source.lastModifiedAtEpochMillis,
            dateTakenEpochMillis = captureTime?.epochMillis,
        )
    }

    /**
     * Queues [transferId] again from a fresh read after its original changed before or while it was sent, which left it
     * needing attention with nothing of it registered in iCloud. It is read again as the user's Retry reads it, and stays
     * a backup item. Returns false when the read fails; the row then keeps its reason and waits for the user's Retry.
     */
    suspend fun restage(transferId: String): Boolean = runSuspendCatching { retry(transferId) }.isSuccess

    private suspend fun copyStaged(source: StagedSourceEntity, output: OutputStream): ExactOriginalEvidence {
        val staged = try {
            staging.openVerified(source.ownedFileToken, source.byteCount, source.sha256Hex)
        } catch (_: me.lvca.alba.engine.cache.StagedOriginalUnavailableException) {
            throw PhotoCompanionException.Refused(StoredMessage.THE_STAGED_ORIGINAL_CHANGED_OR_IS_MISSING_SELECT_THE_PHOTO_AGAIN)
        }
        staged.openOnce().use { it.copyTo(output) }
        return ExactOriginalEvidence(
            contentUri = source.contentUri, displayName = source.displayName, mimeType = source.mimeType,
            lineageKey = source.lineageKey, sourceRevision = source.sourceRevision, acquisitionMethod = source.originalAcquisition,
            originalFormatRequested = source.originalFormatRequested, unredacted = source.unredacted,
            formatValidated = source.formatValidated, byteCount = source.byteCount, sha256Hex = source.sha256Hex,
            lastModifiedAtEpochMillis = source.lastModifiedAtEpochMillis, dateTakenEpochMillis = source.capturedAtEpochMillis,
        )
    }

    /** Retries every item [retry] accepts. One that is refused again keeps its row and reason. */
    suspend fun retryAll(binding: AccountBinding): Int = transferDao.findRetryable(binding.accountId).count { row ->
        runSuspendCatching { retry(row.transferId) }.isSuccess
    }

    /** Records an item automatic backup found but the uploader refuses, so the user sees it and why. */
    private suspend fun recordSkipped(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        item: DeviceMediaRecord,
        reason: String,
    ) {
        val sourceId = UUID.randomUUID().toString()
        val recordedAt = now()
        val authorityId = "enrollment:${enrollment.enrollmentId}:${enrollment.revision}"
        database.withTransaction {
            val active = refuseIfNull(accountDao.findActiveAccount(), StoredMessage.SIGN_IN_TO_ICLOUD_BEFORE_UPLOADING)
            refuseUnless(active.toBinding() == binding, StoredMessage.THE_ICLOUD_ACCOUNT_CHANGED_WHILE_STAGING_THIS_PHOTO)
            transferDao.insertStagedSource(
                StagedSourceEntity(
                    stagedSourceId = sourceId,
                    accountId = binding.accountId,
                    authEpoch = binding.authEpoch,
                    operationFence = binding.operationFence,
                    authorityType = AUTHORITY_AUTOMATIC,
                    authorityId = authorityId,
                    enrollmentId = enrollment.enrollmentId,
                    enrollmentRevision = enrollment.revision,
                    mediaId = item.id,
                    contentUri = item.contentUri,
                    displayName = item.fileName,
                    mimeType = item.mimeType,
                    lineageKey = "${item.volumeName}:${item.mediaStoreId}",
                    sourceRevision = item.sourceRevision,
                    originalAcquisition = "NOT_STAGED",
                    originalFormatRequested = false,
                    unredacted = false,
                    formatValidated = false,
                    // Nothing was staged: the token names no file and the row is released from the start.
                    ownedFileToken = "skipped:$sourceId",
                    byteCount = item.byteCount,
                    sha256Hex = "",
                    createdAtEpochMillis = recordedAt,
                    releasedAtEpochMillis = recordedAt,
                ),
            )
            transferDao.insertTransfer(
                TransferEntity(
                    transferId = UUID.randomUUID().toString(),
                    stagedSourceId = sourceId,
                    accountId = binding.accountId,
                    authEpoch = binding.authEpoch,
                    operationFence = binding.operationFence,
                    authorityType = AUTHORITY_AUTOMATIC,
                    authorityId = authorityId,
                    enrollmentId = enrollment.enrollmentId,
                    enrollmentRevision = enrollment.revision,
                    mediaId = item.id,
                    displayName = item.fileName,
                    state = TransferState.UNSUPPORTED,
                    stateVersion = 0,
                    activeAttemptId = null,
                    leaseToken = null,
                    leaseExpiresAtEpochMillis = null,
                    reconciliationDueAtEpochMillis = null,
                    reconciliationDeadlineEpochMillis = null,
                    reconciliationChangeToken = null,
                    verifiedAtEpochMillis = null,
                    createdAtEpochMillis = recordedAt,
                    updatedAtEpochMillis = recordedAt,
                    message = reason,
                ),
            )
        }
    }

    /**
     * Where discovery resumes for this enrollment. A JPEG-only enrollment keeps its original id. For the current scope
     * the folders and video access are part of it, so adding a folder or allowing videos looks again from enrollment
     * rather than skipping items the old checkpoint already passed.
     */
    private fun discoveryCheckpointId(
        binding: AccountBinding,
        enrollment: BackupEnrollmentEntity,
        scope: BackupScope,
        folders: Set<String>,
    ): String {
        val base = "${binding.accountId}:${enrollment.enrollmentId}:${enrollment.revision}:external"
        if (scope == BackupScope.CAMERA_JPEGS) return base
        val coverage = (folders.sorted() + "video=${originals.hasVideoAccess()}" + "formats=$FORMAT_RULES_VERSION")
            .joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(coverage.toByteArray(Charsets.UTF_8))
        return "$base:media:" + digest.copyOf(COVERAGE_KEY_BYTES).toHex()
    }

    private fun BackupEnrollmentEntity.baseline(): LocalDiscoveryCheckpoint? = discoveryBaselineVersion?.let { version ->
        discoveryBaselineGeneration?.let { generation ->
            LocalDiscoveryCheckpoint("external", version, generation, Long.MAX_VALUE)
        }
    }

    /**
     * Why [item], which the uploader cannot take, is skipped. A RAW saved beside its JPEG says the JPEG backs up:
     * iCloud.com takes each file as its own item and no RAW at all, so the pair cannot be uploaded together.
     */
    private suspend fun skipReason(enrollment: BackupEnrollmentEntity, item: DeviceMediaRecord): String {
        val reason = UploadMediaFormat.unsupportedReason(item.mimeType)
        if (reason != UnsupportedUploadException.RAW) return reason
        val scope = BackupScope.valueOf(enrollment.scope)
        val folders = BackupFolders.extraFolders(scope, authority.settings.deviceFolders)
        val names = runSuspendCatching {
            originals.companionJpegNames(
                item, scope, folders, enrollment.consentedAtEpochMillis, enrollment.baseline(), enrollment.includeExisting,
            )
        }.getOrDefault(emptyList())
        return if (RawJpegPairs.hasJpegCompanion(item.fileName, names)) UnsupportedUploadException.RAW_WITH_JPEG else reason
    }

    private suspend fun createTransfer(
        binding: AccountBinding,
        authorityType: String,
        authorityId: String,
        enrollment: BackupEnrollmentEntity?,
        mediaId: String?,
        contentUri: String,
        replaces: TransferEntity? = null,
        /** Reads the original in place instead of copying it; null, or a null result, stages a private copy. */
        readInPlace: (suspend () -> StagedExactOriginal?)? = null,
        /** The capture time to give iCloud instead of the one read from the staged bytes. */
        captureTime: CaptureTime? = null,
        /** A converted copy: never a motion photo, whatever its format. */
        converted: Boolean = false,
        copy: suspend (OutputStream) -> ExactOriginalEvidence,
    ): UploadTicket {
        val staged = diagnostics.traced(BackupPhase.STAGE, mapOf(BackupAttribute.OUTCOME to if (readInPlace != null) "in_place" else "copy")) {
            readInPlace?.invoke() ?: staging.stageExact(captureTime, copy)
        }
        val sourceId = UUID.randomUUID().toString()
        val transferId = UUID.randomUUID().toString()
        val createdAt = now()
        var releasedToken: String? = null
        try {
            database.withTransaction {
                val active = refuseIfNull(accountDao.findActiveAccount(), StoredMessage.SIGN_IN_TO_ICLOUD_BEFORE_UPLOADING)
                refuseUnless(active.toBinding() == binding, StoredMessage.THE_ICLOUD_ACCOUNT_CHANGED_WHILE_STAGING_THIS_PHOTO)
                if (replaces != null) {
                    // The old row must still be the one the user retried; a concurrent retry already replaced it.
                    refuseUnless(transferDao.deleteRetried(replaces.transferId) == 1, StoredMessage.THIS_ITEM_IS_NO_LONGER_IN_THE_QUEUE)
                    motionDao.delete(replaces.transferId)
                    if (transferDao.deleteUnattemptedSource(replaces.stagedSourceId) == 0) {
                        // Its attempts keep the row as history, but no transfer uses its staged copy any more: the new
                        // transfer staged its own, so the old copy is released rather than kept forever.
                        transferDao.findStagedSource(replaces.stagedSourceId)?.let { old ->
                            transferDao.markStagesReleased(listOf(old.stagedSourceId), createdAt)
                            releasedToken = old.ownedFileToken
                        }
                    }
                }
                if (enrollment != null) {
                    refuseUnless(
                        authority.stillAuthorizes(enrollment.enrollmentId, enrollment.revision, binding),
                        StoredMessage.AUTOMATIC_BACKUP_PERMISSION_OR_CONSENT_CHANGED,
                    )
                }
                refuseUnless(
                    transferDao.findExistingTransferForBytes(binding.accountId, staged.sha256Hex) == null,
                    StoredMessage.THESE_EXACT_BYTES_ARE_ALREADY_QUEUED_OR_VERIFIED_IN_ICLOUD,
                )
                refuseUnless(
                    transferDao.countActiveSuppressions(
                        binding.accountId,
                        staged.evidence.lineageKey,
                        staged.sha256Hex,
                    ) == 0,
                    StoredMessage.A_PREVIOUS_UPLOAD_OF_THESE_BYTES_IS_UNRESOLVED_AND_WILL_NOT_BE_REPEATED,
                )
                transferDao.insertStagedSource(
                    StagedSourceEntity(
                        stagedSourceId = sourceId,
                        accountId = binding.accountId,
                        authEpoch = binding.authEpoch,
                        operationFence = binding.operationFence,
                        authorityType = authorityType,
                        authorityId = authorityId,
                        enrollmentId = enrollment?.enrollmentId,
                        enrollmentRevision = enrollment?.revision,
                        mediaId = mediaId,
                        contentUri = contentUri,
                        displayName = staged.evidence.displayName,
                        mimeType = staged.evidence.mimeType,
                        lineageKey = staged.evidence.lineageKey,
                        sourceRevision = staged.evidence.sourceRevision,
                        originalAcquisition = staged.evidence.acquisitionMethod,
                        originalFormatRequested = staged.evidence.originalFormatRequested,
                        unredacted = staged.evidence.unredacted,
                        formatValidated = staged.evidence.formatValidated,
                        lastModifiedAtEpochMillis = staged.evidence.lastModifiedAtEpochMillis,
                        capturedAtEpochMillis = staged.captureTime?.epochMillis,
                        captureOffsetMinutes = staged.captureTime?.offsetMinutes,
                        ownedFileToken = staged.ownedFileToken,
                        byteCount = staged.byteCount,
                        sha256Hex = staged.sha256Hex,
                        createdAtEpochMillis = createdAt,
                    ),
                )
                transferDao.insertTransfer(
                    TransferEntity(
                        transferId = transferId,
                        stagedSourceId = sourceId,
                        accountId = binding.accountId,
                        authEpoch = binding.authEpoch,
                        operationFence = binding.operationFence,
                        authorityType = authorityType,
                        authorityId = authorityId,
                        enrollmentId = enrollment?.enrollmentId,
                        enrollmentRevision = enrollment?.revision,
                        mediaId = mediaId,
                        displayName = staged.evidence.displayName,
                        state = TransferState.READY,
                        stateVersion = 0,
                        activeAttemptId = null,
                        leaseToken = null,
                        leaseExpiresAtEpochMillis = null,
                        reconciliationDueAtEpochMillis = null,
                        reconciliationDeadlineEpochMillis = null,
                        reconciliationChangeToken = null,
                        verifiedAtEpochMillis = null,
                        createdAtEpochMillis = createdAt,
                        updatedAtEpochMillis = createdAt,
                        message = StoredMessage.WAITING_TO_UPLOAD.code,
                    ),
                )
                // A backup photo queued under "Photo and video separately" or "As Live Photo" may be a motion photo: its
                // video is looked for once the still is backed up.
                if (enrollment != null && !converted) {
                    MotionPhotoParts.newPart(
                        transferId, binding.accountId, mediaId, staged.evidence.mimeType, authority.settings.motionPhotos, createdAt,
                    )?.let { motionDao.insert(it) }
                }
            }
        } catch (error: Throwable) {
            staging.deleteOwned(staged.ownedFileToken)
            throw error
        }
        releasedToken?.let(staging::deleteOwned)
        if (authorityType == AUTHORITY_AUTOMATIC) runSuspendCatching { scheduler.scheduleSoon() }
        return UploadTicket(TransferId(transferId))
    }

    private companion object {
        /** Items checked per discovery page; at most one of them is staged. */
        const val AUTO_DISCOVERY_PAGE_SIZE = 20

        /** Pages of the existing library one pass may read when every item on them is already backed up. */
        const val EXISTING_PAGES_PER_PASS = 10

        /** Reads of the existing library started again to pick up items it passed over, before it is called complete. */
        const val MAX_EXISTING_SWEEPS = 2L
        const val SCAN_SWEEPING = 0L
        const val SCAN_COMPLETE = 1L
        const val MEDIA_STORE_PREFIX = "content://media/"

        /** Names a motion photo's video queued as its own item: Alba's private copy, not a phone file. */
        const val MOTION_VIDEO_PREFIX = "alba-motion-video:"

        /** Staging failures after which an item is reported as skipped instead of tried again. */
        const val MAX_ITEM_FAILURES = 3

        /** Enough of the coverage digest to tell folder sets apart in a checkpoint id. */
        const val COVERAGE_KEY_BYTES = 8
        val RETRYABLE_STATES = setOf(TransferState.NEEDS_ATTENTION, TransferState.UNSUPPORTED)

        /** Skips for an item's format or codec, which a later version's rules may judge differently. */
        val FORMAT_SKIPS = setOf(
            UnsupportedUploadException.MESSAGE, UnsupportedUploadException.ANIMATED, UnsupportedUploadException.VIDEO_CODEC,
            UnsupportedUploadException.AVIF, UnsupportedUploadException.IMAGE_SEQUENCE, UnsupportedUploadException.GIF,
            UnsupportedUploadException.RAW, UnsupportedUploadException.RAW_WITH_JPEG, UnsupportedUploadException.TIFF,
            UnsupportedUploadException.VIDEO_CONTAINER, UnsupportedUploadException.NOT_ACCEPTED,
        )

        /**
         * The version of the format rules. It is part of the discovery checkpoint, so raising it makes discovery read
         * the covered items once more and rows skipped for their format ([FORMAT_SKIPS]) are judged by the new rules.
         */
        const val FORMAT_RULES_VERSION = 2
        val PASSED_OVER = setOf(
            StoredMessage.THESE_EXACT_BYTES_ARE_ALREADY_QUEUED_OR_VERIFIED_IN_ICLOUD,
            StoredMessage.A_PREVIOUS_UPLOAD_OF_THESE_BYTES_IS_UNRESOLVED_AND_WILL_NOT_BE_REPEATED,
        )
    }
}
