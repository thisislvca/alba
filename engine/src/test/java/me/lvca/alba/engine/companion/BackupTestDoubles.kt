package me.lvca.alba.engine.companion

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import me.lvca.alba.engine.model.AccountBinding
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.CandidatePage
import me.lvca.alba.engine.model.CloudLibraryIndex
import me.lvca.alba.engine.model.ICloudDestination
import me.lvca.alba.engine.model.ICloudPhotoProtocol
import me.lvca.alba.engine.model.ICloudStorageFullException
import me.lvca.alba.engine.model.LibraryCandidate
import me.lvca.alba.engine.model.LibraryIndexState
import me.lvca.alba.engine.model.LivePhotoAttachRefusedException
import me.lvca.alba.engine.model.LivePhotoAttachment
import me.lvca.alba.engine.model.LivePhotoVideo
import me.lvca.alba.engine.model.OneShotUploadSource
import me.lvca.alba.engine.model.PhoneMetadata
import me.lvca.alba.engine.model.PreparedICloudUpload
import me.lvca.alba.engine.model.ProtocolArea
import me.lvca.alba.engine.model.ProtocolPause
import me.lvca.alba.engine.model.ProtocolStatusGate
import me.lvca.alba.engine.model.RemoteOriginalObservation
import me.lvca.alba.engine.model.RemotePairCandidate
import me.lvca.alba.engine.model.RemoteRecordRef
import me.lvca.alba.engine.model.UploadAcceptance
import me.lvca.alba.engine.model.UploadProcessingStatus
import me.lvca.alba.engine.model.UploadReceipt
import me.lvca.alba.engine.model.WakeupScheduler
import me.lvca.alba.engine.source.DeviceMediaRecord
import me.lvca.alba.engine.source.ExactOriginalEvidence
import me.lvca.alba.engine.source.ExactOriginalSource
import me.lvca.alba.engine.source.ExistingMedia
import me.lvca.alba.engine.source.ExistingMediaCursor
import me.lvca.alba.engine.source.ExistingMediaPage
import me.lvca.alba.engine.source.InPlaceDescription
import me.lvca.alba.engine.source.InPlaceOriginal
import me.lvca.alba.engine.source.LocalDiscoveryCheckpoint
import me.lvca.alba.engine.source.LocalDiscoveryPage
import me.lvca.alba.engine.source.LocalTrashState
import me.lvca.alba.engine.source.UnsupportedUploadException
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest

/**
 * A phone whose MediaStore items and bytes the test sets. [items] are new since enrollment; [existing] were already on
 * the phone then; [uncovered] are on the phone but outside what backup covers.
 */
internal open class TestPhone(private val context: Context) : ExactOriginalSource {
    val items = mutableListOf<DeviceMediaRecord>()
    val existing = mutableListOf<DeviceMediaRecord>()
    val uncovered = mutableListOf<DeviceMediaRecord>()

    /** Each item's bytes, by content URI. */
    val bytes = mutableMapOf<String, ByteArray>()

    /** Each item's MediaStore revision (generation and size), by content URI. */
    val revisions = mutableMapOf<String, String>()

    /** The bytes of any item picked by a content URI the test did not add; null when such an item cannot be read. */
    var pickedBytes: ByteArray? = null

    /** MediaStore's DATE_TAKEN by content URI; items without one have only their modification date. */
    val dateTaken = mutableMapOf<String, Long>()

    /** Items the upload format check refuses, with the refusal's message, by content URI. */
    val refusals = mutableMapOf<String, String>()

    /** Items whose copy always fails. */
    val unreadable = mutableSetOf<String>()

    /** Items whose bytes changed since they were backed up: a hash reads other bytes, though the revision is the same. */
    val changed = mutableSetOf<String>()

    /** Items whose revision can no longer be read. */
    val revisionUnknown = mutableSetOf<String>()

    /** Items edited after their last check: their revision reads as new. */
    val editedAfterCheck = mutableSetOf<String>()

    /** What the phone records about an item beyond its bytes, by content URI. */
    val metadata = mutableMapOf<String, PhoneMetadata>()

    /** How many times a whole file was read to hash it, without a copy. */
    var hashReads = 0
    var onHash: () -> Unit = {}
    var existingPagesRead = 0
    var lastScope: BackupScope? = null
    var backupAccess = true
    var fingerprint = "full:unredacted:test"
    var boot: String? = null
    var trashState: LocalTrashState? = LocalTrashState(true, null)

    /** When every item was last modified, as MediaStore reports it. */
    var modifiedAt = MODIFIED_AT

    /** A record for item [id], with its [content] and revision known to the phone but in none of its lists yet. */
    fun record(
        id: Long, name: String = "IMG_$id.jpg", content: ByteArray = jpeg(id), capturedAt: Long = 1_000L + id,
        mimeType: String = "image/jpeg",
    ): DeviceMediaRecord {
        val record = DeviceMediaRecord(
            id = "device:external:$id", fileName = name, capturedAtEpochMillis = capturedAt, width = 10, height = 10,
            contentUri = "content://media/external/images/media/$id", sourceRevision = "rev:$id", volumeName = "external",
            volumeVersion = "v1", mediaStoreId = id, generationModified = id, mimeType = mimeType,
            byteCount = content.size.toLong(),
        )
        bytes[record.contentUri] = content
        revisions[record.contentUri] = record.sourceRevision
        return record
    }

    fun add(id: Long, name: String = "IMG_$id.jpg", content: ByteArray = jpeg(id), capturedAt: Long = 1_000L + id) =
        record(id, name, content, capturedAt).also { items += it }

    private fun find(contentUri: String) = (items + existing + uncovered).firstOrNull { it.contentUri == contentUri }

    override fun permissionFingerprint() = fingerprint
    override fun hasAutomaticBackupAccess() = backupAccess
    override fun bootSessionId() = boot
    override suspend fun captureEnrollmentBaseline() = LocalDiscoveryCheckpoint("external", "v1", 0, Long.MAX_VALUE)
    override suspend fun phoneMetadata(contentUri: String, mimeType: String) = metadata[contentUri] ?: PhoneMetadata()

    override suspend fun discoverEligibleMedia(
        checkpoint: LocalDiscoveryCheckpoint?, limit: Int, scope: BackupScope, folders: Set<String>,
        addedAfterEpochMillis: Long, enrollmentBaseline: LocalDiscoveryCheckpoint?,
    ): LocalDiscoveryPage {
        lastScope = scope
        val after = checkpoint?.generationModified ?: -1L
        val remaining = items.filter { it.generationModified > after }
        val page = remaining.take(limit)
        return LocalDiscoveryPage(
            page,
            LocalDiscoveryCheckpoint("external", "v1", page.lastOrNull()?.generationModified ?: after, page.lastOrNull()?.mediaStoreId ?: -1),
            remaining.size > limit,
        )
    }

    /** [existing], newest first, as MediaStore pages it. */
    override suspend fun discoverExistingMedia(
        cursor: ExistingMediaCursor?, limit: Int, scope: BackupScope, folders: Set<String>,
        addedAfterEpochMillis: Long, enrollmentBaseline: LocalDiscoveryCheckpoint?,
    ): ExistingMediaPage {
        existingPagesRead += 1
        val newestFirst = existing.sortedWith(compareByDescending<DeviceMediaRecord> { it.capturedAtEpochMillis }.thenByDescending { it.mediaStoreId })
            .map { ExistingMedia(it, ExistingMediaCursor("v1", it.capturedAtEpochMillis, it.mediaStoreId)) }
        val remaining = if (cursor == null) newestFirst else newestFirst.filter {
            it.cursor.sortKeyEpochMillis < cursor.sortKeyEpochMillis ||
                (it.cursor.sortKeyEpochMillis == cursor.sortKeyEpochMillis && it.cursor.mediaStoreId < cursor.mediaStoreId)
        }
        return ExistingMediaPage(remaining.take(limit), remaining.size > limit)
    }

    override suspend fun eligibleMediaIds(
        scope: BackupScope, folders: Set<String>, addedAfterEpochMillis: Long,
        enrollmentBaseline: LocalDiscoveryCheckpoint?, includeExisting: Boolean,
    ) = (items + if (includeExisting) existing else emptyList()).map { it.id }.toSet()

    override suspend fun companionJpegNames(
        raw: DeviceMediaRecord, scope: BackupScope, folders: Set<String>, addedAfterEpochMillis: Long,
        enrollmentBaseline: LocalDiscoveryCheckpoint?, includeExisting: Boolean,
    ) = (items + if (includeExisting) existing else emptyList())
        .filter { it.deviceFolderId == raw.deviceFolderId && it.mimeType == "image/jpeg" }
        .map { it.fileName }

    override suspend fun copySelected(contentUri: String, displayNameHint: String?, output: OutputStream) =
        evidence(contentUri, displayNameHint, output)

    override suspend fun copyMediaStoreItem(contentUri: String, expectedRevision: String, output: OutputStream): ExactOriginalEvidence {
        refusals[contentUri]?.let { throw UnsupportedUploadException(it) }
        check(contentUri !in unreadable) { "unreadable" }
        check(expectedRevision.isBlank() || expectedRevision == revisions[contentUri]) { "changed before staging" }
        return evidence(contentUri, null, output)
    }

    override suspend fun hashMediaStoreItem(contentUri: String, expectedRevision: String): ExactOriginalEvidence {
        hashReads += 1
        onHash()
        return evidence(contentUri, null, null, if (contentUri in changed) byteArrayOf(-1, -40, -1, 9) else null)
    }

    override suspend fun currentRevision(contentUri: String): String? = when (contentUri) {
        in revisionUnknown -> null
        in editedAfterCheck -> "edited"
        else -> revisions[contentUri] ?: pickedBytes?.let { PICKED_REVISION }
    }

    /** Whether items can be read in place, as MediaStore files on a phone can; otherwise each is staged as a copy. */
    var readsInPlace = false

    /** How many times each item was opened in place. */
    val inPlaceOpens = mutableMapOf<String, Int>()

    /** Runs right after an item is opened in place for the nth time, with the content URI and n. */
    var onOpenedInPlace: (String, Int) -> Unit = { _, _ -> }

    /** Edits an item as a photo editor would: new bytes, a new MediaStore revision. */
    fun edit(contentUri: String, content: ByteArray) {
        bytes[contentUri] = content
        revisions[contentUri] = "edited:" + sha256(content).take(8)
    }

    override suspend fun openInPlace(contentUri: String, expectedRevision: String): InPlaceOriginal? {
        if (!readsInPlace) return null
        val revision = requireNotNull(revisions[contentUri])
        require(expectedRevision.isBlank() || expectedRevision == revision) { "changed before staging" }
        val content = requireNotNull(bytes[contentUri])
        // Like MediaStore's: an open descriptor on a file that has no path the app could open again.
        val view = File.createTempFile("in-place", ".jpg").apply { writeBytes(content) }
        val open = java.io.RandomAccessFile(view, "r")
        check(view.delete()) { "The test file keeps no path" }
        return InPlaceOriginal(
            InPlaceDescription(
                contentUri = contentUri, displayName = requireNotNull(find(contentUri)).fileName,
                lineageKey = "lineage:$contentUri", sourceRevision = revision, acquisitionMethod = "TEST_IN_PLACE",
                originalFormatRequested = true, unredacted = true, lastModifiedAtEpochMillis = modifiedAt,
                dateTakenEpochMillis = null,
            ),
            byteCount = content.size.toLong(), descriptor = open.fd,
            stream = {
                val opens = (inPlaceOpens[contentUri] ?: 0) + 1
                inPlaceOpens[contentUri] = opens
                // What the open file holds now; an edit after this point shows in the size and modification time.
                ByteArrayInputStream(requireNotNull(bytes[contentUri])).also { onOpenedInPlace(contentUri, opens) }
            },
            unchanged = { revisions[contentUri] == revision },
            release = { open.close() },
        )
    }

    override suspend fun openMediaStoreBytes(contentUri: String): java.io.InputStream? =
        bytes[contentUri]?.takeIf { contentUri !in unreadable }?.let(::ByteArrayInputStream)

    override fun createTrashRequest(contentUris: List<String>): IntentSender = PendingIntent.getActivity(
        context, 45, Intent("me.lvca.alba.TEST_TRASH").setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE,
    ).intentSender

    override suspend fun readTrashState(contentUri: String): LocalTrashState? = trashState

    private fun evidence(contentUri: String, name: String?, output: OutputStream?, read: ByteArray? = null): ExactOriginalEvidence {
        val content = read ?: requireNotNull(bytes[contentUri] ?: pickedBytes) { "No such item" }
        output?.write(content)
        return ExactOriginalEvidence(
            contentUri = contentUri, displayName = name ?: find(contentUri)?.fileName ?: "selected.jpg",
            mimeType = "image/jpeg", lineageKey = "lineage:$contentUri", sourceRevision = revisions[contentUri] ?: PICKED_REVISION,
            acquisitionMethod = "TEST", originalFormatRequested = true, unredacted = true, formatValidated = true,
            byteCount = content.size.toLong(), sha256Hex = sha256(content), lastModifiedAtEpochMillis = modifiedAt,
            dateTakenEpochMillis = dateTaken[contentUri],
        )
    }

    companion object {
        const val MODIFIED_AT = 1_700_000_000_000L
        const val PICKED_REVISION = "rev"

        /** A minimal JPEG-signed original, distinct per [id]. */
        fun jpeg(id: Long, size: Int = 7) = ByteArray(size) { index ->
            when (index) {
                0, 2 -> -1
                1 -> -40
                else -> (id + index).toByte()
            }
        }
    }
}

/**
 * iCloud as the upload protocol sees it. Each upload goes through the protocol's journal phases; Apple's content store
 * answers with a receipt for the bytes it read, and the registered CPLMaster carries the receipt's size and checksum in
 * its original resource and fingerprint, as Apple's own records do. Tests can change what iCloud records, hold uploads
 * in flight, freeze them at a phase as a process death would, drop their connection, and lose a registration's
 * response. [library] holds originals already in the iCloud library before backup, by asset record name.
 */
internal class TestICloud : ICloudPhotoProtocol {
    /** Each attempt's journal phase, as the real protocol saves it. */
    val phases = mutableMapOf<String, String>()
    private val receipts = mutableMapOf<String, UploadReceipt>()

    /** The bytes each attempt sent, by attempt id. */
    val sentBytes = mutableMapOf<String, ByteArray>()

    /** The library's change feed since the upload started: every registered pair, plus [extraPairs]. */
    val registered = mutableListOf<RemotePairCandidate>()
    val extraPairs = mutableListOf<RemotePairCandidate>()

    /** What iCloud stores for each master, for downloads. */
    val stored = mutableMapOf<String, ByteArray>()

    /** Uploaded originals downloaded afresh (byte checks). */
    var downloads = 0
    var registrations = 0
    var uploadStarts = 0
    var uploadCancels = 0
    val uploadedNames = mutableListOf<String>()

    /** Each prepared upload's file name, the date iCloud is given, and its capture offset. */
    val preparedDates = mutableListOf<Triple<String, Long?, Int?>>()
    var beforePrepare: () -> Unit = {}
    var beforeStart: suspend () -> Unit = {}

    /** Apple's receipt for the bytes it read; returning null models a protocol without receipts. */
    var receiptFor: (ByteArray) -> UploadReceipt? = { UploadReceipt(it.size.toLong(), checksum(it)) }

    /** Changes the CPLMaster iCloud records for a registration, to model a difference on Apple's side. */
    var recordAs: (RemotePairCandidate) -> RemotePairCandidate = { it }

    /** Changes the bytes iCloud serves for a master, to model an original that differs from what was received. */
    var serveAs: (ByteArray) -> ByteArray = { it }

    /** While set, iCloud refuses each file at registration with this status, as it does a file it will not take. */
    var rejectStatus: Int? = null

    /** While set, iCloud refuses each reservation for lack of storage, before any byte is sent. */
    var storageFull = false

    /** Whether Apple reports each upload as a copy of an asset already in the library (HTTP 409). */
    var duplicate = false

    /** The processing job iCloud names in each acceptance, and what its status endpoint answers. */
    var uploadJobId: String? = null
    var processingStatus: UploadProcessingStatus = UploadProcessingStatus.Unknown
    var statusReadFails = false
    var authorized = true

    /** The next registrations reach iCloud but their response is lost. */
    var lostResponses = 0

    /** Phases at which the next uploads freeze, one per upload, as a process death there would leave them. */
    val freezeAt = ArrayDeque<String>()
    var frozen = 0
    var onFrozen: (Int) -> Unit = {}

    /** Phases at which the next uploads lose their connection, one per upload: RESERVED, BYTES_SENDING or REGISTERING. */
    val dropAt = ArrayDeque<String>()

    /** While set, iCloud keeps no upload journal: every attempt answers this to canResume, and none is known unsent. */
    var resumeWithoutJournal: Boolean? = null

    /** While set, each upload waits here after its bytes are read, so several can be in flight at once. */
    var hold: CompletableDeferred<Unit>? = null
    var inFlight = 0
    var maxInFlight = 0
    var onInFlight: (Int) -> Unit = {}

    override fun isWriteAuthorized() = authorized
    override suspend fun canResume(binding: AccountBinding, attemptId: String) =
        resumeWithoutJournal ?: (phases[attemptId] in RESUMABLE)
    override suspend fun registrationNeverSent(binding: AccountBinding, attemptId: String) =
        resumeWithoutJournal == null && phases[attemptId].let { it == null || it in BEFORE_REGISTRATION }
    override suspend fun uploadReceipt(binding: AccountBinding, attemptId: String) = receipts[attemptId]
    override fun currentDestination() = ICloudDestination(ACCOUNT, "session", "test@example.com")
    var onCaptureChangeToken: () -> Unit = {}
    override suspend fun captureChangeToken(binding: AccountBinding) = "before".also { onCaptureChangeToken() }

    override suspend fun uploadProcessingStatus(binding: AccountBinding, acceptance: UploadAcceptance): UploadProcessingStatus {
        check(acceptance.uploadJobId == uploadJobId)
        if (statusReadFails) throw IOException("Status endpoint unavailable")
        return processingStatus
    }

    override suspend fun prepareOriginal(
        binding: AccountBinding, fileName: String, source: OneShotUploadSource, lastModifiedAtEpochMillis: Long?,
        captureOffsetMinutes: Int?,
    ): PreparedICloudUpload {
        beforePrepare()
        preparedDates += Triple(fileName, lastModifiedAtEpochMillis, captureOffsetMinutes)
        return object : PreparedICloudUpload {
            override suspend fun startOnce(attemptId: String) = start(attemptId, fileName, source)
            override fun cancel() { uploadCancels += 1 }
        }
    }

    private suspend fun start(attemptId: String, fileName: String, source: OneShotUploadSource): UploadAcceptance {
        uploadStarts += 1
        beforeStart()
        val freeze = freezeAt.removeFirstOrNull()
        val drop = dropAt.removeFirstOrNull()
        if (phases[attemptId] == null || phases[attemptId] == "RESERVING") reserve(attemptId, freeze, drop)
        if (phases[attemptId] == "RESERVED") send(attemptId, source, freeze, drop)
        check(phases[attemptId] == "RECEIPT_SAVED") { "An uncertain write cannot be replayed" }
        phases[attemptId] = "REGISTERING"
        dropIf(drop, "REGISTERING")
        rejectStatus?.let { throw me.lvca.alba.engine.model.ICloudRejectedUploadException(it) }
        val bytes = requireNotNull(sentBytes[attemptId])
        registrations += 1
        uploadedNames += fileName
        val master = "master:$attemptId"
        stored[master] = bytes
        registered += recordAs(
            RemotePairCandidate(
                RemoteRecordRef(master, "tag"), RemoteRecordRef("asset:$attemptId", "tag"),
                relationIsCurrent = true, masterDeleted = false, assetDeleted = false,
                originalResourceIdentity = "resource:$master",
                originalByteCount = bytes.size.toLong(),
                originalFileChecksum = checksum(bytes),
                originalFingerprint = checksum(bytes),
            ),
        )
        if (lostResponses > 0) {
            lostResponses -= 1
            throw IOException("connection reset after registration")
        }
        phases[attemptId] = "ACCEPTED"
        return UploadAcceptance("request", master, "asset:$attemptId", duplicate, uploadJobId, receipts[attemptId])
    }

    private suspend fun reserve(attemptId: String, freeze: String?, drop: String?) {
        phases[attemptId] = "RESERVING"
        if (storageFull) throw ICloudStorageFullException()
        phases[attemptId] = "RESERVED"
        if (freeze == "RESERVED") freeze()
        dropIf(drop, "RESERVED")
    }

    /** Sends the bytes of a reserved attempt and saves Apple's receipt for them. */
    private suspend fun send(attemptId: String, source: OneShotUploadSource, freeze: String?, drop: String?) {
        phases[attemptId] = "BYTES_SENDING"
        dropIf(drop, "BYTES_SENDING")
        val read = source.openOnce().use { it.readBytes() }
        if (freeze == "BYTES_SENDING") freeze()
        inFlight += 1
        maxInFlight = maxOf(maxInFlight, inFlight)
        onInFlight(inFlight)
        try {
            hold?.await()
        } finally {
            inFlight -= 1
        }
        sentBytes[attemptId] = read
        receiptFor(read)?.let { receipts[attemptId] = it }
        phases[attemptId] = "RECEIPT_SAVED"
        if (freeze == "RECEIPT_SAVED") freeze()
    }

    private fun dropIf(drop: String?, phase: String) {
        if (drop == phase) throw IOException("connection reset at $phase")
    }

    private suspend fun freeze(): Nothing {
        frozen += 1
        onFrozen(frozen)
        awaitCancellation()
    }

    /** While set, the change feed has not caught up: it reports no new records, though they are in the library. */
    var feedLags = false

    /** While set, the change feed answers with these pages in turn, the last one again once they run out. */
    var feedPages: List<CandidatePage>? = null
    var candidateReads = 0

    override suspend fun findUploadCandidates(
        binding: AccountBinding, afterChangeToken: String, acceptance: UploadAcceptance?, limit: Int,
    ): CandidatePage {
        candidateReads += 1
        feedPages?.let { return it[minOf(candidateReads - 1, it.lastIndex)] }
        return CandidatePage(if (feedLags) emptyList() else registered + extraPairs, nextChangeToken = "after", moreComing = false)
    }

    override suspend fun streamFreshOriginal(
        binding: AccountBinding, pair: RemotePairCandidate, output: OutputStream,
    ): RemoteOriginalObservation {
        library[pair.asset.name]?.let { return streamLibraryOriginal(pair, it, output) }
        downloads += 1
        val bytes = serveAs(requireNotNull(stored[pair.master.name]) { "Nothing stored for ${pair.master.name}" })
        output.write(bytes)
        return RemoteOriginalObservation(pair.originalResourceIdentity, bytes.size.toLong())
    }

    override suspend fun libraryPair(binding: AccountBinding, masterRecordName: String, assetRecordName: String): RemotePairCandidate? {
        lookups += assetRecordName
        if (assetRecordName in library) {
            return libraryItem(assetRecordName.removePrefix("asset-")).takeUnless { assetRecordName in recentlyDeleted + expunged }
        }
        return (registered + extraPairs).firstOrNull { it.master.name == masterRecordName && it.asset.name == assetRecordName }
    }

    /** Originals already in the library, by asset record name ("asset-<name>", with master "master-<name>"). */
    val library = mutableMapOf<String, ByteArray>()
    val recentlyDeleted = mutableSetOf<String>()

    /** Assets Photos expunged; like Recently Deleted, the protocol never offers them. */
    val expunged = mutableSetOf<String>()

    /** Wraps the sink's refusals the way a transport may, so the check cannot rely on the exception's type. */
    var wrapWriteErrors = false

    /** Library assets whose download ends early, after this many bytes, as a cut connection would. */
    val truncatedTo = mutableMapOf<String, Int>()

    /** Library assets whose original changes between the fresh lookup and the download. */
    val identityChanges = mutableSetOf<String>()

    /** Runs as each library original starts to download. */
    var onStream: suspend () -> Unit = {}

    /** While set, every library original fails to download. */
    var failDownloads = false
    val lookups = mutableListOf<String>()
    val libraryDownloads = mutableListOf<String>()
    var bytesStreamed = 0

    /** The pair of library item [name], as the protocol reads it. */
    fun libraryItem(name: String) = RemotePairCandidate(
        RemoteRecordRef("master-$name", "tag"), RemoteRecordRef("asset-$name", "tag"),
        relationIsCurrent = true, masterDeleted = false, assetDeleted = false, originalResourceIdentity = "resource:asset-$name",
    )

    private suspend fun streamLibraryOriginal(pair: RemotePairCandidate, original: ByteArray, output: OutputStream): RemoteOriginalObservation {
        libraryDownloads += pair.asset.name
        onStream()
        if (failDownloads) throw IOException("connection reset")
        val sent = original.copyOf(truncatedTo[pair.asset.name] ?: original.size)
        try {
            sent.forEach { byte -> output.write(byte.toInt()); bytesStreamed += 1 }
        } catch (refused: IOException) {
            throw if (wrapWriteErrors) IOException("transport failed while streaming", refused) else refused
        }
        val identity = if (pair.asset.name in identityChanges) "changed" else pair.originalResourceIdentity
        // Reports the full size even when cut short: only what actually arrived may count.
        return RemoteOriginalObservation(identity, original.size.toLong())
    }

    /** A library item another client uploaded with exactly [bytes], under [master]. */
    fun pairLike(bytes: ByteArray, master: String) = RemotePairCandidate(
        RemoteRecordRef(master, "tag"), RemoteRecordRef("asset-of-$master", "tag"),
        relationIsCurrent = true, masterDeleted = false, assetDeleted = false, originalResourceIdentity = "resource:$master",
        originalByteCount = bytes.size.toLong(), originalFileChecksum = checksum(bytes),
        originalFingerprint = checksum(bytes),
    ).also { stored[master] = bytes }

    /** Edits made to the iCloud records after upload, and how many were tried. */
    val applied = mutableListOf<Pair<String, PhoneMetadata>>()
    var metadataAttempts = 0
    var metadataFails = false

    override suspend fun applyPhoneMetadata(binding: AccountBinding, assetRecordName: String, metadata: PhoneMetadata) {
        metadataAttempts += 1
        if (metadataFails) throw IOException("connection reset while editing")
        applied += assetRecordName to metadata
    }

    /** Each master's Live Photo video, as the attach left it. */
    val liveVideos = mutableMapOf<String, ByteArray>()

    /** Each Live Photo attach's journal phase, as the real protocol saves it: receipts saved, then modified. */
    val livePhases = mutableMapOf<String, String>()
    val attaches = mutableListOf<LivePhotoVideo>()
    var liveUploads = 0
    var liveModifies = 0

    /** While set, iCloud refuses each attach with this code, as it does one a retry would not change. */
    var refuseLive: String? = null

    /** The next attaches die after the video was uploaded and its receipts saved, before the records are modified. */
    var liveCrashesAfterUpload = 0

    /** Changes what a re-read of a master's video shows, to model a record without the attached video. */
    var liveRecordAs: (UploadReceipt?) -> UploadReceipt? = { it }

    /** Changes the Live Photo video bytes iCloud serves, to model one that differs from what was attached. */
    var serveLiveAs: (ByteArray) -> ByteArray = { it }
    var liveDownloads = 0

    override suspend fun attachLivePhotoVideo(
        binding: AccountBinding,
        attachId: String,
        masterRecordName: String,
        assetRecordName: String,
        video: LivePhotoVideo,
    ): LivePhotoAttachment {
        refuseLive?.let { throw LivePhotoAttachRefusedException("refused", it) }
        attaches += video
        if (livePhases[attachId] == null) {
            liveUploads += 1
            livePhases[attachId] = "LIVE_RECEIPTS_SAVED"
            if (liveCrashesAfterUpload > 0) {
                liveCrashesAfterUpload -= 1
                throw IOException("process died after the video was uploaded")
            }
        }
        if (livePhases[attachId] == "LIVE_RECEIPTS_SAVED") {
            liveModifies += 1
            liveVideos[masterRecordName] = video.bytes
            livePhases[attachId] = "LIVE_MODIFIED"
        }
        return LivePhotoAttachment(UploadReceipt(video.byteCount, checksum(video.bytes)), mediaGroupIdWritten = true)
    }

    override suspend fun livePhotoVideoResource(binding: AccountBinding, masterRecordName: String): UploadReceipt? =
        liveRecordAs(liveVideos[masterRecordName]?.let { UploadReceipt(it.size.toLong(), checksum(it)) })

    override suspend fun streamLivePhotoVideo(binding: AccountBinding, masterRecordName: String, output: OutputStream): Long {
        liveDownloads += 1
        val bytes = serveLiveAs(requireNotNull(liveVideos[masterRecordName]))
        output.write(bytes)
        return bytes.size.toLong()
    }

    companion object {
        const val ACCOUNT = "account"
        val RESUMABLE = setOf("RESERVING", "RESERVED", "RECEIPT_SAVED", "ACCEPTED")
        val BEFORE_REGISTRATION = setOf("RESERVING", "RESERVED", "BYTES_SENDING", "RECEIPT_SAVED")

        /** Apple's checksum of an original, as its receipt and CPLMaster give it: opaque, and the same for the same bytes. */
        fun checksum(bytes: ByteArray) = "apple:" + sha256(bytes).take(24)
    }
}

/**
 * The synced iCloud catalog over [icloud]'s library: every registered pair and extra pair, by size, named [names] (or
 * after its master). [refreshedAt] is when the test last "refreshed" it; [reads] counts the lookups.
 */
internal class TestLibrary(private val icloud: TestICloud) : CloudLibraryIndex {
    var refreshedAt: Long? = null
    var reads = 0
    val names = mutableMapOf<String, String>()

    override suspend fun state(binding: AccountBinding) =
        if (refreshedAt == null) LibraryIndexState.NOT_SYNCED else LibraryIndexState.READY

    override suspend fun candidates(binding: AccountBinding, byteCount: Long, limit: Int): List<LibraryCandidate> {
        reads += 1
        return (icloud.registered + icloud.extraPairs).filter { it.originalByteCount == byteCount }.take(limit).map {
            LibraryCandidate("icloud:test:${it.asset.name}", it.master.name, it.asset.name, names[it.master.name] ?: it.master.name,
                byteCount, capturedAtEpochMillis = 0)
        }
    }

    override suspend fun refreshedAt(binding: AccountBinding) = refreshedAt
}

/** A remote protocol status the test switches by hand. */
internal class TestProtocolStatus : ProtocolStatusGate {
    private val current = MutableStateFlow<List<ProtocolPause>>(emptyList())
    override val pauses = current
    override suspend fun pauseFor(area: ProtocolArea) = current.value.firstOrNull { area in it.areas }
    fun pause(vararg areas: ProtocolArea) { current.value = listOf(ProtocolPause("pause", areas.toSet())) }
    fun clear() { current.value = emptyList() }
}

internal object NoWakeups : WakeupScheduler {
    override suspend fun scheduleSoon() = Unit
    override suspend fun setAutomaticBackupEnabled(enabled: Boolean) = Unit
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
    .joinToString(separator = "") { "%02x".format(it) }
