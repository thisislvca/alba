package me.lvca.alba.protocol.photos

import kotlinx.serialization.json.*
import me.lvca.alba.engine.model.*
import me.lvca.alba.engine.source.*
import me.lvca.alba.protocol.account.AppleSessionSnapshot
import me.lvca.alba.protocol.auth.AppleProtocolError
import me.lvca.alba.protocol.auth.AppleProtocolException
import me.lvca.alba.protocol.auth.AppleSharedAlbumsThrottledException
import me.lvca.alba.protocol.network.*
import me.lvca.alba.protocol.photos.SharedAlbumJournal.Companion.data
import me.lvca.alba.protocol.text
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

/**
 * Shared albums of both generations behind one [SharedAlbumOperations]. Every operation runs alone
 * on the signed-in session and is checked against it after each network call.
 */
internal class SharedAlbumsCatalog(
    private val transport: AppleHttpTransport,
    client: CloudKitClient,
    session: () -> AppleSessionSnapshot,
    private val account: () -> String,
    private val authorized: () -> Boolean,
    journal: UploadJournal?,
) : SharedAlbumOperations {
    /** The photos of the last snapshot, with their signed download URLs, by shared photo ID. */
    private val photos = ConcurrentHashMap<String, CloudPhotoAsset>()

    /** The albums of the last discovery by ID, so a photo whose download URL expired is read again without listing every album. */
    private val albums = ConcurrentHashMap<String, SharedAlbumRecord>()
    private val ids = SharedAlbumIds(account)
    private val journal = SharedAlbumJournal(journal, account)
    private val connection: SharedAlbumSession = SharedAlbumSession(client, session, authorized) {
        photos.clear(); albums.clear(); legacy.forgetAccount()
    }
    private val legacy: LegacySharedAlbums = LegacySharedAlbums(connection, ids)
    private val modern = ModernSharedAlbums(connection, ids, transport)
    private val discussions = SharedAlbumDiscussions(::backend)
    private val transfers = SharedAlbumTransfers(transport, client, connection, ids, this.journal, account, authorized,
        ::discover, ::fresh, legacy, modern)
    private val invitations = SharedAlbumInvitations(connection, ids, this.journal, authorized, ::discover, legacy)
    private val actions = SharedAlbumActions(ids, this.journal, account, authorized, ::discover, ::backend, modern, discussions, transfers)

    private fun backend(album: SharedAlbumRecord): SharedAlbumBackend = if (album.isLegacy) legacy else modern

    private suspend fun discover(): List<SharedAlbumRecord> {
        val older = legacy.discover()
        val current = modern.discover()
        // A legacy album Apple migrated is listed by both services; show it once, from its CloudKit zone, as Photos does.
        val migrated = current.mapTo(mutableSetOf()) { it.zone }
        val result = older.filterNot { it.migratedZone != null && it.migratedZone in migrated } + current
        check(result.size <= 10000) { "Too many shared albums." }
        return result.distinctBy { it.collection.id }.also { found ->
            albums.keys.retainAll(found.mapTo(mutableSetOf()) { it.collection.id })
            found.forEach { albums[it.collection.id] = it }
        }
    }

    private suspend fun fresh(id: String): SharedAlbumRecord {
        ids.requireOwnAlbum(id)
        return discover().firstOrNull { it.collection.id == id } ?: error("Shared album is no longer available.")
    }

    /**
     * The shared albums that changed since [since], a token an earlier read returned, read whole; every album when it is
     * null or no longer usable. Newer albums are found changed through each database's zone changes, shared streams
     * through their album tag. The albums left [SharedCatalogSnapshot.unchanged] are not read, and the caller keeps what
     * it stored for them.
     */
    suspend fun changes(since: String?): SharedCatalogSnapshot = connection.exclusive {
        val current = connection.bound()
        val previous = since?.let(SharedChangeToken::decode)
        // A token iCloud no longer takes reads every album again.
        val incremental = previous?.let { modernChanges(it) }
        val modernRead = incremental ?: requireNotNull(modernChanges(null))
        val tags = if (incremental != null) previous.legacy else emptyMap<String, String>()
        val modernZones = modernRead.known.values.toSet()
        // A legacy album Apple migrated is listed by both services; show it once, from its CloudKit zone, as Photos does.
        val older = legacy.discover().filterNot { it.migratedZone != null && it.migratedZone in modernZones }
        check(modernRead.known.size + older.size <= 10000) { "Too many shared albums." }
        val unchangedLegacy = older.filter { it.ctag != null && tags[it.collection.id] == it.ctag }.mapTo(HashSet()) { it.collection.id }
        val changedIds = modernRead.changed.mapTo(HashSet()) { it.collection.id }
        val unchanged = modernRead.known.keys.filterTo(HashSet()) { it !in changedIds } + unchangedLegacy

        val records = mutableListOf<RemoteMediaRecord>()
        val members = mutableMapOf<String, Set<String>>()
        val loaded = mutableMapOf<String, CloudPhotoAsset>()
        for (album in older.filter { it.collection.id !in unchangedLegacy } + modernRead.changed) {
            val items = backend(album).readAlbum(album)
            val mapped = items.map { photo ->
                val id = ids.photo(album, photo.assetRecordName)
                loaded[id] = photo
                photo.toRemoteMediaRecord(id, SHARED_ACCENT_START, SHARED_ACCENT_END,
                    resourceFingerprint = photo.resourceFingerprint.ifBlank { "${album.ctag}:${photo.masterRecordName}" })
            }
            records += mapped
            check(records.size <= 100000) { "Shared library is too large for a single snapshot." }
            members[album.collection.id] = mapped.map { it.id }.toSet()
        }
        connection.checkSession(current)

        val present = modernRead.known.keys + older.map { it.collection.id }
        albums.keys.retainAll(present)
        (older + modernRead.changed).forEach { albums[it.collection.id] = it }
        // Photos of albums read again, or gone, are replaced; those of unchanged albums keep their download URLs.
        photos.keys.removeAll { ids.albumOfPhoto(it).let { album -> album !in present || album in members } }
        photos.putAll(loaded)
        val token = modernRead.tokens?.let { databases ->
            SharedChangeToken(databases, modernRead.known, older.mapNotNull { album -> album.ctag?.let { album.collection.id to it } }.toMap())
        }
        SharedCatalogSnapshot(records, CollectionSnapshot((older + modernRead.changed).map { it.collection }, members),
            unchanged, token?.encode().orEmpty())
    }

    /**
     * The newer albums: every one read whole when [previous] is null, otherwise those whose zones changed since its
     * tokens. Null when iCloud refuses those tokens.
     */
    private suspend fun modernChanges(previous: SharedChangeToken?): ModernChanges? {
        // Without CloudKit there are no newer albums to ask about.
        if (connection.bound().webservices["ckdatabasews"] == null) return ModernChanges(emptyMap(), emptyList(), emptyMap())
        val known = previous?.modern.orEmpty().toMutableMap()
        val changed = mutableListOf<SharedAlbumRecord>()
        val tokens = mutableMapOf<String, String>()
        var complete = true
        for (scope in ModernSharedAlbums.SCOPES) {
            val zones = if (previous == null) modern.zoneChanges(scope, null)
                else zoneChangesAfter(scope, previous.databases[scope] ?: return null) ?: return null
            zones.deleted.forEach { known.remove(it) }
            for (zone in zones.changed) {
                val id = modern.albumId(scope, zone)
                known.remove(id)
                modern.album(scope, zone)?.let { changed += it; known[id] = it.zone }
            }
            val next = zones.syncToken
            if (next == null) complete = false else tokens[scope] = next
        }
        return ModernChanges(known, changed, tokens.takeIf { complete })
    }

    /** The zones in [scope] that changed after [token], or null when iCloud refuses the token. */
    private suspend fun zoneChangesAfter(scope: String, token: String): ModernSharedAlbums.ZoneChanges? {
        val read = runCatching { modern.zoneChanges(scope, token) }
        val error = read.exceptionOrNull() ?: return read.getOrThrow()
        if (error is CancellationException || !refusesToken(error)) throw error
        return null
    }

    /**
     * Whether [error] says iCloud would not read changes after a token. A signed-out session, a busy iCloud or no network
     * is no refused token: the read fails as a whole read would.
     */
    private fun refusesToken(error: Throwable) = when (error) {
        is java.io.IOException, is AppleSharedAlbumsThrottledException -> false
        is AppleProtocolException -> error.error != AppleProtocolError.SESSION_EXPIRED
        else -> error is IllegalStateException
    }

    /**
     * Every newer album by ID, with its zone name; those of them read again; and each database's token, null when one
     * gave none.
     */
    private class ModernChanges(val known: Map<String, String>, val changed: List<SharedAlbumRecord>, val tokens: Map<String, String>?)

    /**
     * The photo [mediaId]: the cached one, unless it is [stale], whose download URL Apple refused, or there is none, when
     * its album is read again. A cached photo needs no lock, so thumbnails never wait behind a refresh of every album. When
     * several thumbnails find their URLs expired together, the first read renews the whole album and the others reuse it.
     */
    private suspend fun reference(mediaId: String, stale: CloudPhotoAsset? = null): CloudPhotoAsset {
        connection.bound()
        val id = ids.albumOfPhoto(mediaId)
        photos[mediaId]?.takeIf { it != stale }?.let { return it }
        return connection.exclusive {
            photos[mediaId]?.takeIf { it != stale }?.let { return@exclusive it }
            val known = albums[id]
            val (album, items) = try {
                val album = known ?: rediscover(id)
                album to backend(album).readAlbum(album)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The album may have changed since it was listed; list it again once before giving up.
                if (known == null) throw e
                val album = rediscover(id)
                album to backend(album).readAlbum(album)
            }
            photos.keys.removeAll { it.startsWith("$id:") }
            items.forEach { photos[ids.photo(album, it.assetRecordName)] = it }
            requireNotNull(photos[mediaId]) { "This shared photo is no longer available." }
        }
    }

    private suspend fun rediscover(id: String): SharedAlbumRecord = discover().firstOrNull { it.collection.id == id }
        ?: error("Access to this shared album is no longer available. Refresh the library.")

    suspend fun write(mediaId: String, output: OutputStream, kind: String) {
        fun url(photo: CloudPhotoAsset): String = when (kind) {
            "preview" -> photo.previewDownloadUrl
            "display" -> photo.displayDownloadUrl
            "motion" -> requireNotNull(photo.motionDownloadUrl)
            else -> photo.originalDownloadUrl
        }.also { check(it.isNotBlank()) { "No preview is available for this shared item." } }
        val current = connection.bound()
        val ref = reference(mediaId)
        try { transport.stream(url(ref), output) }
        catch (e: AppleMediaHttpException) {
            if (e.status !in EXPIRED_URL_STATUSES) throw e
            transport.stream(url(reference(mediaId, stale = ref)), output)
        }
        connection.checkSession(current)
    }

    suspend fun playback(mediaId: String, position: Long, length: Long): MediaRead {
        val current = connection.bound()
        var ref = reference(mediaId)
        val result = try { transport.openRange(ref.playbackUrl, position, length) }
        catch (e: AppleMediaHttpException) {
            if (e.status !in EXPIRED_URL_STATUSES) throw e
            ref = reference(mediaId, stale = ref)
            transport.openRange(ref.playbackUrl, position, length)
        }
        try { connection.checkSession(current) } catch (e: Exception) { result.close(); throw e }
        return result
    }

    /** A pending creation is recovered by account and name even after force-stop loses UI saved state. */
    suspend fun create(name: String, operationId: String, generation: SharedAlbumGeneration): GalleryCollection = connection.exclusive {
        require(name.isNotBlank() && name.length <= 255)
        UUID.fromString(operationId)
        check(authorized()) { "Sign in before creating a shared album." }
        val backend = if (generation == SharedAlbumGeneration.LEGACY) legacy else modern
        val key = SharedAlbumJournal.key("shared-create", "${account()}|$generation|$name")
        val old = journal.load(key)
        var data = old?.data()
        if (data == null || (old?.phase == "DONE" && data.text("operationId") != operationId)) {
            data = buildJsonObject { put("operationId", operationId); put("zoneName", backend.newZoneName()) }
            journal.save(key, "READY", data)
        }
        val pending = data
        val zoneName = requireNotNull(pending.text("zoneName"))
        val created = backend.create(name, zoneName, { phase -> journal.save(key, phase, pending) }, ::discover)
        journal.save(key, "DONE", pending)
        created.collection
    }

    suspend fun contribute(id: String, mediaIds: List<String>, operationId: String, caption: String = ""): Boolean = connection.exclusive {
        transfers.contribute(id, mediaIds, operationId, caption)
    }

    suspend fun saveLegacySharedPhoto(mediaId: String, fileName: String, source: OneShotUploadSource) = connection.exclusive {
        transfers.saveLegacyPhoto(mediaId, fileName, source)
    }

    /** Legacy shared streams have no caption on upload, so [caption] applies to modern albums only. */
    suspend fun upload(id: String, fileName: String, source: OneShotUploadSource, operationId: String, caption: String = ""): Boolean =
        connection.exclusive {
            if (ids.isLegacyAlbum(id)) {
                transfers.uploadToLegacy(id, fileName, source, operationId)
                caption.isBlank()
            } else transfers.uploadToModern(id, fileName, source, caption)
        }

    override suspend fun pendingSharedInvitations(): List<SharedInvitation> = connection.exclusive { invitations.pending() }

    override suspend fun resolveSharedInvitation(url: String): SharedInvitation = connection.exclusive { invitations.resolve(url) }

    override suspend fun respondSharedInvitation(id: String, accept: Boolean, operationId: String) = connection.exclusive {
        invitations.respond(id, accept, operationId)
    }

    override suspend fun sharedManagement(id: String): SharedAlbumManagement = connection.exclusive {
        val album = fresh(id)
        backend(album).management(album)
    }

    override suspend fun sharedActivity(id: String, rank: Int): SharedActivityPage = connection.exclusive {
        val album = fresh(id)
        require(!album.isLegacy); require(rank in 0..100000)
        modern.activity(album, rank)
    }

    override suspend fun sharedPostPhotos(id: String): List<String> = connection.exclusive {
        val album = fresh(ids.albumOfPost(id))
        val post = ids.postRecordName(album, id)
        modern.requirePost(album, post)
        modern.postPhotos(album, post, ModernSharedAlbums.MAX_POST_PHOTOS).photoIds
    }

    /** The album is discovered once for the whole batch, rather than once per post. Each post reads at most one page. */
    override suspend fun sharedPostPreviews(ids: List<String>): Map<String, SharedPostPreview> = connection.exclusive {
        require(ids.size in 1..SHARED_POST_PREVIEW_BATCH)
        val albumId = this.ids.albumOfPost(ids.first())
        require(ids.all { this.ids.albumOfPost(it) == albumId }) { "Post previews are read one album at a time." }
        val album = fresh(albumId)
        require(!album.isLegacy)
        ids.distinct().associateWith { id ->
            val post = this.ids.postRecordName(album, id)
            // One small read per post: the photos shown and a few more to count, never the whole post.
            val photos = modern.postPhotos(album, post, ModernSharedAlbums.PREVIEW_COUNT_PROBE)
            SharedPostPreview(photos.photoIds.take(SHARED_POST_PREVIEW_PHOTOS), photos.photoIds.size, photos.complete, modern.reactionCount(album, post))
        }
    }

    override suspend fun sharedPostDiscussion(id: String): SharedDiscussion = connection.exclusive {
        val album = fresh(ids.albumOfPost(id))
        val post = ids.postRecordName(album, id)
        modern.requirePost(album, post)
        discussions.discussion(album, post, post = true)
    }

    override suspend fun sharedDiscussion(mediaId: String): SharedDiscussion = connection.exclusive {
        val album = fresh(ids.albumOfPhoto(mediaId))
        discussions.discussion(album, ids.recordName(album, mediaId))
    }

    override suspend fun changeSharedAlbum(id: String, command: SharedCommand, operationId: String) = connection.exclusive {
        actions.change(id, command, operationId)
    }

    private companion object {
        const val SHARED_ACCENT_START = 0xff294e63
        const val SHARED_ACCENT_END = 0xff497187

        /** Statuses of a signed download URL that expired; the photo is read again for a fresh one. */
        val EXPIRED_URL_STATUSES = setOf(401, 403, 404, 410)
    }
}
