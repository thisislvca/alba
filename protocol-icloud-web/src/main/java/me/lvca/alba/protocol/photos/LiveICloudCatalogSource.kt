package me.lvca.alba.protocol.photos

import kotlinx.serialization.json.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.lvca.alba.engine.model.*
import me.lvca.alba.engine.source.*
import me.lvca.alba.engine.source.CloudCatalogPage
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.RemoteMediaRecord
import me.lvca.alba.protocol.account.AppleSessionSnapshot
import me.lvca.alba.protocol.auth.AppleProtocolError
import me.lvca.alba.protocol.auth.AppleProtocolException
import me.lvca.alba.protocol.fieldFlag
import me.lvca.alba.protocol.fieldInt
import me.lvca.alba.protocol.fieldLong
import me.lvca.alba.protocol.fieldObject
import me.lvca.alba.protocol.fieldText
import me.lvca.alba.protocol.isRemovedFromLibrary
import me.lvca.alba.protocol.network.AppleClientProfile.addWebClientBuild
import me.lvca.alba.protocol.network.AppleHttpRequest
import me.lvca.alba.protocol.network.AppleHttpResponse
import me.lvca.alba.protocol.network.AppleHttpTransport
import me.lvca.alba.protocol.network.AppleMediaHttpException
import me.lvca.alba.protocol.photos.CloudKitErrors.serverErrorCode
import me.lvca.alba.protocol.recordName
import me.lvca.alba.protocol.recordType
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

class LiveICloudCatalogSource(
    private val transport: AppleHttpTransport,
    private val sessionProvider: () -> AppleSessionSnapshot?,
    private val isAuthorized: () -> Boolean = { false },
    private val sharedJournal: UploadJournal? = null,
    private val onSessionUpdated: suspend (AppleSessionSnapshot) -> Unit = {},
    private val onSessionRejected: suspend (AppleSessionSnapshot) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    /**
     * Apple's indexing state did not hold the read back although it was not FINISHED: it FAILED, or it is still running
     * for a library that already answers. Only for diagnostics.
     */
    private val onIndexingAdvisory: (LibraryIndexing) -> Unit = {},
    /** Whether Alba already stores library rows whose media ids start with the prefix, from an earlier read. */
    private val hasStoredLibrary: suspend (prefix: String) -> Boolean = { false },
) : CloudCatalogSource {
    private val cloudKit = CloudKitClient(transport, sessionProvider, onSessionUpdated, onSessionRejected).apply {
        onAccountChanged { downloads.clear(); currentRefreshIds.clear() }
    }
    private val shared = SharedAlbumsCatalog(transport, cloudKit, ::requireSession, { accountLabel }, isAuthorized, sharedJournal)
    private val database = PersonalLibraryDatabase(cloudKit, ::requireSession, isAuthorized)
    private val edits = PersonalLibraryEdits(database, ::requireSession, isAuthorized)
    override suspend fun setFavorite(mediaId: String, favorite: Boolean) = edits.setFavorite(mediaId, favorite)

    /** Backup's edits, through the viewer's edits and their lock, so they never interleave with the user's. */
    val uploadMetadataEditor = UploadMetadataEditor { accountId, assetRecordName, favorite, caption ->
        edits.applyPhoneMetadata(accountId, assetRecordName, favorite, caption)
    }
    override suspend fun createAlbum(name: String) = edits.createAlbum(name)
    override suspend fun deleteAlbum(id: String) = edits.deleteAlbum(id)
    override suspend fun renameAlbum(id: String, name: String) = edits.renameAlbum(id, name)
    override suspend fun addToAlbum(id: String, mediaIds: List<String>) = edits.addToAlbum(id, mediaIds)
    override suspend fun removeFromAlbum(id: String, mediaIds: List<String>) = edits.removeFromAlbum(id, mediaIds)
    override suspend fun setCloudTrashed(mediaIds: List<String>, trashed: Boolean) = edits.setCloudTrashed(mediaIds, trashed)
    override suspend fun setHidden(mediaIds: List<String>, hidden: Boolean) = edits.setHidden(mediaIds, hidden)
    override suspend fun saveLegacySharedPhoto(mediaId: String, fileName: String, source: me.lvca.alba.engine.model.OneShotUploadSource) = shared.saveLegacySharedPhoto(mediaId, fileName, source)
    override suspend fun sharedActivity(id: String, rank: Int) = shared.sharedActivity(id, rank)
    override suspend fun sharedPostDiscussion(id: String) = shared.sharedPostDiscussion(id)
    override suspend fun sharedPostPhotos(id: String) = shared.sharedPostPhotos(id)
    override suspend fun sharedPostPreviews(ids: List<String>) = shared.sharedPostPreviews(ids)
    override suspend fun pendingSharedInvitations() = shared.pendingSharedInvitations()
    override suspend fun resolveSharedInvitation(url: String) = shared.resolveSharedInvitation(url)
    override suspend fun respondSharedInvitation(id: String, accept: Boolean, operationId: String) = shared.respondSharedInvitation(id, accept, operationId)
    override suspend fun sharedManagement(id: String) = shared.sharedManagement(id)
    override suspend fun sharedDiscussion(mediaId: String) = shared.sharedDiscussion(mediaId)
    override suspend fun changeSharedAlbum(id: String, command: me.lvca.alba.engine.model.SharedCommand, operationId: String) = shared.changeSharedAlbum(id, command, operationId)
    override suspend fun contributeToSharedAlbum(id: String, mediaIds: List<String>, operationId: String, caption: String) =
        shared.contribute(id, mediaIds, operationId, caption)
    override suspend fun uploadSharedPhoto(albumId: String, fileName: String, source: OneShotUploadSource, operationId: String, caption: String) =
        shared.upload(albumId, fileName, source, operationId, caption)
    override suspend fun sharedAlbums() = shared.snapshot()
    override suspend fun createSharedAlbum(name: String, operationId: String, generation: me.lvca.alba.engine.model.SharedAlbumGeneration) = shared.create(name, operationId, generation)
    private val parser = CloudKitPhotoResponseParser()
    private val json = Json { ignoreUnknownKeys = true }
    private val downloads = ConcurrentHashMap<String, DownloadReferences>()
    private val currentRefreshIds = ConcurrentHashMap.newKeySet<String>()

    /** The account whose web access and indexing this process last checked. */
    @Volatile private var preparedFor: String? = null

    override val writeAccountId: String? get() = sessionProvider()?.let(ICloudAccountIdentity::accountId)
    override val accountLabel: String
        get() = sessionProvider()?.let(ICloudAccountIdentity::namespace) ?: "signed-out"

    override suspend fun captureSyncToken(): String {
        val response = database.call("zones/list", buildJsonObject {})
        return response["zones"]!!.jsonArray.map { it.jsonObject }.first {
            it["zoneID"]!!.jsonObject["zoneName"]!!.jsonPrimitive.content == PrimarySyncZone.NAME
        }["syncToken"]!!.jsonPrimitive.content
    }

    /** Maps [photo] to the engine record and remembers its signed download URLs. */
    private fun mapped(photo: CloudPhotoAsset, namespace: String = accountLabel): RemoteMediaRecord {
        val id = "icloud:$namespace:${photo.assetRecordName}"
        downloads[id] = DownloadReferences(photo.previewDownloadUrl, photo.originalDownloadUrl, photo.playbackUrl, photo.motionDownloadUrl, photo.displayDownloadUrl)
        return photo.toRemoteMediaRecord(id, accent(id, 0), accent(id, 1))
    }

    /** Photos read by name, and the asset names iCloud said are gone (`NOT_FOUND`, or made from a master that is). */
    private class Hydrated(val photos: List<CloudPhotoAsset>, val gone: Set<String>)

    /** A lookup iCloud did not answer in full: a record error other than `NOT_FOUND`, or a photo that did not parse. */
    private class IncompleteHydrate(message: String) : Exception(message)

    /**
     * Reads the photos [assetNames] by name: their asset records, then the masters they are made from. Records already
     * in [feed], the change page that named them, are taken from it instead of being looked up again, so a new photo
     * (asset and master both in the page) costs no lookup and a favorite or hide (the asset alone) costs one.
     */
    private suspend fun hydrate(assetNames: Collection<String>, includeTrashed: Boolean = false,
        feed: Map<String, JsonObject> = emptyMap()): Hydrated {
        if (assetNames.isEmpty()) return Hydrated(emptyList(), emptySet())
        val (assets, goneAssets) = settle(assetNames.toSet(), feed)
        val (masters, goneMasters) = settle(assets.mapNotNull { it.fieldObject("masterRef")?.recordName() }.toSet(), feed)
        // An asset whose master is gone for good cannot be shown, and is gone with it.
        val orphaned = assets.filter { it.fieldObject("masterRef")?.recordName() in goneMasters }.mapNotNull { it.recordName() }.toSet()
        val live = assets.filter { it.recordName() !in orphaned }
        // Include hidden assets: a change that hides a photo must flag it, not look like a missing record.
        val parsed = parser.parse(buildJsonObject { put("records", JsonArray(live + masters)) }.toString(), includeTrashed, includeHidden = true).photos
        val expected = live.count { asset -> !asset.isRemovedFromLibrary() || asset.isHiddenAsset() || (includeTrashed && asset.isTrashedAsset()) }
        if (parsed.size < expected) throw IncompleteHydrate("${expected - parsed.size} of $expected photos did not parse")
        return Hydrated(parsed, goneAssets + orphaned)
    }

    /**
     * The records [names], from [feed] where it has them and looked up otherwise, and the names iCloud said are gone.
     * Any other record error leaves the answer incomplete.
     */
    private suspend fun settle(names: Set<String>, feed: Map<String, JsonObject>): Pair<List<JsonObject>, Set<String>> {
        val fromFeed = names.mapNotNull { feed[it] }
        val looked = database.lookup(names - fromFeed.mapNotNull { it.recordName() }.toSet())
        val gone = mutableSetOf<String>()
        val found = (fromFeed + looked).filter { record ->
            when (val code = record.serverErrorCode()) {
                null -> true
                NOT_FOUND -> { gone += record.recordName() ?: throw IncompleteHydrate("A missing record named nothing"); false }
                else -> throw IncompleteHydrate("iCloud could not read a changed record ($code)")
            }
        }
        return found to gone
    }

    /**
     * The library changes since [token]. Each changed photo is read whole, a photo in Recently Deleted included, so the
     * page says what happened to it ([CloudChanges.describesPhotos]) and nothing else needs reading again for it.
     *
     * Only a change token iCloud no longer accepts reads the whole library again ([CatalogResetRequired]). A photo iCloud
     * says is gone (`NOT_FOUND`) is removed. A lookup it did not answer in full is tried once more, every record looked
     * up afresh; if that fails too the page is put off ([CatalogChangesDeferred]) and the token is kept for next time.
     */
    override suspend fun changes(token: String, known: KnownCloudRecords): CloudChanges {
        val root = database.call("changes/zone", PrimarySyncZone.changesBody(token, 200))
        val result = root["zones"]!!.jsonArray.single().jsonObject
        result.serverErrorCode()?.let { throw CloudKitErrors.zoneChangesFailure(it, CloudKitErrors.retryAfterMillis(result)) }
        val deleted = mutableSetOf<String>()
        val changedAssets = mutableSetOf<String>()
        val feed = mutableMapOf<String, JsonObject>()
        var touched = ChangedParts.NOTHING
        for (element in result["records"]!!.jsonArray) {
            val record = element.jsonObject
            record.serverErrorCode()?.let { throw CatalogChangesDeferred("iCloud listed a change it could not read ($it)") }
            val type = record.recordType()
            touched += touchedBy(type, record)
            // A record with no name cannot be applied; the reconcile its unknown reach starts reads what it might be.
            val name = record.recordName() ?: continue
            // A newly hidden asset, or one moved to Recently Deleted, is still a photo: read it and flag it.
            if (record.isRemovedFromLibrary() && !record.isHiddenAsset() && !record.isTrashedAsset()) { deleted += name; continue }
            when (type) {
                "CPLAsset" -> { changedAssets += name; feed[name] = record }
                // A master change updates the library assets made from it. A master Alba has no asset for changes
                // nothing it shows: a new photo's master comes with its asset (here or on a later page). It used to
                // force a full read of the library, so adding one photo read every photo again.
                "CPLMaster" -> { feed[name] = record; changedAssets += known.assetRecordNames(name) }
            }
        }
        val names = changedAssets - deleted
        val hydrated = try { hydrate(names, includeTrashed = true, feed = feed) }
        catch (_: IncompleteHydrate) {
            try { hydrate(names, includeTrashed = true) }
            catch (incomplete: IncompleteHydrate) { throw CatalogChangesDeferred("A page of library changes was incomplete", incomplete) }
        }
        val now = clock()
        // iCloud keeps listing an item for a while after its `dateExpunged`, as Recently Deleted does; it is gone.
        val (expired, photos) = hydrated.photos.partition { it.isTrashed && (it.expiresAtEpochMillis ?: Long.MAX_VALUE) <= now }
        val present = photos.map { it.assetRecordName }.toSet()
        deleted += hydrated.gone + expired.map { it.assetRecordName } + (changedAssets - present)
        // A master the page removed stays while a photo still made from it is listed, in Recently Deleted for one.
        deleted -= photos.map { it.masterRecordName }.toSet()
        return CloudChanges(photos.map(::mapped), deleted,
            result["syncToken"]!!.jsonPrimitive.content, result["moreComing"]?.jsonPrimitive?.booleanOrNull == true, touched,
            describesPhotos = true)
    }

    /**
     * What a changed record can reach beyond the library rows. Albums, folders and a photo's place in one are
     * `CPLAlbum` and `CPLContainerRelation` records in the same zone as the photos, so they reach only albums. A photo
     * is a `CPLAsset` (moved to Recently Deleted, hidden, a favorite) or the `CPLMaster` it is made from. A tombstone
     * names no type: it removes a photo or an album, so albums are read again. Any type Alba does not know may matter in
     * ways it cannot tell, and is read as everything.
     */
    private fun touchedBy(type: String?, record: JsonObject): ChangedParts = when {
        type == "CPLAlbum" || type == "CPLContainerRelation" -> ChangedParts.ALBUMS
        type == "CPLAsset" || type == "CPLMaster" -> ChangedParts.PHOTOS
        type == null && record.recordName() != null && record.isRemovedFromLibrary() -> ChangedParts.PHOTOS + ChangedParts.ALBUMS
        else -> ChangedParts.EVERYTHING
    }

    /**
     * The main feed's size from iCloud's index counts, the way iCloud.com and pyicloud read an album's length: one
     * `HyperionIndexCountLookup` query for the count index that matches [PHOTO_LIST_RECORD_TYPE].
     */
    override suspend fun libraryItemCount(): Int? {
        val root = database.call("records/query", buildJsonObject {
            putJsonObject("query") {
                put("recordType", "HyperionIndexCountLookup")
                putJsonArray("filterBy") {
                    add(buildJsonObject {
                        put("fieldName", "indexCountID"); put("comparator", "IN")
                        putJsonObject("fieldValue") { put("type", "STRING_LIST"); putJsonArray("value") { add(LIBRARY_COUNT_INDEX) } }
                    })
                }
            }
            put("zoneID", PrimarySyncZone.zoneId()); put("zoneWide", true); put("resultsLimit", 1)
        })
        val count = root["records"]?.jsonArray?.firstOrNull()?.jsonObject?.fieldLong("itemCount") ?: return null
        return count.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
    }

    override suspend fun collections(): CollectionSnapshot {
        val albums = collections(CollectionPart.ALBUMS)
        val smart = collections(CollectionPart.SMART)
        return CollectionSnapshot(albums.collections + smart.collections, albums.members + smart.members)
    }

    /**
     * Membership reads ask only for the fields they use and keep only record names, a page at a time: the full asset
     * and master records of a large smart album (thousands of Live Photos) do not fit in the app's heap.
     */
    override suspend fun collections(part: CollectionPart): CollectionSnapshot = when (part) {
        CollectionPart.ALBUMS -> personalAlbums()
        CollectionPart.SMART -> smartAlbums()
    }

    private fun id(name: String) = "icloud:$accountLabel:$name"

    private suspend fun names(type: String, field: String?, value: String?, keys: List<String>, pick: (JsonObject) -> String?): Set<String> {
        val found = mutableSetOf<String>()
        database.queryPages(type, field, value, ranked = true, desiredKeys = keys) { page -> page.mapNotNullTo(found, pick) }
        return found
    }

    /** Favorites and the smart albums, a paged query each. */
    private suspend fun smartAlbums(): CollectionSnapshot {
        val smart = mutableListOf<GalleryCollection>()
        val members = mutableMapOf<String, Set<String>>()
        members[GalleryQuery.FAVORITES] = names("CPLAssetAndMasterInSmartAlbumByAssetDate", "smartAlbum", "FAVORITE", MEMBERSHIP_KEYS) {
            if (it.recordType() == "CPLAsset") it.recordName()?.let(::id) else null
        }
        val pick: (JsonObject) -> String? = { record ->
            if (record.recordType() == "CPLAsset" && !record.isRemovedFromLibrary()) record.recordName()?.let(::id) else null
        }
        for (collection in SmartCollection.entries) {
            smart += GalleryCollection(collection.id, collection.title, position = collection.ordinal.toLong())
            members[collection.id] =
                if (collection == SmartCollection.BURSTS) names("CPLBurstStackAssetAndMasterByAssetDate", null, null, MEMBERSHIP_KEYS, pick)
                else names("CPLAssetAndMasterInSmartAlbumByAssetDate", "smartAlbum", collection.appleFilter, MEMBERSHIP_KEYS, pick)
        }
        return CollectionSnapshot(smart, members)
    }

    /** Personal albums and folders: a query per folder level, then a paged query per album for what is in it. */
    private suspend fun personalAlbums(): CollectionSnapshot {
        val albums = mutableListOf<GalleryCollection>()
        val pending = java.util.LinkedList<String?>().apply { add(null) }
        val visited = mutableSetOf<String?>()
        while (pending.isNotEmpty()) {
            val parent = pending.removeFirst()
            check(visited.add(parent)) { "Repeated album folder" }
            for (record in database.queryAll("CPLAlbumByPositionLive", if (parent == null) null else "parentId", parent)) {
                if (record.isRemovedFromLibrary()) continue
                val id = record.recordName() ?: continue
                if (albums.any { it.id == id }) continue
                val encoded = record.fieldText("albumNameEnc") ?: continue
                val name = runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrDefault(encoded)
                val folder = record.fieldInt("albumType") == 3
                albums += GalleryCollection(id, name, record.fieldText("parentId") ?: parent,
                    folder, record.fieldLong("position") ?: albums.size.toLong())
                if (folder) pending.add(id)
            }
            check(albums.size < 10000)
        }
        val members = mutableMapOf<String, Set<String>>()
        for (album in albums.filterNot { it.isFolder }) {
            members[album.id] = names("CPLContainerRelationLiveByAssetDate", "parentId", album.id, RELATION_KEYS) { it.fieldText("itemId")?.let(::id) }
        }
        return CollectionSnapshot(albums, members)
    }

    override suspend fun accountProfile(): CloudAccountProfile {
        val session = requireSession()
        cloudKit.bind(session)
        val profile = ICloudAccountProfileService(transport).load(session)
        check(sessionProvider()?.let { it.dsid == session.dsid && it.clientId == session.clientId } == true) {
            "The iCloud account changed while checking the profile."
        }
        cloudKit.persist(session, null)
        return profile
    }

    override suspend fun storageUsage(): CloudStorageUsage {
        val session = requireSession()
        cloudKit.bind(session)
        val response = cloudKit.send(session, AppleHttpRequest("POST", setupUrl("storageUsageInfo", session), PersonalLibraryDatabase.HEADERS))
        check(sessionProvider()?.dsid == session.dsid) { "Account changed while checking storage." }
        return ICloudStorageParser.parse(response.body)
    }

    override suspend fun recentlyDeleted(): List<RemoteMediaRecord> {
        val session = requireSession()
        val records = database.queryAll("CPLAssetAndMasterDeletedByExpungedDate", ranked = true)
        database.requireUnchanged(session)
        check(records.all { it["serverErrorCode"] == null })
        // Hidden photos deleted elsewhere are listed too, as in Photos.
        val parsed = parser.parse(buildJsonObject { put("records", JsonArray(records)) }.toString(), includeTrashed = true, includeHidden = true).photos
        val expected = records.count { it.recordType() == "CPLAsset" && !it.fieldFlag("isExpunged") }
        check(parsed.size == expected) { "Recently Deleted was incomplete. Refresh to try again." }
        // iCloud keeps listing an item for a while after its `dateExpunged`; iCloud.com leaves those out, and so does Alba.
        val now = clock()
        return parsed.filter { it.isTrashed && (it.expiresAtEpochMillis ?: Long.MAX_VALUE) > now }.map(::mapped)
    }

    /** The Hidden album, read from its own index as iCloud.com and pyicloud do (`CPLAssetAndMasterHiddenByAssetDate`). */
    override suspend fun hiddenMedia(): List<RemoteMediaRecord> {
        val session = requireSession()
        val records = database.queryAll(HIDDEN_LIST_RECORD_TYPE, ranked = true)
        database.requireUnchanged(session)
        check(records.all { it["serverErrorCode"] == null })
        val parsed = parser.parse(buildJsonObject { put("records", JsonArray(records)) }.toString(), includeHidden = true).photos
        val expected = records.count { it.recordType() == "CPLAsset" && it.fieldFlag("isHidden") &&
            !it.fieldFlag("isDeleted") && !it.fieldFlag("isExpunged") }
        check(parsed.count { it.isHidden } == expected) { HIDDEN_INCOMPLETE }
        return parsed.filter { it.isHidden && !it.isTrashed }.map(::mapped)
    }

    private suspend fun freshReferences(mediaId: String): DownloadReferences {
        require(mediaId.startsWith("icloud:$accountLabel:")) { "Media belongs to another account" }
        val photo = try { hydrate(listOf(mediaId.substringAfterLast(':')), includeTrashed = true).photos.singleOrNull() }
        catch (_: IncompleteHydrate) { null }
        catch (_: CatalogResetRequired) { null }
        if (photo == null) throw AppleProtocolException(AppleProtocolError.PHOTOS_UNAVAILABLE, "Media is no longer available")
        mapped(photo)
        return downloads.getValue(mediaId)
    }
    override suspend fun openPlayback(mediaId: String, position: Long, length: Long): MediaRead {
        if (SharedMediaIdentity.isShared(mediaId)) return shared.playback(mediaId, position, length)
        require(mediaId.startsWith("icloud:$accountLabel:"))
        var ref = freshReferences(mediaId)
        return try { transport.openRange(ref.playbackUrl, position, length) }
        catch (expired: AppleMediaHttpException) {
            if (expired.status !in setOf(401, 403, 404, 410)) throw expired
            ref = freshReferences(mediaId)
            transport.openRange(ref.playbackUrl, position, length)
        }
    }

    override suspend fun fetchPage(cursor: String?, limit: Int): CloudCatalogPage {
        require(limit in 1..100) { "iCloud page size must be between 1 and 100" }
        val session = requireSession()
        cloudKit.bind(session)
        // Only a cursor of our own that no longer decodes counts as refused; other argument errors stay bugs.
        val (newest, pageCursor) = try { NewestFirstCursor.decodeOrNull(cursor).let { it to if (it == null) PageCursor.decode(cursor) else null } }
        catch (_: IllegalArgumentException) { throw CatalogCursorRejected("The saved page cursor is not valid") }
        // A read resumed in a new process still checks web access and indexing before its first page.
        if (cursor == null || preparedFor != session.dsid) {
            preparePhotos(session)
            preparedFor = session.dsid
        }
        if (cursor == null) currentRefreshIds.clear()
        // A later page that breaks the newest-first order reads the whole library again oldest first; its rows stay.
        if (newest != null) return newestFirstPage(session, newest, limit) ?: oldestFirstPage(session, PageCursor(0), limit, resumed = true)
        return oldestFirstPage(session, requireNotNull(pageCursor), limit, resumed = cursor != null)
    }

    /**
     * Reads the library newest first: the main feed's index queried `DESCENDING` from the rank of its newest item, the
     * way pyicloud's `PhotoAlbum` pages a `DESCENDING` album (start at `len - 1`, step down by each page's count).
     * Apple's own clients are not known to read this index that way, so the answer must prove it: the page is whole and
     * its dates never rise. Anything else, a refusal included, returns null and the read starts oldest first.
     */
    override suspend fun fetchNewestFirstPage(total: Int, limit: Int): CloudCatalogPage? {
        require(limit in 1..100) { "iCloud page size must be between 1 and 100" }
        if (total <= 0) return null
        val session = requireSession()
        cloudKit.bind(session)
        preparePhotos(session)
        preparedFor = session.dsid
        currentRefreshIds.clear()
        return newestFirstPage(session, NewestFirstCursor(offset = total - 1, top = total), limit)
    }

    /**
     * One page of a newest-first read, or null when the answer does not prove the order. After the oldest item (rank 0)
     * the read goes on oldest first from the count it started with, which picks up anything the count left out.
     * Throttling and sign-in errors are thrown as for any page.
     */
    private suspend fun newestFirstPage(session: AppleSessionSnapshot, cursor: NewestFirstCursor, limit: Int): CloudCatalogPage? {
        val response = try {
            // Sent as a resumed page, so an error CloudKit gives for the query itself is a refusal rather than a failure.
            sendPage(session, AppleHttpRequest("POST", database.url(session, "records/query"), PersonalLibraryDatabase.HEADERS,
                photoQueryBody(cursor.offset, limit, cursor.continuationMarker, DESCENDING)), resumed = true)
        } catch (_: CatalogCursorRejected) { return null }
        val parsed = parser.parse(response.body)
        val dates = parsed.photos.map { it.capturedAtEpochMillis }
        val accumulatedCount = cursor.accumulatedCount + parsed.logicalAssetCount
        val ordered = dates.zipWithNext().all { (newer, older) -> newer >= older } && dates.all { it <= cursor.floor }
        // Without a continuation the answer is the whole page: as many items as it asked for, or every one left below.
        val whole = parsed.continuationMarker != null || accumulatedCount >= minOf(limit, cursor.offset + 1)
        if (!ordered || !whole || accumulatedCount == 0) return null
        val namespace = ICloudAccountIdentity.namespace(session)
        val records = parsed.photos.map { photo -> mapped(photo, namespace).also { currentRefreshIds += it.id } }
        val floor = dates.lastOrNull() ?: cursor.floor
        val nextOffset = cursor.offset - accumulatedCount
        val nextCursor = when {
            parsed.continuationMarker != null ->
                cursor.copy(continuationMarker = parsed.continuationMarker, accumulatedCount = accumulatedCount, floor = floor).encode()
            nextOffset >= 0 -> NewestFirstCursor(nextOffset, cursor.top, floor).encode()
            // Down to the oldest item. Anything the count left out ranks above it, so the read ends oldest first from there.
            else -> PageCursor(cursor.top).encode()
        }
        return CloudCatalogPage(records, nextCursor, parsed.syncToken ?: "rank:${cursor.top}:${parsed.photos.lastOrNull()?.sourceRevision.orEmpty()}")
    }

    private suspend fun oldestFirstPage(session: AppleSessionSnapshot, pageCursor: PageCursor, limit: Int, resumed: Boolean): CloudCatalogPage {
        val response = sendPage(session, AppleHttpRequest(
            method = "POST",
            url = database.url(session, "records/query"),
            headers = PersonalLibraryDatabase.HEADERS,
            body = photoQueryBody(
                offset = pageCursor.offset,
                limit = limit,
                continuationMarker = pageCursor.continuationMarker,
            ),
        ), resumed = resumed)
        val parsed = parser.parse(response.body)
        val namespace = ICloudAccountIdentity.namespace(session)
        val records = parsed.photos.map { photo -> mapped(photo, namespace).also { currentRefreshIds += it.id } }
        val accumulatedCount = pageCursor.accumulatedCount + parsed.logicalAssetCount
        val nextOffset = pageCursor.offset + accumulatedCount
        val nextCursor = when {
            parsed.continuationMarker != null -> PageCursor(
                offset = pageCursor.offset,
                continuationMarker = parsed.continuationMarker,
                accumulatedCount = accumulatedCount,
            ).encode()

            accumulatedCount >= limit -> PageCursor(nextOffset).encode()
            else -> null
        }
        if (nextCursor == null) {
            downloads.keys.retainAll(currentRefreshIds)
            currentRefreshIds.clear()
        }

        return CloudCatalogPage(
            records = records,
            nextCursor = nextCursor,
            changeToken = parsed.syncToken
                ?: "rank:$nextOffset:${parsed.photos.lastOrNull()?.sourceRevision.orEmpty()}",
        )
    }

    override suspend fun writeDisplay(mediaId: String, output: OutputStream) {
        if (SharedMediaIdentity.isShared(mediaId)) return shared.write(mediaId, output, "display")
        stream(mediaId, output, DownloadReferences::displayUrl)
    }

    override suspend fun writePreview(mediaId: String, output: OutputStream) {
        if (SharedMediaIdentity.isShared(mediaId)) return shared.write(mediaId, output, "preview")
        stream(mediaId, output, DownloadReferences::previewUrl)
    }

    /**
     * Renews the download links of these library items with one lookup, as [freshReferences] does for one. An answer
     * that does not cover every item renews nothing; each download then renews its own links if they expired.
     */
    override suspend fun prepareDownloads(mediaIds: List<String>) {
        val prefix = "icloud:$accountLabel:"
        val names = mediaIds.filter { it.startsWith(prefix) }.map { it.substringAfterLast(':') }
        if (names.isEmpty()) return
        cloudKit.bind(requireSession())
        names.chunked(PREPARE_LOOKUP_LIMIT).forEach { chunk ->
            try { hydrate(chunk).photos.forEach { mapped(it) } } catch (_: IncompleteHydrate) { }
        }
    }

    override suspend fun writeMotion(mediaId: String, output: OutputStream) {
        if (SharedMediaIdentity.isShared(mediaId)) return shared.write(mediaId, output, "motion")
        stream(mediaId, output) { requireNotNull(it.motionUrl) { "Live Photo motion is unavailable" } }
    }

    override suspend fun writeOriginal(mediaId: String, output: OutputStream) {
        if (SharedMediaIdentity.isShared(mediaId)) return shared.write(mediaId, output, "original")
        stream(mediaId, output, DownloadReferences::originalUrl)
    }

    private suspend fun stream(
        mediaId: String,
        output: OutputStream,
        selectUrl: (DownloadReferences) -> String,
    ) {
        val session = requireSession()
        cloudKit.bind(session)
        require(mediaId.startsWith("icloud:$accountLabel:"))
        val references = downloads[mediaId] ?: freshReferences(mediaId)
        check(selectUrl(references).isNotBlank()) { "No poster image available" }
        try { transport.stream(selectUrl(references), output) }
        catch (expired: AppleMediaHttpException) {
            if (expired.status !in setOf(401, 403, 404, 410)) throw expired
            transport.stream(selectUrl(freshReferences(mediaId)), output)
        }
        cloudKit.persist(session, null)
    }

    /**
     * Sends a page query. For a page after the first, a request error CloudKit gives for the query itself (a 4xx other
     * than sign-in and throttling, or an error in a 200 body) means it no longer accepts the cursor, as when a
     * continuation marker expired, and the read can start over. A lost connection stays a network error.
     */
    private suspend fun sendPage(session: AppleSessionSnapshot, request: AppleHttpRequest, resumed: Boolean): AppleHttpResponse {
        val raw = cloudKit.exchange(session, request)
        CloudKitErrors.cursorRejection(raw.code, null, resumed)?.let { throw it }
        val response = cloudKit.requireSuccess(session, raw)
        response.jsonObjectOrNull()?.let { root -> CloudKitErrors.throttle(root) ?: CloudKitErrors.cursorRejection(raw.code, root, resumed) }
            ?.let { throw it }
        return response
    }

    /**
     * Looks the library assets up by name. Only NOT_FOUND or an asset that came back deleted is [LibraryLookup.gone]; any
     * other per-record error, an asset or master missing from the answer, or an asset that does not parse is neither,
     * so the read keeps the row.
     */
    override suspend fun libraryRecords(assetRecordNames: List<String>): LibraryLookup {
        val byName = database.lookup(assetRecordNames).associateBy { it.recordName() }
        val gone = assetRecordNames.filterTo(mutableSetOf()) { name -> byName[name]?.let(::certainlyGone) == true }
        val live = assetRecordNames.mapNotNull { byName[it] }.filter { it.serverErrorCode() == null && !it.isRemovedFromLibrary() }
        if (live.isEmpty()) return LibraryLookup(emptyList(), gone)
        val masters = database.lookup(live.mapNotNull { it.fieldObject("masterRef")?.recordName() })
            .filter { it.serverErrorCode() == null }
        val parsed = parser.parse(buildJsonObject { put("records", JsonArray(live + masters)) }.toString()).photos
        return LibraryLookup(parsed.map { mapped(it) }, gone)
    }

    /** NOT_FOUND, or a library asset deleted or moved to Recently Deleted. A hidden asset is still in the library. */
    private fun certainlyGone(asset: JsonObject): Boolean = when (asset.serverErrorCode()) {
        null -> asset.isRemovedFromLibrary() && !asset.isHiddenAsset()
        NOT_FOUND -> true
        else -> false
    }

    private suspend fun preparePhotos(session: AppleSessionSnapshot) {
        val webAccess = cloudKit.send(
            session,
            AppleHttpRequest(
                method = "POST",
                url = setupUrl("requestWebAccessState", session),
            ),
        ).jsonObjectOrNull()
        val protectedWebAccessDisabled = webAccess
            ?.get("isICDRSDisabled")
            ?.jsonPrimitive
            ?.contentOrNull == "true"
        if (protectedWebAccessDisabled) {
            throw AppleProtocolException(
                AppleProtocolError.WEB_ACCESS_DISABLED,
                "Access to iCloud data on the web is disabled for this account.",
            )
        }

        val indexing = cloudKit.send(
            session = session,
            request = AppleHttpRequest(
                method = "POST",
                url = database.url(session, "records/query"),
                headers = PersonalLibraryDatabase.HEADERS,
                body = buildJsonObject {
                    putJsonObject("query") { put("recordType", "CheckIndexingState") }
                    putJsonObject("zoneID") {
                        put("zoneName", PrimarySyncZone.NAME)
                        put("zoneType", PrimarySyncZone.TYPE)
                    }
                    put("resultsLimit", 1)
                }.toString(),
            ),
        )
        // Apple's indexing state is advisory. FINISHED, FAILED or no record at all read the library; so does one still
        // indexing that Alba already stores or that already answers, as Apple can start a new RUNNING job at 0% on a
        // library iCloud.com reads in full. Only a library with nothing stored and nothing to read yet waits.
        val state = LibraryIndexing.parse(indexing.jsonObjectOrNull()) ?: return
        if (state.failed) onIndexingAdvisory(state)
        if (!state.inProgress) return
        if (hasStoredLibrary("icloud:${ICloudAccountIdentity.namespace(session)}:") || libraryAnswers(session)) {
            onIndexingAdvisory(state)
            return
        }
        throw LibraryPreparingException(state.progress)
    }

    /**
     * Whether the main feed already answers: one record name from its first rank. An index error means it is not built
     * yet; any other failure is the read's to report.
     */
    private suspend fun libraryAnswers(session: AppleSessionSnapshot): Boolean {
        val response = cloudKit.exchange(session, AppleHttpRequest(
            method = "POST",
            url = database.url(session, "records/query"),
            headers = PersonalLibraryDatabase.HEADERS,
            body = buildJsonObject {
                putJsonObject("query") {
                    put("recordType", PHOTO_LIST_RECORD_TYPE)
                    putJsonArray("filterBy") {
                        add(buildJsonObject {
                            put("fieldName", "direction"); put("comparator", "EQUALS")
                            putJsonObject("fieldValue") { put("type", "STRING"); put("value", "ASCENDING") }
                        })
                        add(buildJsonObject {
                            put("fieldName", "startRank"); put("comparator", "EQUALS")
                            putJsonObject("fieldValue") { put("type", "INT64"); put("value", 0) }
                        })
                    }
                }
                put("zoneID", PrimarySyncZone.zoneId())
                putJsonArray("desiredKeys") { add(JsonPrimitive("recordName")) }
                put("resultsLimit", 1)
            }.toString(),
        ))
        val root = response.jsonObjectOrNull()
        if (response.code in HTTP_SUCCESS && root != null && !CloudKitErrors.rejectedRequest(root)) {
            return (root["records"] as? kotlinx.serialization.json.JsonArray)?.isNotEmpty() == true
        }
        if (root?.toString()?.contains(INDEX_ERROR, ignoreCase = true) == true) return false
        cloudKit.requireSuccess(session, response)
        root?.let(CloudKitErrors::requireAccepted)
        return false
    }

    private fun requireSession(): AppleSessionSnapshot = sessionProvider()
        ?: throw AppleProtocolException(
            AppleProtocolError.SESSION_EXPIRED,
            "Sign in to iCloud to load the live library.",
        )

    private fun setupUrl(path: String, session: AppleSessionSnapshot): String =
        "$SETUP_ENDPOINT/$path".toHttpUrl().newBuilder()
            .addWebClientBuild()
            .addQueryParameter("clientId", session.clientId)
            .addQueryParameter("dsid", session.dsid)
            .build()
            .toString()

    private fun photoQueryBody(
        offset: Int,
        limit: Int,
        continuationMarker: String?,
        direction: String = ASCENDING,
    ): String = buildJsonObject {
        putJsonObject("query") {
            put("recordType", PHOTO_LIST_RECORD_TYPE)
            putJsonArray("filterBy") {
                add(buildJsonObject {
                    put("fieldName", "direction")
                    put("comparator", "EQUALS")
                    putJsonObject("fieldValue") {
                        put("type", "STRING")
                        put("value", direction)
                    }
                })
                add(buildJsonObject {
                    put("fieldName", "startRank")
                    put("comparator", "EQUALS")
                    putJsonObject("fieldValue") {
                        put("type", "INT64")
                        put("value", offset)
                    }
                })
            }
        }
        putJsonObject("zoneID") {
            put("zoneName", PrimarySyncZone.NAME)
            put("zoneType", PrimarySyncZone.TYPE)
        }
        putJsonArray("desiredKeys") {
            PHOTO_DESIRED_KEYS.forEach { add(JsonPrimitive(it)) }
        }
        put("resultsLimit", limit * RECORDS_PER_PHOTO)
        continuationMarker?.let { put("continuationMarker", it) }
    }.toString()

    private fun AppleHttpResponse.jsonObjectOrNull(): JsonObject? = runCatching {
        json.parseToJsonElement(body) as? JsonObject
    }.getOrNull()

    private fun accent(mediaId: String, offset: Int): Long {
        val index = ((mediaId.hashCode().toUInt().toLong() + offset) % ACCENTS.size).toInt()
        return ACCENTS[index]
    }

    private data class DownloadReferences(
        val previewUrl: String,
        val originalUrl: String,
        val playbackUrl: String,
        val motionUrl: String?,
        val displayUrl: String,
    )

    private data class PageCursor(
        val offset: Int,
        val continuationMarker: String? = null,
        val accumulatedCount: Int = 0,
    ) {
        fun encode(): String {
            val marker = continuationMarker
                ?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray()) }
                .orEmpty()
            return "$offset:$accumulatedCount:$marker"
        }

        companion object {
            fun decode(value: String?): PageCursor {
                if (value == null) return PageCursor(0)
                val parts = value.split(':', limit = 3)
                val offset = parts.firstOrNull()?.toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid iCloud cursor")
                require(offset >= 0) { "Invalid iCloud cursor" }
                val accumulatedCount = parts.getOrNull(1)?.toIntOrNull()
                    ?: throw IllegalArgumentException("Invalid iCloud cursor")
                require(accumulatedCount >= 0) { "Invalid iCloud cursor" }
                val marker = parts.getOrNull(2)
                    ?.takeIf(String::isNotBlank)
                    ?.let { encoded ->
                        runCatching {
                            String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
                        }.getOrElse { throw IllegalArgumentException("Invalid iCloud cursor") }
                    }
                return PageCursor(offset, marker, accumulatedCount)
            }
        }
    }

    /**
     * Where a newest-first read is: [offset] is the ascending rank its next page starts from, stepping down; [top] the
     * count it started with; [floor] the oldest date read so far, which no later page may go above.
     */
    private data class NewestFirstCursor(
        val offset: Int,
        val top: Int,
        val floor: Long = Long.MAX_VALUE,
        val continuationMarker: String? = null,
        val accumulatedCount: Int = 0,
    ) {
        fun encode(): String {
            val marker = continuationMarker?.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray()) }.orEmpty()
            return "$PREFIX$offset:$accumulatedCount:$top:$floor:$marker"
        }

        companion object {
            private const val PREFIX = "n:"
            private const val PARTS = 5

            /** The cursor [value] names, or null for one of an oldest-first read. */
            fun decodeOrNull(value: String?): NewestFirstCursor? {
                if (value == null || !value.startsWith(PREFIX)) return null
                val parts = value.removePrefix(PREFIX).split(':', limit = PARTS)
                require(parts.size == PARTS) { "Invalid iCloud cursor" }
                val field = parts.iterator()
                val offset = requireNotNull(field.next().toIntOrNull()) { "Invalid iCloud cursor" }
                val accumulatedCount = requireNotNull(field.next().toIntOrNull()) { "Invalid iCloud cursor" }
                val top = requireNotNull(field.next().toIntOrNull()) { "Invalid iCloud cursor" }
                val floor = requireNotNull(field.next().toLongOrNull()) { "Invalid iCloud cursor" }
                require(offset >= 0 && accumulatedCount >= 0 && top > offset) { "Invalid iCloud cursor" }
                val marker = field.next().takeIf(String::isNotBlank)?.let { encoded ->
                    runCatching { String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8) }
                        .getOrElse { throw IllegalArgumentException("Invalid iCloud cursor") }
                }
                return NewestFirstCursor(offset, top, floor, marker, accumulatedCount)
            }
        }
    }

    private companion object {
        const val SETUP_ENDPOINT = "https://setup.icloud.com/setup/ws/1"
        const val PHOTO_LIST_RECORD_TYPE = "CPLAssetAndMasterByAssetDateWithoutHiddenOrDeleted"
        const val ASCENDING = "ASCENDING"
        const val DESCENDING = "DESCENDING"

        /** CloudKit's words for a query index it has not built yet. */
        private const val INDEX_ERROR = "No index with requested name"
        private val HTTP_SUCCESS = 200..299
        const val LIBRARY_COUNT_INDEX = "CPLAssetByAssetDateWithoutHiddenOrDeleted"
        const val NOT_FOUND = "NOT_FOUND"
        const val HIDDEN_LIST_RECORD_TYPE = "CPLAssetAndMasterHiddenByAssetDate"
        const val HIDDEN_INCOMPLETE = "Hidden was incomplete. Refresh to try again."
        const val RECORDS_PER_PHOTO = 2

        /** Assets renewed per lookup ahead of downloads; their masters take a second lookup of the same size. */
        const val PREPARE_LOOKUP_LIMIT = 100

        /** What a membership read uses of each record: the asset's name and whether it is still in the library. */
        val MEMBERSHIP_KEYS = listOf("isDeleted", "isExpunged", "isHidden")

        /** What an album's membership read uses: the asset each relation names. */
        val RELATION_KEYS = listOf("itemId")
        val PHOTO_DESIRED_KEYS = listOf(
            "resOriginalVidComplRes", "resOriginalVidComplFileType", "resOriginalVidComplFingerprint",
            "isHidden", "isDeleted", "isFavorite", "duration", "resOriginalFingerprint", "resVidMedRes", "resVidFullRes",
            "resJPEGMedFingerprint", "resJPEGLargeFingerprint", "resJPEGFullFingerprint", "resJPEGThumbFingerprint",
            "resVidMedFingerprint", "resVidFullFingerprint",
            "filenameEnc",
            "itemType",
            "resOriginalFileType",
            "resOriginalWidth",
            "resOriginalHeight",
            "resOriginalRes",
            "resJPEGMedWidth",
            "resJPEGMedHeight",
            "resJPEGMedRes",
            "resJPEGLargeWidth",
            "resJPEGLargeHeight",
            "resJPEGLargeRes",
            "resJPEGFullWidth",
            "resJPEGFullHeight",
            "resJPEGFullRes",
            "resJPEGThumbWidth",
            "resJPEGThumbHeight",
            "resJPEGThumbRes",
            "masterRef",
            "assetDate", "addedDate",
            // Descriptive fields, named as pyicloud requests them.
            "captionEnc", "extendedDescEnc", "locationEnc", "timeZoneOffset", "burstId",
        )
        val ACCENTS = longArrayOf(
            0xFFB86855L,
            0xFF496F82L,
            0xFF879B72L,
            0xFF7C668EL,
            0xFFD09A57L,
            0xFF506A65L,
        )
    }
}

/** A hidden asset that is otherwise live: [isRemovedFromLibrary] counts it as removed, but it belongs in Hidden. */
private fun JsonObject.isHiddenAsset(): Boolean = recordType() == "CPLAsset" && fieldFlag("isHidden") &&
    this["deleted"]?.jsonPrimitive?.booleanOrNull != true && !fieldFlag("isDeleted") && !fieldFlag("isExpunged")

/** An asset in Recently Deleted: deleted, but neither expunged nor a tombstone, so it can still be restored. */
private fun JsonObject.isTrashedAsset(): Boolean = recordType() == "CPLAsset" && fieldFlag("isDeleted") &&
    this["deleted"]?.jsonPrimitive?.booleanOrNull != true && !fieldFlag("isExpunged")
