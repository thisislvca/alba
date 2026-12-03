package me.lvca.alba.engine.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.companion.*
import me.lvca.alba.engine.database.*
import me.lvca.alba.engine.model.*
import me.lvca.alba.engine.source.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class LibraryFeaturesTest {
    @Test fun incrementalRefreshKeepsCachesAndFailedSnapshotKeepsVisibleState() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
        var revision = "one"; var fingerprint = "bytes"; var failCollections = false; var deleted = false; var expireOnce = false
        fun item() = RemoteMediaRecord("item", "photo.jpg", 10, 10, 10, revision, 0, 0,
            masterRecordName = "master", assetRecordName = "asset", resourceFingerprint = fingerprint)
        val library = FakeCloudSource(accountLabel = "a").apply {
            collections = CollectionSnapshot(listOf(GalleryCollection("album", "Trip")),
                mapOf("album" to setOf("item"), GalleryQuery.FAVORITES to setOf("item")))
            original = byteArrayOf(1, 2)
        }
        // A snapshot first, then the change feed, which can expire and ask for a fresh snapshot.
        val source = object : CloudCatalogSource by library {
            override suspend fun captureSyncToken() = "start"
            override suspend fun fetchPage(cursor: String?, limit: Int) = library.apply { records.clear(); records += item() }.fetchPage(cursor, limit)
            override suspend fun changes(token: String, known: KnownCloudRecords): CloudChanges {
                if (expireOnce) { expireOnce = false; throw CatalogResetRequired() }
                return CloudChanges(if (deleted) emptyList() else listOf(item()), if (deleted) setOf("asset") else emptySet(), "end", false)
            }
            override suspend fun collections(): CollectionSnapshot {
                if (failCollections) error("network interrupted")
                return library.collections
            }
        }
        val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { it.clearAll() }
        val repository = DefaultGalleryRepository(db, source, null, cache)
        try {
            repository.refresh(false)
            repository.keepOriginalOffline("item")
            // The fake has no playback endpoint: these bytes must come from the private original.
            repository.openPlayback("item", 1, 1).use { read ->
                assertEquals(1L, read.length)
                assertEquals(2, read.input.read())
                assertEquals(-1, read.input.read())
            }
            assertTrue(runCatching { repository.openPlayback("item", -1, -1) }.isFailure)
            revision = "metadata-only"
            repository.refresh(false)
            assertEquals(1, library.fetches)
            assertEquals(MediaAvailability.ORIGINAL_CACHED, repository.observeGallery().first().single().availability)
            assertTrue(repository.observeGallery(GalleryQuery(collectionId = GalleryQuery.FAVORITES)).first().single().isFavorite)
            failCollections = true
            deleted = true
            assertTrue(runCatching { repository.refresh(false) }.isFailure)
            assertEquals(1, repository.observeGallery().first().size)
            failCollections = false
            deleted = false
            expireOnce = true
            repository.refresh(false)
            assertEquals(2, library.fetches)
            fingerprint = "new-bytes"
            repository.refresh(false)
            assertEquals(MediaAvailability.CLOUD_ONLY, repository.observeGallery().first().single().availability)
            deleted = true
            repository.refresh(false)
            assertTrue(repository.observeGallery().first().isEmpty())
        } finally { db.close(); cache.clearAll() }
    }

    @Test fun batchFailuresAreIsolatedAndDownloadsAreBounded() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AlbaDatabase::class.java).build()
        var account = "a"
        var fail = true
        val active = AtomicInteger(); val maximum = AtomicInteger()
        val gallery = object : OfflineMediaStore {
            override suspend fun keepOriginalOffline(mediaId: String) {
                val count = active.incrementAndGet(); maximum.updateAndGet { maxOf(it, count) }
                try { delay(20); if (mediaId == "bad" && fail) error("failed") } finally { active.decrementAndGet() }
            }
            override suspend fun removeCachedOriginal(mediaId: String) = Unit
        }
        val photos = java.lang.reflect.Proxy.newProxyInstance(PhotoCompanion::class.java.classLoader, arrayOf(PhotoCompanion::class.java)) { _, _, _ -> error("No uploads expected") } as PhotoCompanion
        try {
            val actions = GalleryBatchActions(db.libraryDao(), gallery, photos) { account }
            val id = actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("one", "two", "bad", "one"))
            actions.runPending()
            assertEquals(3, actions.observe().first().size)
            assertEquals(2, actions.observe().first().count { it.status == BatchItemState.DONE })
            assertTrue(maximum.get() <= 2)
            fail = false; actions.retry(id); actions.runPending()
            assertTrue(actions.observe().first().all { it.status == BatchItemState.DONE })
            actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("old-account"))
            account = "b"; actions.runPending()
            assertEquals(BatchItemState.STOPPED, actions.observe().first().last().status)
            db.libraryDao().putBatches(listOf(BatchItemEntity("restart", "uncertain-upload", "b", "UPLOAD", "RUNNING", null, Long.MAX_VALUE)))
            actions.runPending()
            assertEquals(BatchItemState.NEEDS_ATTENTION, actions.observe().first().last().status)
            actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("same-account-new-login"))
            actions.cancelActive()
            assertTrue(db.libraryDao().pendingBatches().isEmpty())
        } finally { db.close() }
    }
}
