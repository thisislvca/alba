package me.lvca.alba.engine.repository

import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.SharedAlbumGeneration
import me.lvca.alba.engine.source.CloudCatalogPage
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.CollectionSnapshot
import me.lvca.alba.engine.source.RemoteMediaRecord
import me.lvca.alba.engine.source.SharedCatalogSnapshot
import java.io.OutputStream

/**
 * An iCloud library for repository tests: [records] read in pages of up to [pageSize], with trashed ones in Recently
 * Deleted, [collections] and [shared] albums, and the same [preview], [original] and [motion] bytes for every item.
 * Each edit is recorded by name in [edits] and changes what the next read returns; while [rejectEdits] is set, iCloud
 * refuses them. A test that needs iCloud to behave otherwise overrides it with `object : CloudCatalogSource by ...`.
 */
internal class FakeCloudSource(
    records: List<RemoteMediaRecord> = emptyList(),
    private val pageSize: Int = Int.MAX_VALUE,
    override val accountLabel: String = "test",
) : CloudCatalogSource {
    val records = records.toMutableList()
    var collections = CollectionSnapshot(emptyList(), emptyMap())
    var shared = SharedCatalogSnapshot(emptyList(), CollectionSnapshot(emptyList(), emptyMap()))
    var preview = byteArrayOf(1)
    var original = byteArrayOf(1, 2, 3)
    var motion = byteArrayOf(4, 5)

    /** While set, every download fails as it would offline. */
    var offline = false
    var rejectEdits = false
    val edits = mutableListOf<String>()
    var fetches = 0
    var originalDownloads = 0

    override suspend fun fetchPage(cursor: String?, limit: Int): CloudCatalogPage {
        fetches += 1
        val library = records.filterNot { it.isTrashed }
        val start = cursor?.toInt() ?: 0
        val end = minOf(start + minOf(limit, pageSize), library.size)
        return CloudCatalogPage(library.subList(start, end), end.takeIf { it < library.size }?.toString(), end.toString())
    }

    override suspend fun recentlyDeleted() = records.filter { it.isTrashed }
    override suspend fun collections() = collections
    override suspend fun sharedAlbums(since: String?) = shared

    override suspend fun writePreview(mediaId: String, output: OutputStream) = output.write(preview)

    override suspend fun writeOriginal(mediaId: String, output: OutputStream) {
        check(!offline) { "offline" }
        originalDownloads += 1
        output.write(original)
    }

    override suspend fun writeMotion(mediaId: String, output: OutputStream) {
        check(!offline) { "offline" }
        output.write(motion)
    }

    private fun edit(name: String) {
        check(!rejectEdits) { "iCloud refused $name" }
        edits += name
    }

    private fun changeMembers(id: String, change: (Set<String>) -> Set<String>) {
        collections = collections.copy(members = collections.members + (id to change(collections.members[id].orEmpty())))
    }

    override suspend fun setCloudTrashed(mediaIds: List<String>, trashed: Boolean) {
        edit("setCloudTrashed")
        records.replaceAll { if (it.id in mediaIds) it.copy(isTrashed = trashed) else it }
    }

    override suspend fun removeFromAlbum(id: String, mediaIds: List<String>) {
        edit("removeFromAlbum")
        changeMembers(id) { it - mediaIds.toSet() }
    }

    override suspend fun addToAlbum(id: String, mediaIds: List<String>) {
        edit("addToAlbum")
        changeMembers(id) { it + mediaIds }
    }

    override suspend fun setFavorite(mediaId: String, favorite: Boolean) = edit("setFavorite")
    override suspend fun renameAlbum(id: String, name: String) = edit("renameAlbum")
    override suspend fun deleteAlbum(id: String) = edit("deleteAlbum")

    override suspend fun createAlbum(name: String): GalleryCollection {
        edit("createAlbum")
        return GalleryCollection("album:$name", name)
    }

    override suspend fun createSharedAlbum(name: String, operationId: String, generation: SharedAlbumGeneration): GalleryCollection {
        edit("createSharedAlbum")
        return GalleryCollection("shared:$name", name)
    }

    companion object {
        /** A photo of the library, [id] by name. */
        fun photo(id: String, fileName: String = "$id.jpg", capturedAt: Long = 1, revision: String = "1") =
            RemoteMediaRecord(id, fileName, capturedAt, 10, 10, revision, 0, 0)
    }
}
