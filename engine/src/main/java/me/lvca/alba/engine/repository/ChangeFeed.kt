package me.lvca.alba.engine.repository

import me.lvca.alba.engine.database.CatalogSyncDao
import me.lvca.alba.engine.database.CollectionMemberEntity
import me.lvca.alba.engine.database.LibraryDao
import me.lvca.alba.engine.model.FullReadReason
import me.lvca.alba.engine.model.GalleryQuery
import me.lvca.alba.engine.model.MediaKind
import me.lvca.alba.engine.model.RefreshDiagnostics
import me.lvca.alba.engine.model.SmartCollection
import me.lvca.alba.engine.source.CatalogChangesDeferred
import me.lvca.alba.engine.source.CatalogResetRequired
import me.lvca.alba.engine.source.ChangedParts
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.CloudChanges
import me.lvca.alba.engine.source.KnownCloudRecords
import me.lvca.alba.engine.source.RemoteMediaRecord

/**
 * The changes a refresh applied: the [token] after them, what else they [touched], whether every page
 * [describesPhotos], and whether they brought [newPhotos] the catalog did not have.
 */
internal class AppliedChanges(val token: String, val touched: ChangedParts, val describesPhotos: Boolean, val newPhotos: Boolean)

/** Refreshes in a row that may find the same page of changes unreadable before the library is read whole. */
internal const val MAX_DEFERRED_CHANGES = 5

/**
 * Applies iCloud's change feed to the catalog, a page at a time, each in its own write ([write] for an account). A page
 * iCloud could not answer in full ([CatalogChangesDeferred]) ends the run at the token before it, so the next refresh
 * asks for it again; after [MAX_DEFERRED_CHANGES] refreshes in a row stuck on the same page, the library is read whole
 * instead ([CatalogResetRequired]).
 */
@Suppress("LongParameterList")
internal class ChangeFeed(
    private val source: CloudCatalogSource,
    private val pacing: RefreshPacing,
    private val diagnostics: RefreshDiagnostics,
    private val sync: CatalogSyncDao,
    private val library: LibraryDao,
    private val checkAccount: (account: String) -> Unit,
    private val write: suspend (account: String, block: suspend () -> Unit) -> Unit,
    private val writeRecords: suspend (records: List<RemoteMediaRecord>, stamp: String) -> Unit,
) {
    /** The change token whose page could not be read in full, and how many refreshes in a row found it so. */
    @Volatile private var deferred: Pair<String, Int>? = null

    /** Applies the changes since [start] for [account], stamping the rows they write with [stamp]. */
    suspend fun apply(start: String, stamp: String, account: String): AppliedChanges {
        var token = start
        var touched = ChangedParts.NOTHING
        var describes = true
        var newPhotos = false
        val visited = mutableSetOf<String>()
        val known = KnownCloudRecords { master -> sync.assetRecordNames(master) }
        var more = true
        while (more) {
            checkAccount(account)
            check(visited.add(token)) { "Repeated change cursor" }
            val page = read(token, known) ?: break
            write(account) {
                page.deletedRecordNames.toList().chunked(DELETED_NAMES_CHUNK).forEach { names ->
                    sync.unstampRecords(names, names, names)
                }
                if (page.describesPhotos) newPhotos = applyPhotoMembership(account, page.upserts) || newPhotos
                writeRecords(page.upserts, stamp)
            }
            token = page.nextToken
            touched += page.touched
            describes = describes && page.describesPhotos
            more = page.moreComing
        }
        return AppliedChanges(token, touched, describes, newPhotos)
    }

    /** The page after [token], or null when it was put off this time. */
    private suspend fun read(token: String, known: KnownCloudRecords): CloudChanges? {
        val page = try { pacing.throttled { source.changes(token, known) } }
        catch (_: CatalogChangesDeferred) {
            val attempts = (deferred?.takeIf { it.first == token }?.second ?: 0) + 1
            deferred = token to attempts
            diagnostics.changesDeferred(attempts)
            if (attempts >= MAX_DEFERRED_CHANGES) {
                deferred = null
                throw CatalogResetRequired(FullReadReason.CHANGES_UNREADABLE)
            }
            return null
        }
        if (deferred?.first == token) deferred = null
        return page
    }

    /**
     * Updates Favorites, Videos and Live Photos for [records] from their own state, as a page that describes its photos
     * allows, instead of reading those again. Returns whether any of them is a library photo the catalog did not have,
     * whose place in the smart albums Apple sorts by type is still to read. Runs before the records are written.
     */
    private suspend fun applyPhotoMembership(account: String, records: List<RemoteMediaRecord>): Boolean {
        val photos = records.filter { it.id.startsWith("icloud:$account:") }
        if (photos.isEmpty()) return false
        val existing = photos.map { it.id }.chunked(SQLITE_BIND_CHUNK).flatMapTo(HashSet()) { sync.existingIds(it) }
        val added = mutableListOf<CollectionMemberEntity>()
        for (photo in photos) {
            val memberships = buildMap {
                photo.isFavorite?.let { put(GalleryQuery.FAVORITES, it) }
                put(SmartCollection.VIDEOS.id, photo.kind == MediaKind.VIDEO)
                put(SmartCollection.LIVE_PHOTOS.id, photo.kind == MediaKind.LIVE_PHOTO)
            }
            memberships.forEach { (collection, member) ->
                if (member) added += CollectionMemberEntity(account, collection, photo.id)
                else library.removeMember(account, collection, photo.id)
            }
        }
        library.putMembers(added)
        return photos.any { it.id !in existing && !it.isTrashed }
    }

    private companion object {
        /** Deleted names bind three times in one statement (asset, master, media id), within SQLite's 999 limit. */
        const val DELETED_NAMES_CHUNK = 300
        const val SQLITE_BIND_CHUNK = 900
    }
}
