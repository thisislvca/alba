package me.lvca.alba.engine.repository

import kotlinx.coroutines.flow.first
import me.lvca.alba.engine.database.LibraryDao
import me.lvca.alba.engine.database.toModel
import me.lvca.alba.engine.model.GalleryQuery
import me.lvca.alba.engine.source.ChangedParts
import me.lvca.alba.engine.source.CollectionPart
import me.lvca.alba.engine.source.CollectionSnapshot
import me.lvca.alba.engine.source.CollectionsSource
import me.lvca.alba.engine.source.plus

/** How often a refresh reads Recently Deleted, Hidden and every album whole, even when the change feed says nothing. */
internal const val RECONCILE_MILLIS = 86_400_000L

/**
 * What a refresh reads besides the library, given what the change feed [touched] and when the last full reconcile ran.
 * [photos]: Recently Deleted, Hidden, Favorites and the smart albums. [albums]: personal albums. A [reconcile] reads
 * both: after a full read of the library, a feed that touched both, a day since the last one, or a clock gone backwards.
 */
internal data class RefreshReads(val reconcile: Boolean, val photos: Boolean, val albums: Boolean) {
    companion object {
        operator fun invoke(touched: ChangedParts, reconciledAt: Long?, refreshedAt: Long): RefreshReads {
            val reconcile = touched == ChangedParts.EVERYTHING || reconciledAt == null || refreshedAt - reconciledAt !in 0 until RECONCILE_MILLIS
            return RefreshReads(reconcile, reconcile || touched.photos, reconcile || touched.albums)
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
