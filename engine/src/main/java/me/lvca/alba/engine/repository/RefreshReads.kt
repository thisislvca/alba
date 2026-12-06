package me.lvca.alba.engine.repository

import kotlinx.coroutines.flow.first
import me.lvca.alba.engine.database.CatalogItemEntity
import me.lvca.alba.engine.database.CatalogSyncDao
import me.lvca.alba.engine.database.LibraryDao
import me.lvca.alba.engine.database.mediaDetails
import me.lvca.alba.engine.database.toModel
import me.lvca.alba.engine.model.GalleryQuery
import me.lvca.alba.engine.model.MediaKind
import me.lvca.alba.engine.source.ChangedParts
import me.lvca.alba.engine.source.CollectionPart
import me.lvca.alba.engine.source.CollectionSnapshot
import me.lvca.alba.engine.source.CollectionsSource
import me.lvca.alba.engine.source.RemoteMediaRecord
import me.lvca.alba.engine.source.SharedCatalogSnapshot
import me.lvca.alba.engine.source.plus

/** How often a refresh reads Recently Deleted, Hidden and every album whole, even when the change feed says nothing. */
internal const val RECONCILE_MILLIS = 86_400_000L

/**
 * How long new photos wait, at most, for the smart albums Apple sorts by a photo's type (Screenshots, Portrait and the
 * like), which a photo's own records do not say: those are read again for new photos at most this often.
 */
internal const val SMART_REREAD_MILLIS = 3_600_000L

/**
 * What a refresh reads besides the library, given what the change feed [touched] and when the last full reconcile ran.
 * [snapshots]: Recently Deleted and Hidden. [smart]: Favorites and the smart albums. [albums]: personal albums. A
 * [reconcile] reads all of them: after a full read of the library, a feed that may have reached anything, a day since
 * the last one, or a clock gone backwards.
 *
 * A feed that describes its photos (see [me.lvca.alba.engine.source.CloudChanges.describesPhotos]) already says what a
 * photo change did to Recently Deleted, Hidden, Favorites, Videos and Live Photos, so a photo change reads none of them.
 * Only new photos ([newPhotosPending]) need the smart albums read again, at most every [SMART_REREAD_MILLIS] since they
 * were last read ([smartReadAt], or the last reconcile).
 */
internal data class RefreshReads(val reconcile: Boolean, val snapshots: Boolean, val smart: Boolean, val albums: Boolean) {
    companion object {
        @Suppress("LongParameterList")
        operator fun invoke(touched: ChangedParts, reconciledAt: Long?, refreshedAt: Long, describesPhotos: Boolean = false,
            newPhotosPending: Boolean = false, smartReadAt: Long? = null): RefreshReads {
            val reconcile = touched.unknown || reconciledAt == null || refreshedAt - reconciledAt !in 0 until RECONCILE_MILLIS
            val photos = reconcile || (touched.photos && !describesPhotos)
            val lastSmart = listOfNotNull(smartReadAt, reconciledAt).maxOrNull()
            val smartStale = lastSmart == null || refreshedAt - lastSmart !in 0 until SMART_REREAD_MILLIS
            return RefreshReads(reconcile, photos, photos || (newPhotosPending && smartStale), reconcile || touched.albums)
        }
    }
}

/**
 * The personal collections a refresh publishes: both halves read whole, or the half that may have changed read and the
 * other as [library] stores it for [account].
 */
internal suspend fun CollectionsSource.changedCollections(library: LibraryDao, account: String, albums: Boolean, smart: Boolean) = when {
    albums && smart -> collections()
    albums -> collections(CollectionPart.ALBUMS) + library.storedCollections(account, CollectionPart.SMART)
    else -> collections(CollectionPart.SMART) + library.storedCollections(account, CollectionPart.ALBUMS)
}

/**
 * This account's personal collections in [part] as the catalog stores them, with their members: the half of the
 * collections a refresh did not read again.
 */
internal suspend fun LibraryDao.storedCollections(account: String, part: CollectionPart): CollectionSnapshot {
    val stored = observeCollections().first()
        .filter { it.account == account && it.sharedGeneration == null && CollectionPart.of(it.collectionId) == part }
    // Favorites has members but no row of its own.
    val ids = stored.map { it.collectionId }.toSet() + if (part == CollectionPart.SMART) setOf(GalleryQuery.FAVORITES) else emptySet()
    val members = observeMembers().first().filter { it.account == account && it.collectionId in ids }
    return CollectionSnapshot(stored.map { it.toModel() },
        members.groupBy { it.collectionId }.mapValues { (_, rows) -> rows.map { it.mediaId }.toSet() })
}

/**
 * This read with the albums it left [SharedCatalogSnapshot.unchanged] filled in from [stored], the shared albums as the
 * catalog stores them: their members and photos, and the album too unless this read lists it afresh. Null when [stored]
 * no longer has one of them, and only a whole read can say what it holds.
 */
internal fun SharedCatalogSnapshot.keeping(stored: SharedCatalogSnapshot): SharedCatalogSnapshot? {
    val storedById = stored.collections.collections.associateBy { it.id }
    if (!storedById.keys.containsAll(unchanged)) return null
    val listed = collections.collections.mapTo(HashSet()) { it.id }
    val members = stored.collections.members.filterKeys { it in unchanged }
    val kept = members.values.flatten().toSet()
    return copy(
        records = records + stored.records.filter { it.id in kept },
        collections = CollectionSnapshot(
            collections.collections + unchanged.filter { it !in listed }.map { storedById.getValue(it) },
            collections.members + members,
        ),
    )
}

/** The shared albums of [account] as the catalog stores them, with their photos (ids under [prefix]) and members. */
internal suspend fun LibraryDao.storedSharedAlbums(sync: CatalogSyncDao, prefix: String, account: String): SharedCatalogSnapshot {
    val previous = observeCollections().first().filter { it.account == account && it.sharedGeneration != null }
    // No shared albums yet: nothing to keep, and the refresh reads no more of the catalog for them.
    if (previous.isEmpty()) return SharedCatalogSnapshot(emptyList(), CollectionSnapshot(emptyList(), emptyMap()))
    val collectionIds = previous.map { it.collectionId }.toSet()
    val records = sync.cloudItemsWithPrefix(prefix).map { it.toRemote() }
    val recordIds = records.map { it.id }.toSet()
    val members = observeMembers().first().filter { it.account == account && it.collectionId in collectionIds && it.mediaId in recordIds }
    return SharedCatalogSnapshot(records, CollectionSnapshot(previous.map { it.toModel() },
        members.groupBy { it.collectionId }.mapValues { (_, rows) -> rows.map { it.mediaId }.toSet() }))
}

internal fun CatalogItemEntity.toRemote() = RemoteMediaRecord(mediaId, fileName, capturedAtEpochMillis,
    width, height, sourceRevision, accentStartArgb, accentEndArgb,
    MediaKind.valueOf(kind), mimeType, durationMillis, masterRecordName, assetRecordName, resourceFingerprint, motionMimeType, addedAtEpochMillis,
    byteCount = byteCount, isHidden = isHidden, details = mediaDetails)
