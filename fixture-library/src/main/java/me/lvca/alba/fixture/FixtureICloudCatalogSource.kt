package me.lvca.alba.fixture

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.lvca.alba.engine.model.*
import me.lvca.alba.engine.source.CloudCatalogPage
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.RemoteMediaRecord
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The fixture account's iCloud library: bundled photos and a video ([FixtureMedia]), albums, shared albums with sample
 * people and invitations, Recently Deleted and Hidden. Edits change it for the life of the instance; nothing reaches
 * Apple. Shared uploads and copies are real bytes kept in [uploadDirectory].
 *
 * [generatedItems] adds that many older photos for measuring a large library (the benchmark build's first sync, or a
 * JVM measurement): deterministic, about one every three hours going back from the oldest sample, each showing one of
 * the bundled photos, so no new assets are needed. They are in no album.
 *
 * Like iCloud's main feed, [fetchPage] reads the library oldest first; [fetchNewestFirstPage] reads it newest first.
 */
class FixtureICloudCatalogSource(
    private val includeSharedAlbums: Boolean = false,
    private val openPhoto: (Int) -> java.io.InputStream = FixtureMedia::photo,
    private val openVideo: () -> java.io.InputStream = FixtureMedia::video,
    private val uploadDirectory: File? = null,
    generatedItems: Int = 0,
) : CloudCatalogSource {
    override val accountLabel: String = "demo-library"

    private val baseFixtures = fixtureRecords()
    private val fixtures = baseFixtures + generatedRecords(generatedItems)
    private val recordsById = fixtures.associateBy(FixtureRecord::recordId).toMutableMap()
    private val extraRecords = java.util.concurrent.ConcurrentHashMap<String, RemoteMediaRecord>()
    private val imported = java.util.concurrent.ConcurrentHashMap<String, FixtureImportedMedia>()
    private val importLock = Mutex()
    private val hidden = mutableSetOf(HIDDEN_SAMPLE)
    private fun personalRecords() = fixtures.map { it.remote.let { record -> if (record.id in hidden) record.copy(isHidden = true) else record } } +
        extraRecords.values.filter { it.id.startsWith("fixture:") }
    private fun record(id: String) = extraRecords[id] ?: requireFixture(id).toRemoteRecord().copy(id = id)
    private fun sharedIds(id: String) = (sharedFixtures.keys + extraRecords.keys).filter { it.startsWith("$id:") }
    private fun copyMedia(from: String, to: String) {
        extraRecords[to] = record(from).copy(id = to, addedAtEpochMillis = System.currentTimeMillis())
        imported[from]?.let { imported[to] = it } ?: run { recordsById[to] = requireFixture(from) }
    }
    private val sharedAlbums = mutableListOf(
        me.lvca.alba.engine.model.GalleryCollection("shared:demo-library:legacy:owner:one", "Family archive", position = 0,
            shared = me.lvca.alba.engine.model.SharedAlbumInfo(me.lvca.alba.engine.model.SharedAlbumGeneration.LEGACY, me.lvca.alba.engine.model.SharedAlbumRole.VIEWER)),
        me.lvca.alba.engine.model.GalleryCollection("shared:demo-library:private:owner:two", "Family moments", position = 1,
            shared = me.lvca.alba.engine.model.SharedAlbumInfo(me.lvca.alba.engine.model.SharedAlbumGeneration.MODERN, me.lvca.alba.engine.model.SharedAlbumRole.OWNER, participantCount = 1)),
    ).apply {
        listOf("Weekends away", "Good company", "Little moments", "Around town", "Sunday mornings", "Our favorites")
            .forEachIndexed { index, name ->
                add(me.lvca.alba.engine.model.GalleryCollection("shared:demo-library:private:owner:album-${index + 3}", name, position = (index + 2).toLong(),
                    shared = me.lvca.alba.engine.model.SharedAlbumInfo(me.lvca.alba.engine.model.SharedAlbumGeneration.MODERN, me.lvca.alba.engine.model.SharedAlbumRole.OWNER, participantCount = 1)))
            }
    }

    // Reuse the compact bundled media while keeping stable, album-scoped identities.
    private val sharedFixtures = mutableMapOf<String, FixtureRecord>().apply {
        val photosByAlbum = listOf(
            listOf(11, 12, 13, 14), listOf(19, 7, 11, 14, 18),
            listOf(5, 8, 10, 15, 18), listOf(6, 7, 11, 12, 14, 3, 4, 5, 8, 10),
            listOf(7, 11, 12, 13, 14), listOf(8, 12, 15, 17, 18),
            listOf(9, 10, 11, 12, 14), listOf(10, 11, 13, 14, 16, 18),
        )
        sharedAlbums.forEachIndexed { albumIndex, album ->
            photosByAlbum[albumIndex].forEach { photoIndex ->
                val suffix = when {
                    albumIndex == 0 && photoIndex == 11 -> "photo"
                    albumIndex == 1 && photoIndex == 19 -> "video"
                    else -> "photo-$photoIndex"
                }
                put("${album.id}:$suffix", fixtures.first { it.index == photoIndex })
            }
        }
    }
    private val discussions = mutableMapOf<String, MutableList<me.lvca.alba.engine.model.SharedComment>>()
    private val management = mutableMapOf<String, me.lvca.alba.engine.model.SharedAlbumManagement>()
    private val sharedDone = mutableSetOf<String>()
    override suspend fun sharedActivity(id: String, rank: Int): me.lvca.alba.engine.model.SharedActivityPage {
        val album = sharedAlbums.first { it.id == id }; require(album.shared?.generation == me.lvca.alba.engine.model.SharedAlbumGeneration.MODERN)
        return me.lvca.alba.engine.model.SharedActivityPage(if (rank == 0) listOf(me.lvca.alba.engine.model.SharedPost("post:$id:demo-post", "Demo owner", true, 1790205441000, album.name)) else emptyList(), null)
    }
    override suspend fun sharedPostPhotos(id: String): List<String> = sharedIds(id.removePrefix("post:").substringBeforeLast(':')).take(4)
    override suspend fun sharedPostDiscussion(id: String): me.lvca.alba.engine.model.SharedDiscussion {
        val album = sharedAlbums.first { it.id == id.removePrefix("post:").substringBeforeLast(':') }
        return me.lvca.alba.engine.model.SharedDiscussion(discussions[id].orEmpty().toList(), album.shared!!.canComment, album.shared!!.generation)
    }
    override suspend fun sharedManagement(id: String): me.lvca.alba.engine.model.SharedAlbumManagement {
        val album = sharedAlbums.first { it.id == id }
        return (management[id] ?: me.lvca.alba.engine.model.SharedAlbumManagement(album,
            listOf(me.lvca.alba.engine.model.SharedParticipant("demo-owner", "Demo owner", me.lvca.alba.engine.model.SharedAlbumRole.OWNER, isCurrentUser = album.shared?.canManage == true)), allowContributions = true,
            requests = if (id.endsWith(":two")) listOf(SharedAccessRequest("sample-alex", "Alex (sample)"), SharedAccessRequest("sample-sam", "Sam (sample)")) else emptyList(),
            blocked = if (id.endsWith(":two")) listOf(SharedAccessRequest("sample-jamie", "Jamie (sample)")) else emptyList())).copy(album = album)
    }
    override suspend fun sharedDiscussion(mediaId: String): me.lvca.alba.engine.model.SharedDiscussion {
        require(mediaId in sharedIds(mediaId.substringBeforeLast(':')))
        val info = requireNotNull(sharedAlbums.first { it.id == mediaId.substringBeforeLast(':') }.shared)
        return me.lvca.alba.engine.model.SharedDiscussion(discussions[mediaId].orEmpty().toList(), info.canComment, info.generation, canRemovePhoto = info.canManage)
    }
    override suspend fun changeSharedAlbum(id: String, command: me.lvca.alba.engine.model.SharedCommand, operationId: String) {
        if (operationId in sharedDone) return
        val state = sharedManagement(id); val info = requireNotNull(state.album.shared)
        val comments = discussions.getOrPut(command.subject) { mutableListOf() }
        when(command.action) {
            me.lvca.alba.engine.model.SharedAction.POST_COMMENT, me.lvca.alba.engine.model.SharedAction.POST_REACTION, me.lvca.alba.engine.model.SharedAction.COMMENT, me.lvca.alba.engine.model.SharedAction.REACTION -> {
                require(info.canComment && command.subject.removePrefix("post:").substringBeforeLast(':') == id)
                val reaction = command.action in setOf(me.lvca.alba.engine.model.SharedAction.REACTION, me.lvca.alba.engine.model.SharedAction.POST_REACTION)
                if (reaction) comments.removeAll { it.isMine && it.reaction }
                if (command.value.isNotBlank()) comments += me.lvca.alba.engine.model.SharedComment(operationId, "You", command.value, System.currentTimeMillis(), true, true, reaction)
            }
            me.lvca.alba.engine.model.SharedAction.POST_DELETE_COMMENT, me.lvca.alba.engine.model.SharedAction.DELETE_COMMENT -> { require(comments.any { it.id == command.value && it.canDelete }); comments.removeAll { it.id == command.value } }
            me.lvca.alba.engine.model.SharedAction.REMOVE_MEDIA -> { require(info.canManage); require(command.subject in sharedIds(id)); sharedFixtures.remove(command.subject); extraRecords.remove(command.subject); discussions.remove(command.subject) }
            me.lvca.alba.engine.model.SharedAction.SAVE_TO_LIBRARY -> { require(command.subject in sharedIds(id)); copyMedia(command.subject, "fixture:saved:$operationId") }
            me.lvca.alba.engine.model.SharedAction.LEAVE -> { require(info.role != me.lvca.alba.engine.model.SharedAlbumRole.OWNER); sharedAlbums.removeAll { it.id == id }; sharedFixtures.keys.removeAll { it.startsWith("$id:") }; extraRecords.keys.removeAll { it.startsWith("$id:") } }
            else -> {
                require(info.canManage)
                when(command.action) {
                    me.lvca.alba.engine.model.SharedAction.CREATE_INVITE_LINK -> management[id] = state.copy(invitationLinks = state.invitationLinks + "https://example.invalid/alba-demo-invitation/$operationId")
                    me.lvca.alba.engine.model.SharedAction.REVOKE_INVITE_LINKS -> management[id] = state.copy(invitationLinks = emptyList())
                    me.lvca.alba.engine.model.SharedAction.UNBLOCK -> management[id] = state.copy(blocked = state.blocked.filterNot { it.id == command.subject })
                    SharedAction.APPROVE_REQUEST -> {
                        val person = state.requests.first { it.id == command.subject }
                        management[id] = state.copy(requests = state.requests - person,
                            participants = state.participants + SharedParticipant(person.id, person.name, SharedAlbumRole.CONTRIBUTOR))
                    }
                    me.lvca.alba.engine.model.SharedAction.DENY_REQUEST -> {
                        val person = state.requests.first { it.id == command.subject }
                        management[id] = state.copy(requests = state.requests - person, blocked = state.blocked + person)
                    }
                    SharedAction.BLOCK -> {
                        val person = state.participants.first { it.id == command.subject && it.role != SharedAlbumRole.OWNER }
                        management[id] = state.copy(participants = state.participants - person,
                            blocked = state.blocked + SharedAccessRequest(person.id, person.name))
                    }
                    me.lvca.alba.engine.model.SharedAction.RENAME -> sharedAlbums[sharedAlbums.indexOfFirst { it.id == id }] = state.album.copy(name = command.value)
                    me.lvca.alba.engine.model.SharedAction.INVITE -> management[id] = state.copy(participants = state.participants + me.lvca.alba.engine.model.SharedParticipant(operationId, command.value, me.lvca.alba.engine.model.SharedAlbumRole.CONTRIBUTOR, pending = true))
                    me.lvca.alba.engine.model.SharedAction.REMOVE_PARTICIPANT -> management[id] = state.copy(participants = state.participants.filter { it.id != command.subject })
                    me.lvca.alba.engine.model.SharedAction.ROLE -> management[id] = state.copy(participants = state.participants.map { if (it.id != command.subject) it else it.copy(role = when(command.value) { "manager" -> me.lvca.alba.engine.model.SharedAlbumRole.MANAGER; "commenter" -> me.lvca.alba.engine.model.SharedAlbumRole.COMMENTER; else -> me.lvca.alba.engine.model.SharedAlbumRole.CONTRIBUTOR }) })
                    me.lvca.alba.engine.model.SharedAction.PUBLIC_ACCESS -> management[id] = state.copy(publicAccess = command.enabled, publicUrl = if (command.enabled) "https://example.invalid/alba-demo/$id" else null)
                    me.lvca.alba.engine.model.SharedAction.CONTRIBUTIONS -> management[id] = state.copy(allowContributions = command.enabled)
                    me.lvca.alba.engine.model.SharedAction.ACCESS_REQUESTS -> management[id] = state.copy(allowAccessRequests = command.enabled)
                    me.lvca.alba.engine.model.SharedAction.TEMPORARY -> management[id] = state.copy(temporary = command.enabled)
                    me.lvca.alba.engine.model.SharedAction.DELETE_ALBUM -> { sharedAlbums.removeAll { it.id == id }; sharedFixtures.keys.removeAll { it.startsWith("$id:") }; extraRecords.keys.removeAll { it.startsWith("$id:") } }
                    me.lvca.alba.engine.model.SharedAction.COVER -> {
                        require(command.subject in sharedIds(id))
                        sharedAlbums[sharedAlbums.indexOfFirst { it.id == id }] = state.album.copy(coverMediaId = command.subject)
                    }
                    else -> error("Unsupported fixture action")
                }
            }
        }
        sharedDone += operationId
    }

    override suspend fun sharedAlbums(): me.lvca.alba.engine.source.SharedCatalogSnapshot {
        val shown = if (includeSharedAlbums) sharedAlbums.toList() else emptyList()
        return me.lvca.alba.engine.source.SharedCatalogSnapshot(shown.flatMap { sharedIds(it.id) }.distinct().map(::record),
            me.lvca.alba.engine.source.CollectionSnapshot(shown, shown.associate { it.id to sharedIds(it.id).toSet() }))
    }

    private val invitations = mutableListOf(
        SharedInvitation("demo-invite-modern", "Sample weekend together", SharedAlbumGeneration.MODERN, true),
        SharedInvitation("demo-invite-legacy", "Sample family trip", SharedAlbumGeneration.LEGACY, true),
    )
    override suspend fun pendingSharedInvitations() = if (includeSharedAlbums) invitations.toList() else emptyList()
    override suspend fun resolveSharedInvitation(url: String): SharedInvitation = invitations.firstOrNull {
        url == "https://example.invalid/alba-demo/invitation/${it.id}"
    } ?: error("Use one of the fixture library's sample invitations")
    override suspend fun respondSharedInvitation(id: String, accept: Boolean, operationId: String) {
        if (operationId in sharedDone) return
        val invitation = invitations.first { it.id == id }
        if (accept) {
            val album = GalleryCollection("shared:demo-library:invited:$id", invitation.name,
                shared = SharedAlbumInfo(invitation.generation, SharedAlbumRole.CONTRIBUTOR, "Sample friend", 2))
            sharedAlbums += album
            listOf(1, 2, 3).forEach { index -> sharedFixtures["${album.id}:photo-$index"] = fixtures.first { it.index == index } }
        }
        invitations.remove(invitation)
        sharedDone += operationId
    }

    /** Copies are session-local and cannot create upload verification or reclaim eligibility. */
    override suspend fun saveLegacySharedPhoto(mediaId: String, fileName: String, source: OneShotUploadSource) {
        require(mediaId in sharedIds(mediaId.substringBeforeLast(':')))
        importMedia(fileName, source.openOnce(), "fixture:saved:${java.util.UUID.randomUUID()}", source.byteCount, source.sha256Hex)
    }
    suspend fun importMedia(fileName: String, input: InputStream, id: String = "fixture:upload:${java.util.UUID.randomUUID()}",
        expectedBytes: Long? = null, expectedHash: String? = null): String = input.use { stream ->
        importLock.withLock {
            val media = FixtureImportedMedia.copy(requireNotNull(uploadDirectory), fileName, stream, expectedBytes, expectedHash)
            imported[id] = media
            extraRecords[id] = media.record(id)
            id
        }
    }

    override suspend fun createSharedAlbum(name: String, operationId: String, generation: me.lvca.alba.engine.model.SharedAlbumGeneration): me.lvca.alba.engine.model.GalleryCollection {
        val id = "shared:demo-library:${generation.name}:owner:$operationId"
        return sharedAlbums.firstOrNull { it.id == id } ?: me.lvca.alba.engine.model.GalleryCollection(id, name,
            shared = me.lvca.alba.engine.model.SharedAlbumInfo(generation, me.lvca.alba.engine.model.SharedAlbumRole.OWNER, participantCount = 1,
                createdAt = System.currentTimeMillis()))
            .also { sharedAlbums += it }
    }
    override suspend fun uploadSharedPhoto(albumId: String, fileName: String, source: me.lvca.alba.engine.model.OneShotUploadSource, operationId: String, caption: String): Boolean {
        require(sharedAlbums.first { it.id == albumId }.shared?.canContribute == true)
        val id = "$albumId:$operationId-${source.sha256Hex}"
        if (!extraRecords.containsKey(id)) importMedia(fileName, source.openOnce(), id, source.byteCount, source.sha256Hex)
        return true
    }
    override suspend fun contributeToSharedAlbum(id: String, mediaIds: List<String>, operationId: String, caption: String): Boolean {
        require(sharedAlbums.first { it.id == id }.shared?.canContribute == true)
        mediaIds.forEach { media -> copyMedia(media, "$id:$operationId-${media.hashCode()}") }
        return true
    }

    /** Recently Deleted: each item and when it is deleted for good, 30 days after it was deleted, as in iCloud. */
    private val expunges = mutableMapOf<String, Long>()
    private val trashed: Set<String> get() = expunges.keys

    /** Every library item the fixture has listed, so a change page can report the ones that left. */
    private val listed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    override suspend fun captureSyncToken() = CHANGE_TOKEN
    override suspend fun changes(token: String, known: me.lvca.alba.engine.source.KnownCloudRecords): me.lvca.alba.engine.source.CloudChanges {
        if (token != CHANGE_TOKEN) throw me.lvca.alba.engine.source.CatalogResetRequired()
        // The fixture lists every item on each change page, and reports as deleted what it listed before and no longer has.
        val current = personalRecords().filterNot { it.id in trashed }
        val left = listed - current.map { it.id }.toSet()
        listed += current.map { it.id }
        return me.lvca.alba.engine.source.CloudChanges(current, trashed + left, CHANGE_TOKEN, false)
    }
    override suspend fun libraryItemCount() = personalRecords().count { !it.isHidden }
    private val albums = mutableListOf(
        me.lvca.alba.engine.model.GalleryCollection("demo:journeys", "Journeys", isFolder = true),
        me.lvca.alba.engine.model.GalleryCollection("demo:coast", "By the sea", "demo:journeys"),
        me.lvca.alba.engine.model.GalleryCollection("demo:days", "Everyday", position = 1))
    private val members = mutableMapOf(
        "demo:coast" to baseFixtures.filter { it.scene == Scene.COAST }.map { it.recordId }.toSet(),
        "demo:days" to baseFixtures.filter { it.scene != Scene.COAST }.map { it.recordId }.toSet(),
        me.lvca.alba.engine.model.GalleryQuery.FAVORITES to baseFixtures.filter { it.index % 3 == 1 }.map { it.recordId }.toSet())
    override suspend fun collections(): me.lvca.alba.engine.source.CollectionSnapshot {
        val smart = me.lvca.alba.engine.model.SmartCollection.entries
        val smartMembers = smart.associate { collection -> collection.id to fixtures.filter {
            when (collection) {
                me.lvca.alba.engine.model.SmartCollection.VIDEOS -> it.index == 19
                me.lvca.alba.engine.model.SmartCollection.LIVE_PHOTOS -> it.index == 20
                me.lvca.alba.engine.model.SmartCollection.SCREENSHOTS -> it.index == 4
                me.lvca.alba.engine.model.SmartCollection.PANORAMAS -> it.index == 10
                me.lvca.alba.engine.model.SmartCollection.BURSTS -> it.index == 6
                me.lvca.alba.engine.model.SmartCollection.PORTRAIT, me.lvca.alba.engine.model.SmartCollection.SLO_MO,
                me.lvca.alba.engine.model.SmartCollection.TIME_LAPSE, me.lvca.alba.engine.model.SmartCollection.ANIMATED -> false
            }
        }.map { it.recordId }.toSet() + extraRecords.values.filter { record ->
            record.id.startsWith("fixture:") && when (collection) {
                SmartCollection.VIDEOS -> record.kind == MediaKind.VIDEO
                SmartCollection.LIVE_PHOTOS -> record.kind == MediaKind.LIVE_PHOTO
                else -> false
            }
        }.map { it.id } }
        return me.lvca.alba.engine.source.CollectionSnapshot(albums.toList() + smart.map { me.lvca.alba.engine.model.GalleryCollection(it.id, it.title) },
            members.toMap() + smartMembers)
    }
    override suspend fun setFavorite(mediaId: String, favorite: Boolean) {
        record(mediaId)
        val id = me.lvca.alba.engine.model.GalleryQuery.FAVORITES
        members[id] = if (favorite) members[id].orEmpty() + mediaId else members[id].orEmpty() - mediaId
    }
    override suspend fun createAlbum(name: String): me.lvca.alba.engine.model.GalleryCollection {
        val album = me.lvca.alba.engine.model.GalleryCollection("demo:" + java.util.UUID.randomUUID(), name, position = System.currentTimeMillis())
        albums += album
        return album
    }
    override suspend fun deleteAlbum(id: String) {
        require(albums.any { it.id == id && !it.isFolder })
        albums.removeAll { it.id == id }
        members.remove(id)
    }
    override suspend fun renameAlbum(id: String, name: String) {
        val index = albums.indexOfFirst { it.id == id && !it.isFolder }
        require(index >= 0)
        albums[index] = albums[index].copy(name = name)
    }
    override suspend fun addToAlbum(id: String, mediaIds: List<String>) {
        require(albums.any { it.id == id && !it.isFolder })
        mediaIds.forEach(::record)
        members[id] = members[id].orEmpty() + mediaIds
    }
    override suspend fun removeFromAlbum(id: String, mediaIds: List<String>) {
        require(albums.any { it.id == id && !it.isFolder })
        mediaIds.forEach(::record)
        members[id] = members[id].orEmpty() - mediaIds.toSet()
    }
    override suspend fun setCloudTrashed(mediaIds: List<String>, trashed: Boolean) {
        mediaIds.forEach(::record)
        val expires = System.currentTimeMillis() + TRASH_DAYS * 86_400_000L
        if (trashed) mediaIds.forEach { expunges.putIfAbsent(it, expires) } else expunges.keys.removeAll(mediaIds.toSet())
    }
    override suspend fun recentlyDeleted() = personalRecords().filter { it.id in trashed }
        .map { it.copy(isTrashed = true, expiresAtEpochMillis = expunges[it.id]) }
    override suspend fun hiddenMedia() = personalRecords().filter { it.id in hidden && it.id !in trashed }
    override suspend fun setHidden(mediaIds: List<String>, hidden: Boolean) {
        mediaIds.forEach(::record)
        if (hidden) this.hidden.addAll(mediaIds) else this.hidden.removeAll(mediaIds.toSet())
    }
    override suspend fun storageUsage() = me.lvca.alba.engine.model.CloudStorageUsage(3_277L shl 20, 5L shl 30, listOf(me.lvca.alba.engine.model.StorageCategory("Photos", 2_867L shl 20),
            me.lvca.alba.engine.model.StorageCategory("Other", 410L shl 20)), System.currentTimeMillis())
    override suspend fun writeMotion(mediaId: String, output: OutputStream) {
        require(requireFixture(mediaId).index == 20)
        openVideo().use { it.copyTo(output) }
    }
    override suspend fun openPlayback(mediaId: String, position: Long, length: Long): me.lvca.alba.engine.source.MediaRead {
        imported[mediaId]?.let { return it.openPlayback(position, length) }
        require(requireFixture(mediaId).index in setOf(19, 20))
        val bytes = openVideo().use { it.readBytes() }
        require(position in 0..bytes.size.toLong())
        val count = if (length < 0) bytes.size - position.toInt() else minOf(length, bytes.size - position).toInt()
        return object : me.lvca.alba.engine.source.MediaRead {
            override val input = java.io.ByteArrayInputStream(bytes, position.toInt(), count)
            override val length = count.toLong()
            override fun close() = input.close()
        }
    }

    override suspend fun fetchPage(cursor: String?, limit: Int): CloudCatalogPage {
        require(limit in 1..100) { "Fixture page size must be between 1 and 100" }
        val newestFirst = cursor?.startsWith(NEWEST_FIRST) == true
        val offset = (if (newestFirst) cursor?.removePrefix(NEWEST_FIRST) else cursor)?.let { it.toIntOrNull() ?: -1 } ?: 0
        // Like iCloud's main feed, the library pages leave Hidden out, and list the oldest first.
        val all = personalRecords().filterNot { it.isHidden }.sortedBy { it.capturedAtEpochMillis }.let { if (newestFirst) it.asReversed() else it }
        if (offset !in 0..all.size) throw me.lvca.alba.engine.source.CatalogCursorRejected("Invalid fixture cursor: $cursor")
        val page = all.subList(offset, minOf(all.size, offset + limit))
        listed += page.map { it.id }
        val nextOffset = offset + page.size
        return CloudCatalogPage(
            records = page.filterNot { it.id in trashed },
            nextCursor = nextOffset.takeIf { it < all.size }?.let { if (newestFirst) "$NEWEST_FIRST$it" else it.toString() },
            changeToken = CHANGE_TOKEN,
        )
    }

    override suspend fun fetchNewestFirstPage(total: Int, limit: Int): CloudCatalogPage = fetchPage("${NEWEST_FIRST}0", limit)

    override suspend fun writePreview(mediaId: String, output: OutputStream) {
        imported[mediaId]?.let { it.writePreview(output); return }
        render(
            fixture = requireFixture(mediaId),
            output = output,
            maxLongEdge = 560,
            quality = 88,
        )
    }

    override suspend fun writeOriginal(mediaId: String, output: OutputStream) {
        imported[mediaId]?.let { it.file.inputStream().use { input -> input.copyTo(output) }; return }
        if (requireFixture(mediaId).index == 19) { openVideo().use { it.copyTo(output) }; return }
        render(
            fixture = requireFixture(mediaId),
            output = output,
            maxLongEdge = 1_920,
            quality = 96,
        )
    }

    private fun requireFixture(mediaId: String): FixtureRecord = requireNotNull(recordsById[mediaId] ?: sharedFixtures[mediaId]) {
        "Unknown fixture media item: $mediaId"
    }

    private fun render(
        fixture: FixtureRecord,
        output: OutputStream,
        maxLongEdge: Int,
        quality: Int,
    ) {
        // Keep bundled photos compact as WebP; encode the requested JPEG preview/original
        // so the catalog MIME type, export filename and actual bytes continue to agree.
        val decoded = openPhoto(fixture.imageIndex).use { input ->
            requireNotNull(BitmapFactory.decodeStream(input)) { "Could not decode fixture photo ${fixture.index}" }
        }
        val ratio = (maxLongEdge.toFloat() / max(decoded.width, decoded.height)).coerceAtMost(1f)
        val scaled = if (ratio < 1f) Bitmap.createScaledBitmap(decoded,
            (decoded.width * ratio).roundToInt().coerceAtLeast(1),
            (decoded.height * ratio).roundToInt().coerceAtLeast(1), true) else decoded
        try {
            check(scaled.compress(Bitmap.CompressFormat.JPEG, quality, output)) { "Could not encode fixture photo ${fixture.index}" }
        } finally {
            if (scaled !== decoded) scaled.recycle()
            decoded.recycle()
        }
    }

    private data class FixtureRecord(
        val index: Int,
        val fileName: String,
        val capturedAt: String,
        val width: Int,
        val height: Int,
        val accentStart: Long,
        val accentEnd: Long,
        val scene: Scene,
        /** The bundled image to show; burst frames and the Hidden sample reuse another photo's image. */
        val imageIndex: Int = index,
        val details: MediaDetails = MediaDetails(),
    ) {
        val recordId: String = "fixture:icloud:${index.toString().padStart(4, '0')}"

        /** [toRemoteRecord], made once: a generated library lists every record on each page. */
        val remote: RemoteMediaRecord by lazy { toRemoteRecord() }

        fun toRemoteRecord(): RemoteMediaRecord = RemoteMediaRecord(
            id = recordId,
            fileName = fileName,
            capturedAtEpochMillis = Instant.parse(capturedAt).toEpochMilli(),
            width = width,
            height = height,
            sourceRevision = "fixture-pexels-v2-$index",
            accentStartArgb = accentStart,
            accentEndArgb = accentEnd,
            kind = when (index) { 19 -> me.lvca.alba.engine.model.MediaKind.VIDEO; 20 -> me.lvca.alba.engine.model.MediaKind.LIVE_PHOTO; else -> me.lvca.alba.engine.model.MediaKind.PHOTO },
            motionMimeType = "video/mp4",
            mimeType = if (index == 19) "video/mp4" else "image/jpeg",
            durationMillis = if (index == 19) 3000 else null,
            details = details,
        )
    }

    private enum class Scene {
        COAST,
        HILLS,
        CITY,
        GARDEN,
        INTERIOR,
        NIGHT,
    }

    private companion object {
        const val CHANGE_TOKEN = "fixture-catalog-pexels-v6"
        const val TRASH_DAYS = 30L
        const val HIDDEN_SAMPLE = "fixture:icloud:0023"
        const val NEWEST_FIRST = "n:"

        /** Generated photos are numbered from here, past every sample's index. */
        private const val FIRST_GENERATED = 1_000
        private const val BUNDLED_PHOTOS = 18
        private const val GENERATED_STEP_MINUTES = 197L
        private val OLDEST_SAMPLE: Instant = Instant.parse("2026-05-15T08:24:00Z")

        /** [count] older photos, the same on every run: see the class's description. */
        fun generatedRecords(count: Int): List<FixtureRecord> = List(count) { i ->
            val image = 1 + i % BUNDLED_PHOTOS
            val wide = i % 2 == 0
            val accents = GENERATED_ACCENTS[i % GENERATED_ACCENTS.size]
            FixtureRecord(FIRST_GENERATED + i, "IMG_G%05d.JPG".format(i),
                OLDEST_SAMPLE.minus(java.time.Duration.ofMinutes(GENERATED_STEP_MINUTES * (i + 1))).toString(),
                if (wide) 960 else 640, if (wide) 640 else 960, accents.first, accents.second,
                Scene.entries[i % Scene.entries.size], imageIndex = image)
        }

        private val GENERATED_ACCENTS = listOf(0xFFE89362 to 0xFF4D7D8C, 0xFFF4C876 to 0xFF607D68,
            0xFF6E7A9E to 0xFF18243B, 0xFFC9D8D1 to 0xFF687D75, 0xFFF3B4A2 to 0xFF6F8F70)
        private const val BURST = "demo-burst-coast"

        // Sample places for the fixture's location details. They are public landmarks, not anyone's home.
        private fun place(latitude: Double, longitude: Double, altitude: Double? = null) =
            MediaDetails(latitude = latitude, longitude = longitude, altitude = altitude)

        fun fixtureRecords(): List<FixtureRecord> = listOf(
            FixtureRecord(20, "Live sea breeze.JPG", "2026-08-23T18:00:00Z", 540, 960, 0xFF496F82, 0xFF879B72, Scene.COAST),
            FixtureRecord(19, "Sea breeze.mp4", "2026-08-22T18:00:00Z", 540, 960, 0xFF496F82, 0xFF879B72, Scene.COAST),
            FixtureRecord(1, "IMG_8421.JPG", "2026-08-21T18:42:00Z", 960, 640, 0xFFE89362, 0xFF4D7D8C, Scene.COAST,
                details = place(44.3036, 9.2101, 4.0).copy(caption = "Sunset at the harbour",
                    description = "Last swim of the summer before the boats came in.", timeZoneOffsetSeconds = 7200)),
            FixtureRecord(2, "IMG_8377.JPG", "2026-08-19T07:15:00Z", 960, 640, 0xFFF4C876, 0xFF607D68, Scene.HILLS),
            FixtureRecord(3, "IMG_8294.JPG", "2026-08-12T20:03:00Z", 960, 638, 0xFF6E7A9E, 0xFF18243B, Scene.INTERIOR),
            FixtureRecord(4, "IMG_8210.JPG", "2026-08-03T12:28:00Z", 720, 960, 0xFFC9D8D1, 0xFF687D75, Scene.INTERIOR),
            FixtureRecord(5, "IMG_8108.JPG", "2026-07-27T16:12:00Z", 960, 960, 0xFFF3B4A2, 0xFF6F8F70, Scene.CITY,
                details = place(45.4642, 9.1900, 122.0).copy(caption = "Afternoon in the city", timeZoneOffsetSeconds = 7200)),
            FixtureRecord(6, "IMG_8033.JPG", "2026-07-20T19:48:00Z", 640, 960, 0xFFF0A762, 0xFF4F8B9A, Scene.COAST,
                details = MediaDetails(burstId = BURST, timeZoneOffsetSeconds = 7200)),
            FixtureRecord(21, "IMG_8034.JPG", "2026-07-20T19:48:01Z", 640, 960, 0xFFF0A762, 0xFF4F8B9A, Scene.COAST,
                imageIndex = 6, details = MediaDetails(burstId = BURST, timeZoneOffsetSeconds = 7200)),
            FixtureRecord(22, "IMG_8035.JPG", "2026-07-20T19:48:02Z", 640, 960, 0xFFF0A762, 0xFF4F8B9A, Scene.COAST,
                imageIndex = 6, details = MediaDetails(burstId = BURST, timeZoneOffsetSeconds = 7200)),
            FixtureRecord(7, "IMG_7912.JPG", "2026-07-02T21:31:00Z", 641, 960, 0xFF8D93B4, 0xFF252B45, Scene.INTERIOR),
            FixtureRecord(8, "IMG_7824.JPG", "2026-07-16T10:04:00Z", 640, 960, 0xFFE7D49B, 0xFF4F7258, Scene.CITY),
            FixtureRecord(9, "IMG_7751.JPG", "2026-07-10T14:43:00Z", 640, 960, 0xFFDAB0A6, 0xFF795C79, Scene.INTERIOR),
            FixtureRecord(10, "IMG_7690.JPG", "2026-07-03T17:50:00Z", 720, 960, 0xFF88B8C5, 0xFF345D72, Scene.GARDEN),
            FixtureRecord(11, "IMG_7544.JPG", "2026-06-25T09:20:00Z", 720, 960, 0xFFEAD8C4, 0xFF7D695A, Scene.INTERIOR),
            FixtureRecord(12, "IMG_7411.JPG", "2026-06-21T18:02:00Z", 960, 640, 0xFFB4A6C9, 0xFF3D4868, Scene.GARDEN,
                details = MediaDetails(caption = "Garden in bloom", description = "The roses finally opened.")),
            FixtureRecord(13, "IMG_7304.JPG", "2026-06-16T13:36:00Z", 960, 640, 0xFFFFC986, 0xFF507F68, Scene.GARDEN),
            FixtureRecord(14, "IMG_7188.JPG", "2026-06-10T06:58:00Z", 960, 641, 0xFFF2B99D, 0xFF547B72, Scene.CITY),
            FixtureRecord(15, "IMG_7051.JPG", "2026-06-05T20:17:00Z", 960, 640, 0xFF66739A, 0xFF161D34, Scene.NIGHT),
            FixtureRecord(16, "IMG_6920.JPG", "2026-06-01T11:40:00Z", 960, 640, 0xFFD8C9B8, 0xFF776656, Scene.INTERIOR),
            FixtureRecord(17, "IMG_6812.JPG", "2026-05-29T15:09:00Z", 640, 960, 0xFF79B5C2, 0xFF31566A, Scene.COAST),
            FixtureRecord(18, "IMG_6704.JPG", "2026-05-15T08:24:00Z", 960, 640, 0xFFE8C47F, 0xFF476B50, Scene.HILLS),
            FixtureRecord(23, "IMG_6705.JPG", "2026-05-15T08:30:00Z", 960, 640, 0xFFE8C47F, 0xFF476B50, Scene.HILLS,
                imageIndex = 18, details = MediaDetails(caption = "Sample hidden photo")),
        )
    }
}
