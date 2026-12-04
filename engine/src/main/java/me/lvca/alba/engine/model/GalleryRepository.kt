package me.lvca.alba.engine.model

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class RefreshSummary(
    val cloudItemCount: Int,
    val deviceItemCount: Int,
    val refreshedAtEpochMillis: Long,
    val sharedAlbumsUnavailable: Boolean = false,
    /** Hidden could not be read completely; the last hidden photos are kept until a later refresh succeeds. */
    val hiddenUnavailable: Boolean = false,
)

/**
 * A full read of the iCloud library while it runs: [loadedCount] items so far, out of [totalCount] when iCloud said how
 * many there are. Once [pagesComplete], every page is in and the read is loading albums and the rest. [initialLoad] is
 * true for the first load of a library Alba stored nothing of; a read of a library it already shows is a refresh.
 */
data class CatalogScanProgress(
    val loadedCount: Int,
    val totalCount: Int? = null,
    val pagesComplete: Boolean = false,
    val initialLoad: Boolean = true,
)

/** Reading the catalog does not imply permission to edit or export originals. */
interface GalleryReader {
    suspend fun findMedia(id: String): GalleryMedia?
    fun observeGallery(): Flow<List<GalleryMedia>>

    /**
     * The newest [limit] items as [observeGallery] would list them first, read without loading the whole library, so the
     * first screen of tiles shows sooner. Empty where there is nothing faster than [observeGallery].
     */
    suspend fun newestMedia(limit: Int): List<GalleryMedia> = emptyList()
    fun observeGallery(query: GalleryQuery): Flow<List<GalleryMedia>> = observeGallery().map { query.apply(it) }
    fun observeCollections(): Flow<List<GalleryCollection>>
    suspend fun refreshDevice()
    suspend fun refresh(includeDeviceMedia: Boolean): RefreshSummary

    /**
     * The quiet check Alba makes every minute or so while on screen: what changed in the iCloud library, without the
     * phone, which reports its own changes, and with shared albums only every few minutes, as each is read whole.
     * Joins a refresh already running rather than overlapping it.
     */
    suspend fun checkForChanges(): RefreshSummary = refresh(includeDeviceMedia = false)
    suspend fun clearCloudCatalog()

    /** The signed-in account's unfinished first library read, or null when there is none. */
    fun observeCatalogScan(): Flow<CatalogScanProgress?> = kotlinx.coroutines.flow.flowOf(null)

    /**
     * When the signed-in account's library last finished a refresh, in epoch millis: in this process or an earlier one,
     * on screen or in background work. Null before its first.
     */
    fun observeLastRefresh(): Flow<Long?> = kotlinx.coroutines.flow.flowOf(null)

    /** Continues an unfinished first library read, as background work does; null when there is none to continue. */
    suspend fun resumeCatalogScan(): RefreshSummary? = null
}

interface OriginalExporter {
    suspend fun exportOriginal(mediaId: String, output: java.io.OutputStream, motion: Boolean = false)
}

interface OfflineMediaStore {
    suspend fun keepOriginalOffline(mediaId: String)
    suspend fun removeCachedOriginal(mediaId: String)
}

interface GalleryMediaAccess : OriginalExporter, OfflineMediaStore {
    suspend fun localStorageUsage(): LocalMediaStorage
    suspend fun clearLocalMedia(category: LocalMediaCategory)
    suspend fun openPlayback(mediaId: String, position: Long, length: Long): me.lvca.alba.engine.source.MediaRead
    suspend fun ensureViewer(mediaId: String)
    suspend fun ensurePreview(mediaId: String)

    /** The previews now on screen or in the prefetch window: they count as just used, and trims leave them. */
    suspend fun notePreviewsShown(mediaIds: List<String>) {}

    /**
     * Applies the current thumbnail budget and cache limit: recomputes the offline set, then trims the cache to its
     * limit, or makes room on a phone low on space.
     */
    suspend fun applyStorageLimits() {}
}

interface GalleryEdits {
    suspend fun removeFromAlbum(id: String, mediaIds: List<String>)
    suspend fun setCloudTrashed(mediaIds: List<String>, trashed: Boolean)
    suspend fun setFavorite(mediaId: String, favorite: Boolean)

    /** Moves iCloud photos into or out of the Hidden album. */
    suspend fun setHidden(mediaIds: List<String>, hidden: Boolean)
    suspend fun createAlbum(name: String): GalleryCollection
    suspend fun deleteAlbum(id: String)
    suspend fun renameAlbum(id: String, name: String)
    suspend fun addToAlbum(id: String, mediaIds: List<String>)
}

/** A file to add to a shared album: its display name and a way to copy its bytes. */
class SharedUploadFile(val name: String, val write: (java.io.OutputStream) -> Unit)

/** All gallery capabilities are required here; partial consumers use the smaller interfaces above. */
interface GalleryRepository : GalleryReader, GalleryMediaAccess, GalleryEdits, SharedAlbumOperations, OfflineThumbnails {
    /**
     * Adds library or phone items to a shared album as one post, with [caption] where the album supports one. Returns
     * false when the post was made without the caption.
     */
    suspend fun contributeToSharedAlbum(id: String, mediaIds: List<String>, operationId: String, caption: String = ""): Boolean

    /** Adds files another app shared with Alba to a shared album; they are not in the catalog. False as above. */
    suspend fun contributeFilesToSharedAlbum(id: String, files: List<SharedUploadFile>, operationId: String, caption: String = ""): Boolean =
        error("Shared contribution is unavailable")

    /** Shared albums' item counts read from Apple, for the background activity check; publishes nothing. */
    suspend fun sharedAlbumCounts(): List<SharedAlbumCount> = error("Shared albums are unavailable")
    suspend fun createSharedAlbum(name: String, operationId: String, generation: SharedAlbumGeneration = SharedAlbumGeneration.MODERN): GalleryCollection
    suspend fun accountProfile(): CloudAccountProfile?
    suspend fun storageUsage(): CloudStorageUsage
    override suspend fun sharedActivity(id: String, rank: Int): SharedActivityPage
    override suspend fun sharedPostDiscussion(id: String): SharedDiscussion
    override suspend fun sharedPostPhotos(id: String): List<String>
    override suspend fun sharedPostPreviews(ids: List<String>): Map<String, SharedPostPreview>
    override suspend fun pendingSharedInvitations(): List<SharedInvitation>
    override suspend fun resolveSharedInvitation(url: String): SharedInvitation
    override suspend fun respondSharedInvitation(id: String, accept: Boolean, operationId: String)
    override suspend fun sharedManagement(id: String): SharedAlbumManagement
    override suspend fun sharedDiscussion(mediaId: String): SharedDiscussion
    override suspend fun changeSharedAlbum(id: String, command: SharedCommand, operationId: String)
}
