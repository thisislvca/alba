package me.lvca.alba.engine.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.model.GalleryCollection
import me.lvca.alba.engine.model.RefreshDiagnostics
import me.lvca.alba.engine.model.RefreshStep
import me.lvca.alba.engine.model.RefreshStepResult
import me.lvca.alba.engine.model.RefreshTrace
import me.lvca.alba.engine.model.SharedAlbumGeneration
import me.lvca.alba.engine.model.SharedAlbumInfo
import me.lvca.alba.engine.model.SharedAlbumRole
import me.lvca.alba.engine.source.CloudCatalogPage
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.CloudChanges
import me.lvca.alba.engine.source.CollectionSnapshot
import me.lvca.alba.engine.source.KnownCloudRecords
import me.lvca.alba.engine.source.LibraryLookup
import me.lvca.alba.engine.source.RemoteMediaRecord
import me.lvca.alba.engine.source.SharedCatalogSnapshot
import me.lvca.alba.engine.source.ThrottledFailure
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.io.OutputStream

/** A refresh publishes the library and albums first, and shared albums on their own once they are read. */
@RunWith(AndroidJUnit4::class)
class StagedRefreshTest {
    private lateinit var database: AlbaDatabase
    private lateinit var cache: MediaFileCache
    private val pauses = mutableListOf<Long>()
    private val steps = mutableListOf<Pair<RefreshStep, RefreshStepResult>>()
    private val throttles = mutableListOf<Triple<RefreshStep, Int, Long>>()
    private val diagnostics = object : RefreshDiagnostics {
        override fun start(step: RefreshStep) = RefreshTrace { result -> synchronized(steps) { steps += step to result } }
        override fun throttled(step: RefreshStep, attempt: Int, waitMillis: Long) {
            synchronized(throttles) { throttles += Triple(step, attempt, waitMillis) }
        }
    }

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
        cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { runBlocking { it.clearAll() } }
    }

    @After
    fun tearDown() {
        runBlocking { cache.clearAll() }
        database.close()
    }

    private fun repository(source: CloudCatalogSource) =
        DefaultGalleryRepository(database, source, null, cache, pause = { pauses += it }, diagnostics = diagnostics)

    @Test
    fun albumsAndPhotosShowWhileSharedAlbumsAreStillBeingRead() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val source = Source().apply { beforeShared = { gate.await() } }
        val repository = repository(source)

        val refresh = async(Dispatchers.Default) { repository.refresh(false) }
        // Albums and photos are published before the shared read ends: nothing waits on the slowest read.
        withTimeout(TIMEOUT_MILLIS) { repository.observeCollections().first { it.any { album -> album.id == PERSONAL_ALBUM } } }
        assertTrue(repository.observeGallery().first().any { it.id == PERSONAL_PHOTO })
        assertFalse(repository.observeCollections().first().any { it.id == SHARED_ALBUM })
        assertFalse(refresh.isCompleted)

        gate.complete(Unit)
        assertFalse(withTimeout(TIMEOUT_MILLIS) { refresh.await() }.sharedAlbumsUnavailable)
        assertEquals(setOf(PERSONAL_ALBUM, SHARED_ALBUM), repository.observeCollections().first().map { it.id }.toSet())
        assertEquals(setOf(PERSONAL_PHOTO, SHARED_PHOTO), repository.observeGallery().first().map { it.id }.toSet())
        assertEquals(
            listOf(RefreshStep.LIBRARY, RefreshStep.RECENTLY_DELETED, RefreshStep.HIDDEN, RefreshStep.ALBUMS,
                RefreshStep.PUBLISH, RefreshStep.SHARED_ALBUMS, RefreshStep.PUBLISH_SHARED),
            steps.map { it.first },
        )
        assertEquals(1, steps.single { it.first == RefreshStep.SHARED_ALBUMS }.second.itemCount)
    }

    @Test
    fun throttledSharedAlbumsWaitAndAskAgain() = runBlocking {
        val source = Source().apply { sharedThrottles = 2 }

        assertFalse(repository(source).refresh(false).sharedAlbumsUnavailable)

        assertEquals(listOf(2_000L, 4_000L), pauses)
        assertEquals(listOf(Triple(RefreshStep.SHARED_ALBUMS, 1, 2_000L), Triple(RefreshStep.SHARED_ALBUMS, 2, 4_000L)), throttles)
        val shared = steps.single { it.first == RefreshStep.SHARED_ALBUMS }.second
        assertEquals(RefreshStepResult("success", throttleWaits = 2, throttleWaitMillis = 6_000L, itemCount = 1), shared)
        assertTrue(database.libraryDao().observeCollections().first().any { it.collectionId == SHARED_ALBUM })
    }

    private class Throttled : IOException("Throttled"), ThrottledFailure {
        override val retryAfterMillis: Long? = null
    }

    private class Source : CloudCatalogSource {
        override val accountLabel = ACCOUNT
        var beforeShared: suspend () -> Unit = {}
        var sharedThrottles = 0

        private fun personal() = RemoteMediaRecord(PERSONAL_PHOTO, "IMG_1.JPG", 1, 10, 10, "rev-1", 0, 0,
            masterRecordName = "master-1", assetRecordName = "asset-1")

        override suspend fun captureSyncToken(): String? = null
        override suspend fun libraryItemCount() = 1
        override suspend fun libraryRecords(assetRecordNames: List<String>) = LibraryLookup(listOf(personal()), emptySet())
        override suspend fun setFavorite(mediaId: String, favorite: Boolean) = Unit
        override suspend fun fetchPage(cursor: String?, limit: Int) = CloudCatalogPage(listOf(personal()), null, "rank:0")
        override suspend fun changes(token: String, known: KnownCloudRecords) = CloudChanges(emptyList(), emptySet(), token, false)
        override suspend fun hiddenMedia() = emptyList<RemoteMediaRecord>()
        override suspend fun recentlyDeleted() = emptyList<RemoteMediaRecord>()
        override suspend fun collections() =
            CollectionSnapshot(listOf(GalleryCollection(PERSONAL_ALBUM, "Trips")), mapOf(PERSONAL_ALBUM to setOf(PERSONAL_PHOTO)))
        override suspend fun sharedAlbums(): SharedCatalogSnapshot {
            beforeShared()
            if (sharedThrottles > 0) { sharedThrottles--; throw Throttled() }
            val photo = RemoteMediaRecord(SHARED_PHOTO, "shared.JPG", 2, 10, 10, "rev-s", 0, 0)
            val album = GalleryCollection(SHARED_ALBUM, "Family", shared = SharedAlbumInfo(SharedAlbumGeneration.LEGACY, SharedAlbumRole.VIEWER))
            return SharedCatalogSnapshot(listOf(photo), CollectionSnapshot(listOf(album), mapOf(SHARED_ALBUM to setOf(SHARED_PHOTO))))
        }
        override suspend fun writePreview(mediaId: String, output: OutputStream) = output.write(byteArrayOf(1))
        override suspend fun writeOriginal(mediaId: String, output: OutputStream) = output.write(byteArrayOf(1, 2))
    }

    private companion object {
        const val ACCOUNT = "account-a"
        const val PERSONAL_PHOTO = "icloud:$ACCOUNT:asset-1"
        const val SHARED_PHOTO = "shared:$ACCOUNT:album-1:photo-1"
        const val PERSONAL_ALBUM = "personal-album"
        const val SHARED_ALBUM = "shared-album"
        const val TIMEOUT_MILLIS = 10_000L
    }
}
