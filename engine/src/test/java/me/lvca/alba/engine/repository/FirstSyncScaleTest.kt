package me.lvca.alba.engine.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.source.CatalogCursorRejected
import me.lvca.alba.engine.source.CloudCatalogPage
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.engine.source.CloudChanges
import me.lvca.alba.engine.source.KnownCloudRecords
import me.lvca.alba.engine.source.LibraryLookup
import me.lvca.alba.engine.source.RemoteMediaRecord
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.OutputStream

/**
 * A first sync of a large library: the newest photos come first, and the library on screen is read again in a few
 * growing steps rather than after every page.
 *
 * Set ALBA_FIRST_SYNC_ITEMS (for example 20000) to measure a library of that size: the test then prints how long the
 * newest photos took to show, how long the sync took, and how many rows the library read in all.
 */
@RunWith(AndroidJUnit4::class)
class FirstSyncScaleTest {
    private lateinit var database: AlbaDatabase
    private lateinit var cache: MediaFileCache
    private val size = System.getenv("ALBA_FIRST_SYNC_ITEMS")?.toIntOrNull() ?: DEFAULT_SIZE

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

    @Test
    fun theNewestPhotosShowFromTheFirstPageAndTheLibraryIsReadInAFewSteps() = runBlocking {
        val run = firstSync(GeneratedLibrary(size, newestFirst = true))

        // The newest photo is in the first library shown with any photo in it.
        val firstShown = run.emissions.first { it.size > 0 }
        assertTrue(firstShown.hasNewest)
        // Every page lands, but the library is read again only as it doubles: a handful of reads for the whole sync.
        assertEquals(size, run.emissions.last().size)
        assertTrue("${run.emissions.map { it.size }} reads", run.emissions.size <= maxReads(size))
        report("newest first", run)
    }

    @Test
    fun aSourceThatCannotReadNewestFirstStillReadsTheWholeLibrary() = runBlocking {
        val run = firstSync(GeneratedLibrary(size, newestFirst = false))

        assertEquals(size, run.emissions.last().size)
        assertTrue("${run.emissions.map { it.size }} reads", run.emissions.size <= maxReads(size))
        report("oldest first", run)
    }

    private class Emission(val nanos: Long, val size: Int, val hasNewest: Boolean)
    private class Run(val emissions: List<Emission>, val syncNanos: Long)

    private suspend fun firstSync(library: GeneratedLibrary): Run = coroutineScope {
        val repository = DefaultGalleryRepository(database, library, null, cache, pause = { })
        val watching = CompletableDeferred<Unit>()
        val started = java.util.concurrent.atomic.AtomicLong()
        // Every library the screen would get, until the whole library is in: the empty one first, then the read's.
        val shown = async(Dispatchers.Default) {
            repository.observeGallery().transformWhile { items: List<GalleryMedia> ->
                emit(Emission(System.nanoTime() - started.get(), items.size, items.any { it.id == library.newestId }))
                watching.complete(Unit)
                items.size != library.count
            }.toList()
        }
        watching.await()
        started.set(System.nanoTime())
        repository.refresh(includeDeviceMedia = false)
        val syncNanos = System.nanoTime() - started.get()
        Run(shown.await().drop(1), syncNanos)
    }

    private fun report(label: String, run: Run) {
        if (System.getenv("ALBA_FIRST_SYNC_ITEMS") == null) return
        val newest = run.emissions.firstOrNull { it.hasNewest }?.nanos
        println("FirstSyncScale[$label] items=$size newestShownMs=${newest?.div(NANOS_PER_MILLI)} " +
            "syncMs=${run.syncNanos / NANOS_PER_MILLI} reads=${run.emissions.size} rowsRead=${run.emissions.sumOf { it.size }}")
    }

    /** One read per doubling up to the step cap, then one per step, plus the reads around starting and publishing. */
    private fun maxReads(size: Int): Int {
        var reads = EXTRA_READS
        var shown = PAGE
        while (shown < size) { shown += shown.coerceAtMost(MAX_STEP); reads++ }
        return reads
    }

    /**
     * [count] photos, one an hour, paged oldest first as iCloud's main feed is and, when [newestFirst], also newest
     * first. Nothing changes while it is read.
     */
    private class GeneratedLibrary(val count: Int, private val newestFirst: Boolean) : CloudCatalogSource {
        override val accountLabel = "account-a"
        private val records = List(count) { i ->
            RemoteMediaRecord("icloud:account-a:asset-$i", "IMG_$i.JPG", HOUR * i, 4, 3, "r$i", 0, 0, assetRecordName = "asset-$i")
        }
        val newestId = records.last().id

        override suspend fun captureSyncToken() = "token"
        override suspend fun libraryItemCount() = count
        override suspend fun changes(token: String, known: KnownCloudRecords) = CloudChanges(emptyList(), emptySet(), "token", false)
        override suspend fun libraryRecords(assetRecordNames: List<String>) = LibraryLookup(emptyList(), emptySet())
        override suspend fun fetchNewestFirstPage(total: Int, limit: Int) = if (newestFirst) fetchPage("n:0", limit) else null

        override suspend fun fetchPage(cursor: String?, limit: Int): CloudCatalogPage {
            val descending = cursor?.startsWith("n:") == true
            val start = cursor?.removePrefix("n:")?.toIntOrNull() ?: if (cursor == null) 0 else throw CatalogCursorRejected(cursor)
            val ordered = if (descending) records.asReversed() else records
            val end = minOf(start + limit, count)
            val next = end.takeIf { it < count }?.let { if (descending) "n:$it" else "$it" }
            return CloudCatalogPage(ordered.subList(start, end), next, "token")
        }

        override suspend fun writePreview(mediaId: String, output: OutputStream) = error("No downloads")
        override suspend fun writeOriginal(mediaId: String, output: OutputStream) = error("No downloads")
    }

    private companion object {
        const val DEFAULT_SIZE = 2_000
        const val PAGE = 100
        const val MAX_STEP = 5_000
        const val EXTRA_READS = 6
        const val HOUR = 3_600_000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
