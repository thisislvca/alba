package me.lvca.alba.engine.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.model.*
import me.lvca.alba.engine.source.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.OutputStream

@RunWith(AndroidJUnit4::class)
class SharedGalleryRepositoryTest {
    @Test fun firstRefreshStillPublishesPersonalPhotosWhenSharedServiceIsUnavailable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
        val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE })
        val source = Source().apply { offline = true }
        val repo = DefaultGalleryRepository(db, source, null, cache)
        try {
            assertTrue(repo.refresh(false).sharedAlbumsUnavailable)
            assertEquals("icloud:test:asset", repo.observeGallery().first().single().id)
            assertEquals("personal-album", repo.observeCollections().first().single().id)
            source.offline = false
            assertFalse(repo.refresh(false).sharedAlbumsUnavailable)
            assertEquals(2, repo.observeGallery().first().size)
        } finally { cache.clearAll(); db.close() }
    }
    @Test fun offlineSharedCopiesSurviveErrorsAndNeverEnterPersonalChangesOrEdits() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
        val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { it.clearAll() }
        val source = Source()
        val repo = DefaultGalleryRepository(db, source, null, cache)
        try {
            repo.refresh(false)
            val initial = repo.observeGallery().first()
            assertEquals(2, initial.size)
            assertEquals(listOf("icloud:test:asset"), GalleryQuery().apply(initial).map { it.id })
            assertEquals(1, GalleryQuery(collectionId = Source.ALBUM).apply(initial).size)
            repo.keepOriginalOffline(Source.SHARED)
            source.offline = true
            source.personalName = "Updated personal photo.jpg"
            assertTrue(repo.refresh(false).sharedAlbumsUnavailable)
            assertEquals(source.personalName, repo.observeGallery().first().first { it.id == "icloud:test:asset" }.fileName)
            var media = repo.observeGallery().first().first { it.id == Source.SHARED }
            assertEquals(MediaAvailability.ORIGINAL_CACHED, media.availability)
            assertEquals(SharedAlbumGeneration.LEGACY, repo.observeCollections().first().first { it.id == Source.ALBUM }.shared!!.generation)
            assertTrue(runCatching { repo.setFavorite(Source.SHARED, true) }.isFailure)
            assertTrue(runCatching { repo.setCloudTrashed(listOf(Source.SHARED), true) }.isFailure)
            assertTrue(runCatching { repo.addToAlbum("personal-album", listOf(Source.SHARED)) }.isFailure)
            assertTrue(runCatching { repo.deleteAlbum(Source.ALBUM) }.isFailure)
            assertEquals(0, source.edits)
            source.offline = false
            repo.refresh(false)
            // The shared copy has the same record names as the personal photo; only the personal one is known.
            assertEquals(listOf("asset"), source.known)
            media = repo.observeGallery().first().first { it.id == Source.SHARED }
            assertEquals(MediaAvailability.ORIGINAL_CACHED, media.availability)
            val path = requireNotNull(media.originalReference)
            source.revoked = true
            repo.refresh(false)
            assertFalse(repo.observeGallery().first().any { it.id == Source.SHARED })
            assertFalse(java.io.File(path).exists())
        } finally { cache.clearAll(); db.close() }
    }
    @Test fun aRefreshKeepsSharedAlbumsThatDidNotChangeAndReadsThemAllAgainADayLater() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
        val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { it.clearAll() }
        fun photo(id: String) = RemoteMediaRecord(id, "$id.jpg", 1000, 640, 480, "rev-$id", 0, 0)
        fun album(id: String) = GalleryCollection(id, id, shared = SharedAlbumInfo(SharedAlbumGeneration.MODERN, SharedAlbumRole.VIEWER))
        val a = "shared:test:private:owner:a"; val b = "shared:test:private:owner:b"
        val asked = mutableListOf<String?>()
        var answer: (String?) -> SharedCatalogSnapshot = { SharedCatalogSnapshot(listOf(photo("$a:1"), photo("$b:1")),
            CollectionSnapshot(listOf(album(a), album(b)), mapOf(a to setOf("$a:1"), b to setOf("$b:1"))), changeToken = "t1") }
        val source = object : CloudCatalogSource by FakeCloudSource() {
            override suspend fun sharedAlbums(since: String?) = answer(since).also { asked += since }
        }
        var clock = 1_000_000L
        val repo = DefaultGalleryRepository(db, source, null, cache, now = { clock })
        suspend fun shared() = repo.observeGallery().first().filter { it.isShared }.map { it.id }.toSet()
        try {
            repo.refresh(false)
            assertEquals(setOf("$a:1", "$b:1"), shared())

            // Only b changed: a is kept as stored, b's photos are replaced.
            answer = { SharedCatalogSnapshot(listOf(photo("$b:2")), CollectionSnapshot(listOf(album(b)), mapOf(b to setOf("$b:2"))),
                unchanged = setOf(a), changeToken = "t2") }
            clock += 60_000; repo.refresh(false)
            assertEquals("t1", asked.last())
            assertEquals(setOf("$a:1", "$b:2"), shared())
            assertEquals(setOf(a, b), repo.observeCollections().first().filter { it.shared != null }.map { it.id }.toSet())

            // An album said to be unchanged that the catalog does not have reads every album again.
            answer = { since -> if (since == null) SharedCatalogSnapshot(listOf(photo("$a:1")), CollectionSnapshot(listOf(album(a)),
                mapOf(a to setOf("$a:1"))), changeToken = "t3") else SharedCatalogSnapshot(emptyList(), CollectionSnapshot(emptyList(), emptyMap()),
                unchanged = setOf(a, "shared:test:private:owner:unknown"), changeToken = "t9") }
            clock += 60_000; repo.refresh(false)
            assertEquals(listOf("t2", null), asked.takeLast(2))
            assertEquals(setOf("$a:1"), shared())

            // A day after the last whole read, every album is read whole again.
            clock += RECONCILE_MILLIS; repo.refresh(false)
            assertEquals(null, asked.last())
        } finally { cache.clearAll(); db.close() }
    }

    @Test fun directPhoneContributionStagesValidatedOriginalWithoutPersonalBackupProof() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
        val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { it.clearAll() }
        val image = android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream().also { image.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        image.recycle()
        val source = Source().apply { contributor = true }
        val device = object : DeviceCatalogSource {
            override suspend fun scanImages() = listOf(DeviceMediaRecord("device:test", "phone.jpg", 1000, 8, 8, "content://media/external/images/media/1", "revision", byteCount = bytes.size.toLong()))
            override suspend fun writeOriginal(contentUri: String, output: OutputStream): DeviceOriginalEvidence {
                assertEquals("content://media/external/images/media/1", contentUri); output.write(bytes)
                return DeviceOriginalEvidence(bytes.size.toLong(), "unused")
            }
        }
        val repo = DefaultGalleryRepository(db, source, device, cache)
        try {
            repo.refresh(true)
            repo.contributeToSharedAlbum(Source.ALBUM, listOf("device:test"), java.util.UUID.randomUUID().toString())
            assertArrayEquals(bytes, source.uploaded)
            assertTrue(repo.observeGallery().first().any { it.id == "device:test" })
            assertEquals(1, repo.observeGallery().first().count { it.isShared })
            assertEquals(0, source.edits)
        } finally { cache.clearAll(); db.close() }
    }

    /** One personal photo and a Family shared album holding a copy with the same record names; edits are the library's. */
    private class Source(private val library: FakeCloudSource = FakeCloudSource()) : CloudCatalogSource by library {
        var contributor = false; var uploaded = byteArrayOf()
        var offline = false; var revoked = false; var known = emptyList<String>(); var personalName = "same.jpg"
        val edits get() = library.edits.size
        private fun record(id: String) = RemoteMediaRecord(id, if(id == "icloud:test:asset") personalName else "same.jpg", 1000, 640, 480, "m:a", 0, 0,
            masterRecordName = "master", assetRecordName = "asset", resourceFingerprint = "bytes")
        override suspend fun fetchPage(cursor: String?, limit: Int) = CloudCatalogPage(listOf(record("icloud:test:asset")), null, "token")
        override suspend fun captureSyncToken() = "token"
        override suspend fun changes(token: String, known: me.lvca.alba.engine.source.KnownCloudRecords): CloudChanges {
            this.known = known.assetRecordNames("master")
            return CloudChanges(listOf(record("icloud:test:asset")), emptySet(), "token", false)
        }
        init { library.collections = CollectionSnapshot(listOf(GalleryCollection("personal-album", "Personal")), emptyMap()) }
        override suspend fun sharedAlbums(since: String?): SharedCatalogSnapshot {
            if(offline) throw java.io.IOException("offline")
            if(revoked) return SharedCatalogSnapshot(emptyList(), CollectionSnapshot(emptyList(), emptyMap()))
            return SharedCatalogSnapshot(listOf(record(SHARED)), CollectionSnapshot(listOf(GalleryCollection(ALBUM, "Family",
                shared = SharedAlbumInfo(SharedAlbumGeneration.LEGACY, if(contributor) SharedAlbumRole.CONTRIBUTOR else SharedAlbumRole.VIEWER))), mapOf(ALBUM to setOf(SHARED))))
        }
        override suspend fun uploadSharedPhoto(id: String, fileName: String, source: OneShotUploadSource, operationId: String, caption: String): Boolean {
            assertEquals(ALBUM, id); assertEquals("phone.jpg", fileName)
            uploaded = source.openOnce().use { it.readBytes() }
            assertEquals(source.byteCount, uploaded.size.toLong())
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(uploaded).joinToString("") { "%02x".format(it) }, source.sha256Hex)
            assertTrue(runCatching { source.openOnce() }.isFailure)
            return true
        }
        companion object { const val ALBUM = "shared:test:legacy:owner:album"; const val SHARED = "$ALBUM:asset" }
    }
}
