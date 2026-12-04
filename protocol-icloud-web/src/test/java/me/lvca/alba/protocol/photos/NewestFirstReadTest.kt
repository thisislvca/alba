package me.lvca.alba.protocol.photos

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.lvca.alba.engine.source.CloudCatalogPage
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.protocol.network.AppleHttpRequest
import me.lvca.alba.protocol.network.AppleHttpResponse
import me.lvca.alba.protocol.testing.FakeAppleTransport
import me.lvca.alba.protocol.testing.testSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading the library newest first. The main feed's index is queried `DESCENDING` from its newest rank, as pyicloud
 * pages a `DESCENDING` album; Apple's own clients are not known to, so every answer has to prove the order, and an
 * answer that does not leaves the read to start oldest first, as before.
 */
class NewestFirstReadTest {
    @Test fun aLibraryReadsNewestFirstThenChecksAboveTheCountItStartedWith() = runBlocking {
        val transport = LibraryTransport(count = 5)
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })

        val ids = readAll(source, source.fetchNewestFirstPage(total = 5, limit = 2))

        assertEquals(listOf(4, 3, 2, 1, 0).map(::id), ids)
        assertEquals(listOf("DESCENDING" to 4, "DESCENDING" to 2, "DESCENDING" to 0, "ASCENDING" to 5), transport.queries)
    }

    @Test fun aCountBelowTheLibraryStillReadsEveryItem() = runBlocking {
        // The count index said 3 of 5: the newest two rank above it, and the read ends with them, oldest first.
        val transport = LibraryTransport(count = 5)
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })

        val ids = readAll(source, source.fetchNewestFirstPage(total = 3, limit = 2))

        assertEquals(listOf(2, 1, 0, 3, 4).map(::id), ids)
    }

    @Test fun aServerThatIgnoresTheDirectionIsNotTrusted() = runBlocking {
        // Ascending from the last rank: one item where two were asked for.
        val source = LiveICloudCatalogSource(LibraryTransport(count = 5, ignoresDirection = true), sessionProvider = { SESSION })
        assertNull(source.fetchNewestFirstPage(total = 5, limit = 2))
    }

    @Test fun aPageWhoseDatesRiseIsNotTrusted() = runBlocking {
        val source = LiveICloudCatalogSource(LibraryTransport(count = 5, risingDescending = true), sessionProvider = { SESSION })
        assertNull(source.fetchNewestFirstPage(total = 5, limit = 2))
    }

    @Test fun aRefusedDirectionIsNotAnError() = runBlocking {
        val source = LiveICloudCatalogSource(LibraryTransport(count = 5, refusesDescending = true), sessionProvider = { SESSION })
        assertNull(source.fetchNewestFirstPage(total = 5, limit = 2))
    }

    @Test fun aCountAboveTheLibraryIsNotTrusted() = runBlocking {
        val source = LiveICloudCatalogSource(LibraryTransport(count = 5), sessionProvider = { SESSION })
        assertNull(source.fetchNewestFirstPage(total = 9, limit = 2))
    }

    @Test fun aLaterPageOutOfOrderReadsTheWholeLibraryAgainOldestFirst() = runBlocking {
        val transport = LibraryTransport(count = 5)
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })
        val first = requireNotNull(source.fetchNewestFirstPage(total = 5, limit = 2))
        transport.risingDescending = true

        val ids = readAll(source, first)

        // Nothing is lost: the newest two, then every item again from the oldest.
        assertEquals(listOf(4, 3, 0, 1, 2, 3, 4).map(::id), ids)
        assertEquals("ASCENDING" to 0, transport.queries[2])
    }

    @Test fun aNewestFirstCursorThatNoLongerDecodesIsRefused() = runBlocking {
        val source = LiveICloudCatalogSource(LibraryTransport(count = 5), sessionProvider = { SESSION })
        val error = runCatching { source.fetchPage("n:not-a-cursor", 2) }.exceptionOrNull()
        assertTrue(error is me.lvca.alba.engine.source.CatalogCursorRejected)
    }

    private suspend fun readAll(source: CloudCatalogSource, first: CloudCatalogPage?): List<String> {
        var page = requireNotNull(first)
        val ids = page.records.map { it.assetRecordName.orEmpty() }.toMutableList()
        while (true) {
            page = source.fetchPage(page.nextCursor ?: break, 2)
            ids += page.records.map { it.assetRecordName.orEmpty() }
        }
        return ids
    }

    /**
     * A library of [count] photos, rank i taken on day i. Queries page it from `startRank` up (`ASCENDING`) or down
     * (`DESCENDING`), as many photos as half the records asked for; it can misbehave as a server might.
     */
    private class LibraryTransport(
        private val count: Int,
        private val ignoresDirection: Boolean = false,
        var risingDescending: Boolean = false,
        private val refusesDescending: Boolean = false,
    ) : FakeAppleTransport() {
        val queries = mutableListOf<Pair<String, Int>>()

        override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse = when {
            request.url.contains("requestWebAccessState") -> ok("{\"isICDRSDisabled\":false}")
            request.body.orEmpty().contains("CheckIndexingState") -> ok("""{"records":[{"fields":{"state":{"value":"FINISHED"}}}]}""")
            request.url.contains("/records/query") -> page(Json.parseToJsonElement(request.body.orEmpty()).jsonObject)
            else -> error("Unexpected request: ${request.method} ${request.url}")
        }

        private fun page(body: JsonObject): AppleHttpResponse {
            val filters = body["query"]!!.jsonObject["filterBy"]!!.jsonArray.associate {
                it.jsonObject["fieldName"]!!.jsonPrimitive.content to it.jsonObject["fieldValue"]!!.jsonObject["value"]!!.jsonPrimitive
            }
            val direction = filters.getValue("direction").content
            val start = filters.getValue("startRank").int
            val size = body["resultsLimit"]!!.jsonPrimitive.int / 2
            queries += direction to start
            if (direction == "DESCENDING" && refusesDescending) {
                return AppleHttpResponse(400, emptyMap(), """{"serverErrorCode":"BAD_REQUEST","reason":"Unknown direction"}""")
            }
            val ranks = if (direction == "ASCENDING" || ignoresDirection) (start until minOf(count, start + size)).toList()
                else (start downTo maxOf(0, start - size + 1)).filter { it < count }.let { if (risingDescending) it.reversed() else it }
            val records = ranks.joinToString(",") { rank ->
                """{"recordName":"master-$rank","recordType":"CPLMaster","recordChangeTag":"m","fields":{
                    "filenameEnc":{"value":"SU1HXzAwMDEuSlBH"},"itemType":{"value":"public.jpeg"},
                    "resOriginalRes":{"value":{"downloadURL":"https://p01-content.icloud.com/download/original-$rank"}}}},
                   {"recordName":"${id(rank)}","recordType":"CPLAsset","recordChangeTag":"a","fields":{
                    "masterRef":{"value":{"recordName":"master-$rank"}},"assetDate":{"value":${DAY * (rank + 1)}}}}"""
            }
            return ok("""{"syncToken":"token","records":[$records]}""")
        }
    }

    private companion object {
        val SESSION = testSession(dsid = "123456789")
        const val DAY = 86_400_000L
        fun id(rank: Int) = "asset-$rank"
    }
}
