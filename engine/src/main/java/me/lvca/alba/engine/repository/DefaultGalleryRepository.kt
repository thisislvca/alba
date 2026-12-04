package me.lvca.alba.engine.repository

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import me.lvca.alba.engine.cache.CachePruneResult
import me.lvca.alba.engine.cache.InsufficientStorageException
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.database.CatalogCheckpointEntity
import me.lvca.alba.engine.database.CatalogItemEntity
import me.lvca.alba.engine.database.CatalogScanEntity
import me.lvca.alba.engine.database.CollectionEntity
import me.lvca.alba.engine.database.CollectionMemberEntity
import me.lvca.alba.engine.database.DisplayLink
import me.lvca.alba.engine.database.MediaCacheEntity
import me.lvca.alba.engine.database.mediaDetails
import me.lvca.alba.engine.database.retryFailedReads
import me.lvca.alba.engine.database.toEntity
import me.lvca.alba.engine.database.toModel
import me.lvca.alba.engine.model.*
import me.lvca.alba.engine.model.AvailabilityResolver
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.model.GalleryRepository
import me.lvca.alba.engine.model.MediaOrigin
import me.lvca.alba.engine.model.RefreshSummary
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.source.*
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.DeviceCatalogSource
import java.io.File
import java.util.UUID

class DefaultGalleryRepository(
    private val database: AlbaDatabase,
    private val cloudSource: CloudCatalogSource,
    private val deviceSource: DeviceCatalogSource?,
    private val cache: MediaFileCache,
    private val now: () -> Long = System::currentTimeMillis,
    /** Waits between attempts while iCloud asks Alba to slow down; tests pass a recorder. */
    private val pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    /** Alba's remote protocol status: it can refuse library or Shared Album edits while an iCloud change is checked. */
    private val protocolStatus: ProtocolStatusGate = ProtocolStatusGate.Open,
    /** The thumbnail budget, read whenever the offline set is computed. */
    private val thumbnailBudget: () -> ThumbnailBudget = { ThumbnailBudget.DEFAULT },
    /** How many of the newest photos a budget keeps; tests use small sets. */
    private val setSize: (ThumbnailBudget) -> Int = ThumbnailBudget::capacity,
    /** How long each refresh step took and every wait Apple asked for. */
    private val diagnostics: RefreshDiagnostics = RefreshDiagnostics.None,
) : GalleryRepository {
    private val dao = database.catalogDao()
    private val sync = database.catalogSyncDao()
    private val library = database.libraryDao()
    private val offlineSet = database.offlineThumbnailDao()
    private val refreshLock = Mutex()

    /** One library sync at a time; edits never take it. */
    private val syncLock = Mutex()
    private val editLock = Mutex()
    private val previewPublicationLock = Mutex()
    private val catalogPermits = Semaphore(2)
    private val exclusiveEntry = Mutex()
    private val mediaLocks = Array(MEDIA_LOCK_STRIPES) { Mutex() }
    private val offlineSetLock = Mutex()
    private val priority = SyncPriority()

    /** Counts edits and phone scans of the catalog, which the library shows at once even while a full read runs. */
    private val catalogEdits = MutableStateFlow(0L)

    /** When this process last read every shared album in full, for [checkForChanges]. */
    @Volatile private var sharedAlbumsReadAt: Long? = null

    private val pacing = RefreshPacing(diagnostics, pause)
    private val changeFeed = ChangeFeed(cloudSource, pacing, diagnostics, sync, library,
        checkAccount = { checkAccount(it, "Account changed during sync") },
        write = { account, block -> writeLocked(account) { block() } }, writeRecords = ::writeRecords)

    override suspend fun accountProfile() = cloudSource.accountProfile()
    override suspend fun storageUsage() = cloudSource.storageUsage()

    override suspend fun localStorageUsage() = cache.usage()

    override suspend fun clearLocalMedia(category: LocalMediaCategory) = refreshLock.withLock {
        exclusiveCatalog {
            val removed = cache.clear(category)
            database.withTransaction {
                removed.chunked(400).forEach { paths ->
                    dao.clearPreviewPaths(paths)
                    dao.clearViewerPaths(paths)
                    dao.clearOriginalPaths(paths)
                }
            }
        }
    }

    // Serialize edits with refresh so a snapshot obtained before an edit cannot overwrite it.

    /** Runs an edit of [area] in iCloud; the remote status is checked first, so a paused edit takes no lock. */
    private suspend fun <T> edit(area: ProtocolArea, block: suspend (String) -> T): T {
        requireWritable(area)
        return edit(block)
    }

    /** Refuses a write to iCloud that Alba's remote protocol status pauses now. Nothing changes locally either. */
    private suspend fun requireWritable(area: ProtocolArea) {
        if (protocolStatus.pauseFor(area) != null) throw PhotoCompanionException.Refused(StoredMessage.PAUSED_FOR_AN_ICLOUD_CHANGE)
    }

    private suspend fun <T> edit(block: suspend (String) -> T): T = refreshLock.withLock {
        // Wait for shared-album reads before taking the catalog permits, so a slow read never stalls downloads.
        editLock.withLock { exclusiveCatalog { try { block(cloudSource.accountLabel) } finally { catalogEdits.update { it + 1 } } } }
    }

    // Shared-album reads publish nothing locally, so they skip the refresh lock and catalog permits that made
    // opening a discussion wait for a whole library refresh. They still wait for edits, so a read never sees a
    // shared change half applied. The account check after the call refuses a result that straddled an account
    // switch; the refresh lock never fenced these reads, because sign-out changes the account label first and
    // only then clears the catalog under that lock.
    private suspend fun <T> readShared(block: suspend () -> T): T = editLock.withLock {
        val account = cloudSource.accountLabel
        block().also { checkAccount(account) }
    }

    /** Refuses to publish or return a result once the signed-in account is no longer [account]. */
    private fun checkAccount(account: String, message: String = "Check failed.") {
        check(cloudSource.accountLabel == account) { message }
    }

    private fun checkEditAccount(account: String) =
        checkAccount(account, StoredMessage.ACCOUNT_CHANGED_DURING_EDIT_REFRESH_TO_CHECK_THE_RESULT.code)

    override suspend fun setFavorite(mediaId: String, favorite: Boolean) = edit { account ->
        require(!SharedMediaIdentity.isShared(mediaId)) { "Shared albums use reactions, not personal favorites." }
        val local = dao.findById(mediaId)
        if (local?.origin == MediaOrigin.DEVICE.name) {
            val owner = "device:${local.sourceRevision.substringBefore(':')}"
            if (favorite) library.putMembers(listOf(CollectionMemberEntity(owner, GalleryQuery.FAVORITES, mediaId)))
            else library.removeMember(owner, GalleryQuery.FAVORITES, mediaId)
            dao.setLocalFavorite(mediaId, false)
            return@edit
        }
        requireCloudItem(mediaId)
        // Favorites of phone items stay local; only the iCloud change waits for a remote pause.
        requireWritable(ProtocolArea.LIBRARY_EDITS)
        cloudSource.setFavorite(mediaId, favorite)
        checkEditAccount(account)
        if (favorite) library.putMembers(listOf(CollectionMemberEntity(account, GalleryQuery.FAVORITES, mediaId)))
        else library.removeMember(account, GalleryQuery.FAVORITES, mediaId)
    }

    override suspend fun contributeToSharedAlbum(id: String, mediaIds: List<String>, operationId: String, caption: String): Boolean = edit(ProtocolArea.SHARED_ALBUMS) { account ->
        val album = requireNotNull(library.collection(account, id)).toModel()
        require(album.shared?.canContribute == true) { "You cannot add photos to this album." }
        val ids = mediaIds.distinct()
        require(ids.size in 1..50)
        ids.forEach { require(!SharedMediaIdentity.isShared(it)); requireNotNull(dao.findById(it)) }
        val cloud = ids.filter { requireNotNull(dao.findById(it)).origin == MediaOrigin.ICLOUD.name }
        val local = ids - cloud.toSet()
        // One contribution is one post; its caption goes on the first post written.
        var pendingCaption = caption.trim()
        var captionKept = true
        if (album.shared?.generation == SharedAlbumGeneration.MODERN && cloud.isNotEmpty()) {
            captionKept = cloudSource.contributeToSharedAlbum(id, cloud, operationId, pendingCaption)
            pendingCaption = ""
        }
        val files = if (album.shared?.generation == SharedAlbumGeneration.LEGACY) ids else local
        for (mediaId in files) {
            val item = requireNotNull(dao.findById(mediaId))
            require(!item.isTrashed && supportsLegacySharedUpload(MediaKind.valueOf(item.kind), item.mimeType)) {
                "Choose JPEG, PNG, HEIC, MP4 or MOV. Live Photo pairs need a library copy."
            }
            captionKept = uploadShared(account, id, operationId, "$operationId:$mediaId", item.fileName, pendingCaption) { output ->
                if (item.origin == MediaOrigin.DEVICE.name) requireNotNull(deviceSource).writeOriginal(requireNotNull(item.localUri), output)
                else if (cache.isReadable(item.originalCachePath)) java.io.File(item.originalCachePath!!).inputStream().use { it.copyTo(output) }
                else cloudSource.writeOriginal(mediaId, output)
            } && captionKept
            pendingCaption = ""
        }
        checkAccount(account, "Account changed. Refresh to check the contribution.")
        // Copies have their own remote identities. Only a fresh shared snapshot can publish membership.
        captionKept
    }

    override suspend fun contributeFilesToSharedAlbum(id: String, files: List<SharedUploadFile>, operationId: String, caption: String): Boolean = edit(ProtocolArea.SHARED_ALBUMS) { account ->
        val album = requireNotNull(library.collection(account, id)).toModel()
        require(album.shared?.canContribute == true) { "You cannot add photos to this album." }
        require(files.size in 1..50)
        var pendingCaption = caption.trim()
        var captionKept = true
        files.forEachIndexed { index, file ->
            captionKept = uploadShared(account, id, operationId, "$operationId:file:$index", file.name, pendingCaption) { file.write(it) } && captionKept
            pendingCaption = ""
        }
        checkAccount(account, "Account changed. Refresh to check the contribution.")
        captionKept
    }

    /** Reads only the shared albums from Apple and counts them; the catalog is not touched. */
    override suspend fun sharedAlbumCounts() = readShared {
        val snapshot = cloudSource.sharedAlbums()
        val byId = snapshot.records.associateBy { it.id }
        snapshot.collections.collections.map { album ->
            val members = snapshot.collections.members[album.id].orEmpty().mapNotNull(byId::get)
            SharedAlbumCount(album.id, album.name, members.size, members.maxOfOrNull { it.addedAtEpochMillis ?: it.capturedAtEpochMillis } ?: 0)
        }
    }

    /** Stages one file, checks its format and uploads it to the shared album [id]. */
    private suspend fun uploadShared(account: String, id: String, operationId: String, stageKey: String, name: String, caption: String,
        write: suspend (java.io.OutputStream) -> Unit): Boolean {
        val staged = cache.writeAtomically("shared-stage:$stageKey", "shared") { output -> write(output) }
        return try {
            val prepared = prepareSharedUpload(staged)
            checkAccount(account, "Account changed before shared upload.")
            cloudSource.uploadSharedPhoto(id, prepared.format.fileName(name), prepared.source, operationId, caption)
        } finally { cache.delete(staged.absolutePath) }
    }

    override suspend fun sharedActivity(id: String, rank: Int) = readShared { cloudSource.sharedActivity(id, rank) }
    override suspend fun sharedPostDiscussion(id: String) = readShared { cloudSource.sharedPostDiscussion(id) }
    override suspend fun sharedPostPhotos(id: String) = readShared { cloudSource.sharedPostPhotos(id) }
    override suspend fun sharedPostPreviews(ids: List<String>) = readShared {
        require(ids.size <= SHARED_POST_PREVIEW_BATCH)
        if (ids.isEmpty()) emptyMap() else cloudSource.sharedPostPreviews(ids)
    }
    override suspend fun pendingSharedInvitations() = readShared { cloudSource.pendingSharedInvitations() }
    override suspend fun resolveSharedInvitation(url: String) = readShared { cloudSource.resolveSharedInvitation(url) }
    override suspend fun respondSharedInvitation(id: String, accept: Boolean, operationId: String) = edit(ProtocolArea.SHARED_ALBUMS) { account ->
        cloudSource.respondSharedInvitation(id, accept, operationId); checkAccount(account)
    }
    override suspend fun sharedManagement(id: String) = readShared { cloudSource.sharedManagement(id) }
    override suspend fun sharedDiscussion(mediaId: String) = readShared {
        requireCloudItem(mediaId)
        cloudSource.sharedDiscussion(mediaId)
    }
    override suspend fun changeSharedAlbum(id: String, command: SharedCommand, operationId: String) = edit(ProtocolArea.SHARED_ALBUMS) { account ->
        val info = requireNotNull(library.collection(account, id)).toModel().shared ?: error("Not a shared album")
        if (command.action == SharedAction.SAVE_TO_LIBRARY && info.generation == SharedAlbumGeneration.LEGACY) {
            require(command.subject.substringBeforeLast(':') == id)
            val item = requireCloudItem(command.subject)
            val staged = cache.writeAtomically("shared-save:$operationId:${item.mediaId}", "shared") { cloudSource.writeOriginal(item.mediaId, it) }
            try {
                val prepared = prepareSharedUpload(staged)
                val format = prepared.format
                checkAccount(account)
                cloudSource.saveLegacySharedPhoto(item.mediaId, format.fileName(item.fileName), prepared.source)
            } finally { cache.delete(staged.absolutePath) }
        } else cloudSource.changeSharedAlbum(id, command, operationId)
        checkAccount(account, "Account changed. Refresh to check the result.")
    }

    override suspend fun createSharedAlbum(name: String, operationId: String, generation: me.lvca.alba.engine.model.SharedAlbumGeneration): GalleryCollection = edit(ProtocolArea.SHARED_ALBUMS) { account ->
        val album = cloudSource.createSharedAlbum(validAlbumName(name), operationId, generation)
        checkEditAccount(account)
        library.putCollections(listOf(album.toEntity(account)))
        album
    }

    override suspend fun createAlbum(name: String): GalleryCollection = edit(ProtocolArea.LIBRARY_EDITS) { account ->
        val album = cloudSource.createAlbum(validAlbumName(name))
        checkEditAccount(account)
        library.putCollections(listOf(CollectionEntity(account, album.id, album.name, album.parentId, album.isFolder, album.position)))
        album
    }

    override suspend fun deleteAlbum(id: String) = edit(ProtocolArea.LIBRARY_EDITS) { account ->
        editableAlbum(account, id)
        cloudSource.deleteAlbum(id)
        checkEditAccount(account)
        database.withTransaction {
            library.deleteCollectionMembers(account, id)
            library.deleteCollection(account, id)
        }
    }

    override suspend fun renameAlbum(id: String, name: String) = edit(ProtocolArea.LIBRARY_EDITS) { account ->
        val album = editableAlbum(account, id)
        val title = validAlbumName(name)
        cloudSource.renameAlbum(id, title)
        checkEditAccount(account)
        library.putCollections(listOf(album.copy(name = title)))
    }

    override suspend fun addToAlbum(id: String, mediaIds: List<String>) = edit(ProtocolArea.LIBRARY_EDITS) { account ->
        editableAlbum(account, id)
        val ids = mediaIds.distinct()
        require(ids.isNotEmpty() && ids.size <= 50) { StoredMessage.SELECT_UP_TO_50_ICLOUD_PHOTOS_AT_A_TIME.code }
        ids.forEach { require(!SharedMediaIdentity.isShared(it)); requireCloudItem(it) }
        cloudSource.addToAlbum(id, ids)
        checkEditAccount(account)
        library.putMembers(ids.map { CollectionMemberEntity(account, id, it) })
    }

    override suspend fun removeFromAlbum(id: String, mediaIds: List<String>) = edit(ProtocolArea.LIBRARY_EDITS) { account ->
        editableAlbum(account, id)
        val ids = mediaIds.distinct()
        require(ids.isNotEmpty() && ids.size <= 50)
        ids.forEach { require(!SharedMediaIdentity.isShared(it)); requireCloudItem(it) }
        cloudSource.removeFromAlbum(id, ids)
        checkEditAccount(account)
        database.withTransaction { ids.forEach { library.removeMember(account, id, it) } }
    }

    override suspend fun setCloudTrashed(mediaIds: List<String>, trashed: Boolean) = edit(ProtocolArea.LIBRARY_EDITS) { account ->
        val ids = mediaIds.distinct()
        require(ids.isNotEmpty() && ids.size <= 50)
        val items = ids.map { require(!SharedMediaIdentity.isShared(it)); requireCloudItem(it) }
        cloudSource.setCloudTrashed(ids, trashed)
        checkEditAccount(account)
        // iCloud deletes an item for good 30 days after it is deleted; the next refresh reads its own `dateExpunged`.
        val expires = if (trashed) now() + RECENTLY_DELETED_DAYS * DAY_MILLIS else null
        dao.upsertItems(items.map { it.copy(isTrashed = trashed, expiresAtEpochMillis = expires) })
    }

    override suspend fun setHidden(mediaIds: List<String>, hidden: Boolean) = edit(ProtocolArea.LIBRARY_EDITS) { account ->
        val ids = mediaIds.distinct()
        require(ids.isNotEmpty() && ids.size <= 50) { StoredMessage.SELECT_UP_TO_50_ICLOUD_PHOTOS_AT_A_TIME.code }
        val items = ids.map { require(!SharedMediaIdentity.isShared(it)); requireCloudItem(it) }
        require(items.none { it.isTrashed })
        cloudSource.setHidden(ids, hidden)
        checkEditAccount(account)
        dao.upsertItems(items.map { it.copy(isHidden = hidden) })
    }

    private suspend fun editableAlbum(account: String, id: String): CollectionEntity {
        require(!SharedMediaIdentity.isShared(id) && !id.startsWith("smart:") && !id.startsWith("device-folder:")) { StoredMessage.MEDIA_COLLECTIONS_CANNOT_BE_EDITED.code }
        return requireNotNull(library.collection(account, id)) { StoredMessage.ALBUM_IS_NO_LONGER_AVAILABLE_REFRESH_THE_LIBRARY.code }
            .also { require(!it.isFolder) { StoredMessage.CHOOSE_AN_ALBUM_NOT_A_FOLDER.code } }
    }
    private fun validAlbumName(name: String): String = name.trim().also {
        require(it.isNotEmpty() && it.length <= 255) { StoredMessage.USE_AN_ALBUM_NAME_BETWEEN_1_AND_255_CHARACTERS.code }
    }

    override suspend fun exportOriginal(mediaId: String, output: java.io.OutputStream, motion: Boolean) = withMediaLock(mediaId) {
        val item = requireCloudItem(mediaId)
        require(!motion || item.kind == MediaKind.LIVE_PHOTO.name) { StoredMessage.THIS_PHOTO_HAS_NO_MOTION_CLIP.code }
        val path = if (motion) item.motionCachePath else item.originalCachePath
        if (cache.isReadable(path)) java.io.File(path!!).inputStream().use { it.copyTo(output) }
        else if (motion) cloudSource.writeMotion(mediaId, output) else cloudSource.writeOriginal(mediaId, output)
        Unit
    }

    override suspend fun findMedia(id: String): GalleryMedia? = dao.findById(id)?.let(::toModel)

    override fun observeGallery(): Flow<List<GalleryMedia>> =
        gallery(catalogInSteps(database, catalogEdits) { sync.scan(cloudSource.accountLabel) }.retryFailedReads("catalog"))

    // The same rows as the top of [observeGallery], from a query that reads only them: the first screen of tiles shows
    // while the whole library still loads.
    override suspend fun newestMedia(limit: Int): List<GalleryMedia> = gallery(flowOf(CatalogRead(dao.newest(limit), dao.observeCache().first()))).first()

    private fun gallery(reads: Flow<CatalogRead>): Flow<List<GalleryMedia>> = flow {
        // Cache writes do not invalidate catalog metadata. Reuse model conversion
        // and filesystem probes for unchanged records while thumbnails arrive.
        val models = mutableMapOf<String, CachedGalleryModel>()
        var metadataFor: Triple<List<CatalogItemEntity>, List<CollectionMemberEntity>, List<DisplayLink>>? = null
        var metadata: List<GalleryMetadata> = emptyList()
        // One combine, so a read that brings new rows and new cache rows together is shown once.
        combine(reads,
            library.observeMembers().retryFailedReads("album members").distinctUntilChanged(),
            dao.observeDisplayLinks().retryFailedReads("backed-up phone photos").distinctUntilChanged()) { read, members, links ->
            val inputs = Triple(read.rows, members, links)
            if (metadataFor?.let { it.first !== inputs.first || it.second !== members || it.third !== links } != false) {
                metadata = galleryMetadata(read.rows, members, links, cloudSource.writeAccountId)
                metadataFor = inputs
            }
            models(metadata, read.cache, models)
        }.distinctUntilChanged().collect { emit(it) }
    }.flowOn(Dispatchers.IO)

    /** The models of [entries], reusing those in [models] whose row and cached files did not change. */
    private fun models(entries: List<GalleryMetadata>, cacheRows: List<MediaCacheEntity>,
        models: MutableMap<String, CachedGalleryModel>): List<GalleryMedia> {
        val caches = cacheRows.associateBy { it.mediaId }
        val ids = entries.mapTo(HashSet(entries.size)) { it.entity.mediaId }
        models.keys.retainAll(ids)
        // Loading the library converts every row: one listing of the cache folders answers for all their files.
        val readable = if (entries.size - models.size > BULK_PROBE_ROWS) cache.readableSnapshot() else cache::isReadable
        return entries.map { entry ->
            val cached = caches[entry.entity.mediaId]
            val previous = models[entry.entity.mediaId]
            if (previous?.metadata == entry && previous.cache == cached) previous.model
            else {
                val base = if (previous?.metadata?.entity == entry.entity && previous.cache == cached) previous.model
                    else toModel(cached?.applyTo(entry.entity) ?: entry.entity, readable)
                val model = base.copy(collectionIds = entry.collections,
                    isFavorite = entry.entity.localFavorite || GalleryQuery.FAVORITES in entry.collections,
                    linkedDeviceId = entry.deviceId, linkedDeviceReference = entry.deviceReference)
                models[entry.entity.mediaId] = CachedGalleryModel(entry, cached, model)
                model
            }
        }
    }

    private data class CachedGalleryModel(val metadata: GalleryMetadata,
        val cache: me.lvca.alba.engine.database.MediaCacheEntity?, val model: GalleryMedia)

    override fun observeCollections(): Flow<List<GalleryCollection>> = library.observeCollections().retryFailedReads("albums").map { rows ->
        rows.map { it.toModel() }
    }

    override suspend fun openPlayback(mediaId: String, position: Long, length: Long): MediaRead {
        require(position >= 0 && length >= -1) { "Invalid playback range" }
        val item = requireCloudItem(mediaId)
        val playbackPath = if (item.kind == MediaKind.LIVE_PHOTO.name) item.motionCachePath else item.originalCachePath
        if (cache.isReadable(playbackPath)) {
            val file = java.io.RandomAccessFile(playbackPath!!, "r")
            file.seek(position)
            val available = (file.length() - position).coerceAtLeast(0).let { if (length < 0) it else minOf(it, length) }
            return object : MediaRead {
                override val length = available
                override val input = object : java.io.InputStream() {
                    private var remaining = available
                    override fun read(): Int = if (remaining == 0L) -1 else file.read().also { if (it >= 0) remaining-- }
                    override fun read(b: ByteArray, off: Int, len: Int): Int = if (len == 0) 0 else if (remaining == 0L) -1 else
                        file.read(b, off, minOf(len.toLong(), remaining).toInt()).also { if (it > 0) remaining -= it }
                }
                override fun close() = file.close()
            }
        }
        return cloudSource.openPlayback(mediaId, position, length)
    }

    override suspend fun refreshDevice() = refreshLock.withLock { exclusiveCatalog {
        deviceSource?.let { publishDeviceScan(it.scanImages(), now()) }
        Unit
    } }

    private suspend fun publishDeviceScan(deviceRecords: List<DeviceMediaRecord>, refreshedAt: Long) {
        if (deviceSource != null) {
            val deviceScanId = UUID.randomUUID().toString()
            val favorites = dao.localFavorites().associateBy { it.mediaId }
            database.withTransaction {
                dao.upsertItems(
                    deviceRecords.map { record ->
                        CatalogItemEntity(
                            mediaId = record.id,
                            fileName = record.fileName,
                            capturedAtEpochMillis = record.capturedAtEpochMillis,
                            addedAtEpochMillis = record.addedAtEpochMillis,
                            width = record.width,
                            height = record.height,
                            origin = MediaOrigin.DEVICE.name,
                            mimeType = record.mimeType,
                            sourceRevision = record.sourceRevision,
                            localUri = record.contentUri,
                            localFavorite = favorites[record.id]?.let { it.sourceRevision.substringBefore(':') == record.sourceRevision.substringBefore(':') } ?: false,
                            kind = if (record.mimeType.startsWith("video/")) MediaKind.VIDEO.name else MediaKind.PHOTO.name,
                            durationMillis = record.durationMillis, byteCount = record.byteCount,
                            deviceFolderId = record.deviceFolderId, deviceFolderName = record.deviceFolderName,
                            isTrashed = record.isTrashed, expiresAtEpochMillis = record.expiresAtEpochMillis,
                            previewCachePath = null,
                            originalCachePath = null,
                            accentStartArgb = DEFAULT_DEVICE_ACCENT_START,
                            accentEndArgb = DEFAULT_DEVICE_ACCENT_END,
                            lastSeenScanId = deviceScanId,
                        )
                    },
                )
                dao.deleteMissing(MediaOrigin.DEVICE.name, deviceScanId)
                dao.upsertCheckpoint(
                    CatalogCheckpointEntity(
                        scope = "device:images",
                        changeToken = deviceScanId,
                        refreshedAtEpochMillis = refreshedAt,
                    ),
                )
            }
            catalogEdits.update { it + 1 }
        }
    }

    override fun observeCatalogScan(): Flow<CatalogScanProgress?> = sync.observeScans().map { scans ->
        scans.firstOrNull { it.account == cloudSource.accountLabel }?.let {
            CatalogScanProgress(it.loadedCount, it.totalCount, it.pagesComplete, it.initialLoad)
        }
    }.distinctUntilChanged()

    // Every library refresh saves its change token with the time it ran, whether on screen or in background work. The
    // account is read at every change rather than once: the screen starts observing before the saved account is
    // restored, and observing "signed-out" then never saw a refresh.
    override fun observeLastRefresh(): Flow<Long?> = sync.observeCloudCheckpoints().map { rows ->
        val scope = "icloud:${cloudSource.accountLabel}"
        rows.firstOrNull { it.scope == scope }?.refreshedAtEpochMillis
    }.distinctUntilChanged()

    /**
     * A refresh already running, on screen or in the background, continues any unfinished read: this waits for it to
     * end, then continues the read only if one is still unfinished. Null when there was none to continue, so a caller
     * that needs a fresh library asks for a refresh of its own.
     */
    override suspend fun resumeCatalogScan(): RefreshSummary? {
        priority.awaitRunning()
        if (sync.scan(cloudSource.accountLabel) == null) return null
        return priority.shared(includeDeviceMedia = false) { device -> syncLock.withLock { refreshUnderSyncLock(device) } }.summary
    }

    /** A refresh that starts after this call: asked for while another runs, it shares the one follow-up that comes next. */
    override suspend fun refresh(includeDeviceMedia: Boolean): RefreshSummary =
        priority.shared(includeDeviceMedia) { device -> syncLock.withLock { refreshUnderSyncLock(device) } }.summary

    override suspend fun checkForChanges(): RefreshSummary =
        priority.shared(includeDeviceMedia = false) { device -> syncLock.withLock { refreshUnderSyncLock(device, check = true) } }.summary

    /**
     * Reads the library into the catalog page by page, never holding it in memory, then replaces what Recently Deleted,
     * Hidden and albums list, and removes the rows the read no longer saw. Shared albums come last, published on their
     * own: reading every shared album can take minutes, and the albums and library must not wait for it.
     *
     * Only one refresh runs at a time ([syncLock]). The refresh lock that edits share is taken only to write each page
     * and to publish, so favorites, trash, phone scans and signing out never wait for a long first read. Publishing
     * reads what edits change (albums, favorites, Recently Deleted, Hidden) again under that lock, so a page fetched
     * before an edit cannot undo it for long.
     */
    private suspend fun refreshUnderSyncLock(includeDeviceMedia: Boolean, check: Boolean = false): RefreshSummary {
        val refreshedAt = now()
        val deviceRecords = refreshLock.withLock {
            val records = if (includeDeviceMedia && deviceSource != null) deviceSource.scanImages() else emptyList()
            if (includeDeviceMedia) exclusiveCatalog { publishDeviceScan(records, refreshedAt) }
            records
        }
        val account = cloudSource.accountLabel
        retainPreviewPaths()
        val libraryRead = pacing.library { syncLibrary(account) }
        val hiddenComplete = refreshLock.withLock { publishRefresh(account, libraryRead, refreshedAt) }
        // A quiet check reads shared albums, each read whole, only when they were last read a while ago.
        val sharedDue = !check || sharedAlbumsReadAt?.let { refreshedAt - it in 0 until SHARED_CHECK_MILLIS } != true
        val sharedAlbumsAvailable = !sharedDue || refreshLock.withLock { refreshSharedAlbums(account) }
            .also { if (it) sharedAlbumsReadAt = refreshedAt }
        return RefreshSummary(
            cloudItemCount = sync.cloudCount(),
            deviceItemCount = deviceRecords.size,
            refreshedAtEpochMillis = refreshedAt,
            sharedAlbumsUnavailable = !sharedAlbumsAvailable,
            hiddenUnavailable = !hiddenComplete,
        )
    }

    /**
     * Publishes the library read with Recently Deleted, Hidden and albums, keeping the account's last shared albums as
     * they are until [refreshSharedAlbums] replaces them. Returns whether Hidden was read in full, or was last time.
     * These take dozens of requests, so only what the change feed may have changed and could not say itself is read
     * (see [RefreshReads]); a full read, a feed that reached something unknown, or a day since the last reconcile reads
     * all of them, for what a feed may miss.
     */
    private suspend fun publishRefresh(account: String, libraryRead: LibraryRead, refreshedAt: Long): Boolean {
        val reconcileScope = "icloud:$account:reconciled"
        val smartScope = "icloud:$account:smart"
        // New photos whose place in the smart albums sorted by type is still to read: the time stands for "pending".
        val pendingScope = "icloud:$account:smart-pending"
        val newPhotosPending = libraryRead.newPhotos || dao.checkpoint(pendingScope) != null
        val reads = RefreshReads(libraryRead.touched,
            dao.checkpoint(reconcileScope)?.refreshedAtEpochMillis, refreshedAt, libraryRead.describesPhotos, newPhotosPending,
            dao.checkpoint(smartScope)?.refreshedAtEpochMillis)
        val trash = if (!reads.snapshots) emptyList()
            else pacing.traced(RefreshStep.RECENTLY_DELETED, { it.size }) { pacing.throttled(it) { cloudSource.recentlyDeleted() } }
        val hiddenRead = if (reads.snapshots) hiddenSnapshot(account) else null
        val personalCollections = if (!reads.smart && !reads.albums) null else pacing.traced(RefreshStep.ALBUMS, { it.collections.size }) {
            pacing.throttled(it) { cloudSource.changedCollections(library, account, albums = reads.albums, smart = reads.smart) }
        }
        val shared = storedSharedAlbums(account)
        // The library rows are in the catalog already. These snapshots are small and replace their rows whole; Hidden
        // comes after Recently Deleted so the Hidden album's own reading wins for a photo in both.
        val snapshots = (trash + hiddenRead?.records.orEmpty() + shared.records).associateBy { it.id }.values.toList()
        val collections = personalCollections?.let { it + shared.collections }
        checkAccount(account, StoredMessage.ACCOUNT_CHANGED_DURING_REFRESH.code)

        pacing.traced(RefreshStep.PUBLISH) { exclusiveCatalog {
            checkAccount(account, "Account changed before publishing refresh")
            database.withTransaction {
                // A finished read removes every row it did not see and could not find by name, as a snapshot did.
                libraryRead.completedScanId?.let { sync.unstampOutsideScan(it) }
                // Recently Deleted rows are replaced whole when read; unread, they keep their stamps and stay.
                if (reads.snapshots) sync.unstampSnapshots() else sync.unstampWithPrefix(sharedPrefix(account))
                // Downloads continue during network sync. Read their current paths only once
                // publication owns the catalog, so refresh cannot discard a finished download.
                writeRecords(snapshots, libraryRead.stamp)
                sync.deleteUnstamped()
                val scope = "icloud:$account"
                // A read without a change token must not leave an older token behind for the next refresh.
                if (libraryRead.changeToken.isBlank()) sync.deleteCheckpoint(scope)
                else dao.upsertCheckpoint(CatalogCheckpointEntity(scope, libraryRead.changeToken, refreshedAt))
                sync.deleteScan(account)
                // A read under any other account is over: this one replaced its rows.
                sync.deleteOtherScans(account)
                if (collections != null) {
                    library.clearMembers()
                    library.clearCollections()
                    library.putCollections(collections.collections.map { it.toEntity(account) })
                    val present = collections.members.values.flatten().distinct().chunked(SQLITE_BIND_CHUNK_SIZE)
                        .flatMapTo(HashSet()) { sync.existingIds(it) }
                    library.putMembers(collections.members.flatMap { (id, members) ->
                        members.filter { it in present }.map { CollectionMemberEntity(account, id, it) }
                    })
                }
                // An incomplete Hidden read is no reconcile: the next refresh reads everything again.
                if (hiddenRead?.complete == false) sync.deleteCheckpoint(reconcileScope)
                else if (reads.reconcile) dao.upsertCheckpoint(CatalogCheckpointEntity(reconcileScope, "", refreshedAt))
                if (reads.smart) {
                    dao.upsertCheckpoint(CatalogCheckpointEntity(smartScope, "", refreshedAt))
                    sync.deleteCheckpoint(pendingScope)
                } else if (newPhotosPending) dao.upsertCheckpoint(CatalogCheckpointEntity(pendingScope, "", refreshedAt))
            }

            cache.pruneTo(sync.cloudCachePaths().toSet())
            // New photos may move the offline set. It is named again on the next download or trim that needs it, not
            // here, so a refresh reads no more of the catalog than before; until then every thumbnail stays.
            cache.forgetOfflineThumbnails()
            forgetCached(cache.trimCache())
        } }
        return hiddenRead?.complete ?: true
    }

    /** This account's last shared albums as the catalog stores them, with their cached bytes. */
    private suspend fun storedSharedAlbums(account: String): SharedCatalogSnapshot {
        val previous = library.observeCollections().first().filter { it.account == account && it.sharedGeneration != null }
        // No shared albums yet: nothing to keep, and the refresh reads no more of the catalog for them.
        if (previous.isEmpty()) return SharedCatalogSnapshot(emptyList(), CollectionSnapshot(emptyList(), emptyMap()))
        val collectionIds = previous.map { it.collectionId }.toSet()
        val records = sync.cloudItemsWithPrefix(sharedPrefix(account)).map(::toRemote)
        val recordIds = records.map { it.id }.toSet()
        val members = library.observeMembers().first().filter { it.account == account && it.collectionId in collectionIds && it.mediaId in recordIds }
        return SharedCatalogSnapshot(records, CollectionSnapshot(previous.map { it.toModel() },
            members.groupBy { it.collectionId }.mapValues { (_, rows) -> rows.map { it.mediaId }.toSet() }))
    }

    /**
     * Reads every shared album and replaces the account's shared albums with them. Returns false when they could not be
     * read: an optional service outage must not fail the refresh, so the last shared albums stay, with their cached bytes.
     */
    private suspend fun refreshSharedAlbums(account: String): Boolean {
        val shared = try {
            pacing.traced(RefreshStep.SHARED_ALBUMS, { it.records.size }) { pacing.throttled(it) { cloudSource.sharedAlbums() } }
        }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) {
            checkAccount(account, "Account changed during shared refresh")
            return false
        }
        checkAccount(account, StoredMessage.ACCOUNT_CHANGED_DURING_REFRESH.code)
        pacing.traced(RefreshStep.PUBLISH_SHARED) { exclusiveCatalog {
            checkAccount(account, "Account changed before publishing shared albums")
            val removed = database.withTransaction {
                val prefix = sharedPrefix(account)
                // Only this account's shared rows, albums and members are replaced; the library published already.
                sync.unstampWithPrefix(prefix)
                writeRecords(shared.records, UUID.randomUUID().toString())
                val gone = sync.deleteUnstampedWithPrefix(prefix)
                library.clearSharedMembers(account)
                library.clearSharedCollections(account)
                library.putCollections(shared.collections.collections.map { it.toEntity(account) })
                val present = shared.collections.members.values.flatten().distinct().chunked(SQLITE_BIND_CHUNK_SIZE)
                    .flatMapTo(HashSet()) { sync.existingIds(it) }
                library.putMembers(shared.collections.members.flatMap { (id, members) ->
                    members.filter { it in present }.map { CollectionMemberEntity(account, id, it) }
                })
                gone
            }
            // Only photos that left a shared album can free cached bytes, so the catalog is read again only then.
            if (removed > 0) cache.pruneTo(sync.cloudCachePaths().toSet())
        } }
        return true
    }

    private fun sharedPrefix(account: String) = "shared:$account:"

    /** Upgrades old preview paths even if the upcoming network refresh is offline, a page of rows at a time. */
    private suspend fun retainPreviewPaths() {
        var after = ""
        do {
            // In turn with edits and phone scans, a page of rows at a time.
            val rows = refreshLock.withLock { exclusiveCatalog {
                sync.cloudItemsAfter(after, CATALOG_WALK_SIZE).onEach { item ->
                    val retained = cache.retainPreview(item.mediaId, item.previewCachePath)?.absolutePath
                    if (retained != null && retained != item.previewCachePath) dao.setPreviewPath(item.mediaId, retained)
                }
            } }
            after = rows.lastOrNull()?.mediaId ?: after
        } while (rows.size == CATALOG_WALK_SIZE)
    }

    /**
     * How the library rows got into the catalog this refresh. [stamp] marks the rows seen; [completedScanId] is set
     * when a full read finished, so publishing removes every row it did not see.
     */
    private class LibraryRead(val stamp: String, val completedScanId: String?, val changeToken: String,
        val touched: ChangedParts = ChangedParts.EVERYTHING, val describesPhotos: Boolean = false, val newPhotos: Boolean = false)

    /**
     * Brings the library rows up to date: continues an unfinished full read, applies changes since the saved token, or
     * starts a full read when there is no token or iCloud no longer accepts it. Only that reads the whole library again;
     * a sign-in that expired fails the refresh and keeps the token, so the refresh after signing in again goes on from it.
     */
    private suspend fun syncLibrary(account: String): LibraryRead {
        if (sync.scan(account) == null) {
            val checkpoint = dao.checkpoint("icloud:$account")?.changeToken?.takeUnless { it.startsWith("rank:") }
            if (checkpoint != null) {
                val stamp = UUID.randomUUID().toString()
                try {
                    val changes = changeFeed.apply(checkpoint, stamp, account)
                    return LibraryRead(stamp, null, changes.token, changes.touched, changes.describesPhotos, changes.newPhotos)
                } catch (reset: CatalogResetRequired) { diagnostics.fullRead(reset.reason) }
            } else diagnostics.fullRead(FullReadReason.NO_CHANGE_TOKEN)
        }
        return try { readLibrary(account) }
        catch (_: CatalogResetRequired) {
            diagnostics.fullRead(FullReadReason.TOKEN_RESET_DURING_READ)
            // The token captured before the read expired while it ran: read once more from the first page. A first
            // load stays one, although its first pass stored rows.
            val initialLoad = writeLocked(account) { sync.scan(account)?.initialLoad.also { sync.deleteScan(account) } }
            try { readLibrary(account, initialLoad) }
            catch (_: CatalogResetRequired) { abandonScan(account, "The library's change token expired twice during one read") }
        }
    }

    /**
     * The full library read. Each page is written to the catalog in its own transaction together with the cursor that
     * follows it, so a read cut short by process death, a lost connection or the system stopping background work
     * continues from the last page written. Rows already in the catalog stay browsable throughout, and new ones show
     * up as their pages land. Rows it did not see are looked up by name before publishing removes any.
     */
    private suspend fun readLibrary(account: String, initialLoad: Boolean? = null): LibraryRead {
        var scan = sync.scan(account) ?: startScan(account, initialLoad)
        var resumed = scan.cursor != null
        val visitedCursors = mutableSetOf<String?>()
        while (!scan.pagesComplete) {
            checkAccount(account, "Account changed during catalog refresh")
            if (!visitedCursors.add(scan.cursor)) abandonScan(account, "The library repeated a page cursor")
            val page = try { pacing.throttled { scan.cursor?.let { cloudSource.fetchPage(cursor = it, limit = PAGE_SIZE) } ?: firstPage(scan.totalCount) } }
            catch (rejected: CatalogCursorRejected) {
                if (!resumed) throw rejected
                // Refused a second time, as when the process died after a restart and the marker expired again: drop
                // the read, keeping its rows, so the next refresh starts a fresh one instead of failing forever.
                if (scan.restarted) abandonScan(account, "The library refused its saved page twice")
                null
            }
            resumed = false
            val current = scan
            scan = writeLocked(account) {
                check(sync.scan(account)?.scanId == current.scanId) { "The library read was discarded" }
                // A saved cursor the source refuses starts the read over once from the first page; rows stay.
                val next = if (page == null) current.copy(cursor = null, loadedCount = 0, restarted = true)
                    else current.copy(cursor = page.nextCursor, pagesComplete = page.nextCursor == null,
                        loadedCount = current.loadedCount + page.records.size)
                page?.let { writeRecords(it.records, current.scanId) }
                next.copy(updatedAtEpochMillis = now()).also { sync.upsertScan(it) }
            }
            if (page == null) visitedCursors.clear()
        }
        val token = scan.catchUpToken?.let { changeFeed.apply(it, scan.scanId, account).token }.orEmpty()
        keepUnseenRowsThatStillExist(account, scan.scanId)
        return LibraryRead(scan.scanId, scan.scanId, token)
    }

    /**
     * The first page of a full read: newest first when the library's size is known and the source can prove it reads
     * that way, so today's photos show within a page of signing in while older years fill in behind. Otherwise the read
     * starts oldest first, as it always did. Either way the cursor that follows covers the whole library.
     */
    private suspend fun firstPage(total: Int?): CloudCatalogPage =
        total?.takeIf { it > 0 }?.let { cloudSource.fetchNewestFirstPage(it, PAGE_SIZE) }
            ?: cloudSource.fetchPage(cursor = null, limit = PAGE_SIZE)

    /**
     * Looks up by name the account's library rows the read did not see, and keeps those still in the library. Pages
     * are read by position, so a photo deleted earlier in the library moves the rest up one place, and the photo that
     * crossed a page boundary is never on any page.
     *
     * This fails closed: a row is left for publishing to remove only when iCloud said for certain it is gone, or a
     * change already reported it deleted. A temporary per-item error, an item missing from the answer, or a row
     * without a record name to look up keeps the row; a failed lookup fails the refresh before anything is published.
     */
    private suspend fun keepUnseenRowsThatStillExist(account: String, scanId: String) {
        var after = ""
        do {
            val rows = sync.unseenLibraryRows("icloud:$account:", scanId, after, LOOKUP_CHUNK)
            after = rows.lastOrNull()?.mediaId ?: after
            val names = rows.mapNotNull { it.assetRecordName }
            val lookup = if (names.isEmpty()) LibraryLookup(emptyList(), emptySet())
                else pacing.throttled { cloudSource.libraryRecords(names) }
            // A source that cannot look items up pages exactly, so what its read did not list is gone.
            val gone = lookup?.gone ?: names.toSet()
            val kept = rows.filter { it.assetRecordName == null || it.assetRecordName !in gone }.map { it.mediaId }
            writeLocked(account) {
                kept.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { sync.stampRows(it, scanId) }
                lookup?.present?.let { writeRecords(it.filter { record -> record.assetRecordName !in gone }, scanId) }
            }
            // Pace the lookups a little; a library can have many unseen rows after an account change.
            if (rows.size == LOOKUP_CHUNK) pause(LOOKUP_PACE_MILLIS)
        } while (rows.size == LOOKUP_CHUNK)
    }

    /**
     * Starts a full read. It is the library's [initialLoad] when Alba stores none of the account's library yet, unless
     * the caller says otherwise; a read of a library Alba already shows is a quiet refresh.
     */
    private suspend fun startScan(account: String, initialLoad: Boolean? = null): CatalogScanEntity {
        // Capture the token first: catching up from it after the last page covers every change made during the read.
        val token = pacing.throttled { cloudSource.captureSyncToken() }
        val total = try { cloudSource.libraryItemCount() }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        val startedAt = now()
        val scan = CatalogScanEntity(account = account, scanId = UUID.randomUUID().toString(), cursor = null,
            pagesComplete = false, catchUpToken = token, loadedCount = 0, totalCount = total,
            startedAtEpochMillis = startedAt, updatedAtEpochMillis = startedAt)
        return writeLocked(account) {
            scan.copy(initialLoad = initialLoad ?: !sync.hasCloudItemsWithPrefix("icloud:$account:")).also { sync.upsertScan(it) }
        }
    }

    /** Discards the account's unfinished read, keeping every row, so the next refresh starts a fresh one. */
    private suspend fun abandonScan(account: String, reason: String): Nothing {
        writeLocked(account) { sync.deleteScan(account) }
        throw CatalogScanAbandoned(reason)
    }

    /** Writes to the catalog for [account] in one transaction, in turn with edits, and only while it is signed in. */
    private suspend fun <T> writeLocked(account: String, block: suspend () -> T): T = refreshLock.withLock {
        exclusiveCatalog {
            checkAccount(account, "Account changed before publishing page")
            database.withTransaction { block() }
        }
    }

    /** Writes [records] stamped [stamp], keeping the cached files of rows whose resources did not change. */
    private suspend fun writeRecords(records: List<RemoteMediaRecord>, stamp: String) {
        if (records.isEmpty()) return
        val existing = records.map { it.id }.chunked(SQLITE_BIND_CHUNK_SIZE).flatMap { dao.findByIds(it) }.associateBy { it.mediaId }
        dao.upsertItems(records.map { record ->
            catalogEntity(record, existing[record.id]?.takeIf { it.resourceFingerprint == record.resourceFingerprint }, stamp)
        })
    }

    private class HiddenRead(val records: List<RemoteMediaRecord>, val complete: Boolean)

    /**
     * The Hidden album. An incomplete read keeps the last hidden rows rather than failing the whole refresh, and is
     * reported in the refresh summary so the user hears about it.
     */
    private suspend fun hiddenSnapshot(account: String): HiddenRead =
        try { HiddenRead(pacing.traced(RefreshStep.HIDDEN, { it.size }) { pacing.throttled(it) { cloudSource.hiddenMedia() } }, complete = true) }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) {
            checkAccount(account, "Account changed during hidden refresh")
            HiddenRead(sync.hiddenCloudItems("icloud:$account:").map(::toRemote), false)
        }

    override suspend fun ensureViewer(mediaId: String): Unit = priority.foreground {
        ensureOfflineSet()
        withMediaLock(mediaId) {
            val entity = requireCloudItem(mediaId)
            val viewerSaved = cache.isReadable(entity.viewerCachePath)
            // Opened again: it counts as just used, for the cache's order.
            if (viewerSaved) cache.noteUsed(entity.viewerCachePath)
            if (viewerSaved || cache.isReadable(entity.originalCachePath) || entity.kind == MediaKind.VIDEO.name) return@withMediaLock
            previewPublicationLock.withLock {
                val file = cache.writeAtomically(mediaId, "viewer") { output -> cloudSource.writeDisplay(mediaId, output) }
                database.withTransaction {
                    dao.setViewerPath(mediaId, file.absolutePath)
                    forgetCached(cache.trimCache(onlyIfNeeded = true))
                }
            }
        }
    }

    override suspend fun ensurePreview(mediaId: String): Unit = priority.foreground {
        ensureOfflineSet()
        withMediaLock(mediaId) {
            savePreview(mediaId) { write ->
                try { write() } catch (full: InsufficientStorageException) {
                    // The cache, used longest ago first, makes room for the one on screen; with nothing to remove, the
                    // phone is full. The media lock's permit already keeps refresh pruning and clearing out.
                    if (forgetCached(cache.trimCache()) == 0) throw full
                    write()
                }
            }
        }
        // Batched: a trim goes well under the limit, so most writes only compare two numbers here.
        if (cache.needsTrim()) catalogPermits.withPermit { forgetCached(cache.trimCache(onlyIfNeeded = true)) }
    }

    /**
     * Saves [mediaId]'s thumbnail unless one is on the phone already: an older copy is adopted, otherwise [download]
     * runs the given write. Returns the new file, or null when nothing was downloaded. Callers hold the media lock.
     */
    private suspend fun savePreview(mediaId: String, download: suspend (suspend () -> File) -> File): File? {
        if (adoptPreview(mediaId)) return null
        // Only the same item's writes are serialized. A slow thumbnail or full-size
        // viewer must not hold a global lock over every visible tile's network request.
        val file = download { cache.writeAtomically(mediaId, "preview") { output -> cloudSource.writePreview(mediaId, output) } }
        dao.setPreviewPath(mediaId, file.absolutePath)
        return file
    }

    /** Whether [mediaId]'s thumbnail is on the phone already, adopting an older copy. Callers hold the media lock. */
    private suspend fun adoptPreview(mediaId: String): Boolean {
        val entity = requireCloudItem(mediaId)
        val retained = cache.retainPreview(mediaId, entity.previewCachePath) ?: return false
        if (retained.absolutePath != entity.previewCachePath) dao.setPreviewPath(mediaId, retained.absolutePath)
        return true
    }

    override suspend fun notePreviewsShown(mediaIds: List<String>) = cache.notePreviewsShown(mediaIds)

    override suspend fun applyStorageLimits() {
        refreshOfflineSet()
        // A permit keeps refresh pruning and clearing, which take both, from deleting the same files.
        catalogPermits.withPermit { forgetCached(cache.trimCache()) }
    }

    /** Clears the catalog paths of removed files, so tiles and viewers download them again when they come back. */
    private suspend fun forgetCached(result: CachePruneResult): Int {
        result.evictedPaths.chunked(SQLITE_BIND_CHUNK_SIZE).forEach { paths ->
            dao.clearPreviewPaths(paths); dao.clearViewerPaths(paths)
        }
        return result.evictedPaths.size
    }

    /** Names the offline set to the cache: the newest photos the thumbnail budget holds. */
    private suspend fun refreshOfflineSet() = offlineSetLock.withLock {
        cache.setOfflineThumbnails(offlineSet.newestLibraryIds(setSize(thumbnailBudget())))
    }

    /** Names the offline set once per process, before the first trim needs it. */
    private suspend fun ensureOfflineSet() {
        if (!cache.hasOfflineSet) offlineSetLock.withLock {
            if (!cache.hasOfflineSet) cache.setOfflineThumbnails(offlineSet.newestLibraryIds(setSize(thumbnailBudget())))
        }
    }

    override fun observeOfflineThumbnails(budget: ThumbnailBudget): Flow<OfflineThumbnailProgress> =
        offlineSet.observeOfflineThumbnails(setSize(budget))
            .map { OfflineThumbnailProgress(it.libraryCount, it.setSize, it.savedCount) }
            .distinctUntilChanged()

    override suspend fun missingOfflineThumbnails(limit: Int, skip: Collection<String>): List<String> =
        offlineSet.missingOfflineThumbnails(setSize(thumbnailBudget()), skip.toList(), limit)

    override suspend fun prepareDownloads(mediaIds: List<String>) = cloudSource.prepareDownloads(mediaIds)

    /**
     * Downloads with no catalog permit held: the permits are for writing, and a refresh's page writes and the tiles on
     * screen used to queue behind the fill's two downloads. A thumbnail is small, so its bytes wait in memory until a
     * permit writes them. Nothing is trimmed to make room: the fill stops before the low-storage reserve instead.
     */
    override suspend fun saveOfflineThumbnail(mediaId: String) {
        if (withMediaLock(mediaId) { adoptPreview(mediaId) }) return
        val bytes = java.io.ByteArrayOutputStream().also { cloudSource.writePreview(mediaId, it) }.toByteArray()
        withMediaLock(mediaId) {
            // The grid may have saved it meanwhile.
            if (adoptPreview(mediaId)) return@withMediaLock
            val file = cache.writeAtomically(mediaId, "preview") { output -> output.write(bytes) }
            dao.setPreviewPath(mediaId, file.absolutePath)
            cache.markUnseen(mediaId, file)
        }
    }

    override fun backgroundTurns(): Flow<Boolean> = priority.backgroundTurns

    override suspend fun offlineThumbnailRoom(): Long = cache.roomBeforeReserve()

    override suspend fun keepOriginalOffline(mediaId: String) = withMediaLock(mediaId) {
        val entity = requireCloudItem(mediaId)
        if (!cache.isReadable(entity.originalCachePath)) {
            val file = cache.writeAtomically(mediaId, "original") { output -> cloudSource.writeOriginal(mediaId, output) }
            dao.setOriginalPath(mediaId, file.absolutePath)
        }
        if (entity.kind == MediaKind.LIVE_PHOTO.name && !cache.isReadable(entity.motionCachePath)) {
            val file = cache.writeAtomically(mediaId, "motion") { output -> cloudSource.writeMotion(mediaId, output) }
            dao.setMotionPath(mediaId, file.absolutePath)
        }
    }

    override suspend fun removeCachedOriginal(mediaId: String) = withMediaLock(mediaId) {
        val entity = requireCloudItem(mediaId)
        cache.delete(entity.originalCachePath)
        cache.delete(entity.motionCachePath)
        dao.setOriginalPath(mediaId, null)
        dao.setMotionPath(mediaId, null)
    }

    override suspend fun clearCloudCatalog() {
        refreshLock.withLock { exclusiveCatalog {
        cache.clearAll()
        cache.forgetOfflineThumbnails()
        database.withTransaction {
            dao.deleteByOrigin(MediaOrigin.ICLOUD.name)
            dao.deleteCheckpoints("icloud:%")
            sync.deleteScans()
            library.clearMembers()
            library.clearCollections()
        }
        } }
    }

    private fun toRemote(it: CatalogItemEntity) = RemoteMediaRecord(it.mediaId, it.fileName, it.capturedAtEpochMillis,
        it.width, it.height, it.sourceRevision, it.accentStartArgb, it.accentEndArgb,
        MediaKind.valueOf(it.kind), it.mimeType, it.durationMillis, it.masterRecordName, it.assetRecordName, it.resourceFingerprint, it.motionMimeType, it.addedAtEpochMillis,
        byteCount = it.byteCount, isHidden = it.isHidden, details = it.mediaDetails)

    private fun catalogEntity(record: RemoteMediaRecord, existing: CatalogItemEntity?, scanId: String) =
        CatalogItemEntity(
            mediaId = record.id,
            fileName = record.fileName,
            capturedAtEpochMillis = record.capturedAtEpochMillis,
            addedAtEpochMillis = record.addedAtEpochMillis,
            width = record.width,
            height = record.height,
            byteCount = record.byteCount,
            origin = MediaOrigin.ICLOUD.name,
            sourceRevision = record.sourceRevision,
            localUri = null,
            previewCachePath = existing?.previewCachePath,
            viewerCachePath = existing?.viewerCachePath,
            originalCachePath = existing?.originalCachePath,
            motionCachePath = existing?.motionCachePath,
            accentStartArgb = record.accentStartArgb,
            accentEndArgb = record.accentEndArgb,
            lastSeenScanId = scanId,
            kind = record.kind.name, mimeType = record.mimeType, durationMillis = record.durationMillis,
            masterRecordName = record.masterRecordName, assetRecordName = record.assetRecordName,
            resourceFingerprint = record.resourceFingerprint, motionMimeType = record.motionMimeType, isTrashed = record.isTrashed,
            expiresAtEpochMillis = record.expiresAtEpochMillis.takeIf { record.isTrashed },
            isHidden = record.isHidden, details = record.details.takeIf { it != MediaDetails() },
        )

    private suspend fun requireCloudItem(mediaId: String): CatalogItemEntity {
        val entity = requireNotNull(dao.findById(mediaId)) { "Unknown media item: $mediaId" }
        require(entity.origin == MediaOrigin.ICLOUD.name) { "Device originals are not cache entries" }
        return entity
    }

    private suspend fun <T> withMediaLock(mediaId: String, block: suspend () -> T): T =
        catalogPermits.withPermit { mediaLocks[Math.floorMod(mediaId.hashCode(), mediaLocks.size)].withLock { block() } }

    /**
     * Runs [block] holding both catalog permits. Both are taken under one lock: two callers taking them one at a time
     * could each hold one and wait forever for the other, as a library refresh and a phone scan once did.
     */
    private suspend fun <T> exclusiveCatalog(block: suspend () -> T): T {
        var held = 0
        try {
            exclusiveEntry.withLock { repeat(2) { catalogPermits.acquire(); held++ } }
            return block()
        } finally { repeat(held) { catalogPermits.release() } }
    }

    private fun toModel(entity: CatalogItemEntity, readable: (String?) -> Boolean = cache::isReadable): GalleryMedia {
        val origin = MediaOrigin.valueOf(entity.origin)
        val previewReadable = readable(entity.previewCachePath)
        val originalReadable = readable(entity.originalCachePath)
        return GalleryMedia(
            id = entity.mediaId,
            sourceRevision = entity.sourceRevision,
            fileName = entity.fileName,
            capturedAtEpochMillis = entity.capturedAtEpochMillis,
            addedAtEpochMillis = entity.addedAtEpochMillis,
            width = entity.width,
            height = entity.height,
            origin = origin,
            availability = AvailabilityResolver.resolve(origin, previewReadable, originalReadable &&
                (entity.kind != MediaKind.LIVE_PHOTO.name || readable(entity.motionCachePath))),
            motionReference = entity.motionCachePath?.takeIf(readable),
            motionMimeType = entity.motionMimeType,
            previewReference = when {
                origin == MediaOrigin.DEVICE -> entity.localUri
                previewReadable -> entity.previewCachePath
                else -> null
            },
            originalReference = when {
                origin == MediaOrigin.DEVICE -> entity.localUri
                originalReadable -> entity.originalCachePath
                else -> null
            },
            accentStartArgb = entity.accentStartArgb,
            accentEndArgb = entity.accentEndArgb,
            viewerReference = entity.viewerCachePath?.takeIf(readable),
            byteCount = entity.byteCount ?: entity.originalCachePath?.takeIf { originalReadable }?.let { java.io.File(it).length() }, deviceFolderId = entity.deviceFolderId, deviceFolderName = entity.deviceFolderName,
            isTrashed = entity.isTrashed, expiresAtEpochMillis = entity.expiresAtEpochMillis,
            kind = MediaKind.valueOf(entity.kind), mimeType = entity.mimeType, durationMillis = entity.durationMillis,
            isHidden = entity.isHidden, details = entity.mediaDetails,
        )
    }

    private companion object {
        const val PAGE_SIZE = 100
        const val CATALOG_WALK_SIZE = 500
        const val LOOKUP_CHUNK = 200
        const val LOOKUP_PACE_MILLIS = 250L

        /** How often [checkForChanges] reads shared albums again. */
        const val SHARED_CHECK_MILLIS = 15 * 60_000L
        const val MEDIA_LOCK_STRIPES = 64
        const val RECENTLY_DELETED_DAYS = 30L
        const val DAY_MILLIS = 86_400_000L
        const val SQLITE_BIND_CHUNK_SIZE = 900
        const val DEFAULT_DEVICE_ACCENT_START = 0xFF5C6670L
        const val DEFAULT_DEVICE_ACCENT_END = 0xFF1F252BL

        /** Above this many rows to convert, a folder listing is cheaper than probing each file. */
        const val BULK_PROBE_ROWS = 64
    }
}
