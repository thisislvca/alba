package me.lvca.alba.engine.source

import android.content.IntentSender
import me.lvca.alba.engine.model.BackupLibrarySummary
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.DeviceFolder
import me.lvca.alba.engine.model.PhoneMetadata
import java.io.OutputStream

data class ExactOriginalEvidence(
    val contentUri: String,
    val displayName: String,
    val mimeType: String,
    val lineageKey: String,
    val sourceRevision: String,
    val acquisitionMethod: String,
    val originalFormatRequested: Boolean,
    val unredacted: Boolean,
    val formatValidated: Boolean,
    val byteCount: Long,
    val sha256Hex: String,
    val lastModifiedAtEpochMillis: Long? = null,
    /** MediaStore's DATE_TAKEN, when the source has one. */
    val dateTakenEpochMillis: Long? = null,
)

/** What MediaStore says about an original opened in place, as staging records it for a copy. */
data class InPlaceDescription(
    val contentUri: String,
    val displayName: String,
    val lineageKey: String,
    val sourceRevision: String,
    val acquisitionMethod: String,
    val originalFormatRequested: Boolean,
    val unredacted: Boolean,
    val lastModifiedAtEpochMillis: Long?,
    val dateTakenEpochMillis: Long?,
)

/**
 * A MediaStore original opened where it is, read in place rather than copied. [descriptor] is the open, seekable file
 * itself, read by position for format checks and the capture time and never closed by readers; [openStream] reads it
 * from the start; [isUnchanged] tells whether it still has the size and modification time it had when it was opened.
 */
class InPlaceOriginal(
    val description: InPlaceDescription,
    val byteCount: Long,
    val descriptor: java.io.FileDescriptor,
    private val stream: () -> java.io.InputStream,
    private val unchanged: () -> Boolean,
    private val release: () -> Unit,
) : java.io.Closeable {
    fun openStream(): java.io.InputStream = stream()

    fun isUnchanged(): Boolean = unchanged()

    override fun close() = release()
}

data class LocalDiscoveryCheckpoint(
    val volumeName: String,
    val volumeVersion: String,
    val generationModified: Long,
    val mediaStoreId: Long,
)

data class LocalDiscoveryPage(
    val items: List<DeviceMediaRecord>,
    val checkpoint: LocalDiscoveryCheckpoint,
    val moreComing: Boolean,
)

/**
 * Where reading the items that were on the phone before enrollment continues: the last item read, by capture time
 * (or, without one, the time it was added) and MediaStore id, newest first. Only valid for [volumeVersion].
 */
data class ExistingMediaCursor(
    val volumeVersion: String,
    val sortKeyEpochMillis: Long,
    val mediaStoreId: Long,
)

/** One item read from the phone's existing library, and the cursor that continues after it. */
data class ExistingMedia(
    val record: DeviceMediaRecord,
    val cursor: ExistingMediaCursor,
)

data class ExistingMediaPage(
    val items: List<ExistingMedia>,
    val moreComing: Boolean,
)

data class LocalTrashState(
    val isTrashed: Boolean,
    val expiresAtEpochMillis: Long?,
)

interface ExactOriginalSource {
    suspend fun copySelected(
        contentUri: String,
        displayNameHint: String?,
        output: OutputStream,
    ): ExactOriginalEvidence

    suspend fun copyMediaStoreItem(
        contentUri: String,
        expectedRevision: String,
        output: OutputStream,
    ): ExactOriginalEvidence

    suspend fun hashMediaStoreItem(
        contentUri: String,
        expectedRevision: String,
    ): ExactOriginalEvidence

    /**
     * Opens a MediaStore item's exact original where it is, so it can be checked and uploaded without a private copy.
     * Refuses when its revision is no longer [expectedRevision] (any revision when blank). Null when this source cannot
     * open it reliably as a regular file for random access; the caller then stages a private copy instead. The caller
     * closes it.
     */
    suspend fun openInPlace(contentUri: String, expectedRevision: String): InPlaceOriginal? = null

    /**
     * Opens a MediaStore item's exact original bytes as they are, whatever their format, to tell a refused format apart
     * and to convert it; it is only ever read. Null when it cannot be opened. The caller closes it.
     */
    suspend fun openMediaStoreBytes(contentUri: String): java.io.InputStream? = null

    fun permissionFingerprint(): String

    fun hasAutomaticBackupAccess(): Boolean

    /** Whether videos can be read. Without it, automatic backup covers photos only. */
    fun hasVideoAccess(): Boolean = false

    /**
     * Returns only items [scope] covers, from the camera folder and the chosen [folders], added strictly after
     * enrollment; never older edited items. Formats the uploader refuses are returned too, so they can be reported.
     */
    suspend fun discoverEligibleMedia(
        checkpoint: LocalDiscoveryCheckpoint?,
        limit: Int,
        scope: BackupScope,
        folders: Set<String>,
        addedAfterEpochMillis: Long,
        enrollmentBaseline: LocalDiscoveryCheckpoint? = null,
    ): LocalDiscoveryPage = error("This source cannot enforce automatic backup scope")

    /**
     * Returns the items [scope] covers in the camera folder and the chosen [folders] that were already on the phone at
     * enrollment, the complement of [discoverEligibleMedia]: newest first, one page after [cursor] at a time, so the
     * library is never held in memory. A cursor from another MediaStore version starts again from the newest item.
     */
    suspend fun discoverExistingMedia(
        cursor: ExistingMediaCursor?,
        limit: Int,
        scope: BackupScope,
        folders: Set<String>,
        addedAfterEpochMillis: Long,
        enrollmentBaseline: LocalDiscoveryCheckpoint? = null,
    ): ExistingMediaPage = ExistingMediaPage(emptyList(), moreComing = false)

    /**
     * The ids of every item [discoverEligibleMedia] covers, regardless of checkpoint, for counting progress. With
     * [includeExisting], also those [discoverExistingMedia] covers.
     */
    suspend fun eligibleMediaIds(
        scope: BackupScope,
        folders: Set<String>,
        addedAfterEpochMillis: Long,
        enrollmentBaseline: LocalDiscoveryCheckpoint? = null,
        includeExisting: Boolean = false,
    ): Set<String> = emptySet()

    /**
     * Display names of JPEGs in [raw]'s folder that [RawJpegPairs] could pair with it, among only the items automatic
     * backup covers for this [scope], [folders] and enrollment, so a match is a JPEG that itself backs up. Empty when
     * this source cannot tell.
     */
    suspend fun companionJpegNames(
        raw: DeviceMediaRecord,
        scope: BackupScope,
        folders: Set<String>,
        addedAfterEpochMillis: Long,
        enrollmentBaseline: LocalDiscoveryCheckpoint?,
        includeExisting: Boolean,
    ): List<String> = emptyList()

    /** Folders holding photos or videos on every volume, the camera first. */
    suspend fun deviceFolders(): List<DeviceFolder> = emptyList()

    /**
     * How many photos and videos [scope] covers in the camera folder and [folders], before and after enrollment, and
     * their bytes. Null without full access to photos and videos, since a partial count would mislead.
     */
    suspend fun librarySummary(scope: BackupScope, folders: Set<String>): BackupLibrarySummary? = null

    suspend fun captureEnrollmentBaseline(): LocalDiscoveryCheckpoint? = null

    /** Stable during a device boot; null means reboot cannot be proved. */
    fun bootSessionId(): String? = null

    /**
     * The MediaStore revision (generation and size) of [contentUri] now, or null when this source cannot tell. Checked
     * again right before Android's trash request, so a file edited after its proof check is never trashed.
     */
    suspend fun currentRevision(contentUri: String): String? = null

    /**
     * What the phone records about [contentUri] beyond its bytes: whether it is a favourite, and its own caption. A
     * value that cannot be read counts as absent.
     */
    suspend fun phoneMetadata(contentUri: String, mimeType: String): PhoneMetadata = PhoneMetadata()

    fun createTrashRequest(contentUris: List<String>): IntentSender

    suspend fun readTrashState(contentUri: String): LocalTrashState?
}
