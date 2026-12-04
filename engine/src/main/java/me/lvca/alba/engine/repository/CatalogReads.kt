package me.lvca.alba.engine.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.database.CatalogItemEntity
import me.lvca.alba.engine.database.CatalogScanEntity
import me.lvca.alba.engine.database.CollectionMemberEntity
import me.lvca.alba.engine.database.DisplayLink
import me.lvca.alba.engine.database.MediaCacheEntity
import me.lvca.alba.engine.model.MediaKind
import me.lvca.alba.engine.model.MediaOrigin
import me.lvca.alba.engine.model.SharedMediaIdentity

/** The catalog's rows and their cached files, as one read of both. */
internal class CatalogRead(val rows: List<CatalogItemEntity>, val cache: List<MediaCacheEntity>)

/** A catalog row with the albums it is in and the phone photo it was backed up from. */
internal data class GalleryMetadata(val entity: CatalogItemEntity, val collections: Set<String>,
    val deviceId: String?, val deviceReference: String?)

private const val CATALOG_TABLE = "catalog_items"
private const val CACHE_TABLE = "media_cache"
private const val SCAN_TABLE = "catalog_scans"

/** Not a table: an edit or phone scan, among the changes [catalogInSteps] reads. */
private const val EDIT = "edit"

/** A full read's page, and the smallest step the library shows while pages land. */
private const val FIRST_STEP = 100

/** The most rows of a full read's pages the library can be behind the catalog while the read runs. */
internal const val MAX_PAGES_BEHIND = 5_000

/**
 * The catalog's rows and cached files, each read again after it changes, except while a full read writes its pages.
 * A read costs the library's size, so reading both again after every page of a first load made that load quadratic:
 * 500 reads of a growing table for 50,000 photos. While pages land they show in steps instead, each as large as
 * everything shown before it, up to [MAX_PAGES_BEHIND] rows: a handful of reads in all. A thumbnail, an edit or a
 * phone scan ([edits] counts them) is read at once, and outside a full read so is every change. [scan] is the
 * signed-in account's unfinished read, if any.
 */
internal fun catalogInSteps(database: AlbaDatabase, edits: Flow<Long>, scan: suspend () -> CatalogScanEntity?): Flow<CatalogRead> = flow {
    val dao = database.catalogDao()
    var shownLoaded: Int? = null
    var rows: List<CatalogItemEntity>? = null
    var cached: List<MediaCacheEntity>? = null
    val changed = mutableSetOf<String>()
    // A page writes its rows, their cache rows and the read's progress in one transaction. Room may report several
    // transactions as one change, so an edit says so itself rather than being told apart from pages by its tables.
    merge(database.invalidationTracker.createFlow(CATALOG_TABLE, CACHE_TABLE, SCAN_TABLE),
        edits.drop(1).map { setOf(EDIT) }).collect { event ->
        val edit = EDIT in event
        changed += if (edit) setOf(CATALOG_TABLE, CACHE_TABLE) else event
        val loaded = scan()?.takeUnless { it.pagesComplete }?.loadedCount
        val shown = shownLoaded
        val waits = !edit && loaded != null && shown != null && loaded - shown in 0 until shown.coerceIn(FIRST_STEP, MAX_PAGES_BEHIND)
        // While pages wait, a thumbnail still shows: the cached files are read, the rows not.
        val readRows = rows == null || (CATALOG_TABLE in changed && !waits)
        val readCache = cached == null || (CACHE_TABLE in changed && (!waits || event.all { it == CACHE_TABLE }))
        if (!readRows && !readCache) return@collect
        // A read equal to the last one keeps it, so nothing downstream is worked out again.
        val read = CatalogRead(
            if (readRows) dao.observeAll().first().let { fresh -> rows?.takeIf { it == fresh } ?: fresh } else requireNotNull(rows),
            if (readCache) dao.observeCache().first().let { fresh -> cached?.takeIf { it == fresh } ?: fresh } else requireNotNull(cached))
        if (readRows) {
            changed.clear()
            shownLoaded = loaded
        } else changed -= CACHE_TABLE
        rows = read.rows
        cached = read.cache
        emit(read)
    }
}

/** Each of [entities] with the albums it is in and the phone photo it was backed up from, for [writeAccountId]. */
internal fun galleryMetadata(entities: List<CatalogItemEntity>, members: List<CollectionMemberEntity>, links: List<DisplayLink>,
    writeAccountId: String?): List<GalleryMetadata> {
    val byMedia = members.groupBy { it.mediaId }
    val byId = entities.associateBy { it.mediaId }
    val devices = links.filter { it.accountId == writeAccountId }.groupBy { it.cloudId }
        .mapValues { (_, matches) -> matches.minBy { it.deviceId }.deviceId }
    return entities.map { entity ->
        val collections = buildSet {
            addAll(byMedia[entity.mediaId].orEmpty().filter { member ->
                !member.account.startsWith("device:") ||
                    (entity.origin == MediaOrigin.DEVICE.name && member.account == "device:" + entity.sourceRevision.substringBefore(':'))
            }.map { it.collectionId })
            entity.deviceFolderId?.let(::add)
            if (!SharedMediaIdentity.isShared(entity.mediaId) && entity.kind == MediaKind.VIDEO.name) add("smart:videos")
            if (entity.deviceFolderName.equals("Screenshots", ignoreCase = true)) add("smart:screenshots")
        }
        GalleryMetadata(entity, collections, devices[entity.mediaId], devices[entity.mediaId]?.let { byId[it]?.localUri })
    }
}
