package me.lvca.alba.engine.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.model.FullReadReason
import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.GalleryQuery
import me.lvca.alba.engine.model.MediaKind
import me.lvca.alba.engine.model.RefreshDiagnostics
import me.lvca.alba.engine.model.SmartCollection
import me.lvca.alba.engine.source.CatalogChangesDeferred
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
 * feed, then one read each for Recently Deleted, Hidden, Favorites and the smart albums, and personal albums. iCloud's
 * own feed describes each changed photo, so a photo change is the feed alone (the lookups it takes are counted in
 * `LiveICloudCatalogSourceTest.aSinglePhotoChangeCostsAtMostTwoRequests`).
 */
@RunWith(AndroidJUnit4::class)
class IncrementalCollectionsTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
    private val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { runBlocking { it.clearAll() } }
    private val cloud = Library()
    private var clock = START
    private val diagnostics = RecordedDiagnostics()
    private val repository = DefaultGalleryRepository(db, cloud, null, cache, now = { clock }, diagnostics = diagnostics)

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

    /**
     * A source whose change feed cannot say what a photo change did reads Recently Deleted, Hidden and the smart albums
     * again, but not personal albums.
     */
    @Test fun aPhotoChangeAFeedCannotDescribeReadsRecentlyDeletedHiddenAndSmartAlbumsButNotPersonalAlbums() = runBlocking {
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

    /**
     * iCloud's own feed says what a photo change did: a favorite on another device is the feed alone, one request, and
     * Favorites follows from the photo's own record.
     */
    @Test fun aFavoriteChangedElsewhereIsTheFeedAlone() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.reads = Reads()
        val p1 = cloud.photos.first { it.id == "icloud:a:p1" }.copy(isFavorite = true)
        val p2 = cloud.photos.first { it.id == "icloud:a:p2" }.copy(isFavorite = false)
        cloud.smartMembers = cloud.smartMembers + (GalleryQuery.FAVORITES to setOf(p1.id))
        cloud.feed = described(listOf(p1, p2))

        repository.refresh(false)

        assertEquals(Reads(changes = 1), cloud.reads)
        assertEquals(setOf("icloud:a:p1"), ids(GalleryQuery(collectionId = GalleryQuery.FAVORITES)))
        assertEquals(setOf("icloud:a:p1"), ids(GalleryQuery(collectionId = "trip")))
        // The next day's reconcile reads Favorites from iCloud and agrees.
        clock += DAY
        cloud.feed = described(emptyList(), touched = ChangedParts.NOTHING)
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
        assertEquals(setOf("icloud:a:p1"), ids(GalleryQuery(collectionId = GalleryQuery.FAVORITES)))
    }

    /**
     * A new photo is the feed alone too: Videos and Live Photos follow from its kind. The smart albums Apple sorts by
     * type (Screenshots, Portrait and the like) are read for new photos at most once an hour.
     */
    @Test fun aNewPhotoReadsTheSmartAlbumsAtMostHourly() = runBlocking {
        repository.refresh(false)
        clock += MINUTE
        cloud.reads = Reads()
        val video = photo("p3").copy(kind = MediaKind.VIDEO, isFavorite = false)
        val live = photo("p4").copy(kind = MediaKind.LIVE_PHOTO, isFavorite = false)
        cloud.photos += listOf(video, live)
        cloud.smartMembers = cloud.smartMembers + (SmartCollection.VIDEOS.id to setOf(video.id)) +
            (SmartCollection.LIVE_PHOTOS.id to setOf(live.id)) + (SmartCollection.SCREENSHOTS.id to setOf(live.id))
        cloud.feed = described(listOf(video, live))

        repository.refresh(false)

        assertEquals(Reads(changes = 1), cloud.reads)
        assertEquals(setOf("icloud:a:p1", "icloud:a:p2", "icloud:a:p3", "icloud:a:p4"), ids(GalleryQuery()))
        assertEquals(setOf("icloud:a:p3"), ids(GalleryQuery(collectionId = SmartCollection.VIDEOS.id)))
        assertEquals(setOf("icloud:a:p4"), ids(GalleryQuery(collectionId = SmartCollection.LIVE_PHOTOS.id)))
        assertEquals(emptySet<String>(), ids(GalleryQuery(collectionId = SmartCollection.SCREENSHOTS.id)))

        // Still within the hour: nothing more.
        cloud.feed = described(emptyList(), touched = ChangedParts.NOTHING)
        clock += MINUTE
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1), cloud.reads)

        // An hour after the smart albums were last read, the one read the new photos waited for.
        clock = START + HOUR
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1, smart = 1), cloud.reads)
        assertEquals(setOf("icloud:a:p4"), ids(GalleryQuery(collectionId = SmartCollection.SCREENSHOTS.id)))
        cloud.reads = Reads()
        clock += HOUR
        repository.refresh(false)
        assertEquals(Reads(changes = 1), cloud.reads)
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

    /**
     * On the iPhone, p1 goes to Recently Deleted and p2 to Hidden. The feed brings each with its own state, so both
     * move on the next refresh with no other read; restoring p1 brings it back the same way.
     */
    @Test fun aPhotoDeletedOrHiddenOnAnotherDeviceMovesOnTheNextRefreshFromTheFeedAlone() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        val trashed = cloud.photos.first { it.id == "icloud:a:p1" }.copy(isTrashed = true, expiresAtEpochMillis = clock + 30 * DAY)
        val hidden = cloud.photos.first { it.id == "icloud:a:p2" }.copy(isHidden = true)
        cloud.photos.removeAll { it.id == trashed.id || it.id == hidden.id }
        cloud.trash += trashed
        cloud.hidden += hidden
        cloud.feed = described(listOf(trashed, hidden))
        cloud.reads = Reads()

        repository.refresh(false)

        assertEquals(Reads(changes = 1), cloud.reads)
        assertEquals(emptySet<String>(), ids(GalleryQuery()))
        assertEquals(setOf("icloud:a:gone", "icloud:a:p1"), ids(GalleryQuery(trashOnly = true)))
        assertEquals(setOf("icloud:a:secret", "icloud:a:p2"), ids(GalleryQuery(collectionId = GalleryQuery.HIDDEN)))
        assertEquals(emptySet<String>(), ids(GalleryQuery(collectionId = "trip")))

        val restored = trashed.copy(isTrashed = false, expiresAtEpochMillis = null)
        cloud.trash.remove(trashed)
        cloud.photos += restored
        cloud.feed = described(listOf(restored))
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1), cloud.reads)
        assertEquals(setOf("icloud:a:p1"), ids(GalleryQuery()))
        assertEquals(setOf("icloud:a:gone"), ids(GalleryQuery(trashOnly = true)))
        assertEquals("Its album membership was kept", setOf("icloud:a:p1"), ids(GalleryQuery(collectionId = "trip")))
    }

    /**
     * A page of changes iCloud could not answer in full is put off: the refresh keeps the token from before it and
     * publishes the rest, and the next refresh asks for the same changes again. Only after five refreshes in a row stuck
     * on it is the library read whole, and diagnostics hear why.
     */
    @Test fun aPageThatCannotBeReadIsPutOffNotAFullRead() = runBlocking {
        repository.refresh(false)
        assertEquals(listOf(FullReadReason.NO_CHANGE_TOKEN), diagnostics.fullReads)
        clock += HOUR
        cloud.deferring = true
        cloud.tokens.clear()
        cloud.reads = Reads()

        repeat(4) { attempt ->
            repository.refresh(false)
            assertEquals("Attempt ${attempt + 1}", Reads(changes = 1), cloud.reads)
            cloud.reads = Reads()
        }
        assertEquals(List(4) { "t1" }, cloud.tokens)
        assertEquals(listOf(1, 2, 3, 4), diagnostics.deferrals)
        assertEquals(setOf("icloud:a:p1", "icloud:a:p2"), ids(GalleryQuery()))

        repository.refresh(false)
        assertEquals(Reads(changes = 2, pages = 1, trash = 1, hidden = 1, smart = 1, albums = 1), cloud.reads)
        assertEquals(listOf(FullReadReason.NO_CHANGE_TOKEN, FullReadReason.CHANGES_UNREADABLE), diagnostics.fullReads)
    }

    /** A page put off once and then read in full goes on as usual, and its count starts again. */
    @Test fun aPageReadOnTheNextTryCarriesOn() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.deferring = true
        repeat(4) { repository.refresh(false) }
        cloud.deferring = false
        val p3 = photo("p3").copy(isFavorite = false)
        cloud.photos += p3
        cloud.feed = described(listOf(p3)).copy(nextToken = "t2")
        repository.refresh(false)
        assertTrue("icloud:a:p3" in ids(GalleryQuery()))

        cloud.deferring = true
        cloud.reads = Reads()
        repeat(4) { repository.refresh(false) }
        assertEquals(Reads(changes = 4), cloud.reads)
        assertEquals(listOf(FullReadReason.NO_CHANGE_TOKEN), diagnostics.fullReads)
    }

    /**
     * A sign-in that expired fails the refresh and keeps the change token: once signed in again, the refresh carries on
     * from it instead of reading the library again.
     */
    @Test fun anExpiredSignInDoesNotReadTheLibraryAgain() = runBlocking {
        repository.refresh(false)
        clock += HOUR
        cloud.signedOut = true
        cloud.reads = Reads()
        assertTrue(runCatching { repository.refresh(false) }.isFailure)

        cloud.signedOut = false
        cloud.reads = Reads()
        repository.refresh(false)
        assertEquals(Reads(changes = 1), cloud.reads)
        assertEquals(listOf(FullReadReason.NO_CHANGE_TOKEN), diagnostics.fullReads)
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
        assertEquals(listOf(FullReadReason.NO_CHANGE_TOKEN, FullReadReason.TOKEN_RESET), diagnostics.fullReads)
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

    /**
     * The check Alba makes every minute or so on screen is the feed alone when nothing changed: shared albums, each read
     * whole, are read again only every 15 minutes, while a refresh reads them every time.
     */
    @Test fun aQuietCheckReadsSharedAlbumsOnlyEveryFifteenMinutes() = runBlocking {
        repository.refresh(false)
        assertEquals(1, cloud.sharedReads)
        clock += MINUTE
        cloud.reads = Reads()

        repository.checkForChanges()
        assertEquals(Reads(changes = 1), cloud.reads)
        assertEquals(1, cloud.sharedReads)

        clock += 15 * MINUTE
        repository.checkForChanges()
        assertEquals(2, cloud.sharedReads)
        repository.refresh(false)
        assertEquals(3, cloud.sharedReads)
    }

    private suspend fun ids(query: GalleryQuery) = repository.observeGallery(query).first().map { it.id }.toSet()

    /** A feed page as iCloud's own: each changed photo with its own state. */
    private fun described(upserts: List<RemoteMediaRecord>, touched: ChangedParts = ChangedParts.PHOTOS) =
        CloudChanges(upserts, emptySet(), "t1", false, touched, describesPhotos = true)

    /** The full reads and put-off pages a refresh reports. */
    private class RecordedDiagnostics : RefreshDiagnostics by RefreshDiagnostics.None {
        val fullReads = mutableListOf<FullReadReason>()
        val deferrals = mutableListOf<Int>()
        override fun fullRead(reason: FullReadReason) { fullReads += reason }
        override fun changesDeferred(attempt: Int) { deferrals += attempt }
    }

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

        /** The feed puts off every page, as when iCloud cannot answer a changed photo's lookup. */
        var deferring = false

        /** The web session expired: every request fails until it is signed in again. */
        var signedOut = false

        /** The tokens the feed was asked for. */
        val tokens = mutableListOf<String>()

        /** How many times every shared album was read. */
        var sharedReads = 0

        override suspend fun sharedAlbums(since: String?): me.lvca.alba.engine.source.SharedCatalogSnapshot {
            sharedReads++
            return base.sharedAlbums()
        }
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
            tokens += token
            check(!signedOut) { "The iCloud session expired" }
            if (resetFeed) { resetFeed = false; throw CatalogResetRequired() }
            if (deferring) throw CatalogChangesDeferred("A changed photo could not be read")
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
        const val MINUTE = 60_000L
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        val SMART_IDS = SmartCollection.entries.map { it.id }.toSet()

        fun photo(name: String) = FakeCloudSource.photo("icloud:a:$name")
    }
}
