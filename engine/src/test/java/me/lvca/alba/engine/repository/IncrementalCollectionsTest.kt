package me.lvca.alba.engine.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.GalleryQuery
import me.lvca.alba.engine.model.SmartCollection
import me.lvca.alba.engine.source.CatalogResetRequired
import me.lvca.alba.engine.source.ChangedParts
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.CloudChanges
import me.lvca.alba.engine.source.CollectionPart
import me.lvca.alba.engine.source.CollectionSnapshot
import me.lvca.alba.engine.source.KnownCloudRecords
import me.lvca.alba.engine.source.RemoteMediaRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A refresh reads Recently Deleted, Hidden and albums only when iCloud's change feed says they may have changed, and all
 * of them at least once a day. The fake counts every read, as the requests it would send: one `changes/zone` for the
 * feed, then one read each for Recently Deleted, Hidden, Favorites and the smart albums, and personal albums.
 */
@RunWith(AndroidJUnit4::class)
class IncrementalCollectionsTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
    private val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { runBlocking { it.clearAll() } }
    private val cloud = Library()
    private var clock = START
    private val repository = DefaultGalleryRepository(db, cloud, null, cache, now = { clock })

    @After fun close() {
        db.close()
        runBlocking { cache.clearAll() }
    }

    @Test fun aFeedWithNoChangesReadsNothingElse() = runBlocking {
        repository.refresh(false)
        // The first read: the library's pages, the feed since the read began, and everything else.
        assertEquals(Reads(changes = 1, pages = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)

        clock += HOUR
        cloud.reads = Reads()
        repository.refresh(false)

        assertEquals(Reads(changes = 1), cloud.reads)
        // What was not read again stays as it was.
        assertEquals(setOf("icloud:a:p1", "icloud:a:p2"), ids(GalleryQuery()))
        assertEquals(setOf("icloud:a:p1"), ids(GalleryQuery(collectionId = "trip")))
        assertEquals(setOf("icloud:a:p2"), ids(GalleryQuery(collectionId = GalleryQuery.FAVORITES)))
        assertEquals(setOf("icloud:a:gone"), ids(GalleryQuery(trashOnly = true)))
        assertEquals(setOf("icloud:a:secret"), ids(GalleryQuery(collectionId = GalleryQuery.HIDDEN)))
        assertEquals(setOf("trip") + SMART_IDS, repository.observeCollections().first().map { it.id }.toSet())
    }

    @Test fun aPhotoChangeReadsRecentlyDeletedHiddenAndSmartAlbumsButNotPersonalAlbums() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.reads = Reads()
        val video = photo("p3")
        cloud.photos += video
        cloud.smartMembers = cloud.smartMembers + (SmartCollection.VIDEOS.id to setOf(video.id))
        cloud.feed = CloudChanges(listOf(video), emptySet(), "t1", false, ChangedParts.PHOTOS)

        repository.refresh(false)

        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1), cloud.reads)
        assertEquals(setOf("icloud:a:p1", "icloud:a:p2", "icloud:a:p3"), ids(GalleryQuery()))
        assertEquals(setOf("icloud:a:p3"), ids(GalleryQuery(collectionId = SmartCollection.VIDEOS.id)))
        // Personal albums were not read, and keep what they had.
        assertEquals(setOf("icloud:a:p1"), ids(GalleryQuery(collectionId = "trip")))
        assertTrue(repository.observeCollections().first().any { it.id == "trip" })
    }

    @Test fun anAlbumChangeReadsPersonalAlbumsOnly() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.reads = Reads()
        cloud.albums = CollectionSnapshot(cloud.albums.collections + GalleryCollection("party", "Party"),
            mapOf("trip" to emptySet(), "party" to setOf("icloud:a:p1", "icloud:a:p2")))
        cloud.feed = CloudChanges(emptyList(), emptySet(), "t1", false, ChangedParts.ALBUMS)

        repository.refresh(false)

        assertEquals(Reads(changes = 1, albums = 1), cloud.reads)
        assertEquals(setOf("icloud:a:p1", "icloud:a:p2"), ids(GalleryQuery(collectionId = "party")))
        assertEquals(emptySet<String>(), ids(GalleryQuery(collectionId = "trip")))
        // Favorites and the smart albums were not read, and keep what they had.
        assertEquals(setOf("icloud:a:p2"), ids(GalleryQuery(collectionId = GalleryQuery.FAVORITES)))
        assertTrue(repository.observeCollections().first().any { it.id == SmartCollection.VIDEOS.id })
    }

    @Test fun aPhotoDeletedOrHiddenOnAnotherDeviceLeavesTheLibraryOnTheNextRefresh() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        // On the iPhone, p1 goes to Recently Deleted and p2 to Hidden: the feed names p1 removed and p2 hidden.
        val trashed = cloud.photos.first { it.id == "icloud:a:p1" }.copy(isTrashed = true)
        val hidden = cloud.photos.first { it.id == "icloud:a:p2" }.copy(isHidden = true)
        cloud.photos.removeAll { it.id == trashed.id || it.id == hidden.id }
        cloud.trash += trashed
        cloud.hidden += hidden
        cloud.feed = CloudChanges(listOf(hidden), setOf(trashed.id), "t1", false, ChangedParts.PHOTOS)
        cloud.reads = Reads()

        repository.refresh(false)

        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1), cloud.reads)
        assertEquals(emptySet<String>(), ids(GalleryQuery()))
        assertEquals(setOf("icloud:a:gone", "icloud:a:p1"), ids(GalleryQuery(trashOnly = true)))
        assertEquals(setOf("icloud:a:secret", "icloud:a:p2"), ids(GalleryQuery(collectionId = GalleryQuery.HIDDEN)))
        assertEquals(emptySet<String>(), ids(GalleryQuery(collectionId = "trip")))
    }

    @Test fun aReconcileADayOldReadsEverything() = runBlocking {
        repository.refresh(false)
        clock += DAY - 1
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1), cloud.reads)

        // A photo trashed with nothing in the feed to say so, as a feed that misses a change would.
        cloud.trash += cloud.photos.removeAt(0).copy(isTrashed = true)
        clock += 1
        cloud.reads = Reads()
        repository.refresh(false)

        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
        assertEquals(setOf("icloud:a:gone", "icloud:a:p1"), ids(GalleryQuery(trashOnly = true)))
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1), cloud.reads)
    }

    @Test fun anIncompleteHiddenReadKeepsTheReconcilePending() = runBlocking {
        repository.refresh(false)
        clock += DAY
        cloud.hiddenFails = true
        cloud.reads = Reads()

        // The daily reconcile, but Hidden is not read in full: its last hidden rows are kept.
        assertTrue(repository.refresh(false).hiddenUnavailable)
        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
        assertEquals(setOf("icloud:a:secret"), ids(GalleryQuery(collectionId = GalleryQuery.HIDDEN)))

        // Nothing changed since, but the reconcile is still to do: the next refresh reads everything again.
        clock += HOUR
        cloud.hiddenFails = false
        cloud.reads = Reads()
        assertFalse(repository.refresh(false).hiddenUnavailable)
        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1), cloud.reads)
    }

    @Test fun aFirstReadWithAnIncompleteHiddenIsNoReconcile() = runBlocking {
        cloud.hiddenFails = true
        assertTrue(repository.refresh(false).hiddenUnavailable)
        clock += HOUR
        cloud.hiddenFails = false
        cloud.reads = Reads()

        assertFalse(repository.refresh(false).hiddenUnavailable)

        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
        assertEquals(setOf("icloud:a:secret"), ids(GalleryQuery(collectionId = GalleryQuery.HIDDEN)))
    }

    @Test fun anIncompleteHiddenReadAfterAPhotoChangeMakesTheNextRefreshAReconcile() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.feed = CloudChanges(emptyList(), setOf("icloud:a:p1"), "t1", false, ChangedParts.PHOTOS)
        cloud.hiddenFails = true
        assertTrue(repository.refresh(false).hiddenUnavailable)

        cloud.hiddenFails = false
        cloud.feed = CloudChanges(emptyList(), emptySet(), "t1", false, ChangedParts.NOTHING)
        cloud.reads = Reads()
        repository.refresh(false)

        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
    }

    @Test fun aTokenICloudNoLongerAcceptsReadsEverything() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.resetFeed = true
        cloud.reads = Reads()

        repository.refresh(false)

        // The refused feed, then the feed since the new read began.
        assertEquals(Reads(changes = 2, pages = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
    }

    @Test fun anotherAccountReadsEverything() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.account = "b"
        cloud.photos.replaceAll { it.copy(id = it.id.replace("icloud:a:", "icloud:b:")) }
        cloud.reads = Reads()

        repository.refresh(false)

        assertEquals(Reads(changes = 1, pages = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
        assertEquals(setOf("icloud:b:p1", "icloud:b:p2"), ids(GalleryQuery()))
    }

    private suspend fun ids(query: GalleryQuery) = repository.observeGallery(query).first().map { it.id }.toSet()

    /** How many times each read was sent. */
    private data class Reads(val changes: Int = 0, val pages: Int = 0, val trash: Int = 0, val hidden: Int = 0,
        val smart: Int = 0, val albums: Int = 0)

    /**
     * A library of two photos (p1 in the album Trip, p2 a favorite), one in Recently Deleted and one in Hidden, whose
     * change feed answers [feed] until the test changes it.
     */
    private class Library(private val base: FakeCloudSource = FakeCloudSource()) : CloudCatalogSource by base {
        var account = "a"
        override val accountLabel get() = account
        var reads = Reads()
        val photos = mutableListOf(photo("p1"), photo("p2"))
        val trash = mutableListOf(photo("gone").copy(isTrashed = true))
        val hidden = mutableListOf(photo("secret").copy(isHidden = true))
        var hiddenFails = false
        var resetFeed = false
        var feed = CloudChanges(emptyList(), emptySet(), "t1", false, ChangedParts.NOTHING)
        var albums = CollectionSnapshot(listOf(GalleryCollection("trip", "Trip")), mapOf("trip" to setOf("icloud:a:p1")))
        var smartMembers = mapOf(GalleryQuery.FAVORITES to setOf("icloud:a:p2"), SmartCollection.VIDEOS.id to emptySet())

        override suspend fun captureSyncToken() = "t0"
        override suspend fun fetchPage(cursor: String?, limit: Int): me.lvca.alba.engine.source.CloudCatalogPage {
            reads = reads.copy(pages = reads.pages + 1)
            return me.lvca.alba.engine.source.CloudCatalogPage(photos.toList(), null, "end")
        }
        override suspend fun changes(token: String, known: KnownCloudRecords): CloudChanges {
            reads = reads.copy(changes = reads.changes + 1)
            if (resetFeed) { resetFeed = false; throw CatalogResetRequired() }
            return feed
        }
        override suspend fun recentlyDeleted(): List<RemoteMediaRecord> {
            reads = reads.copy(trash = reads.trash + 1)
            return trash.toList()
        }
        override suspend fun hiddenMedia(): List<RemoteMediaRecord> {
            reads = reads.copy(hidden = reads.hidden + 1)
            check(!hiddenFails) { "Hidden was incomplete" }
            return hidden.toList()
        }
        private val smart get() = CollectionSnapshot(SmartCollection.entries.map { GalleryCollection(it.id, it.title) }, smartMembers)
        override suspend fun collections(): CollectionSnapshot {
            reads = reads.copy(smart = reads.smart + 1, albums = reads.albums + 1)
            return CollectionSnapshot(albums.collections + smart.collections, albums.members + smart.members)
        }
        override suspend fun collections(part: CollectionPart): CollectionSnapshot = when (part) {
            CollectionPart.ALBUMS -> albums.also { reads = reads.copy(albums = reads.albums + 1) }
            CollectionPart.SMART -> smart.also { reads = reads.copy(smart = reads.smart + 1) }
        }
    }

    private companion object {
        const val START = 1_800_000_000_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        val SMART_IDS = SmartCollection.entries.map { it.id }.toSet()

        fun photo(name: String) = FakeCloudSource.photo("icloud:a:$name")
    }
}
