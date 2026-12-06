package me.lvca.alba.engine.source

import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.MediaKind
import java.io.InputStream
import java.io.OutputStream

data class RemoteMediaRecord(
    val id: String,
    val fileName: String,
    val capturedAtEpochMillis: Long,
    val width: Int,
    val height: Int,
    val sourceRevision: String,
    val accentStartArgb: Long,
    val accentEndArgb: Long,
    val kind: MediaKind = MediaKind.PHOTO,
    val mimeType: String = "image/jpeg",
    val durationMillis: Long? = null,
    val masterRecordName: String? = null,
    val assetRecordName: String? = null,
    val resourceFingerprint: String = sourceRevision,
    val motionMimeType: String = "video/quicktime",
    val addedAtEpochMillis: Long? = null,
    val isTrashed: Boolean = false,
    val byteCount: Long? = null,
    val isHidden: Boolean = false,
    val details: me.lvca.alba.engine.model.MediaDetails = me.lvca.alba.engine.model.MediaDetails(),
    /** For a trashed item, when its trash deletes it for good. */
    val expiresAtEpochMillis: Long? = null,
    /** Whether the photo is a favorite, when the source read it from the photo's own record; null when it cannot tell. */
    val isFavorite: Boolean? = null,
)

/**
 * A page of library changes. [touched] is what else they may have changed: a source that cannot tell says
 * [ChangedParts.EVERYTHING], so Recently Deleted, Hidden and every album are read again.
 *
 * A page that [describesPhotos] carries each changed photo's own state: a photo moved to Recently Deleted is an upsert
 * with [RemoteMediaRecord.isTrashed] and its expiry, a hidden one has [RemoteMediaRecord.isHidden], and every upsert
 * says [RemoteMediaRecord.isFavorite]. Recently Deleted, Hidden, Favorites, Videos and Live Photos then follow from the
 * page alone, without reading them again; only the smart albums Apple sorts by a photo's type (Screenshots, Portrait
 * and the like) wait for a later read when a new photo arrives.
 */
data class CloudChanges(val upserts: List<RemoteMediaRecord>, val deletedRecordNames: Set<String>,
    val nextToken: String, val moreComing: Boolean, val touched: ChangedParts = ChangedParts.EVERYTHING,
    val describesPhotos: Boolean = false)

/**
 * What library changes reached besides the library's own rows. [photos]: a photo changed, so Recently Deleted, Hidden,
 * Favorites and the smart albums may have; Apple works those out from a photo's own fields. [albums]: an album, a
 * folder or a photo's place in one changed. [unknown]: something the source cannot place changed, so everything is read
 * again.
 */
data class ChangedParts(val photos: Boolean, val albums: Boolean, val unknown: Boolean = false) {
    operator fun plus(other: ChangedParts) =
        ChangedParts(photos || other.photos, albums || other.albums, unknown || other.unknown)

    companion object {
        val NOTHING = ChangedParts(photos = false, albums = false)
        val PHOTOS = ChangedParts(photos = true, albums = false)
        val ALBUMS = ChangedParts(photos = false, albums = true)
        val EVERYTHING = ChangedParts(photos = true, albums = true, unknown = true)
    }
}

/** The two halves of a library's collections, read apart: personal albums and folders, or Favorites and smart albums. */
enum class CollectionPart {
    /** Personal albums and folders, and the photos in each. */
    ALBUMS,

    /** Favorites and the smart albums (Videos, Screenshots and the rest), which iCloud fills from each photo's fields. */
    SMART;

    companion object {
        private val SMART_IDS = me.lvca.alba.engine.model.SmartCollection.entries.map { it.id }.toSet() +
            me.lvca.alba.engine.model.GalleryQuery.FAVORITES

        /** The part a personal collection id belongs to. */
        fun of(collectionId: String) = if (collectionId in SMART_IDS) SMART else ALBUMS
    }
}

operator fun CollectionSnapshot.plus(other: CollectionSnapshot) =
    CollectionSnapshot(collections + other.collections, members + other.members)

/** Only the collections of this snapshot in [part], with their members. */
fun CollectionSnapshot.only(part: CollectionPart) = CollectionSnapshot(
    collections.filter { CollectionPart.of(it.id) == part },
    members.filterKeys { CollectionPart.of(it) == part },
)

data class CollectionSnapshot(val collections: List<GalleryCollection>, val members: Map<String, Set<String>>)

/**
 * Shared albums as read. Albums in [unchanged] were not read again because they have not changed since the token the
 * read was given: the caller keeps the members and photos it stored for them, and the stored album too unless
 * [collections] lists it afresh. [changeToken] is for the next read; blank when the source cannot read only changes.
 */
data class SharedCatalogSnapshot(
    val records: List<RemoteMediaRecord>,
    val collections: CollectionSnapshot,
    val unchanged: Set<String> = emptySet(),
    val changeToken: String = "",
)

/** The saved change token is no longer usable, and the library must be read whole again. [reason] is for diagnostics. */
class CatalogResetRequired(val reason: me.lvca.alba.engine.model.FullReadReason = me.lvca.alba.engine.model.FullReadReason.TOKEN_RESET) :
    Exception("The library needs a fresh snapshot")

/**
 * A page of changes could not be read in full this time, as when iCloud answered a photo's lookup with a temporary
 * error. The caller keeps the token from before the page, so the next refresh asks for the same changes again.
 */
class CatalogChangesDeferred(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * A failure where iCloud asked Alba to slow down: HTTP 429 or 503, or a CloudKit THROTTLED or TRY_AGAIN_LATER error.
 * [retryAfterMillis] is the wait iCloud asked for, when it said.
 */
interface ThrottledFailure {
    val retryAfterMillis: Long?
}

/**
 * The library rows Alba already has, looked up on demand so a library change never needs the whole catalog in memory.
 */
fun interface KnownCloudRecords {
    /** The asset record names of the library items made from iCloud master record [masterRecordName]. */
    suspend fun assetRecordNames(masterRecordName: String): List<String>

    companion object {
        val NONE = KnownCloudRecords { emptyList() }

        /** Known rows from a list, for small sources and tests. */
        fun of(records: List<RemoteMediaRecord>) = KnownCloudRecords { master ->
            records.filter { it.masterRecordName == master }.mapNotNull { it.assetRecordName }
        }
    }
}
interface MediaRead : java.io.Closeable {
    val input: InputStream
    val length: Long
}

data class CloudCatalogPage(
    val records: List<RemoteMediaRecord>,
    val nextCursor: String?,
    val changeToken: String,
)

/** iCloud's Hidden album, which the main library feed leaves out. */
interface HiddenAlbumSource {
    /** The Hidden album's assets, each with [RemoteMediaRecord.isHidden] set. */
    suspend fun hiddenMedia(): List<RemoteMediaRecord> = emptyList()
    suspend fun setHidden(mediaIds: List<String>, hidden: Boolean): Unit = error("Hiding photos is unavailable")
}

/** What the first full read needs besides pages: the library's size for its progress, and checking unseen items. */
interface LibraryScanSource {
    /** How many items the library's main feed holds, when iCloud can say so in one cheap request; null otherwise. */
    suspend fun libraryItemCount(): Int? = null

    /**
     * Looks these asset record names up by name rather than by position. A full read pages by position, so an item can
     * shift past a page boundary while it runs; a row the read did not see is removed only when this says it is
     * [LibraryLookup.gone]. Null when the source cannot look items up and its pages never shift.
     */
    suspend fun libraryRecords(assetRecordNames: List<String>): LibraryLookup? = null
}

/**
 * What a lookup by name found: the [present] library items, and the names iCloud said for certain are [gone] (not
 * found, or deleted). A name in neither, such as one that came back with a temporary error, is kept as it is.
 */
data class LibraryLookup(val present: List<RemoteMediaRecord>, val gone: Set<String>)

/** The source no longer accepts a saved page cursor, as when an iCloud continuation marker expired. */
class CatalogCursorRejected(message: String) : Exception(message)

/** A full read that cannot finish as it is, such as one whose cursors repeat. It is discarded; its rows stay. */
class CatalogScanAbandoned(message: String) : IllegalStateException(message)

/** Getting ready for a run of downloads, such as the background fill of offline thumbnails. */
interface DownloadPreparation {
    /**
     * Renews the download links of these items in one request, so each download does not look its own links up.
     * Links that expire later are still renewed per item by the write.
     */
    suspend fun prepareDownloads(mediaIds: List<String>) = Unit
}

/** A library's personal albums, Favorites and smart albums, whole or a [CollectionPart] at a time. */
interface CollectionsSource {
    suspend fun collections(): CollectionSnapshot = CollectionSnapshot(emptyList(), emptyMap())

    /** One [part] of [collections], read without the other. */
    suspend fun collections(part: CollectionPart): CollectionSnapshot = collections().only(part)
}

interface CloudCatalogSource : me.lvca.alba.engine.model.SharedAlbumOperations, HiddenAlbumSource, LibraryScanSource, DownloadPreparation,
    CollectionsSource {
    suspend fun saveLegacySharedPhoto(mediaId: String, fileName: String, source: me.lvca.alba.engine.model.OneShotUploadSource): Unit = error("Shared save is unavailable")

    /**
     * Uploads one file to a shared album; [caption] is written to its post where the album supports captions. Returns
     * false when the post was made without the caption.
     */
    suspend fun uploadSharedPhoto(albumId: String, fileName: String, source: me.lvca.alba.engine.model.OneShotUploadSource,
        operationId: String, caption: String = ""): Boolean = error("Shared upload is unavailable")

    /**
     * The shared albums that changed since [since], a [SharedCatalogSnapshot.changeToken] from an earlier read, or every
     * album when it is null or no longer usable.
     */
    suspend fun sharedAlbums(since: String? = null): SharedCatalogSnapshot = SharedCatalogSnapshot(emptyList(), CollectionSnapshot(emptyList(), emptyMap()))

    /** Returns false when the post was made without its [caption]. */
    suspend fun contributeToSharedAlbum(id: String, mediaIds: List<String>, operationId: String, caption: String = ""): Boolean =
        error("Shared contribution is unavailable")
    suspend fun createSharedAlbum(name: String, operationId: String, generation: me.lvca.alba.engine.model.SharedAlbumGeneration = me.lvca.alba.engine.model.SharedAlbumGeneration.MODERN): GalleryCollection = error("Shared album creation is unavailable")
    suspend fun removeFromAlbum(id: String, mediaIds: List<String>): Unit = error("Album editing is unavailable")
    suspend fun setCloudTrashed(mediaIds: List<String>, trashed: Boolean): Unit = error("iCloud trash is unavailable")
    suspend fun setFavorite(mediaId: String, favorite: Boolean): Unit = error("Favorites are unavailable")
    suspend fun createAlbum(name: String): me.lvca.alba.engine.model.GalleryCollection = error("Album editing is unavailable")
    suspend fun deleteAlbum(id: String): Unit = error("Album editing is unavailable")
    suspend fun renameAlbum(id: String, name: String): Unit = error("Album editing is unavailable")
    suspend fun addToAlbum(id: String, mediaIds: List<String>): Unit = error("Album editing is unavailable")
    suspend fun recentlyDeleted(): List<RemoteMediaRecord> = emptyList()
    suspend fun accountProfile(): me.lvca.alba.engine.model.CloudAccountProfile? = null
    suspend fun storageUsage(): me.lvca.alba.engine.model.CloudStorageUsage = error("Storage information is unavailable")
    suspend fun writeMotion(mediaId: String, output: OutputStream): Unit = error("Live Photo motion is unavailable")
    val writeAccountId: String? get() = null
    val accountLabel: String

    suspend fun fetchPage(cursor: String?, limit: Int): CloudCatalogPage

    suspend fun captureSyncToken(): String? = null
    suspend fun changes(token: String, known: KnownCloudRecords): CloudChanges = throw CatalogResetRequired()
    suspend fun openPlayback(mediaId: String, position: Long, length: Long): MediaRead =
        error("Playback is unavailable for this source")

    suspend fun writeDisplay(mediaId: String, output: OutputStream) = writeOriginal(mediaId, output)

    suspend fun writePreview(mediaId: String, output: OutputStream)

    suspend fun writeOriginal(mediaId: String, output: OutputStream)
}
