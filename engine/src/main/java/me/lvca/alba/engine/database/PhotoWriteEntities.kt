package me.lvca.alba.engine.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "accounts",
    indices = [Index(value = ["active"]), Index(value = ["authSessionId"])],
)
data class AccountEntity(
    @PrimaryKey val accountId: String,
    val authSessionId: String,
    val destinationLabel: String,
    val authEpoch: Long,
    val operationFence: Long,
    val active: Boolean,
    val updatedAtEpochMillis: Long,
)

@Entity(
    tableName = "staged_sources",
    indices = [
        Index(value = ["accountId"]),
        Index(value = ["lineageKey"]),
        Index(value = ["sha256Hex"]),
        Index(value = ["ownedFileToken"], unique = true),
    ],
)
data class StagedSourceEntity(
    @PrimaryKey val stagedSourceId: String,
    val accountId: String,
    val authEpoch: Long,
    val operationFence: Long,
    val authorityType: String,
    val authorityId: String,
    val enrollmentId: String?,
    val enrollmentRevision: Long?,
    val mediaId: String?,
    val contentUri: String,
    val displayName: String,
    val mimeType: String,
    val lineageKey: String,
    val sourceRevision: String,
    val originalAcquisition: String,
    val originalFormatRequested: Boolean,
    val unredacted: Boolean,
    @androidx.room.ColumnInfo(name = "jpegHeaderValidated") val formatValidated: Boolean,
    val ownedFileToken: String,
    val byteCount: Long,
    val sha256Hex: String,
    val createdAtEpochMillis: Long,
    val releasedAtEpochMillis: Long? = null,
    val lastModifiedAtEpochMillis: Long? = null,
    /** When the item was captured, read from the staged original or MediaStore; the date iCloud is given. */
    val capturedAtEpochMillis: Long? = null,
    /** The capture's offset east of UTC in minutes, when the original records it. */
    val captureOffsetMinutes: Int? = null,
)

@Entity(
    tableName = "transfers",
    indices = [
        Index(value = ["accountId", "state"]),
        Index(value = ["state"]),
        Index(value = ["stagedSourceId"], unique = true),
        Index(value = ["mediaId"]),
        Index(value = ["activeAttemptId"]),
    ],
)
data class TransferEntity(
    @PrimaryKey val transferId: String,
    val stagedSourceId: String,
    val accountId: String,
    val authEpoch: Long,
    val operationFence: Long,
    val authorityType: String,
    val authorityId: String,
    val enrollmentId: String?,
    val enrollmentRevision: Long?,
    val mediaId: String?,
    val displayName: String,
    val state: TransferState,
    val stateVersion: Long,
    val activeAttemptId: String?,
    val leaseToken: String?,
    val leaseExpiresAtEpochMillis: Long?,
    val reconciliationDueAtEpochMillis: Long?,
    val reconciliationDeadlineEpochMillis: Long?,
    val reconciliationChangeToken: String?,
    val verifiedAtEpochMillis: Long?,
    val createdAtEpochMillis: Long,
    val updatedAtEpochMillis: Long,
    val message: String?,
    /** Fresh attempts started on their own after an earlier one was proven never to have reached iCloud. */
    @androidx.room.ColumnInfo(defaultValue = "0") val automaticRetries: Int = 0,
    /** A READY transfer waiting out its retry backoff is not started before this time. */
    val notBeforeEpochMillis: Long? = null,
    /**
     * What backup found when it looked for these bytes in the iCloud library before uploading, one of the
     * ExistingCopyCheck results. Null until it has looked, and for uploads it does not look for (the user's own).
     */
    val existingCopyCheck: String? = null,
    /** When reading the iCloud library first failed for this transfer; the failure window runs from here. */
    val existingCopyFirstFailureAtEpochMillis: Long? = null,
    /**
     * Why the transfer stopped for good, one of the TransferFailureReason names: a permanent error that no automatic
     * retry or re-upload fixes. Null while it can still go through on its own.
     */
    val failureReason: String? = null,
    /** When its upload became uncertain (AMBIGUOUS or NOT_OBSERVED); the self-healing window runs from here. */
    val unresolvedSinceEpochMillis: Long? = null,
    /** When the uncertain upload was last looked for in a refreshed iCloud library. */
    val healCheckedAtEpochMillis: Long? = null,
    /** State version last cleared from Activity; later state changes become visible again. */
    val activityDismissedStateVersion: Long? = null,
)

/**
 * Each attempt is sent at most once. A transfer has one attempt, or a chain linked by [UploadAttemptEntity.predecessorAttemptId]
 * when an earlier attempt was proven never to have reached iCloud.
 */
@Entity(
    tableName = "upload_attempts",
    indices = [Index(value = ["transferId"]), Index(value = ["accountId"])],
)
data class UploadAttemptEntity(
    @PrimaryKey val attemptId: String,
    val transferId: String,
    val stagedSourceId: String,
    val accountId: String,
    val authEpoch: Long,
    val operationFence: Long,
    val preUploadChangeToken: String,
    val predecessorAttemptId: String?,
    val authorizedAtEpochMillis: Long,
)

@Entity(tableName = "upload_acceptances")
data class UploadAcceptanceEntity(
    @PrimaryKey val attemptId: String,
    val requestUuid: String?,
    val masterRecordName: String?,
    val assetRecordName: String?,
    val duplicateHint: Boolean?,
    val receivedAtEpochMillis: Long,
    val uploadJobId: String? = null,
    /** The size Apple's content store reported receiving, from the upload receipt; null for acceptances before schema 24. */
    val receiptByteCount: Long? = null,
    /** Apple's checksum of the received bytes, from the upload receipt; the new CPLMaster must carry the same one. */
    val receiptFileChecksum: String? = null,
    /** How many bytes Alba sent, counted as they were read for the request; null when they went before a restart. */
    val sentByteCount: Long? = null,
    /** SHA-256 of exactly the bytes sent, hashed as they were read for the request; null as for [sentByteCount]. */
    val sentSha256Hex: String? = null,
)

@Entity(tableName = "upload_uncertainties")
data class UploadUncertaintyEntity(
    @PrimaryKey val attemptId: String,
    val reason: String,
    val observedAtEpochMillis: Long,
)

/** A write slot an attempt holds from arming until it is verified or resolved; an account has a few at most. */
@Entity(tableName = "account_write_slots", indices = [Index(value = ["accountId"])])
data class AccountWriteSlotEntity(
    val accountId: String,
    @PrimaryKey val attemptId: String,
    val authEpoch: Long,
    val acquiredAtEpochMillis: Long,
)

@Entity(
    tableName = "remote_asset_pairs",
    indices = [
        Index(value = ["accountId"]),
        Index(value = ["accountId", "masterRecordName", "assetRecordName"], unique = true),
    ],
)
data class RemoteAssetPairEntity(
    @PrimaryKey val remotePairId: String,
    val accountId: String,
    val observedAuthEpoch: Long,
    val databaseScope: String,
    val zoneName: String,
    val masterRecordName: String,
    val masterChangeTag: String,
    val masterDeleted: Boolean,
    val assetRecordName: String,
    val assetChangeTag: String,
    val assetDeleted: Boolean,
    val relationIsCurrent: Boolean,
    val originalResourceIdentity: String,
    val hydratedAtEpochMillis: Long,
) {
    companion object {
        /**
         * The personal library's CloudKit database, as [databaseScope] names it. The gallery merges a phone item with its
         * iCloud copy only for pairs in this scope. Rows written before schema 20 said "com.apple.photos.cloud/private";
         * the 19 to 20 migration renames them.
         */
        const val PRIVATE_DATABASE_SCOPE = "private"
    }
}

@Entity(
    tableName = "reconciliation_matches",
    primaryKeys = ["attemptId", "remotePairId"],
    indices = [Index(value = ["remotePairId"])],
)
data class ReconciliationMatchEntity(
    val attemptId: String,
    val remotePairId: String,
    val observedAtEpochMillis: Long,
)

@Entity(
    tableName = "asset_links",
    indices = [
        Index(value = ["accountId"]),
        Index(value = ["mediaId"]),
        Index(value = ["remotePairId"]),
        Index(value = ["attemptId"], unique = true),
    ],
)
data class AssetLinkEntity(
    @PrimaryKey val linkId: String,
    val accountId: String,
    val mediaId: String?,
    val stagedSourceId: String,
    val remotePairId: String,
    val attemptId: String,
    val linkedAtEpochMillis: Long,
    val status: String,
)

@Entity(
    tableName = "verification_proofs",
    indices = [
        Index(value = ["accountId"]),
        Index(value = ["linkId"], unique = true),
        Index(value = ["remotePairId"]),
        Index(value = ["mediaId", "accountId", "invalidatedAtEpochMillis", "verifiedAtEpochMillis"]),
    ],
)
data class VerificationProofEntity(
    @PrimaryKey val proofId: String,
    val accountId: String,
    val verificationAuthEpoch: Long,
    val invocationAuthEpoch: Long,
    val linkId: String,
    val mediaId: String?,
    val stagedSourceId: String,
    val sourceRevision: String,
    val remotePairId: String,
    val masterChangeTag: String,
    val assetChangeTag: String,
    val originalResourceIdentity: String,
    val byteCount: Long,
    val sha256Hex: String,
    val verifiedAtEpochMillis: Long,
    val invalidatedAtEpochMillis: Long?,
    val invalidationReason: String?,
    /**
     * How the iCloud copy was proven: [METHOD_RECEIPT] when Apple's receipt for the sent bytes matched the new record,
     * [METHOD_BYTES] when Alba downloaded the iCloud original and compared every byte. Proofs before schema 24 were all
     * byte comparisons.
     */
    @androidx.room.ColumnInfo(defaultValue = "'BYTES'") val method: String = METHOD_BYTES,
    /** When the last byte check of this proof passed; null for a receipt proof not yet byte-checked. */
    val byteCheckedAtEpochMillis: Long? = null,
) {
    companion object {
        /** Apple's receipt for the exact bytes sent matched the CPLMaster's original size, checksum and fingerprint. */
        const val METHOD_RECEIPT = "RECEIPT"

        /** The iCloud original was downloaded and every byte compared with the phone's. */
        const val METHOD_BYTES = "BYTES"

        /**
         * Set as [invalidationReason] when the byte check before a deletion found the iCloud original differs from the
         * phone's: the proof no longer counts, so the phone copy is kept and never offered for deletion again.
         */
        const val BYTE_CHECK_FAILED = "BYTE_CHECK_FAILED"
    }
}

@Entity(
    tableName = "upload_suppressions",
    indices = [
        Index(value = ["accountId", "lineageKey"]),
        Index(value = ["accountId", "sha256Hex"]),
        Index(value = ["attemptId"]),
    ],
)
data class UploadSuppressionEntity(
    @PrimaryKey val suppressionId: String,
    val accountId: String,
    val attemptId: String,
    val lineageKey: String,
    val sha256Hex: String,
    val reason: String,
    val active: Boolean,
    val createdAtEpochMillis: Long,
)

@Entity(
    tableName = "backup_enrollment_drafts",
    indices = [Index(value = ["accountId"]), Index(value = ["expiresAtEpochMillis"])],
)
data class BackupEnrollmentDraftEntity(
    @PrimaryKey val draftId: String,
    val accountId: String,
    val authEpoch: Long,
    val operationFence: Long,
    val destinationLabel: String,
    val scope: String,
    val disclosureRevision: String,
    val phase: String,
    val shownAtEpochMillis: Long,
    val acceptedAtEpochMillis: Long?,
    val expiresAtEpochMillis: Long,
)

@Entity(
    tableName = "backup_enrollments",
    indices = [Index(value = ["accountId"], unique = true), Index(value = ["enabled"])],
)
data class BackupEnrollmentEntity(
    @PrimaryKey val enrollmentId: String,
    val accountId: String,
    val authorizedAuthEpoch: Long,
    val revision: Long,
    val operationFence: Long,
    val scope: String,
    val disclosureRevision: String,
    val consentedAtEpochMillis: Long,
    val permissionFingerprint: String,
    val enabled: Boolean,
    val updatedAtEpochMillis: Long,
    val discoveryBaselineVersion: String? = null,
    val discoveryBaselineGeneration: Long? = null,
    /** Backup also covers what was on the phone at enrollment, read newest first after what is added later. */
    @androidx.room.ColumnInfo(defaultValue = "0") val includeExisting: Boolean = false,
)

@Entity(
    tableName = "local_assets",
    indices = [
        Index(value = ["volumeName", "mediaStoreId", "volumeVersion"], unique = true),
        Index(value = ["lineageKey"]),
        Index(
            value = [
                "volumeName",
                "volumeVersion",
                "permissionFingerprint",
                "generationModified",
                "mediaStoreId",
                "mimeType",
            ],
        ),
    ],
)
data class LocalAssetEntity(
    @PrimaryKey val localAssetId: String,
    val volumeName: String,
    val volumeVersion: String,
    val mediaStoreId: Long,
    val generationModified: Long,
    val contentUri: String,
    val lineageKey: String,
    val displayName: String,
    val mimeType: String,
    val byteCount: Long,
    val capturedAtEpochMillis: Long,
    val permissionFingerprint: String,
    val lastSeenAtEpochMillis: Long,
)

@Entity(tableName = "media_store_checkpoints")
data class MediaStoreCheckpointEntity(
    @PrimaryKey val checkpointId: String,
    val volumeName: String,
    val volumeVersion: String,
    val permissionFingerprint: String,
    val generationModified: Long,
    val mediaStoreId: Long,
    val updatedAtEpochMillis: Long,
)

@Entity(
    tableName = "reclaim_proposals",
    indices = [Index(value = ["accountId"]), Index(value = ["expiresAtEpochMillis"])],
)
data class ReclaimProposalEntity(
    @PrimaryKey val proposalId: String,
    val accountId: String,
    val authEpoch: Long,
    val operationFence: Long,
    val state: String,
    val createdAtEpochMillis: Long,
    val expiresAtEpochMillis: Long,
    val blockedReason: String?,
)

@Entity(
    tableName = "reclaim_proposal_items",
    primaryKeys = ["proposalId", "mediaId"],
    indices = [Index(value = ["proofId"])],
)
data class ReclaimProposalItemEntity(
    val proposalId: String,
    val mediaId: String,
    val contentUri: String,
    val proofId: String,
    val localSha256Hex: String,
    val remoteSha256Hex: String,
    val verifiedAtEpochMillis: Long,
)

@Entity(
    tableName = "trash_attempts",
    indices = [
        Index(value = ["proposalId"], unique = true),
        Index(value = ["accountId"]),
        Index(value = ["consentDisposition"]),
    ],
)
data class TrashAttemptEntity(
    @PrimaryKey val trashAttemptId: String,
    val proposalId: String,
    val accountId: String,
    val authEpoch: Long,
    val operationFence: Long,
    val consentDisposition: String,
    val handedOffAtEpochMillis: Long,
    val callbackAtEpochMillis: Long?,
    val callbackResult: String?,
    val bootSessionId: String? = null,
)

/**
 * Uploads for an account wait because Apple refused one for lack of iCloud storage. The refused attempt stays
 * resumable; nothing is uploaded until the user retries or [retryAtEpochMillis] passes.
 */
@Entity(tableName = "upload_pauses")
data class UploadPauseEntity(
    @PrimaryKey val accountId: String,
    val reason: String,
    val pausedAtEpochMillis: Long,
    val retryAtEpochMillis: Long,
)

/** An item automatic backup failed to stage, and how often, so a file that never reads is skipped, not retried forever. */
@Entity(tableName = "discovery_failures", primaryKeys = ["accountId", "mediaId"])
data class DiscoveryFailureEntity(
    val accountId: String,
    val mediaId: String,
    val failures: Int,
    val lastReason: String,
    val updatedAtEpochMillis: Long,
)

@Entity(
    tableName = "trash_obligations",
    primaryKeys = ["trashAttemptId", "mediaId"],
    indices = [Index(value = ["contentUri"])],
)
data class TrashObligationEntity(
    val trashAttemptId: String,
    val mediaId: String,
    val contentUri: String,
    val proofId: String,
    val uriState: String,
    val trashExpiresAtEpochMillis: Long?,
    val resolvedAtEpochMillis: Long?,
)
