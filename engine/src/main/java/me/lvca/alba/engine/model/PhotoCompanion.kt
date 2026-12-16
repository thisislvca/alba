package me.lvca.alba.engine.model

import android.content.IntentSender
import kotlinx.coroutines.flow.Flow
import java.io.InputStream
import java.io.OutputStream

@JvmInline
value class TransferId(val value: String)

@JvmInline
value class BackupDraftId(val value: String)

@JvmInline
value class ReclaimProposalId(val value: String)

@JvmInline
value class TrashAttemptId(val value: String)

data class UserSelectedPhoto(
    val contentUri: String,
    val displayName: String? = null,
)

data class UploadTicket(val id: TransferId)

enum class TransferViewState {
    WAITING,
    UPLOADING,
    CHECKING_ICLOUD,
    VERIFIED,
    UNRESOLVED,
    SKIPPED,
    NEEDS_SIGN_IN,
    NEEDS_ATTENTION,
    UNSUPPORTED,
}

data class TransferView(
    val id: TransferId,
    val mediaId: String?,
    val displayName: String,
    val state: TransferViewState,
    val byteCount: Long,
    val updatedAtEpochMillis: Long,
    val verifiedAtEpochMillis: Long? = null,
    val message: String? = null,
    /** Automatic backup found it, rather than the user choosing it. */
    val automatic: Boolean = false,
    /** Nothing was sent for it, so staging it again from the phone is safe. */
    val retryable: Boolean = false,
    /** Backed up without an upload: the exact same original was already in the iCloud library. */
    val alreadyInICloud: Boolean = false,
    /** Why it has not gone through yet, for grouping by what fixes it; null while nothing is wrong. */
    val failureReason: TransferFailureReason? = null,
    /** When Alba tries it again on its own, for an item waiting out a retry backoff. */
    val nextTryAtEpochMillis: Long? = null,
)

/** Why a backup item has not gone through, grouped by what fixes it. */
enum class TransferFailureReason {
    /** An upload stopped before iCloud received it; Alba tries again on its own after a backoff. */
    WAITING_TO_RETRY,

    /** Larger than [LARGE_ITEM_BYTES]: it uploads only on an unmetered network, in a long foreground run. */
    NEEDS_UNMETERED,

    /** iCloud has no space for it. */
    STORAGE_FULL,

    /** Alba lost the photo access automatic backup needs. */
    PHOTO_ACCESS,

    /** iCloud.com does not take the format, or iCloud would not keep the file. Nothing retries it. */
    FORMAT_NOT_SUPPORTED,

    /** The file is no longer on the phone. */
    FILE_GONE,

    /** Its upload could not be confirmed yet; Alba looks for it again after library refreshes and never sends it twice. */
    CHECKING_ICLOUD,

    /** It stopped for another reason and waits for the user's Retry. */
    STOPPED,

    /** The photo is backed up, but its motion video could not be attached to it as a Live Photo; Retry tries again. */
    LIVE_PHOTO_NOT_ATTACHED,
}

/** Automatic items larger than this upload only on an unmetered network, in a foreground run with a long time budget. */
const val LARGE_ITEM_BYTES = 100L * 1_000_000

/** What automatic backup reads. Names are persisted with each enrollment; keep them stable. */
enum class BackupScope {
    /** Enrollments consented before backup covered videos and every accepted format. Kept as they were agreed. */
    CAMERA_JPEGS,

    /** Every photo and video format the uploader accepts, from the camera folder and the folders the user adds. */
    CAMERA_MEDIA,
    ;

    companion object {
        /** The scope a new enrollment asks the user to agree to. */
        val CURRENT = CAMERA_MEDIA
    }
}

/** A disclosure shown for [scope]. The UI words it; [revision] is what the user's consent is recorded against. */
data class BackupDraft(
    val id: BackupDraftId,
    val destinationLabel: String,
    val scope: BackupScope,
    val revision: String,
)

sealed interface BackupSetupEffect {
    data class RequestMediaPermissions(val permissions: List<String>) : BackupSetupEffect
    data class Refused(val reason: String) : BackupSetupEffect
}

data class BackupView(
    val enabled: Boolean,
    val destinationLabel: String? = null,
    val scope: BackupScope? = null,
    val message: String? = null,
    /** False when the user agreed to an older disclosure, so what backup covers now needs their consent again. */
    val disclosureCurrent: Boolean = true,
    /** When iCloud refused an upload for lack of storage; backup waits instead of failing item by item. */
    val storageFullSinceEpochMillis: Long? = null,
    /** Whether backup also covers what was on the phone before it was turned on, not only what is added after. */
    val includesExisting: Boolean = false,
    /** Alba paused uploads remotely, for example for an iCloud change; items stay queued until it clears. */
    val protocolPause: ProtocolPause? = null,
)

/** How much of what automatic backup covers is verified in iCloud. */
data class BackupProgress(
    val backedUp: Int,
    val eligible: Int,
    /** Items backup can still do on its own: not yet discovered, or queued, sending or being checked. */
    val pending: Int = 0,
)

/** What backing up the whole library would upload: how many photos and videos backup covers, and their bytes. */
data class BackupLibrarySummary(val items: Int, val bytes: Long)

/** Phone items with a current exact iCloud proof, which Android's trash could take off the phone. */
data class FreeUpSpaceCandidates(
    val mediaIds: List<String>,
    val byteCount: Long,
    /** Each item's bytes, in [mediaIds] order. */
    val byteCounts: List<Long> = emptyList(),
)

/** A folder on the phone that automatic backup can include. [id] is stable across scans. */
data class DeviceFolder(
    val id: String,
    val name: String,
    val relativePath: String,
    val itemCount: Int,
    val isCamera: Boolean,
    /** A screenshots folder, which [SCREENSHOTS] covers on every volume, whether or not it exists yet. */
    val isScreenshots: Boolean = false,
) {
    companion object {
        /**
         * Chosen in [BackupSettings.deviceFolders], it covers Pictures/Screenshots and DCIM/Screenshots by path, so
         * a screenshots folder made after backup was turned on is covered too. New enrollments start with it.
         */
        const val SCREENSHOTS = "device-folder-path:screenshots"
    }
}

/** Manual uploads finished and still to go in the current run. */
data class TransferProgress(val done: Int, val total: Int)

sealed interface BackupChange {
    data object Disable : BackupChange

    /** Back up what was already on the phone when backup was turned on, newest first, as well as what is added later. */
    data object IncludeExisting : BackupChange
}

data class ReclaimProposal(
    val id: ReclaimProposalId,
    val eligibleMediaIds: Set<String>,
    val expiresAtEpochMillis: Long,
    val blockedReason: String? = null,
    /** Why each left-out item stays on the phone, as stored message codes. */
    val refusals: Map<String, String> = emptyMap(),
    /** Items not checked yet because the consent window would close first; check them in a later proposal. */
    val unchecked: List<String> = emptyList(),
)

data class TrashHandoff(
    val attemptId: TrashAttemptId,
    val intentSender: IntentSender,
    /** Items in Android's request; any whose phone file changed since its check are left out. */
    val mediaIds: Set<String> = emptySet(),
)

enum class SystemConsentCallback {
    APPROVED,
    DENIED,
    CANCELED,
}

interface PhotoCompanion {
    fun observeTransfers(): Flow<List<TransferView>>

    fun observeBackup(): Flow<BackupView>

    suspend fun uploadSelected(photo: UserSelectedPhoto): UploadTicket

    suspend fun uploadDeviceMedia(mediaId: String): UploadTicket

    suspend fun beginBackupEnrollment(scope: BackupScope): BackupDraft

    suspend fun acceptBackupDisclosure(draft: BackupDraftId): BackupSetupEffect

    /** Turns backup on; with [includeExisting] it also backs up what is already on the phone, newest first. */
    suspend fun finishBackupEnrollment(draft: BackupDraftId, includeExisting: Boolean = false): BackupView

    suspend fun changeBackup(change: BackupChange): BackupView

    /** Execute manual uploads from the user-visible platform transfer runner. */
    suspend fun runUserUploads()

    suspend fun hasPendingUserUploads(): Boolean

    /** Stop unsent uploads; retain uncertain attempts for read-only verification. */
    suspend fun cancelUserUploads()

    suspend fun continuePastUnresolved(transfer: TransferId)

    /**
     * Re-checks [items] against freshly read phone and iCloud bytes. Without [allowPartial] one failure blocks the whole
     * proposal; with it, items that fail are left out and only an empty result is blocked.
     */
    suspend fun prepareTrash(
        items: Set<String>,
        allowPartial: Boolean = false,
        onProgress: suspend (checked: Int, total: Int) -> Unit = { _, _ -> },
    ): ReclaimProposal

    /** Backup status, settings, retry and "Free up space". */
    val backup: BackupControls

    suspend fun beginTrash(proposal: ReclaimProposalId): TrashHandoff

    suspend fun recordTrashResult(attempt: TrashAttemptId, result: SystemConsentCallback)

    suspend fun accountWillChange(): AccountChangeResult
}

/** What the Backup page and the transfer runner need beyond uploading: status, settings, retry and free space. */
interface BackupControls {
    /** Phone items backed up with a current proof, for "Free up space", oldest first. */
    suspend fun freeUpSpaceCandidates(): FreeUpSpaceCandidates

    /** Stages an item again whose earlier try sent nothing to Apple. Uncertain uploads are never retried here. */
    suspend fun retryTransfer(transfer: TransferId): UploadTicket

    /** Retries every item [retryTransfer] accepts. Returns how many it queued. */
    suspend fun retryAllTransfers(): Int

    /**
     * The user opened an item whose upload is ambiguous (several iCloud copies matched): downloads each candidate and
     * compares its bytes, and verifies the upload when an exact copy is there. Returns true when it did.
     */
    suspend fun checkUncertain(transfer: TransferId): Boolean = false

    /** The user asked to try now: items waiting out a retry backoff start on the next pass. Returns how many. */
    suspend fun retryWaitingNow(): Int = 0

    /**
     * Removes stopped items from the list, as for files no longer on the phone. Only items that sent nothing are removed;
     * anything that may be in iCloud stays. Returns how many it removed.
     */
    suspend fun dismissFailed(transfers: List<TransferId>): Int = 0

    /** How much of what backup covers is verified, counted from the phone and the journal. */
    suspend fun backupProgress(): BackupProgress

    /** How many automatic backups were verified at or after [sinceEpochMillis]; cheap enough to ask often. */
    suspend fun verifiedSince(sinceEpochMillis: Long): Int = 0

    /** Folders on the phone that hold photos or videos, for choosing what backup includes. */
    suspend fun deviceFolders(): List<DeviceFolder>

    /**
     * Every photo and video on the phone that backup of the current scope covers in the camera folder and [folders],
     * for the setup's "Back up all" choice. Null when Alba cannot read the whole library yet, so it cannot count it.
     */
    suspend fun libraryToBackUp(folders: Set<String>): BackupLibrarySummary? = null

    /**
     * The user changed backup settings: re-plan background work for the networks they now allow. Pausing stops the
     * running pass; an upload it interrupts resumes later or goes to read-only verification, never to a blind resend.
     */
    suspend fun backupSettingsChanged()

    /**
     * Android's photo or location access changed while Alba ran, as granting it in a prompt or in Settings does (revoking
     * restarts the process). The backup status reads access again, and backup is re-planned for what it now has.
     */
    suspend fun accessChanged() {}

    /** The user asked to try again after iCloud storage was full. */
    suspend fun retryAfterStorageFull()

    /** Manual uploads done and in total since [sinceEpochMillis], for the transfer notification. */
    suspend fun userUploadProgress(sinceEpochMillis: Long): TransferProgress

    /** The skipped files automatic backup could upload converted copies of, by group, read from their bytes. */
    suspend fun conversionSummary(): ConversionSummary = ConversionSummary()

    /**
     * Queues converted copies of the skipped files in [groups]; backup converts them one at a time and uploads each copy.
     * The originals stay on the phone unchanged. Returns how many it queued.
     */
    suspend fun convertSkipped(groups: Set<ConversionGroupKind>): Int = 0
}

sealed interface AccountChangeResult {
    data object Allowed : AccountChangeResult
    data class Blocked(val reason: String) : AccountChangeResult
}

enum class WakeReason {
    PROCESS_STARTED,
    FOREGROUND,
    BACKGROUND,

    /**
     * A background run in the foreground, with a long time budget: the only run that starts automatic items larger than
     * [LARGE_ITEM_BYTES], and only on an unmetered network. An ordinary background run would always cut them off.
     */
    LONG_RUNNING,
    USER_REQUESTED,
    USER_TRANSFER,
}

data class WakeSummary(
    val recoveredInvocations: Int,
    val reconciledTransfers: Int,
    val stagedAutomaticTransfers: Int,
    val invokedTransfers: Int,
    val moreWorkScheduled: Boolean,
    /** When the next pass has something to do: now when an upload is ready, else the next check or retry. */
    val nextWorkAtEpochMillis: Long? = null,
) {
    /** Whether this pass moved anything forward, so another pass right away may move more. */
    val progressed: Boolean get() = reconciledTransfers + stagedAutomaticTransfers + invokedTransfers > 0
}

interface MaintenanceWakeup {
    suspend fun wake(reason: WakeReason): WakeSummary
}

data class ICloudDestination(
    val accountId: String,
    val authSessionId: String,
    val label: String,
)

data class AccountBinding(
    val accountId: String,
    val authEpoch: Long,
    val operationFence: Long,
)

data class UploadAcceptance(
    val requestUuid: String?,
    val masterRecordName: String?,
    val assetRecordName: String?,
    val duplicateHint: Boolean?,
    val uploadJobId: String? = null,
    /** What Apple's content store said it received; null when the protocol has no receipt for the upload. */
    val receipt: UploadReceipt? = null,
)

/**
 * The receipt Apple's content store returns for an upload's bytes: the size it received and its own checksum of them
 * (`singleFile.size` and `singleFile.fileChecksum`). The photo registered with the receipt carries the same two values on
 * its CPLMaster, as `resOriginalRes.size`, `resOriginalRes.fileChecksum` and `resOriginalFingerprint`.
 */
data class UploadReceipt(
    val byteCount: Long,
    val fileChecksum: String,
)

sealed interface UploadProcessingStatus {
    data object Unknown : UploadProcessingStatus
    data class Processing(val progress: Int?) : UploadProcessingStatus
    data object Complete : UploadProcessingStatus
    data class Failed(val code: Int) : UploadProcessingStatus
}

data class RemoteRecordRef(
    val name: String,
    val changeTag: String,
)

data class RemotePairCandidate(
    val master: RemoteRecordRef,
    val asset: RemoteRecordRef,
    val relationIsCurrent: Boolean,
    val masterDeleted: Boolean,
    val assetDeleted: Boolean,
    val originalResourceIdentity: String,
    /** The master's `resOriginalRes.size`; null when the record does not say. */
    val originalByteCount: Long? = null,
    /** The master's `resOriginalRes.fileChecksum`, Apple's checksum of the original it stores. */
    val originalFileChecksum: String? = null,
    /** The master's `resOriginalFingerprint`, which Apple sets to the same checksum. */
    val originalFingerprint: String? = null,
) {
    /**
     * Whether this pair is the photo registered with [receipt] for [byteCount] sent bytes: the master's original has the
     * receipt's size and checksum, and its fingerprint is that checksum too. A pair that lacks any of them never matches.
     */
    fun matchesReceipt(receipt: UploadReceipt, byteCount: Long): Boolean =
        receipt.byteCount == byteCount &&
            originalByteCount == byteCount &&
            originalFileChecksum == receipt.fileChecksum &&
            originalFingerprint == receipt.fileChecksum
}

data class CandidatePage(
    val candidates: List<RemotePairCandidate>,
    val nextChangeToken: String?,
    val moreComing: Boolean,
)

data class RemoteOriginalObservation(
    val resourceIdentity: String,
    val byteCount: Long,
)

interface OneShotUploadSource {
    val byteCount: Long

    val sha256Hex: String

    fun openOnce(): InputStream
}

/**
 * Apple refused to reserve an upload because the account's iCloud storage is full. It is raised only before any byte is
 * sent, so the attempt stays safely resumable; backup pauses instead of failing each item.
 */
class ICloudStorageFullException(message: String = "iCloud storage is full") : RuntimeException(message)

/**
 * iCloud answered the registration of an upload by refusing that file (a client error for it, not for the session or the
 * account). Nothing was added to the library, and the same bytes would be refused again, so the upload stops for good.
 */
class ICloudRejectedUploadException(val status: Int) : RuntimeException("iCloud refused this file (status $status)")

interface PreparedICloudUpload {
    suspend fun startOnce(attemptId: String): UploadAcceptance

    fun cancel()
}

interface ICloudPhotoProtocol {
    fun isWriteAuthorized(): Boolean = true

    suspend fun canResume(binding: AccountBinding, attemptId: String): Boolean = false

    /**
     * True only when the protocol's own write journal proves [attemptId] never sent the request that registers a
     * photo in the library, so iCloud cannot have received it as a library item. False when it may have, or when the
     * journal cannot tell.
     */
    suspend fun registrationNeverSent(binding: AccountBinding, attemptId: String): Boolean = false

    /**
     * The receipt Apple's content store returned for [attemptId]'s bytes, read from the protocol's own write journal. It
     * is there once the bytes were received, even when the registration that followed was lost. Null when no receipt
     * was saved, or the journal cannot be read.
     */
    suspend fun uploadReceipt(binding: AccountBinding, attemptId: String): UploadReceipt? = null
    fun currentDestination(): ICloudDestination?

    suspend fun captureChangeToken(binding: AccountBinding): String

    suspend fun prepareOriginal(
        binding: AccountBinding,
        fileName: String,
        source: OneShotUploadSource,
        lastModifiedAtEpochMillis: Long? = null,
        /** The capture's offset east of UTC in minutes, when the original records one; else the phone's zone is used. */
        captureOffsetMinutes: Int? = null,
    ): PreparedICloudUpload

    suspend fun uploadProcessingStatus(
        binding: AccountBinding,
        acceptance: UploadAcceptance,
    ): UploadProcessingStatus = UploadProcessingStatus.Unknown

    suspend fun findUploadCandidates(
        binding: AccountBinding,
        afterChangeToken: String,
        acceptance: UploadAcceptance?,
        limit: Int,
    ): CandidatePage

    suspend fun streamFreshOriginal(
        binding: AccountBinding,
        pair: RemotePairCandidate,
        output: OutputStream,
    ): RemoteOriginalObservation

    /**
     * Reads the library item made of [masterRecordName] and [assetRecordName] afresh, for comparing its original with a
     * phone file. Null when it is gone, in Recently Deleted, or no longer pairs the two; also null when the protocol
     * cannot look items up, in which case nothing is ever matched and backup uploads as before.
     */
    suspend fun libraryPair(
        binding: AccountBinding,
        masterRecordName: String,
        assetRecordName: String,
    ): RemotePairCandidate? = null

    /**
     * Carries [metadata] the phone keeps for an item onto the iCloud asset [assetRecordName] that was just verified as
     * its upload: marks it a favourite, and sets its caption when it has none. It never clears or overwrites what iCloud
     * already has, so applying it again changes nothing. The upload is already done; a failure here is the caller's
     * to ignore.
     */
    suspend fun applyPhoneMetadata(binding: AccountBinding, assetRecordName: String, metadata: PhoneMetadata): Unit = Unit

    /**
     * Attaches [video] to the still Alba just uploaded ([masterRecordName], [assetRecordName]) so iCloud shows it as a
     * Live Photo. Journalled under [attachId]: calling it again after a crash resumes rather than repeating what was
     * done, and once attached it returns the saved result. Throws [LivePhotoAttachRefusedException] when iCloud refuses
     * it in a way a retry would not change; anything else may pass on retry.
     */
    suspend fun attachLivePhotoVideo(
        binding: AccountBinding,
        attachId: String,
        masterRecordName: String,
        assetRecordName: String,
        video: LivePhotoVideo,
    ): LivePhotoAttachment = throw LivePhotoAttachRefusedException("This iCloud connection cannot attach Live Photo videos")

    /** The Live Photo video [masterRecordName] holds, read afresh: Apple's size and checksum of it, or null when none. */
    suspend fun livePhotoVideoResource(binding: AccountBinding, masterRecordName: String): UploadReceipt? = null

    /** Downloads the Live Photo video [masterRecordName] holds into [output], for the byte check; returns its size. */
    suspend fun streamLivePhotoVideo(binding: AccountBinding, masterRecordName: String, output: OutputStream): Long =
        throw UnsupportedOperationException("This iCloud connection cannot read Live Photo videos")
}

/**
 * A motion photo's embedded video, to attach to its still as a Live Photo. It is a few seconds long, so it is held in
 * memory and sent once for each resource iCloud keeps (the original and two smaller ones, all these same bytes).
 */
class LivePhotoVideo(
    val bytes: ByteArray,
    val sha256Hex: String,
    val durationNanos: Long,
    /** When in the video the still was taken. */
    val stillTimeNanos: Long,
    val width: Int,
    val height: Int,
    /** A UUID pairing the still and the video, as Apple's ContentIdentifier does; sent as the asset's mediaGroupId. */
    val contentIdentifier: String,
) {
    val byteCount: Long get() = bytes.size.toLong()
}

/** A Live Photo video attached: Apple's receipt for the original video resource, and whether mediaGroupId was written. */
data class LivePhotoAttachment(val receipt: UploadReceipt, val mediaGroupIdWritten: Boolean)

/** iCloud refused a Live Photo attach in a way a retry would not change; [code] is CloudKit's error code or HTTP status. */
class LivePhotoAttachRefusedException(message: String, val code: String? = null) : RuntimeException(message)

/** What the phone records about an item beyond its bytes, carried into iCloud after upload. */
data class PhoneMetadata(
    /** MediaStore's IS_FAVORITE. */
    val favorite: Boolean = false,
    /** The item's own caption, from XMP dc:description or EXIF ImageDescription, without camera boilerplate. */
    val caption: String? = null,
) {
    /** Whether there is anything to carry into iCloud. */
    val isEmpty: Boolean get() = !favorite && caption == null
}

/**
 * How automatic backup treats an Android motion photo, a JPEG or HEIC with a short MP4 embedded at its end. Stored by
 * name; keep the names.
 */
enum class MotionPhotoMode {
    /** The still only, byte for byte with its embedded video kept, as iCloud.com takes it. */
    PHOTO_ONLY,

    /** The still, and the embedded video extracted and uploaded as its own video item. */
    PHOTO_AND_VIDEO,

    /** The default: the still, with its embedded video attached to it in iCloud as a Live Photo. */
    LIVE_PHOTO,
}

/**
 * What automatic backup does with a file iCloud refuses (DNG, TIFF, GIF, AVIF, WebM…). The original never changes:
 * at most a converted copy is uploaded in its place. Stored by name; keep the names.
 */
enum class UnsupportedFilesMode {
    /** The default: skipped with its reason, and the Backup page offers to convert what was skipped. */
    ASK,

    /** Converted copies are queued as backup finds the files. */
    CONVERT,

    /** Skipped with its reason; nothing is converted. */
    KEEP_ON_PHONE,
}

/** The groups refused files are converted in, each with the format its copies take. */
enum class ConversionGroupKind {
    /** DNG, to HEIC (or JPEG without an HEVC encoder). */
    RAW_DNG,

    /** Animated GIF, to an H.264 MP4. */
    ANIMATED_GIF,

    /** Still GIF, TIFF and BMP, to PNG. */
    STILL_IMAGES,

    /** AVIF, to HEIC (or JPEG). */
    AVIF,

    /** WebM, Matroska and 3GP, to an H.264/AAC MP4. */
    VIDEOS,
}

/**
 * The skipped files backup could convert, by group, read from their bytes; and how many it cannot convert on this phone
 * (RAW formats other than DNG, files a conversion already failed on, and other formats), which stay on the phone.
 */
data class ConversionSummary(val counts: Map<ConversionGroupKind, Int> = emptyMap(), val unconvertible: Int = 0)

/** The network automatic backup sees now. */
enum class BackupNetwork { OFFLINE, UNMETERED, METERED, ROAMING }

/** The user's backup settings. Everything that spends mobile data is off until they turn it on. */
data class BackupSettings(
    val photosOnMobileData: Boolean = false,
    val videosOnMobileData: Boolean = false,
    val whileRoaming: Boolean = false,
    /** Extra [DeviceFolder.id]s the user chose, beyond the camera folder. */
    val deviceFolders: Set<String> = emptySet(),
    /** The user paused backup; nothing automatic runs until they resume it. */
    val paused: Boolean = false,
    /** Automatic backup uploads only while the phone is charging, as Google Photos' "While charging only". */
    val onlyWhileCharging: Boolean = false,
    /** How automatic backup treats a motion photo's embedded video. */
    val motionPhotos: MotionPhotoMode = MotionPhotoMode.LIVE_PHOTO,
    /** What automatic backup does with files iCloud refuses. */
    val unsupportedFiles: UnsupportedFilesMode = UnsupportedFilesMode.ASK,
) {
    /** Whether automatic backup may upload a photo, or a video when [video], on [network]. */
    fun allows(network: BackupNetwork, video: Boolean): Boolean = !paused && when (network) {
        BackupNetwork.UNMETERED -> true
        BackupNetwork.METERED -> if (video) videosOnMobileData else photosOnMobileData
        BackupNetwork.ROAMING -> whileRoaming && (if (video) videosOnMobileData else photosOnMobileData)
        BackupNetwork.OFFLINE -> false
    }

    /** Whether anything automatic may use the network on [network]. */
    fun allowsAny(network: BackupNetwork): Boolean = allows(network, video = false) || allows(network, video = true)

    /** Whether background work may need a metered network. */
    val usesMobileData: Boolean get() = photosOnMobileData || videosOnMobileData
}

fun interface AutomaticBackupPolicy {
    fun isUnmetered(): Boolean

    fun network(): BackupNetwork = if (isUnmetered()) BackupNetwork.UNMETERED else BackupNetwork.METERED

    fun settings(): BackupSettings = BackupSettings()

    /** Whether the phone is charging now, as WorkManager's charging constraint sees it. */
    fun isCharging(): Boolean = true
}

interface WakeupScheduler {
    suspend fun scheduleAt(notBeforeEpochMillis: Long) = scheduleSoon()

    suspend fun scheduleSoon()

    /** Plans periodic backup, or stops planning it. Called again whenever the networks backup may use change. */
    suspend fun setAutomaticBackupEnabled(enabled: Boolean)

    /** Stops a background backup pass that is running now. */
    suspend fun cancelRunningBackup() = Unit
}
