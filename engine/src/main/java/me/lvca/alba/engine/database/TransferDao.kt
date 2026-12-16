package me.lvca.alba.engine.database

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow
import me.lvca.alba.engine.model.StoredMessage

data class TransferProjection(
    val transferId: String,
    val mediaId: String?,
    val displayName: String,
    val state: TransferState,
    val byteCount: Long,
    val updatedAtEpochMillis: Long,
    val verifiedAtEpochMillis: Long?,
    val message: String?,
    val authorityType: String = "MANUAL",
    val activeAttemptId: String? = null,
    val automaticRetries: Int = 0,
    val notBeforeEpochMillis: Long? = null,
    val failureReason: String? = null,
)

data class ReleasableStageProjection(
    val stagedSourceId: String,
    val ownedFileToken: String,
)

/** The upload state machine: staged sources, transfers, attempts, the per-account write slot and suppressions. */
@Dao
interface TransferDao {
    @Transaction
    @Query(
        """
        SELECT t.transferId, t.mediaId, t.displayName, t.state,
               s.byteCount, t.updatedAtEpochMillis, t.verifiedAtEpochMillis, t.message,
               t.authorityType, t.activeAttemptId, t.automaticRetries, t.notBeforeEpochMillis, t.failureReason
        FROM transfers t
        JOIN staged_sources s ON s.stagedSourceId = t.stagedSourceId
        JOIN accounts a ON a.accountId = t.accountId AND a.active = 1
        ORDER BY t.updatedAtEpochMillis DESC, t.transferId DESC
        """,
    )
    fun observeTransfers(): Flow<List<TransferProjection>>

    @Query(
        """
        UPDATE transfers
        SET state = 'NEEDS_ATTENTION', stateVersion = stateVersion + 1,
            updatedAtEpochMillis = :now, message = :message
        WHERE accountId = :accountId AND state = 'READY'
        """,
    )
    suspend fun markReadyTransfersNeedAttention(accountId: String, now: Long, message: String): Int

    @Query(
        """
        UPDATE transfers
        SET state = 'NEEDS_ATTENTION', stateVersion = stateVersion + 1,
            updatedAtEpochMillis = :now, message = :message
        WHERE accountId = :accountId AND authorityType = 'AUTOMATIC' AND state = 'READY'
        """,
    )
    suspend fun markReadyAutomaticTransfersNeedAttention(accountId: String, now: Long, message: String): Int

    @Query("""
        UPDATE transfers SET state = 'NEEDS_ATTENTION', stateVersion = stateVersion + 1,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            updatedAtEpochMillis = :now, message = :message
        WHERE accountId = :accountId AND authorityType = 'MANUAL' AND state = 'READY'
    """)
    suspend fun cancelReadyManualTransfers(
        accountId: String,
        now: Long,
        message: String = StoredMessage.UPLOAD_CANCELED_SELECT_THE_FILE_AGAIN_TO_UPLOAD_IT.code,
    ): Int

    @Query("SELECT COUNT(*) FROM transfers WHERE accountId = :accountId AND authorityType = 'MANUAL' AND state IN ('READY', 'SENDING')")
    suspend fun countPendingManualTransfers(accountId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertStagedSource(source: StagedSourceEntity)

    @Query("SELECT * FROM staged_sources WHERE stagedSourceId = :sourceId")
    suspend fun findStagedSource(sourceId: String): StagedSourceEntity?

    @Query("SELECT ownedFileToken FROM staged_sources WHERE releasedAtEpochMillis IS NULL")
    suspend fun findOwnedStageTokens(): List<String>

    @Query(
        """
        SELECT s.stagedSourceId, s.ownedFileToken FROM staged_sources s
        JOIN transfers t ON t.stagedSourceId = s.stagedSourceId
        WHERE t.state IN ('VERIFIED', 'ABANDONED', 'NEEDS_ATTENTION', 'UNSUPPORTED')
          AND s.releasedAtEpochMillis IS NULL
        """,
    )
    suspend fun findReleasableStages(): List<ReleasableStageProjection>

    @Query(
        """
        UPDATE staged_sources
        SET releasedAtEpochMillis = :releasedAt
        WHERE stagedSourceId IN (:sourceIds) AND releasedAtEpochMillis IS NULL
        """,
    )
    suspend fun markStagesReleased(sourceIds: List<String>, releasedAt: Long): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertTransfer(transfer: TransferEntity)

    @Query("SELECT * FROM transfers WHERE transferId = :transferId")
    suspend fun findTransfer(transferId: String): TransferEntity?

    @Query(
        """
        SELECT t.transferId FROM transfers t
        JOIN staged_sources s ON s.stagedSourceId = t.stagedSourceId
        WHERE t.accountId = :accountId AND s.sha256Hex = :sha256Hex
          AND t.state NOT IN ('NEEDS_ATTENTION', 'UNSUPPORTED', 'ABANDONED')
        ORDER BY t.createdAtEpochMillis DESC LIMIT 1
        """,
    )
    suspend fun findExistingTransferForBytes(accountId: String, sha256Hex: String): String?

    @Query(
        """
        SELECT t.* FROM transfers t
        JOIN staged_sources s ON s.stagedSourceId = t.stagedSourceId
        WHERE t.accountId = :accountId AND t.state = 'READY'
          AND (t.authorityType != 'AUTOMATIC' OR
               (s.mimeType LIKE 'video/%' AND :allowAutomaticVideos) OR
               (s.mimeType NOT LIKE 'video/%' AND :allowAutomaticPhotos))
          AND (:allowManual OR t.authorityType != 'MANUAL')
          AND (t.authorityType != 'AUTOMATIC' OR s.byteCount <= :maxAutomaticBytes)
          AND (t.leaseExpiresAtEpochMillis IS NULL OR t.leaseExpiresAtEpochMillis < :now)
          AND (t.notBeforeEpochMillis IS NULL OR t.notBeforeEpochMillis <= :now)
        ORDER BY CASE t.authorityType WHEN 'MANUAL' THEN 0 ELSE 1 END,
                 t.createdAtEpochMillis, t.transferId
        LIMIT 1
        """,
    )
    suspend fun findNextReady(
        accountId: String,
        now: Long,
        allowAutomaticPhotos: Boolean = true,
        allowAutomaticVideos: Boolean = allowAutomaticPhotos,
        allowManual: Boolean = true,
        /** Automatic items larger than this wait for a long run on an unmetered network. */
        maxAutomaticBytes: Long = Long.MAX_VALUE,
    ): TransferEntity?

    @Query(
        """
        UPDATE transfers
        SET leaseToken = :leaseToken,
            leaseExpiresAtEpochMillis = :leaseExpiresAt,
            stateVersion = stateVersion + 1,
            updatedAtEpochMillis = :now
        WHERE transferId = :transferId AND state = 'READY'
          AND stateVersion = :expectedVersion
          AND (leaseExpiresAtEpochMillis IS NULL OR leaseExpiresAtEpochMillis < :now)
        """,
    )
    suspend fun claimReady(
        transferId: String,
        expectedVersion: Long,
        leaseToken: String,
        leaseExpiresAt: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE transfers
        SET leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            stateVersion = stateVersion + 1, updatedAtEpochMillis = :now,
            message = :message
        WHERE transferId = :transferId AND state = 'READY' AND leaseToken = :leaseToken
        """,
    )
    suspend fun releaseReadyLease(transferId: String, leaseToken: String, now: Long, message: String): Int

    /** Lets go of a leased READY transfer that may not start before [notBefore], as while the iCloud library is read. */
    @Query(
        """
        UPDATE transfers
        SET leaseToken = NULL, leaseExpiresAtEpochMillis = NULL, notBeforeEpochMillis = :notBefore,
            existingCopyFirstFailureAtEpochMillis = COALESCE(existingCopyFirstFailureAtEpochMillis, :firstFailureAt),
            stateVersion = stateVersion + 1, updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND state = 'READY' AND leaseToken = :leaseToken
        """,
    )
    suspend fun deferReadyLease(
        transferId: String,
        leaseToken: String,
        notBefore: Long,
        now: Long,
        message: String,
        firstFailureAt: Long? = null,
    ): Int

    /** Keeps a leased READY transfer leased until [expiresAt]; 0 when the lease was lost meanwhile. */
    @Query(
        """
        UPDATE transfers SET leaseExpiresAtEpochMillis = :expiresAt
        WHERE transferId = :transferId AND state = 'READY' AND leaseToken = :leaseToken
        """,
    )
    suspend fun extendReadyLease(transferId: String, leaseToken: String, expiresAt: Long): Int

    /** Records what the look in the iCloud library found for a leased READY transfer that will now upload. */
    @Query(
        """
        UPDATE transfers SET existingCopyCheck = :result, updatedAtEpochMillis = :now
        WHERE transferId = :transferId AND state = 'READY' AND leaseToken = :leaseToken
        """,
    )
    suspend fun noteExistingCopyCheck(transferId: String, leaseToken: String, result: String, now: Long): Int

    /** A leased READY transfer whose exact bytes are already in the iCloud library is backed up without an attempt. */
    @Query(
        """
        UPDATE transfers
        SET state = 'VERIFIED', stateVersion = stateVersion + 1, existingCopyCheck = :result,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL, notBeforeEpochMillis = NULL,
            verifiedAtEpochMillis = :verifiedAt, updatedAtEpochMillis = :verifiedAt, message = :message
        WHERE transferId = :transferId AND state = 'READY' AND leaseToken = :leaseToken AND activeAttemptId IS NULL
        """,
    )
    suspend fun markAlreadyInICloud(transferId: String, leaseToken: String, verifiedAt: Long, result: String, message: String): Int

    @Query(
        """
        UPDATE transfers
        SET state = 'NEEDS_ATTENTION', stateVersion = stateVersion + 1,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND state = 'READY' AND leaseToken = :leaseToken
        """,
    )
    suspend fun markLeasedTransferNeedsAttention(
        transferId: String,
        leaseToken: String,
        now: Long,
        message: String,
    ): Int

    @Query(
        """
        UPDATE transfers
        SET state = 'SENDING', activeAttemptId = :attemptId,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            stateVersion = stateVersion + 1, updatedAtEpochMillis = :now,
            message = :message
        WHERE transferId = :transferId AND state = 'READY'
          AND stateVersion = :expectedVersion AND leaseToken = :leaseToken
          AND accountId = :accountId AND authEpoch = :authEpoch
          AND operationFence = :operationFence
        """,
    )
    suspend fun armSending(
        transferId: String,
        expectedVersion: Long,
        leaseToken: String,
        accountId: String,
        authEpoch: Long,
        operationFence: Long,
        attemptId: String,
        now: Long,
        message: String = StoredMessage.UPLOADING_TO_ICLOUD.code,
    ): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAttempt(attempt: UploadAttemptEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun acquireWriteSlot(slot: AccountWriteSlotEntity)

    /** Any one of the account's write slots; null when none is held. */
    @Query("SELECT * FROM account_write_slots WHERE accountId = :accountId ORDER BY acquiredAtEpochMillis LIMIT 1")
    suspend fun findWriteSlot(accountId: String): AccountWriteSlotEntity?

    @Query("SELECT * FROM account_write_slots WHERE accountId = :accountId ORDER BY acquiredAtEpochMillis")
    suspend fun findWriteSlots(accountId: String): List<AccountWriteSlotEntity>

    @Query("SELECT COUNT(*) FROM account_write_slots WHERE accountId = :accountId")
    suspend fun countWriteSlots(accountId: String): Int

    /** Automatic items READY and not leased by an upload: what discovery has queued ahead of the uploads. */
    @Query(
        """
        SELECT COUNT(*) FROM transfers t
        JOIN staged_sources s ON s.stagedSourceId = t.stagedSourceId
        WHERE t.accountId = :accountId AND t.state = 'READY' AND t.authorityType = 'AUTOMATIC'
          AND s.byteCount <= :maxAutomaticBytes
          AND (t.leaseExpiresAtEpochMillis IS NULL OR t.leaseExpiresAtEpochMillis < :now)
        """,
    )
    suspend fun countQueuedAutomatic(accountId: String, now: Long, maxAutomaticBytes: Long = Long.MAX_VALUE): Int

    @Query("DELETE FROM account_write_slots WHERE accountId = :accountId AND attemptId = :attemptId")
    suspend fun releaseWriteSlot(accountId: String, attemptId: String): Int

    @Query("SELECT * FROM upload_attempts WHERE attemptId = :attemptId")
    suspend fun findAttempt(attemptId: String): UploadAttemptEntity?

    @Query("SELECT * FROM upload_acceptances WHERE attemptId = :attemptId")
    suspend fun findAcceptance(attemptId: String): UploadAcceptanceEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAcceptance(acceptance: UploadAcceptanceEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUncertainty(uncertainty: UploadUncertaintyEntity): Long

    @Query(
        """
        UPDATE transfers
        SET state = 'RECONCILING', stateVersion = stateVersion + 1,
            reconciliationDueAtEpochMillis = :dueAt,
            reconciliationDeadlineEpochMillis = COALESCE(reconciliationDeadlineEpochMillis, :deadline),
            updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state IN ('SENDING', 'OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
        """,
    )
    suspend fun markReconciling(
        transferId: String,
        attemptId: String,
        dueAt: Long,
        deadline: Long,
        now: Long,
        message: String = StoredMessage.CHECKING_THE_EXACT_ORIGINAL_IN_ICLOUD.code,
    ): Int

    @Query(
        """
        UPDATE transfers
        SET state = 'OUTCOME_UNKNOWN', stateVersion = stateVersion + 1,
            reconciliationDueAtEpochMillis = :now,
            reconciliationDeadlineEpochMillis = COALESCE(reconciliationDeadlineEpochMillis, :deadline),
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            updatedAtEpochMillis = :now,
            message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state = 'SENDING'
        """,
    )
    suspend fun markOutcomeUnknown(
        transferId: String,
        attemptId: String,
        now: Long,
        deadline: Long,
        message: String = StoredMessage.UPLOAD_RESULT_WAS_LOST_ALBA_WILL_CHECK_ICLOUD_WITHOUT_UPLOADING_AGAIN.code,
    ): Int

    @Query("SELECT * FROM transfers WHERE state = 'SENDING'")
    suspend fun findInterruptedSending(): List<TransferEntity>

    /**
     * The attempt was proven never to have reached iCloud: the transfer is READY again, without an attempt, after
     * [notBefore]. Its staged original is kept, and the next attempt links back to this one.
     */
    @Query(
        """
        UPDATE transfers
        SET state = 'READY', stateVersion = stateVersion + 1, activeAttemptId = NULL,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            reconciliationDueAtEpochMillis = NULL, reconciliationDeadlineEpochMillis = NULL,
            reconciliationChangeToken = NULL,
            automaticRetries = automaticRetries + 1, notBeforeEpochMillis = :notBefore,
            updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state IN ('OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
        """,
    )
    suspend fun retryAfterProvenNotReceived(
        transferId: String,
        attemptId: String,
        notBefore: Long,
        now: Long,
        message: String = StoredMessage.UPLOAD_INTERRUPTED_TRYING_AGAIN.code,
    ): Int

    /**
     * iCloud refused [attemptId]'s file for good when it was registered: nothing of it is in the library, and the same
     * bytes would be refused again. The transfer stops without its attempt, with [failureReason] kept; the user may retry.
     */
    @Query(
        """
        UPDATE transfers
        SET state = 'UNSUPPORTED', stateVersion = stateVersion + 1, activeAttemptId = NULL,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL, notBeforeEpochMillis = NULL,
            failureReason = :failureReason, updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId AND state = 'SENDING'
        """,
    )
    suspend fun rejectSending(transferId: String, attemptId: String, now: Long, failureReason: String, message: String): Int

    /** A transfer that stopped (NEEDS_ATTENTION) did so for good, for [failureReason]. */
    @Query(
        """
        UPDATE transfers SET failureReason = :failureReason, message = :message, updatedAtEpochMillis = :now
        WHERE transferId = :transferId AND state = 'NEEDS_ATTENTION' AND activeAttemptId IS NULL
        """,
    )
    suspend fun markStoppedFor(transferId: String, failureReason: String, message: String, now: Long): Int

    /** The user asked to try now: items waiting out a retry backoff may start at once. Returns how many. */
    @Query(
        """
        UPDATE transfers SET notBeforeEpochMillis = NULL, stateVersion = stateVersion + 1, updatedAtEpochMillis = :now
        WHERE accountId = :accountId AND state = 'READY' AND notBeforeEpochMillis > :now
        """,
    )
    suspend fun clearRetryBackoff(accountId: String, now: Long): Int

    /** An attempt armed but never sent: the transfer goes to [state] without it, as if it had not been armed. */
    @Query(
        """
        UPDATE transfers
        SET state = :state, stateVersion = stateVersion + 1, activeAttemptId = NULL,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId AND state = 'SENDING'
        """,
    )
    suspend fun releaseUnsentAttempt(transferId: String, attemptId: String, state: TransferState, now: Long, message: String): Int

    /** When the first READY transfer waiting out a retry backoff may start, if any is waiting. */
    @Query("""
        SELECT MIN(notBeforeEpochMillis) FROM transfers
        WHERE accountId = :accountId AND state = 'READY' AND notBeforeEpochMillis > :now
          AND (:allowManual OR authorityType != 'MANUAL') AND (:allowAutomatic OR authorityType != 'AUTOMATIC')
    """)
    suspend fun earliestRetryDue(accountId: String, now: Long, allowAutomatic: Boolean = true, allowManual: Boolean = true): Long?

    /** The transfer's most recent attempt, which a fresh attempt names as its predecessor. */
    @Query("SELECT attemptId FROM upload_attempts WHERE transferId = :transferId ORDER BY authorizedAtEpochMillis DESC, attemptId DESC LIMIT 1")
    suspend fun findLatestAttemptId(transferId: String): String?

    @Query(
        """
        SELECT * FROM transfers
        WHERE accountId = :accountId AND (:allowAutomatic OR authorityType != 'AUTOMATIC')
          AND state IN ('OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
          AND (reconciliationDueAtEpochMillis IS NULL OR reconciliationDueAtEpochMillis <= :now)
        ORDER BY updatedAtEpochMillis, transferId
        LIMIT 1
        """,
    )
    suspend fun findNextReconciliation(accountId: String, now: Long, allowAutomatic: Boolean = true): TransferEntity?

    @Query(
        """
        UPDATE transfers
        SET state = 'READ_FAILURE', stateVersion = stateVersion + 1,
            reconciliationDueAtEpochMillis = :dueAt, updatedAtEpochMillis = :now,
            message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state IN ('OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
        """,
    )
    suspend fun markReadFailure(
        transferId: String,
        attemptId: String,
        dueAt: Long,
        now: Long,
        message: String,
    ): Int

    @Query(
        """
        UPDATE transfers
        SET reconciliationChangeToken = :changeToken,
            reconciliationDueAtEpochMillis = :dueAt,
            state = 'RECONCILING', stateVersion = stateVersion + 1,
            updatedAtEpochMillis = :now
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state IN ('OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
        """,
    )
    suspend fun advanceReconciliationToken(
        transferId: String,
        attemptId: String,
        changeToken: String,
        dueAt: Long,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE transfers
        SET state = :state, stateVersion = stateVersion + 1,
            reconciliationDueAtEpochMillis = NULL, updatedAtEpochMillis = :now,
            unresolvedSinceEpochMillis = COALESCE(unresolvedSinceEpochMillis, :now), healCheckedAtEpochMillis = NULL,
            failureReason = :failureReason, message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state IN ('OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
        """,
    )
    suspend fun markUnresolvedTerminal(
        transferId: String,
        attemptId: String,
        state: TransferState,
        now: Long,
        message: String,
        failureReason: String? = null,
    ): Int

    /** Uncertain uploads of the account, the one looked for longest ago first. */
    @Query(
        """
        SELECT * FROM transfers
        WHERE accountId = :accountId AND state IN ('AMBIGUOUS', 'NOT_OBSERVED') AND activeAttemptId IS NOT NULL
        ORDER BY COALESCE(healCheckedAtEpochMillis, 0), transferId
        """,
    )
    suspend fun findUnresolved(accountId: String): List<TransferEntity>

    /** The uncertain upload was looked for in the refreshed library at [checkedAt] and is still uncertain. */
    @Query(
        """
        UPDATE transfers SET healCheckedAtEpochMillis = :checkedAt
        WHERE transferId = :transferId AND activeAttemptId = :attemptId AND state IN ('AMBIGUOUS', 'NOT_OBSERVED')
        """,
    )
    suspend fun noteHealChecked(transferId: String, attemptId: String, checkedAt: Long): Int

    /** Several iCloud items could be the upload that was not observed: it stays uncertain, now as ambiguous. */
    @Query(
        """
        UPDATE transfers
        SET state = 'AMBIGUOUS', stateVersion = stateVersion + 1, healCheckedAtEpochMillis = :now,
            updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId AND state = 'NOT_OBSERVED'
        """,
    )
    suspend fun markNotObservedAmbiguous(transferId: String, attemptId: String, now: Long, message: String): Int

    /** A unique copy of the uncertain upload appeared in iCloud: it is verified after all. */
    @Query(
        """
        UPDATE transfers
        SET state = 'VERIFIED', stateVersion = stateVersion + 1, unresolvedSinceEpochMillis = NULL,
            healCheckedAtEpochMillis = NULL, verifiedAtEpochMillis = :verifiedAt, updatedAtEpochMillis = :verifiedAt,
            message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId AND state IN ('AMBIGUOUS', 'NOT_OBSERVED')
        """,
    )
    suspend fun markHealed(
        transferId: String,
        attemptId: String,
        verifiedAt: Long,
        message: String = StoredMessage.VERIFIED_IN_ICLOUD.code,
    ): Int

    /**
     * No copy of the upload appeared in iCloud for the whole healing window, and nothing in the library could be it: the
     * transfer is READY again without its attempt, and the next attempt names it as its predecessor.
     */
    @Query(
        """
        UPDATE transfers
        SET state = 'READY', stateVersion = stateVersion + 1, activeAttemptId = NULL,
            leaseToken = NULL, leaseExpiresAtEpochMillis = NULL,
            reconciliationDueAtEpochMillis = NULL, reconciliationDeadlineEpochMillis = NULL,
            reconciliationChangeToken = NULL, notBeforeEpochMillis = NULL,
            unresolvedSinceEpochMillis = NULL, healCheckedAtEpochMillis = NULL, existingCopyCheck = :existingCopyCheck,
            automaticRetries = 0,
            updatedAtEpochMillis = :now, message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId AND state = 'NOT_OBSERVED'
          AND failureReason IS NULL
        """,
    )
    suspend fun reuploadNotObserved(
        transferId: String,
        attemptId: String,
        now: Long,
        existingCopyCheck: String,
        message: String = StoredMessage.NO_COPY_APPEARED_IN_ICLOUD_UPLOADING_AGAIN.code,
    ): Int

    /** The uncertainty of [attemptId] is settled: its bytes may be uploaded or staged again. */
    @Query("UPDATE upload_suppressions SET active = 0 WHERE attemptId = :attemptId AND active = 1")
    suspend fun deactivateSuppressions(attemptId: String): Int

    @Query(
        """
        UPDATE transfers
        SET state = 'ABANDONED', stateVersion = stateVersion + 1,
            updatedAtEpochMillis = :now,
            message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state IN ('AMBIGUOUS', 'NOT_OBSERVED')
        """,
    )
    suspend fun abandonUnresolved(transferId: String, attemptId: String, now: Long, message: String = StoredMessage.THIS_UNCERTAIN_ITEM_REMAINS_BLOCKED_FROM_UPLOAD_OTHER_PHOTOS_MAY_CONTINUE.code): Int

    @Query(
        """
        UPDATE transfers
        SET state = 'VERIFIED', stateVersion = stateVersion + 1,
            reconciliationDueAtEpochMillis = NULL,
            verifiedAtEpochMillis = :verifiedAt, updatedAtEpochMillis = :verifiedAt,
            message = :message
        WHERE transferId = :transferId AND activeAttemptId = :attemptId
          AND state IN ('OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
        """,
    )
    suspend fun markVerified(
        transferId: String,
        attemptId: String,
        verifiedAt: Long,
        message: String = StoredMessage.VERIFIED_IN_ICLOUD.code,
    ): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSuppression(suppression: UploadSuppressionEntity): Long

    @Query(
        """
        SELECT COUNT(*) FROM upload_suppressions
        WHERE accountId = :accountId AND active = 1
          AND (lineageKey = :lineageKey OR sha256Hex = :sha256Hex)
        """,
    )
    suspend fun countActiveSuppressions(accountId: String, lineageKey: String, sha256Hex: String): Int

    @Query("""
        SELECT MIN(COALESCE(reconciliationDueAtEpochMillis, :now)) FROM transfers
        WHERE accountId = :accountId AND (:allowAutomatic OR authorityType != 'AUTOMATIC') AND state IN ('OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
    """)
    suspend fun earliestReconciliationDue(accountId: String, now: Long, allowAutomatic: Boolean = true): Long?

    @Query("""
        SELECT COUNT(*) FROM transfers t
        JOIN staged_sources s ON s.stagedSourceId = t.stagedSourceId
        WHERE t.accountId = :accountId AND t.state = 'READY'
          AND (t.authorityType != 'AUTOMATIC' OR
               (s.mimeType LIKE 'video/%' AND :allowAutomaticVideos) OR
               (s.mimeType NOT LIKE 'video/%' AND :allowAutomaticPhotos))
          AND (:allowManual OR t.authorityType != 'MANUAL')
          AND (t.authorityType != 'AUTOMATIC' OR s.byteCount <= :maxAutomaticBytes)
          AND (t.notBeforeEpochMillis IS NULL OR t.notBeforeEpochMillis <= :now)
    """)
    suspend fun countRunnableReady(
        accountId: String,
        now: Long,
        allowAutomaticPhotos: Boolean,
        allowAutomaticVideos: Boolean = allowAutomaticPhotos,
        allowManual: Boolean = true,
        maxAutomaticBytes: Long = Long.MAX_VALUE,
    ): Int

    /** Every journal row for the phone item, of any state. */
    @Query("SELECT * FROM transfers WHERE accountId = :accountId AND mediaId = :mediaId")
    suspend fun findTransfersForMedia(accountId: String, mediaId: String): List<TransferEntity>

    /** Gives a skipped row a new reason; any row that is no longer skipped is left alone. */
    @Query("UPDATE transfers SET message = :message, updatedAtEpochMillis = :now WHERE transferId = :transferId AND state = 'UNSUPPORTED'")
    suspend fun updateSkipReason(transferId: String, message: String, now: Long): Int

    /**
     * Skipped automatic items with one of [messages], of [maxBytes] at most, oldest first: the files a conversion may be
     * queued or made for. Only rows with no attempt: nothing of them is in iCloud.
     */
    @Query(
        """
        SELECT t.* FROM transfers t JOIN staged_sources s ON s.stagedSourceId = t.stagedSourceId
        WHERE t.accountId = :accountId AND t.state = 'UNSUPPORTED' AND t.authorityType = 'AUTOMATIC' AND t.activeAttemptId IS NULL
          AND t.message IN (:messages) AND s.byteCount <= :maxBytes
        ORDER BY t.createdAtEpochMillis, t.transferId
        """,
    )
    suspend fun findSkippedWith(accountId: String, messages: List<String>, maxBytes: Long = Long.MAX_VALUE): List<TransferEntity>

    /** How many [findSkippedWith] finds. */
    @Query(
        """
        SELECT COUNT(*) FROM transfers t JOIN staged_sources s ON s.stagedSourceId = t.stagedSourceId
        WHERE t.accountId = :accountId AND t.state = 'UNSUPPORTED' AND t.authorityType = 'AUTOMATIC' AND t.activeAttemptId IS NULL
          AND t.message IN (:messages) AND s.byteCount <= :maxBytes
        """,
    )
    suspend fun countSkippedWith(accountId: String, messages: List<String>, maxBytes: Long = Long.MAX_VALUE): Int

    /**
     * Queues a converted copy of a stopped item that sent nothing (a skipped file, a failed conversion, or a converted
     * copy whose staged file is gone): it waits, skipped, until backup converts it.
     */
    @Query(
        """
        UPDATE transfers
        SET state = 'UNSUPPORTED', stateVersion = stateVersion + 1, failureReason = NULL, notBeforeEpochMillis = NULL,
            message = :message, updatedAtEpochMillis = :now
        WHERE transferId = :transferId AND state IN ('NEEDS_ATTENTION', 'UNSUPPORTED') AND activeAttemptId IS NULL
        """,
    )
    suspend fun queueConversion(transferId: String, now: Long, message: String): Int

    /** Items that stopped before any attempt was armed: nothing reached Apple, so staging them again is safe. */
    @Query(
        """
        SELECT * FROM transfers
        WHERE accountId = :accountId AND state IN ('NEEDS_ATTENTION', 'UNSUPPORTED') AND activeAttemptId IS NULL
        ORDER BY createdAtEpochMillis, transferId
        """,
    )
    suspend fun findRetryable(accountId: String): List<TransferEntity>

    /** Removes a row [findRetryable] returned, once its retry is queued. */
    @Query(
        """
        DELETE FROM transfers
        WHERE transferId = :transferId AND state IN ('NEEDS_ATTENTION', 'UNSUPPORTED') AND activeAttemptId IS NULL
        """,
    )
    suspend fun deleteRetried(transferId: String): Int

    @Query("DELETE FROM staged_sources WHERE stagedSourceId = :sourceId AND NOT EXISTS (SELECT 1 FROM upload_attempts WHERE stagedSourceId = :sourceId)")
    suspend fun deleteUnattemptedSource(sourceId: String): Int

    @Query("SELECT mediaId FROM transfers WHERE accountId = :accountId AND state = 'VERIFIED' AND mediaId IS NOT NULL")
    suspend fun findVerifiedMediaIds(accountId: String): List<String>

    /** Phone items with any journal row: verified, queued, failed or skipped. */
    @Query("SELECT DISTINCT mediaId FROM transfers WHERE accountId = :accountId AND mediaId IS NOT NULL")
    suspend fun findJournaledMediaIds(accountId: String): List<String>

    /** Automatic transfers still on their way: waiting to be converted, queued, sending or being checked in iCloud. */
    @Query(
        """
        SELECT COUNT(*) FROM transfers WHERE accountId = :accountId AND authorityType = 'AUTOMATIC'
          AND (state IN ('READY', 'SENDING', 'OUTCOME_UNKNOWN', 'RECONCILING', 'READ_FAILURE')
               OR (state = 'UNSUPPORTED' AND message = 'waiting_to_convert'))
        """,
    )
    suspend fun countActiveAutomatic(accountId: String): Int

    /** Automatic transfers verified at or after [since]. */
    @Query(
        """
        SELECT COUNT(*) FROM transfers WHERE accountId = :accountId AND authorityType = 'AUTOMATIC'
          AND state = 'VERIFIED' AND verifiedAtEpochMillis >= :since
        """,
    )
    suspend fun countVerifiedAutomaticSince(accountId: String, since: Long): Int

    /** Manual uploads finished since [since], and those still to run, for the transfer notification. */
    @Query(
        """
        SELECT COUNT(*) FROM transfers
        WHERE accountId = :accountId AND authorityType = 'MANUAL'
          AND (state IN ('READY', 'SENDING') OR createdAtEpochMillis >= :since)
        """,
    )
    suspend fun countManualInRun(accountId: String, since: Long): Int

    @Query("UPDATE transfers SET message = :message, updatedAtEpochMillis = :now WHERE transferId = :transferId AND state = 'SENDING'")
    suspend fun noteSendingMessage(transferId: String, message: String, now: Long): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun pauseUploads(pause: UploadPauseEntity)

    @Query("SELECT * FROM upload_pauses WHERE accountId = :accountId")
    suspend fun findUploadPause(accountId: String): UploadPauseEntity?

    @Query(
        """
        SELECT p.* FROM upload_pauses p JOIN accounts a ON a.accountId = p.accountId AND a.active = 1 LIMIT 1
        """,
    )
    fun observeActiveUploadPause(): Flow<UploadPauseEntity?>

    @Query("SELECT * FROM discovery_failures WHERE accountId = :accountId AND mediaId = :mediaId")
    suspend fun findDiscoveryFailure(accountId: String, mediaId: String): DiscoveryFailureEntity?

    @Query("SELECT * FROM discovery_failures WHERE accountId = :accountId")
    suspend fun findDiscoveryFailures(accountId: String): List<DiscoveryFailureEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertDiscoveryFailure(failure: DiscoveryFailureEntity)

    @Query("DELETE FROM discovery_failures WHERE accountId = :accountId AND mediaId = :mediaId")
    suspend fun clearDiscoveryFailure(accountId: String, mediaId: String): Int

    @Query("DELETE FROM upload_pauses WHERE accountId = :accountId")
    suspend fun clearUploadPause(accountId: String): Int
}
