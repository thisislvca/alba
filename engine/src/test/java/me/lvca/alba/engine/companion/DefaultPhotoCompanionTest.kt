package me.lvca.alba.engine.companion

import androidx.room.withTransaction
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.lvca.alba.engine.database.AccountWriteSlotEntity
import me.lvca.alba.engine.database.BatchItemEntity
import me.lvca.alba.engine.database.TransferState
import me.lvca.alba.engine.database.UploadAttemptEntity
import me.lvca.alba.engine.model.AccountChangeResult
import me.lvca.alba.engine.model.AutomaticBackupPolicy
import me.lvca.alba.engine.model.BackupChange
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupSetupEffect
import me.lvca.alba.engine.model.CandidatePage
import me.lvca.alba.engine.model.RemotePairCandidate
import me.lvca.alba.engine.model.RemoteRecordRef
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.SystemConsentCallback
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.engine.model.UploadProcessingStatus
import me.lvca.alba.engine.model.UserSelectedPhoto
import me.lvca.alba.engine.model.WakeReason
import me.lvca.alba.engine.model.WakeupScheduler
import me.lvca.alba.engine.source.LocalTrashState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The upload pipeline end to end against an iCloud with no receipts and no upload journal, so every upload is verified
 * by downloading its bytes: manual uploads and their cancellation, processing jobs, lost responses, restarts, automatic
 * backup on metered networks, and the trash callback that gates an account change.
 */
class DefaultPhotoCompanionTest : BackupHarness() {
    @Before
    fun withoutReceiptsOrJournal() {
        // Any photo the user picks has the same bytes unless the test gives it others.
        phone.pickedBytes = SOURCE_BYTES
        phone.modifiedAt = NOW - 1234
        phone.backupAccess = false
        phone.fingerprint = "none:test"
        phone.boot = "1"
        phone.trashState = LocalTrashState(true, NOW + 86_400_000)
        icloud.receiptFor = { null }
        icloud.resumeWithoutJournal = false
        icloud.uploadJobId = "job"
    }

    /** Automatic backup may read the phone, which has one camera JPEG. */
    private fun automaticAccess() {
        phone.backupAccess = true
        phone.fingerprint = "full:unredacted:test"
        phone.add(7, "camera.jpg", SOURCE_BYTES, capturedAt = NOW)
    }

    /** Each upload's connection drops after its reservation, before its body, and iCloud says it can resume safely. */
    private fun dropsBeforeTheBody(uploads: Int = 1) {
        icloud.resumeWithoutJournal = true
        repeat(uploads) { icloud.dropAt += "RESERVED" }
    }

    /** Each upload reaches iCloud but its response is lost, and nothing new shows in the change feed. */
    private fun losesTheResponse() {
        icloud.lostResponses = 1
        icloud.feedLags = true
    }

    @Test
    fun clearActivityHidesHistoryWithoutCancelingUploadsOrRemovingProofs() = runBlocking {
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/activity", "activity.jpg"))
        database.libraryDao().putBatches(
            listOf(BatchItemEntity("batch", "device:1", TestICloud.ACCOUNT, "UPLOAD", "WAITING", null, NOW)),
        )

        photos.backup.clearActivity()

        assertTrue(photos.observeTransfers().first().single().activityDismissed)
        assertTrue(database.libraryDao().observeBatches().first().single().activityDismissed)
        photos.runUserUploads()
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertFalse(photos.observeTransfers().first().single().activityDismissed)
        assertEquals(1, count("SELECT COUNT(*) FROM verification_proofs"))

        database.libraryDao().finishPendingBatch("batch", "device:1", "DONE", null)
        assertFalse(database.libraryDao().observeBatches().first().single().activityDismissed)
    }

    @Test
    fun clearCompletedActivityKeepsOngoingAndFailedItems() = runBlocking {
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/completed", "completed.jpg"))
        photos.runUserUploads()
        phone.pickedBytes = SOURCE_BYTES + 1
        photos.uploadSelected(UserSelectedPhoto("content://picker/ongoing", "ongoing.jpg"))
        database.libraryDao().putBatches(
            listOf(
                BatchItemEntity("done", "device:1", TestICloud.ACCOUNT, "UPLOAD", "DONE", null, NOW),
                BatchItemEntity("waiting", "device:2", TestICloud.ACCOUNT, "UPLOAD", "WAITING", null, NOW),
                BatchItemEntity("failed", "device:3", TestICloud.ACCOUNT, "UPLOAD", "FAILED", null, NOW),
            ),
        )

        photos.backup.clearActivity(completedOnly = true)

        val transfers = photos.observeTransfers().first().associateBy { it.displayName }
        assertTrue(requireNotNull(transfers["completed.jpg"]).activityDismissed)
        assertFalse(requireNotNull(transfers["ongoing.jpg"]).activityDismissed)
        val batches = database.libraryDao().observeBatches().first().associateBy { it.batchId }
        assertTrue(requireNotNull(batches["done"]).activityDismissed)
        assertFalse(requireNotNull(batches["waiting"]).activityDismissed)
        assertFalse(requireNotNull(batches["failed"]).activityDismissed)
    }

    @Test
    fun maintenanceLeavesManualUploadsForTheTransferRunner() = runBlocking {
        var scheduled = 0
        val scheduler = object : WakeupScheduler {
            override suspend fun scheduleSoon() { scheduled++ }
            override suspend fun setAutomaticBackupEnabled(enabled: Boolean) = Unit
        }
        val photos = companion(scheduler = scheduler)
        photos.uploadSelected(UserSelectedPhoto("content://picker/manual", "manual.jpg"))
        listOf(WakeReason.PROCESS_STARTED, WakeReason.FOREGROUND, WakeReason.BACKGROUND).forEach { photos.wake(it) }
        assertEquals(0, scheduled)
        assertEquals(0, icloud.uploadStarts)
        assertTrue(photos.hasPendingUserUploads())
        photos.runUserUploads()
        assertEquals(1, icloud.uploadStarts)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertFalse(photos.hasPendingUserUploads())
    }

    @Test
    fun maintenanceCannotResumeAnInterruptedManualWrite() = runBlocking {
        dropsBeforeTheBody()
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/interrupted", "interrupted.jpg"))
        photos.wake(WakeReason.USER_TRANSFER)
        assertEquals(1, icloud.uploadStarts)
        val restarted = companion()
        restarted.wake(WakeReason.BACKGROUND)
        assertEquals(1, icloud.uploadStarts)
        assertTrue(restarted.hasPendingUserUploads())
        restarted.runUserUploads()
        assertEquals(2, icloud.uploadStarts)
        assertEquals(TransferViewState.VERIFIED, restarted.observeTransfers().first().single().state)
    }

    @Test
    fun transferRunnerDrainsEveryQueuedManualOriginal() = runBlocking {
        phone.bytes["content://picker/two"] = SOURCE_BYTES + 6.toByte()
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/one", "one.jpg"))
        photos.uploadSelected(UserSelectedPhoto("content://picker/two", "two.jpg"))
        withTimeout(5_000) { photos.runUserUploads() }
        assertEquals(2, icloud.uploadStarts)
        assertEquals(2, photos.observeTransfers().first().count { it.state == TransferViewState.VERIFIED })
        assertFalse(photos.hasPendingUserUploads())
    }

    @Test
    fun cancelQueuedManualUploadSurvivesRestart() = runBlocking {
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/canceled", "canceled.jpg"))
        photos.cancelUserUploads()
        val restarted = companion()
        restarted.wake(WakeReason.BACKGROUND)
        restarted.runUserUploads()
        assertEquals(0, icloud.uploadStarts)
        assertEquals(TransferViewState.NEEDS_ATTENTION, restarted.observeTransfers().first().single().state)
        assertFalse(restarted.hasPendingUserUploads())
        assertNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
    }

    @Test
    fun cancelDuringPreparationNeverStartsTheUpload() = runBlocking {
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/preparing", "preparing.jpg"))
        icloud.beforePrepare = { runBlocking { photos.cancelUserUploads() } }
        photos.runUserUploads()
        assertEquals(0, icloud.uploadStarts)
        assertEquals(1, icloud.uploadCancels)
        assertFalse(photos.hasPendingUserUploads())
        assertNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
    }

    @Test
    fun cancelSendingManualUploadPreventsSafeResumeAfterRestart() = runBlocking {
        val started = CompletableDeferred<Unit>()
        icloud.feedLags = true
        icloud.resumeWithoutJournal = true
        icloud.beforeStart = { started.complete(Unit); awaitCancellation() }
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/sending", "sending.jpg"))
        val run = launch { photos.runUserUploads() }
        try {
            withTimeout(5_000) { started.await(); photos.cancelUserUploads() }
        } finally { run.cancelAndJoin() }
        val restarted = companion()
        restarted.wake(WakeReason.BACKGROUND)
        restarted.runUserUploads()
        assertEquals(1, icloud.uploadStarts)
        assertFalse(restarted.hasPendingUserUploads())
        assertNotNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
        assertTrue(
            database.transferDao().findTransfer(ticket.id.value)?.state in
                setOf(TransferState.OUTCOME_UNKNOWN, TransferState.RECONCILING, TransferState.READ_FAILURE),
        )
    }

    @Test
    fun cancelManualUploadsLeavesAutomaticBackupEnabled() = runBlocking {
        automaticAccess()
        val photos = enrolled(scope = BackupScope.CAMERA_JPEGS)
        photos.uploadSelected(UserSelectedPhoto("content://picker/cancel-manual", "manual.jpg"))
        photos.cancelUserUploads()
        photos.wake(WakeReason.BACKGROUND)
        assertEquals(1, icloud.uploadStarts)
        assertTrue(database.backupDao().findEnabledBackupEnrollment(TestICloud.ACCOUNT)?.enabled == true)
        assertEquals(1, photos.observeTransfers().first().count { it.state == TransferViewState.NEEDS_ATTENTION })
        assertEquals(1, photos.observeTransfers().first().count { it.state == TransferViewState.VERIFIED })
    }

    @Test
    fun acceptedUploadRequiresFreshExactRemoteBytesBeforeVerified() = runBlocking {
        val photos = companion()

        photos.uploadSelected(UserSelectedPhoto("content://picker/one", "one.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)

        val transfer = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.VERIFIED, transfer.state)
        assertNotNull(transfer.verifiedAtEpochMillis)
        assertEquals(1, icloud.uploadStarts)
        assertEquals(SOURCE_BYTES.toList(), icloud.sentBytes.values.single().toList())
        val storedTransfer = requireNotNull(database.transferDao().findTransfer(transfer.id.value))
        val stagedSource = requireNotNull(database.transferDao().findStagedSource(storedTransfer.stagedSourceId))
        assertNotNull(stagedSource.releasedAtEpochMillis)
        assertEquals(NOW - 1234, stagedSource.lastModifiedAtEpochMillis)
        assertEquals(NOW - 1234, icloud.preparedDates.last().second)
    }

    @Test
    fun processingJobSurvivesRestartAndStillNeedsExactOriginalVerification() = runBlocking {
        icloud.processingStatus = UploadProcessingStatus.Processing(95)
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/processing", "processing.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        val row = requireNotNull(database.transferDao().findTransfer(ticket.id.value))
        assertEquals("job", database.transferDao().findAcceptance(requireNotNull(row.activeAttemptId))?.uploadJobId)
        assertEquals(TransferViewState.CHECKING_ICLOUD, photos.observeTransfers().first().single().state)
        assertEquals(0, icloud.candidateReads)
        assertEquals(1, icloud.uploadStarts)

        clock = requireNotNull(row.reconciliationDueAtEpochMillis) + 1
        icloud.processingStatus = UploadProcessingStatus.Complete
        val restarted = companion()
        restarted.wake(WakeReason.PROCESS_STARTED)
        assertEquals(TransferViewState.VERIFIED, restarted.observeTransfers().first().single().state)
        assertEquals(1, icloud.candidateReads)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun processingFailureIsTerminalAndNeverReplaysOrAuthorizesCleanup() = runBlocking {
        icloud.processingStatus = UploadProcessingStatus.Failed(500)
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/failed", "failed.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        photos.wake(WakeReason.PROCESS_STARTED)
        val transfer = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.UNRESOLVED, transfer.state)
        assertNull(transfer.verifiedAtEpochMillis)
        assertEquals(StoredMessage.UPLOAD_PROCESSING_FAILED.code, transfer.message)
        assertEquals(0, icloud.candidateReads)
        assertEquals(1, icloud.uploadStarts)
        // Uncertain uploads give their write slot back; the suppression of their bytes keeps them from being sent twice.
        assertNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
        photos.continuePastUnresolved(ticket.id)
        assertTrue(runCatching { photos.uploadSelected(UserSelectedPhoto("content://picker/failed-again", "failed.jpg")) }.isFailure)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun statusEndpointFailureFallsBackToAuthoritativeCatalogAndOriginalHash() = runBlocking {
        icloud.statusReadFails = true
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/status-down", "status-down.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals(1, icloud.candidateReads)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun processingCannotHoldWriteSlotForeverAfterDeadline() = runBlocking {
        icloud.feedLags = true
        icloud.processingStatus = UploadProcessingStatus.Processing(95)
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/stuck", "stuck.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        clock = requireNotNull(database.transferDao().findTransfer(ticket.id.value)?.reconciliationDeadlineEpochMillis) + 1
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.UNRESOLVED, photos.observeTransfers().first().single().state)
        assertEquals(1, icloud.candidateReads)
        assertEquals(1, icloud.uploadStarts)
        photos.continuePastUnresolved(ticket.id)
        assertNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
    }

    @Test
    fun freshStageIsNotMisclassifiedAsCrashOrphan() {
        val fresh = java.io.File(context.filesDir, "upload_staging/00000000-0000-0000-0000-000000000001.jpeg")
            .apply { writeBytes(byteArrayOf(1)) }

        assertEquals(0, staging.sweepOrphans(emptySet()))
        assertTrue(fresh.exists())
        assertEquals(1, staging.sweepOrphans(emptySet(), minimumAgeMillis = 0))
        assertFalse(fresh.exists())
    }

    @Test
    fun lostUploadResponseIsNeverReplayed() = runBlocking {
        losesTheResponse()
        val photos = companion()

        photos.uploadSelected(UserSelectedPhoto("content://picker/lost", "lost.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        photos.wake(WakeReason.USER_REQUESTED)

        val transfer = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.CHECKING_ICLOUD, transfer.state)
        assertEquals(1, icloud.uploadStarts)
        assertNotNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
    }

    @Test
    fun startupTurnsSendingIntoUnknownWithoutCallingNetwork() = runBlocking {
        icloud.feedLags = true
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/recovery", "recovery.jpg"))
        val dao = database.transferDao()
        val transfer = requireNotNull(dao.findTransfer(ticket.id.value))
        val lease = "test-lease"
        assertEquals(1, dao.claimReady(transfer.transferId, transfer.stateVersion, lease, NOW + 1_000, NOW))
        val claimed = requireNotNull(dao.findTransfer(transfer.transferId))
        val attemptId = "attempt-recovery"
        database.withTransaction {
            dao.insertAttempt(
                UploadAttemptEntity(
                    attemptId, claimed.transferId, claimed.stagedSourceId, claimed.accountId, claimed.authEpoch,
                    claimed.operationFence, "before", null, NOW,
                ),
            )
            dao.acquireWriteSlot(AccountWriteSlotEntity(TestICloud.ACCOUNT, attemptId, claimed.authEpoch, NOW))
            check(
                dao.armSending(
                    claimed.transferId, claimed.stateVersion, lease, claimed.accountId, claimed.authEpoch,
                    claimed.operationFence, attemptId, NOW,
                ) == 1,
            )
        }

        photos.wake(WakeReason.PROCESS_STARTED)

        assertEquals(TransferViewState.CHECKING_ICLOUD, photos.observeTransfers().first().single().state)
        assertEquals(0, icloud.uploadStarts)
        assertNotNull(dao.findWriteSlot(TestICloud.ACCOUNT))
    }

    @Test
    fun corruptedStageCannotCrossInvocationBoundary() = runBlocking {
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/corrupt", "corrupt.jpg"))
        val transfer = requireNotNull(database.transferDao().findTransfer(ticket.id.value))
        val source = requireNotNull(database.transferDao().findStagedSource(transfer.stagedSourceId))
        java.io.File(context.filesDir, "upload_staging/${source.ownedFileToken}").writeBytes(byteArrayOf(1, 2, 3))

        runCatching { photos.wake(WakeReason.USER_REQUESTED) }

        assertEquals(0, icloud.uploadStarts)
        assertNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
        assertEquals(TransferViewState.NEEDS_ATTENTION, photos.observeTransfers().first().single().state)
    }

    @Test
    fun selectingTheSameExactBytesTwiceCreatesOnlyOneTransfer() = runBlocking {
        val photos = companion()

        photos.uploadSelected(UserSelectedPhoto("content://picker/one", "one.jpg"))
        val duplicate = runCatching { photos.uploadSelected(UserSelectedPhoto("content://picker/one-again", "one-again.jpg")) }

        assertTrue(duplicate.isFailure)
        assertEquals(1, photos.observeTransfers().first().size)
    }

    @Test
    fun exactMatchesAcrossPagesMustBeUniqueBeforeVerification() = runBlocking {
        icloud.feedPages = listOf(
            CandidatePage(listOf(candidate("master", "asset")), "page-two", moreComing = true),
            CandidatePage(listOf(candidate("master-two", "asset-two")), "done", moreComing = false),
        )
        icloud.stored["master"] = SOURCE_BYTES
        icloud.stored["master-two"] = SOURCE_BYTES
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/paged", "paged.jpg"))

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.CHECKING_ICLOUD, photos.observeTransfers().first().single().state)
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.UNRESOLVED, photos.observeTransfers().first().single().state)
        // Uncertain uploads give their write slot back; the suppression of their bytes keeps them from being sent twice.
        assertNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
        photos.continuePastUnresolved(ticket.id)
        assertEquals(TransferViewState.SKIPPED, photos.observeTransfers().first().single().state)
        assertNull(database.transferDao().findWriteSlot(TestICloud.ACCOUNT))
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun automaticBackupCanBeDisabledAndEnrolledAgain() = runBlocking {
        automaticAccess()
        val photos = enrolled(scope = BackupScope.CAMERA_JPEGS)
        photos.changeBackup(BackupChange.Disable)
        enrolled(photos, BackupScope.CAMERA_JPEGS)

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
    }

    @Test
    fun automaticBackupUsesSameVerifiedPipelineAndTrashCallbackIsDurable() = runBlocking {
        automaticAccess()
        val photos = companion()
        val draft = photos.beginBackupEnrollment(BackupScope.CAMERA_JPEGS)
        val effect = photos.acceptBackupDisclosure(draft.id)
        assertTrue(effect is BackupSetupEffect.RequestMediaPermissions)
        photos.finishBackupEnrollment(draft.id)

        photos.wake(WakeReason.USER_REQUESTED)

        val transfer = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.VERIFIED, transfer.state)
        assertEquals(LOCAL_MEDIA_ID, transfer.mediaId)
        assertEquals(1, icloud.uploadStarts)

        val proposal = photos.prepareTrash(setOf(LOCAL_MEDIA_ID))
        assertTrue(proposal.blockedReason == null)
        val handoff = photos.beginTrash(proposal.id)
        photos.recordTrashResult(handoff.attemptId, SystemConsentCallback.APPROVED)
        assertEquals(AccountChangeResult.Allowed, photos.accountWillChange())
    }

    @Test
    fun lostTrashCallbackBlocksAccountReplacement() = runBlocking {
        automaticAccess()
        val photos = enrolled(scope = BackupScope.CAMERA_JPEGS)
        photos.wake(WakeReason.USER_REQUESTED)
        val proposal = photos.prepareTrash(setOf(LOCAL_MEDIA_ID))
        photos.beginTrash(proposal.id)

        photos.wake(WakeReason.PROCESS_STARTED)

        assertTrue(photos.accountWillChange() is AccountChangeResult.Blocked)
    }

    @Test
    fun automaticBackupPausesOnMeteredForegroundAndResumesOnUnmetered() = runBlocking {
        var unmetered = false
        automaticAccess()
        val photos = enrolled(companion(policy = AutomaticBackupPolicy { unmetered }), BackupScope.CAMERA_JPEGS)
        photos.wake(WakeReason.FOREGROUND)
        assertEquals(0, icloud.uploadStarts)
        assertTrue(photos.observeTransfers().first().isEmpty())
        unmetered = true
        photos.wake(WakeReason.FOREGROUND)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun resumableAutomaticSendingDoesNotResumeOnMeteredNetwork() = runBlocking {
        var unmetered = true
        automaticAccess()
        dropsBeforeTheBody(uploads = 2)
        icloud.feedLags = true
        val photos = enrolled(companion(policy = AutomaticBackupPolicy { unmetered }), BackupScope.CAMERA_JPEGS)
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(1, icloud.uploadStarts)
        unmetered = false
        photos.wake(WakeReason.PROCESS_STARTED)
        assertEquals(1, icloud.uploadStarts)
        val transfer = photos.observeTransfers().first().single()
        assertEquals(TransferState.SENDING, database.transferDao().findTransfer(transfer.id.value)?.state)
        unmetered = true
        photos.wake(WakeReason.FOREGROUND)
        assertEquals(2, icloud.uploadStarts)
    }

    @Test
    fun automaticReconciliationWaitsForUnmeteredWithoutSchedulingBusyLoop() = runBlocking {
        var unmetered = true
        automaticAccess()
        losesTheResponse()
        val photos = enrolled(companion(policy = AutomaticBackupPolicy { unmetered }), BackupScope.CAMERA_JPEGS)
        photos.wake(WakeReason.USER_REQUESTED)
        val row = requireNotNull(database.transferDao().findTransfer(photos.observeTransfers().first().single().id.value))
        database.transferDao().markReadFailure(row.transferId, requireNotNull(row.activeAttemptId), NOW, NOW, "Check pending")
        val before = icloud.candidateReads
        unmetered = false
        val wake = photos.wake(WakeReason.FOREGROUND)
        assertEquals(before, icloud.candidateReads)
        assertFalse(wake.moreWorkScheduled)
        unmetered = true
        photos.wake(WakeReason.FOREGROUND)
        assertTrue(icloud.candidateReads > before)
    }

    @Test
    fun authorizationLostDuringResumePreservesSafeJournalState() = runBlocking {
        dropsBeforeTheBody()
        icloud.feedLags = true
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/auth-race", "auth-race.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        icloud.beforePrepare = {
            icloud.authorized = false
            error("Session became offline")
        }
        photos.wake(WakeReason.USER_TRANSFER)
        val row = requireNotNull(database.transferDao().findTransfer(photos.observeTransfers().first().single().id.value))
        assertEquals(TransferState.SENDING, row.state)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun deterministicResumeFailureEndsInReconciliationInsteadOfLooping() = runBlocking {
        dropsBeforeTheBody()
        icloud.feedLags = true
        val photos = companion()
        photos.uploadSelected(UserSelectedPhoto("content://picker/changed", "changed.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        // The protocol's own checks fail the same way on every attempt, e.g. when the source file changed.
        icloud.beforePrepare = { error("Upload filename changed") }
        photos.wake(WakeReason.USER_TRANSFER)
        val row = requireNotNull(database.transferDao().findTransfer(photos.observeTransfers().first().single().id.value))
        assertTrue(row.state != TransferState.SENDING)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun futureReconciliationSchedulesItsDueTime() = runBlocking {
        val times = mutableListOf<Long>()
        val scheduler = object : WakeupScheduler {
            override suspend fun scheduleSoon() = Unit
            override suspend fun scheduleAt(notBeforeEpochMillis: Long) { times += notBeforeEpochMillis }
            override suspend fun setAutomaticBackupEnabled(enabled: Boolean) = Unit
        }
        losesTheResponse()
        val photos = companion(scheduler = scheduler)
        photos.uploadSelected(UserSelectedPhoto("content://picker/future", "future.jpg"))
        photos.wake(WakeReason.USER_REQUESTED)
        assertTrue(times.any { it > NOW })
    }

    @Test
    fun lostTrashCallbackRequiresRebootAndReadableStateBeforeAccountReplacement() = runBlocking {
        automaticAccess()
        val photos = enrolled(scope = BackupScope.CAMERA_JPEGS)
        photos.wake(WakeReason.USER_REQUESTED)
        photos.beginTrash(photos.prepareTrash(setOf(LOCAL_MEDIA_ID)).id)
        phone.trashState = LocalTrashState(false, null)
        photos.wake(WakeReason.PROCESS_STARTED)
        assertTrue(photos.accountWillChange() is AccountChangeResult.Blocked)
        phone.boot = "2"
        phone.trashState = null
        photos.wake(WakeReason.PROCESS_STARTED)
        assertTrue(photos.accountWillChange() is AccountChangeResult.Blocked)
        phone.trashState = LocalTrashState(false, null)
        photos.wake(WakeReason.FOREGROUND)
        assertEquals(AccountChangeResult.Allowed, photos.accountWillChange())
    }

    private companion object {
        const val LOCAL_MEDIA_ID = "device:external:7"
        const val RESOURCE_ID = "resource"
        val SOURCE_BYTES = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 1, 2, 3, 4, 5)

        fun candidate(master: String, asset: String) = RemotePairCandidate(
            RemoteRecordRef(master, "master-tag"), RemoteRecordRef(asset, "asset-tag"),
            relationIsCurrent = true, masterDeleted = false, assetDeleted = false, originalResourceIdentity = RESOURCE_ID,
        )
    }
}
