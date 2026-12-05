package me.lvca.alba.engine.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.lvca.alba.engine.cache.*
import me.lvca.alba.engine.companion.*
import me.lvca.alba.engine.database.*
import me.lvca.alba.engine.model.*
import me.lvca.alba.engine.source.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.ConcurrentHashMap

@RunWith(AndroidJUnit4::class)
class GalleryDownloadControlsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun database() = Room.inMemoryDatabaseBuilder(context, AlbaDatabase::class.java).build()
    private fun photos() = java.lang.reflect.Proxy.newProxyInstance(PhotoCompanion::class.java.classLoader,
        arrayOf(PhotoCompanion::class.java)) { _, _, _ -> error("No upload should be invoked") } as PhotoCompanion
    private fun uploadPhotos(
        staged: MutableList<String>,
        limits: MutableList<Int>,
        hasPending: () -> Boolean = { false },
        onUploadRun: (Int) -> Unit = {},
    ) =
        java.lang.reflect.Proxy.newProxyInstance(PhotoCompanion::class.java.classLoader, arrayOf(PhotoCompanion::class.java)) { _, method, args ->
            when (method.name) {
                "uploadDeviceMedia" -> {
                    val mediaId = args!![0] as String
                    staged += mediaId
                    UploadTicket(TransferId("transfer-$mediaId"))
                }
                "hasPendingUserUploads" -> hasPending()
                "runUserUploads" -> {
                    val concurrency = args?.firstOrNull { it is Int } as? Int ?: MAX_UPLOADS_IN_FLIGHT
                    limits += concurrency
                    onUploadRun(concurrency)
                    null
                }
                else -> error("Unexpected photo operation: ${method.name}")
            }
        } as PhotoCompanion
    private fun gallery(download: suspend (String) -> Unit = {}) = object : OfflineMediaStore {
        override suspend fun keepOriginalOffline(mediaId: String) = download(mediaId)
        override suspend fun removeCachedOriginal(mediaId: String) = Unit
    }

    @Test fun boundedPassLeavesRemainingRowsForTheNextPass() = runBlocking {
        val db = database()
        val calls = ConcurrentHashMap.newKeySet<String>()
        val actions = GalleryBatchActions(db.libraryDao(), gallery { calls += it }, photos()) { "account" }
        try {
            actions.enqueue(BatchAction.KEEP_OFFLINE, (1..10).map { "photo-$it" })
            assertTrue(actions.runPending(limit = 3))
            assertEquals(3, calls.size)
            assertEquals(7, db.libraryDao().pendingBatches().size)
            while (actions.runPending(limit = 3)) Unit
            assertEquals(10, calls.size)
            assertFalse(actions.hasPending())
        } finally { db.close() }
    }

    @Test fun largeUploadBatchKeepsItsRandomRampAcrossRestartThenUsesFullConcurrency() = runBlocking {
        val db = database()
        val staged = java.util.Collections.synchronizedList(mutableListOf<String>())
        val limits = mutableListOf<Int>()
        val actions = GalleryBatchActions(db.libraryDao(), gallery(), uploadPhotos(staged, limits)) { "account" }
        try {
            val firstBatch = actions.enqueue(BatchAction.UPLOAD, (1..30).map { "first-%02d".format(it) })
            val secondBatch = actions.enqueue(BatchAction.UPLOAD, (1..30).map { "second-%02d".format(it) })
            val firstPlan = requireNotNull(uploadRampPlan(firstBatch, 30))
            val secondPlan = requireNotNull(uploadRampPlan(secondBatch, 30))
            assertEquals(firstPlan, uploadRampPlan(firstBatch, 30))
            assertEquals(secondPlan, uploadRampPlan(secondBatch, 30))
            assertNull(uploadRampPlan(firstBatch, 25))
            assertTrue(firstPlan.firstStagePercent in 50..75)
            assertEquals((30 * firstPlan.firstStagePercent + 99) / 100, firstPlan.firstStageItemCount)
            assertEquals((firstPlan.firstStagePercent * MAX_UPLOADS_IN_FLIGHT / 100).coerceAtLeast(1), firstPlan.firstStageConcurrency)

            assertTrue(actions.runPending())
            assertEquals(firstPlan.firstStageItemCount, staged.size)
            assertTrue(staged.all { it.startsWith("first-") })
            assertEquals(listOf(firstPlan.firstStageConcurrency), limits)

            val restarted = GalleryBatchActions(db.libraryDao(), gallery(), uploadPhotos(staged, limits)) { "account" }
            assertTrue(restarted.runPending())
            assertEquals(30, staged.size)
            assertTrue(staged.all { it.startsWith("first-") })
            assertTrue(restarted.runPending())
            assertEquals(30 + secondPlan.firstStageItemCount, staged.size)
            assertTrue(staged.drop(30).all { it.startsWith("second-") })
            assertFalse(restarted.runPending())
            assertEquals(60, staged.size)
            assertEquals(
                listOf(firstPlan.firstStageConcurrency, MAX_UPLOADS_IN_FLIGHT, secondPlan.firstStageConcurrency, MAX_UPLOADS_IN_FLIGHT),
                limits,
            )
            assertTrue(restarted.observe().first().all { it.status == BatchItemState.DONE })
        } finally { db.close() }
    }

    @Test fun smallUploadBatchDoesNotUseTheLargeBatchRamp() = runBlocking {
        val db = database()
        val staged = mutableListOf<String>()
        val limits = mutableListOf<Int>()
        val actions = GalleryBatchActions(db.libraryDao(), gallery(), uploadPhotos(staged, limits)) { "account" }
        try {
            actions.enqueue(BatchAction.UPLOAD, (1..25).map { "photo-$it" })
            assertFalse(actions.runPending())
            assertEquals(25, staged.size)
            assertTrue(limits.isEmpty())
        } finally { db.close() }
    }

    @Test fun resumingTheFirstStageNeverFlushesItsPendingUploadsAtFullConcurrency() = runBlocking {
        val db = database()
        val staged = mutableListOf<String>()
        val limits = mutableListOf<Int>()
        var pendingUploads = true
        val photos = uploadPhotos(staged, limits, hasPending = { pendingUploads }, onUploadRun = { pendingUploads = false })
        val actions = GalleryBatchActions(db.libraryDao(), gallery(), photos) { "account" }
        try {
            val batchId = actions.enqueue(BatchAction.UPLOAD, (1..30).map { "photo-$it" })
            val plan = requireNotNull(uploadRampPlan(batchId, 30))
            assertTrue(actions.runPending())
            assertEquals(plan.firstStageItemCount, staged.size)
            assertEquals(listOf(plan.firstStageConcurrency, plan.firstStageConcurrency), limits)
        } finally { db.close() }
    }

    @Test fun localCleanupDoesNotStartQueuedNetworkTransfers() = runBlocking {
        val db = database()
        val actions = GalleryBatchActions(db.libraryDao(), gallery { error("Network work must stay queued") }, photos()) { "account" }
        try {
            val download = actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("download"))
            val cleanup = actions.enqueue(BatchAction.REMOVE_CACHE, listOf("cached"))
            assertFalse(actions.runPending(localOnly = true))
            val rows = actions.observe().first()
            assertEquals(BatchItemState.DONE, rows.single { it.batchId == cleanup }.status)
            assertEquals(BatchItemState.WAITING, rows.single { it.batchId == download }.status)
            assertTrue(actions.hasPending())
        } finally { db.close() }
    }

    @Test fun cancelKeepsCompletedItemsAndDoesNotCancelAnotherBatchOrReplayOnRestart() = runBlocking {
        val db = database()
        val calls = ConcurrentHashMap.newKeySet<String>()
        val gallery = gallery { id -> calls += id; if (id in setOf("01-running", "02-running", "03-waiting")) awaitCancellation() }
        val actions = GalleryBatchActions(db.libraryDao(), gallery, photos()) { "account" }
        var run: Job? = null
        try {
            val id = actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("00-completed", "01-running", "02-running", "03-waiting"))
            run = launch { actions.runPending() }
            withTimeout(5_000) { actions.observe().first { rows -> rows.any { it.mediaId == "00-completed" && it.status == BatchItemState.DONE } && rows.count { it.status == BatchItemState.RUNNING } == 2 } }
            val other = actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("unrelated"))
            actions.cancelDownload(id)
            run.join()
            val canceled = actions.observe().first().filter { it.batchId == id }
            assertEquals(1, canceled.count { it.status == BatchItemState.DONE })
            assertEquals(3, canceled.count { it.status == BatchItemState.CANCELED })
            assertFalse(calls.contains("03-waiting"))
            val restarted = GalleryBatchActions(db.libraryDao(), gallery, photos()) { "account" }
            restarted.runPending()
            assertEquals(BatchItemState.DONE, restarted.observe().first().single { it.batchId == other }.status)
            assertFalse(calls.contains("03-waiting"))
            val queued = restarted.enqueue(BatchAction.KEEP_OFFLINE, listOf("never-start"))
            restarted.cancelDownload(queued); restarted.runPending()
            assertFalse(calls.contains("never-start"))
        } finally { run?.cancelAndJoin(); db.close() }
    }

    @Test fun cancelAllStopsRunningAndQueuedItemsButKeepsCompletedItemsAfterRestart() = runBlocking {
        val db = database()
        val calls = ConcurrentHashMap.newKeySet<String>()
        val gallery = gallery { id -> calls += id; if (id != "00-completed") awaitCancellation() }
        val actions = GalleryBatchActions(db.libraryDao(), gallery, photos()) { "account" }
        var run: Job? = null
        try {
            actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("00-completed", "01-running", "02-running", "03-waiting"))
            run = launch { actions.runPending() }
            withTimeout(5_000) { actions.observe().first { rows -> rows.any { it.status == BatchItemState.DONE } && rows.count { it.status == BatchItemState.RUNNING } == 2 } }
            actions.enqueue(BatchAction.KEEP_OFFLINE, listOf("04-queued"))
            actions.cancelActive()
            run.join()
            val restarted = GalleryBatchActions(db.libraryDao(), gallery, photos()) { "account" }
            assertFalse(restarted.runPending())
            val rows = restarted.observe().first()
            assertEquals(1, rows.count { it.status == BatchItemState.DONE })
            assertEquals(4, rows.count { it.status == BatchItemState.STOPPED })
            assertFalse(calls.contains("03-waiting"))
            assertFalse(calls.contains("04-queued"))
        } finally { run?.cancelAndJoin(); db.close() }
    }

    @Test fun phoneExportRetriesKnownFailuresButNeverReplaysAnInterruptedPublication() = runBlocking {
        val db = database()
        val calls = mutableListOf<String>()
        var fail = true
        val actions = GalleryBatchActions(db.libraryDao(), gallery(), photos(), saveToPhone = { id ->
            synchronized(calls) { calls += id }; if (id == "bad" && fail) error("failed before publication")
        }) { "account" }
        try {
            val id = actions.enqueue(BatchAction.SAVE_TO_PHONE, listOf("good", "bad"))
            actions.runPending()
            assertEquals(1, actions.observe().first().count { it.status == BatchItemState.DONE })
            fail = false; actions.retry(id); actions.runPending()
            assertEquals(1, calls.count { it == "good" })
            assertEquals(2, calls.count { it == "bad" })
            db.libraryDao().putBatches(listOf(BatchItemEntity("interrupted", "uncertain", "account", "SAVE_TO_PHONE", "RUNNING", null, Long.MAX_VALUE)))
            actions.runPending()
            assertEquals(BatchItemState.NEEDS_ATTENTION, actions.observe().first().single { it.batchId == "interrupted" }.status)
            assertFalse(calls.contains("uncertain"))
        } finally { db.close() }
    }

    @Test fun lowSpaceAndCancellationNeverReplaceCompletedBytesOrLeavePartialFiles() = runBlocking {
        var available = Long.MAX_VALUE
        val cache = MediaFileCache(context, availableBytes = { available })
        cache.clearAll()
        try {
            val original = cache.writeAtomically("same", "original") { it.write(byteArrayOf(1, 2, 3)) }
            val failure = runCatching { cache.writeAtomically("same", "original") {
                it.write(ByteArray(256 * 1024)); available = 0; it.write(ByteArray(256 * 1024))
            } }.exceptionOrNull()
            assertTrue(failure is InsufficientStorageException)
            assertArrayEquals(byteArrayOf(1, 2, 3), original.readBytes())
            assertTrue(original.parentFile!!.listFiles()!!.none { it.extension == "tmp" })
            available = Long.MAX_VALUE
            val started = CompletableDeferred<Unit>()
            val job = launch { cache.writeAtomically("canceled", "preview") { it.write(byteArrayOf(4)); started.complete(Unit); awaitCancellation() } }
            started.await(); job.cancelAndJoin()
            assertEquals(0L, cache.usage().previewBytes)
            assertArrayEquals(byteArrayOf(1, 2, 3), original.readBytes())
            assertTrue(java.io.File(context.filesDir, "gallery_previews").listFiles()!!.isEmpty())
        } finally { cache.clearAll() }
    }

    @Test fun cleanupSeparatesThumbnailsViewingCacheAndOfflineOriginals() = runBlocking {
        val db = database()
        val cache = MediaFileCache(context, availableBytes = { Long.MAX_VALUE }).also { it.clearAll() }
        val source = FakeCloudSource(listOf(RemoteMediaRecord("photo", "photo.jpg", 1, 10, 10, "one", 0, 0)), accountLabel = "account")
            .apply { original = byteArrayOf(2, 3) }
        val repository = DefaultGalleryRepository(db, source, null, cache)
        try {
            repository.refresh(false); repository.ensurePreview("photo"); repository.ensureViewer("photo"); repository.keepOriginalOffline("photo")
            assertEquals(1L, repository.localStorageUsage().previewBytes)
            assertTrue(repository.localStorageUsage().viewerBytes > 0)
            repository.clearLocalMedia(LocalMediaCategory.VIEWERS)
            assertEquals(0L, repository.localStorageUsage().viewerBytes)
            var item = repository.observeGallery().first().single()
            assertNotNull(item.previewReference); assertNotNull(item.originalReference); assertNull(item.viewerReference)
            repository.clearLocalMedia(LocalMediaCategory.PREVIEWS)
            item = repository.observeGallery().first().single()
            assertNull(item.previewReference); assertNotNull(item.originalReference)
            repository.clearLocalMedia(LocalMediaCategory.ORIGINALS)
            assertEquals(MediaAvailability.CLOUD_ONLY, repository.observeGallery().first().single().availability)
            repository.ensurePreview("photo")
            assertNotNull(repository.observeGallery().first().single().previewReference)
        } finally { db.close(); cache.clearAll() }
    }
}
