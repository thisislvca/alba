package me.lvca.alba.protocol.photos

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.lvca.alba.engine.source.ChangedParts
import me.lvca.alba.engine.source.KnownCloudRecords
import me.lvca.alba.protocol.account.AppleSessionSnapshot
import me.lvca.alba.protocol.account.PersistedCookie
import me.lvca.alba.protocol.auth.AppleProtocolError
import me.lvca.alba.protocol.auth.AppleProtocolException
import me.lvca.alba.protocol.network.AppleHttpRequest
import me.lvca.alba.protocol.network.AppleHttpResponse
import me.lvca.alba.protocol.network.AppleHttpTransport
import me.lvca.alba.protocol.testing.FakeAppleTransport
import me.lvca.alba.protocol.testing.testSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.OutputStream

class LiveICloudCatalogSourceTest {
    @Test
    fun `authentication rejection expires the exact catalog session`() = runBlocking {
        var rejected: AppleSessionSnapshot? = null
        val transport = object : FakeAppleTransport() {
            override suspend fun execute(request: AppleHttpRequest) =
                AppleHttpResponse(401, emptyMap(), "{}")
        }
        val source = LiveICloudCatalogSource(
            transport = transport,
            sessionProvider = { SESSION },
            onSessionRejected = { rejected = it },
        )

        val error = runCatching { source.captureSyncToken() }.exceptionOrNull()

        assertTrue(error is AppleProtocolException)
        assertEquals(AppleProtocolError.SESSION_EXPIRED, (error as AppleProtocolException).error)
        assertEquals(SESSION, rejected)
    }

    @Test fun syncTokenErrorTextInsideRecordContentDoesNotResetTheCatalog() = runBlocking {
        val changes = """
            {"zones":[{"zoneID":{"zoneName":"PrimarySync"},"syncToken":"next-token","moreComing":false,"records":[
              {"recordName":"album-1","recordType":"CPLAlbum","fields":{
                "albumNameEnc":{"value":"SYNC_TOKEN_EXPIRED"},"title":{"value":"INVALID_SYNC_TOKEN"}}},
              {"recordName":"INVALID_SYNC_TOKEN","deleted":true}
            ]}]}
        """.trimIndent()
        val source = LiveICloudCatalogSource(ChangesTransport(200, changes), { SESSION })

        val result = source.changes("saved-token", me.lvca.alba.engine.source.KnownCloudRecords.NONE)

        assertEquals("next-token", result.nextToken)
        assertEquals(setOf("INVALID_SYNC_TOKEN"), result.deletedRecordNames)
        assertTrue(result.upserts.isEmpty())
    }

    @Test fun typedSyncTokenErrorsStillResetTheCatalog() = runBlocking {
        val cases = listOf(
            400 to """{"uuid":"request","serverErrorCode":"SYNC_TOKEN_EXPIRED","reason":"expired"}""",
            200 to """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"serverErrorCode":"INVALID_SYNC_TOKEN"}]}""",
            200 to """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"syncToken":"next","records":[
                {"recordName":"asset-1","serverErrorCode":"SYNC_TOKEN_EXPIRED"}]}]}""",
            410 to "{}",
            // Captured from iCloud.com on 2026-10-20: a corrupt saved token is a zone-level BAD_REQUEST with HTTP 200.
            200 to """{"zones":[{"serverErrorCode":"BAD_REQUEST","reason":"Invalid continuation format"}]}""",
        )
        for ((code, body) in cases) {
            val source = LiveICloudCatalogSource(ChangesTransport(code, body), { SESSION })
            val error = runCatching { source.changes("saved-token", me.lvca.alba.engine.source.KnownCloudRecords.NONE) }.exceptionOrNull()
            assertTrue("HTTP $code $body", error is me.lvca.alba.engine.source.CatalogResetRequired)
        }
    }

    @Test fun transientZoneErrorsKeepTheCatalogAndAskForARetry() = runBlocking {
        for (code in listOf("THROTTLED", "ZONE_BUSY", "TRY_AGAIN_LATER", "INTERNAL_ERROR")) {
            val body = """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"serverErrorCode":"$code","reason":"busy"}]}"""
            val source = LiveICloudCatalogSource(ChangesTransport(200, body), { SESSION })
            val error = runCatching { source.changes("saved-token", me.lvca.alba.engine.source.KnownCloudRecords.NONE) }.exceptionOrNull()
            assertTrue("$code: $error", error is AppleProtocolException)
            assertEquals(code, AppleProtocolError.NETWORK, (error as AppleProtocolException).error)
        }
    }

    @Test fun aReadPageThatGetsNoAnswerIsAskedOnceMore() = runBlocking {
        var unanswered = 1
        val asked = mutableListOf<AppleHttpRequest>()
        val transport = object : FakeAppleTransport() {
            override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse {
                asked += request
                if (unanswered-- > 0) throw java.net.SocketTimeoutException("timeout")
                return ok("""{"records":[]}""")
            }
        }
        val source = LiveICloudCatalogSource(transport, { SESSION })
        assertTrue(source.collections(me.lvca.alba.engine.source.CollectionPart.ALBUMS).collections.isEmpty())
        assertEquals(2, asked.size)
        // A write is never sent twice: TrashAndMembershipTest.droppedResponseIsNotRetriedAndAUserRetryReadsTheNewStateFirst.
    }

    @Test fun throttlingSaysHowLongToWaitSoALibraryReadCanBackOff() = runBlocking {
        val body = """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"serverErrorCode":"THROTTLED","retryAfter":12}]}"""
        val zone = runCatching { LiveICloudCatalogSource(ChangesTransport(200, body), { SESSION })
            .changes("saved-token", me.lvca.alba.engine.source.KnownCloudRecords.NONE) }.exceptionOrNull()
        assertEquals(12_000L, (zone as me.lvca.alba.engine.source.ThrottledFailure).retryAfterMillis)
        val failed = runCatching { LiveICloudCatalogSource(ChangesTransport(200, body.replace("THROTTLED", "INTERNAL_ERROR")), { SESSION })
            .changes("saved-token", me.lvca.alba.engine.source.KnownCloudRecords.NONE) }.exceptionOrNull()
        assertFalse(failed is me.lvca.alba.engine.source.ThrottledFailure)

        val cases = listOf(
            AppleHttpResponse(429, mapOf("retry-after" to "30"), "{}") to 30_000L,
            AppleHttpResponse(503, emptyMap(), """{"serverErrorCode":"TRY_AGAIN_LATER","retryAfter":5}""") to 5_000L,
            AppleHttpResponse(429, emptyMap(), "") to null,
        )
        for ((response, wait) in cases) {
            val transport = object : FakeAppleTransport() {
                override suspend fun execute(request: AppleHttpRequest) = response
            }
            val error = runCatching { LiveICloudCatalogSource(transport, { SESSION }).captureSyncToken() }.exceptionOrNull()
            assertTrue("HTTP ${response.code}: $error", error is me.lvca.alba.engine.source.ThrottledFailure)
            assertEquals(wait, (error as me.lvca.alba.engine.source.ThrottledFailure).retryAfterMillis)
            // Still a network problem to the user, as before.
            assertEquals(AppleProtocolError.NETWORK, (error as AppleProtocolException).error)
        }
    }

    @Test fun aRefusedSavedCursorCanStartTheReadOverButSignInThrottlingAndFirstPagesCannot() {
        val error = kotlinx.serialization.json.Json.parseToJsonElement("""{"serverErrorCode":"BAD_REQUEST","reason":"marker"}""")
            as kotlinx.serialization.json.JsonObject
        assertTrue(CloudKitErrors.cursorRejection(400, null, resumed = true) is me.lvca.alba.engine.source.CatalogCursorRejected)
        assertTrue(CloudKitErrors.cursorRejection(410, null, resumed = true) is me.lvca.alba.engine.source.CatalogCursorRejected)
        assertTrue(CloudKitErrors.cursorRejection(200, error, resumed = true) is me.lvca.alba.engine.source.CatalogCursorRejected)
        for (code in listOf(401, 403, 429, 500, 503)) assertNull("HTTP $code", CloudKitErrors.cursorRejection(code, null, resumed = true))
        assertNull(CloudKitErrors.cursorRejection(400, error, resumed = false))
    }

    /**
     * A photo added since the last refresh comes as a new CPLMaster and CPLAsset; Alba stores neither yet. The change is
     * an upsert, not a reason to read all 12,000 photos again, and a master with no library asset changes nothing.
     */
    @Test fun aNewPhotoIsAChangeNotAFullRead() = runBlocking {
        val records = PHOTO_PAGE.substringAfter("\"records\":[").substringBeforeLast("]")
        val changes = """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"syncToken":"next-token","moreComing":false,"records":[
            $records,
            {"recordName":"master-in-recently-deleted","recordType":"CPLMaster","fields":{}}
        ]}]}"""
        val library = Json.parseToJsonElement(PHOTO_PAGE).jsonObject["records"]!!.jsonArray
        val source = LiveICloudCatalogSource(ChangesAndLookupTransport(changes, library), { SESSION })

        val result = source.changes("saved-token", me.lvca.alba.engine.source.KnownCloudRecords.NONE)

        assertEquals(listOf("asset-1"), result.upserts.map { it.assetRecordName })
        assertEquals("master-1", result.upserts.single().masterRecordName)
        assertTrue(result.deletedRecordNames.isEmpty())
        assertEquals("next-token", result.nextToken)
    }

    /**
     * A change page says what else it reached, so a refresh reads only that again. Albums, folders and a photo's place
     * in one are `CPLAlbum` and `CPLContainerRelation` records in the same feed as the photos, live or removed; a photo
     * is its `CPLAsset` (trashed or hidden too) or `CPLMaster`, and both together reach both but nothing more. A
     * tombstone names no type: it removes a photo or an album. The library summary (`CPLLibraryInfo`) reaches nothing.
     * A type Alba does not know may reach anything, and reads
     * everything. A page with nothing in it is the one request.
     */
    @Test fun aChangePageSaysWhatItReached() = runBlocking {
        suspend fun touched(vararg records: String): Pair<ChangedParts, Int> {
            val body = """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"syncToken":"next","moreComing":false,"records":[
                ${records.joinToString(",")}]}]}"""
            val transport = ChangesAndLookupTransport(body, JsonArray(emptyList()))
            val changes = LiveICloudCatalogSource(transport, { SESSION }).changes("saved-token", KnownCloudRecords.NONE)
            return changes.touched to transport.requests
        }
        assertEquals(ChangedParts.NOTHING to 1, touched())
        assertEquals(ChangedParts.ALBUMS, touched(
            """{"recordName":"album","recordType":"CPLAlbum","fields":{"albumNameEnc":{"value":"VHJpcA=="}}}""",
            """{"recordName":"asset-IN-album","recordType":"CPLContainerRelation","fields":{"isDeleted":{"value":1}}}""",
        ).first)
        assertEquals(ChangedParts.PHOTOS, touched(
            """{"recordName":"trashed","recordType":"CPLAsset","fields":{"isDeleted":{"value":1}}}""",
            """{"recordName":"hidden","recordType":"CPLAsset","fields":{"isHidden":{"value":1}}}""",
            """{"recordName":"master","recordType":"CPLMaster","fields":{}}""",
        ).first)
        assertEquals(ChangedParts.PHOTOS + ChangedParts.ALBUMS, touched(
            """{"recordName":"album","recordType":"CPLAlbum","fields":{}}""",
            """{"recordName":"asset","recordType":"CPLAsset","fields":{"isDeleted":{"value":1}}}""",
        ).first)
        assertEquals(ChangedParts.PHOTOS + ChangedParts.ALBUMS, touched("""{"recordName":"expunged","deleted":true}""").first)
        // iCloud rewrites its library summary alongside ordinary edits; it must not force a full reconcile.
        assertEquals(ChangedParts.PHOTOS, touched(
            """{"recordName":"hidden","recordType":"CPLAsset","fields":{"isHidden":{"value":1}}}""",
            """{"recordName":"PrimarySync-0000-LI","recordType":"CPLLibraryInfo","fields":{}}""",
        ).first)
        assertEquals(ChangedParts.EVERYTHING, touched("""{"recordName":"memory","recordType":"CPLMemory","fields":{}}""").first)
    }

    /**
     * A photo changed on another device costs at most two requests: the change feed, and a lookup of what the feed did
     * not carry. A new photo's asset and master both come in the feed, so it is the feed alone; a favorite, a hide or a
     * move to Recently Deleted changes the asset, and only its master is looked up. Each comes back with its own state,
     * so nothing else (Recently Deleted, Hidden, Favorites) needs reading again.
     */
    @Test fun aSinglePhotoChangeCostsAtMostTwoRequests() = runBlocking {
        val library = Json.parseToJsonElement(PHOTO_PAGE).jsonObject["records"]!!.jsonArray
        val known = KnownCloudRecords { if (it == "master-1") listOf("asset-1") else emptyList() }
        suspend fun change(vararg records: String): Pair<me.lvca.alba.engine.source.CloudChanges, Int> {
            val body = """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"syncToken":"next","moreComing":false,"records":[
                ${records.joinToString(",")}]}]}"""
            val transport = ChangesAndLookupTransport(body, library)
            val changes = LiveICloudCatalogSource(transport, { SESSION }, clock = { NOW }).changes("saved-token", known)
            assertTrue(changes.describesPhotos)
            return changes to transport.requests
        }
        fun asset(fields: String) = """{"recordName":"asset-1","recordType":"CPLAsset","recordChangeTag":"asset-tag-2","fields":{
            "masterRef":{"value":{"recordName":"master-1"}},"assetDate":{"value":1777777777000}$fields}}"""

        assertEquals(1, change().second)

        val (added, addedCost) = change(*library.map { it.toString() }.toTypedArray())
        assertEquals(1, addedCost)
        assertEquals(listOf("asset-1"), added.upserts.map { it.assetRecordName })

        val (favorite, favoriteCost) = change(asset(""","isFavorite":{"value":1}"""))
        assertEquals(2, favoriteCost)
        assertEquals(true, favorite.upserts.single().isFavorite)
        assertTrue(favorite.deletedRecordNames.isEmpty())

        val (hidden, hiddenCost) = change(asset(""","isHidden":{"value":1}"""))
        assertEquals(2, hiddenCost)
        assertTrue(hidden.upserts.single().isHidden)

        val (trashed, trashedCost) = change(asset(""","isDeleted":{"value":1},"dateExpunged":{"value":${NOW + DAY}}"""))
        assertEquals(2, trashedCost)
        assertTrue("Recently Deleted keeps the photo", trashed.deletedRecordNames.isEmpty())
        assertTrue(trashed.upserts.single().isTrashed)
        assertEquals(NOW + DAY, trashed.upserts.single().expiresAtEpochMillis)
        assertEquals(false, trashed.upserts.single().isFavorite)

        // Past its `dateExpunged`, as Recently Deleted leaves it out, or expunged: gone.
        val (expired, _) = change(asset(""","isDeleted":{"value":1},"dateExpunged":{"value":${NOW - 1}}"""))
        assertEquals(setOf("asset-1"), expired.deletedRecordNames)
        assertTrue(expired.upserts.isEmpty())
        val (expunged, _) = change(asset(""","isDeleted":{"value":1},"isExpunged":{"value":1}"""))
        assertEquals(setOf("asset-1"), expunged.deletedRecordNames)

        // A master change reads its asset by name, and takes the master from the feed.
        val (edited, editedCost) = change(library.first { it.jsonObject["recordName"]!!.jsonPrimitive.content == "master-1" }.toString())
        assertEquals(2, editedCost)
        assertEquals(listOf("asset-1"), edited.upserts.map { it.assetRecordName })
    }

    /**
     * A record iCloud says it no longer has (`NOT_FOUND`) was deleted: the photo is removed, and nothing else is read. It
     * used to read the whole library again.
     */
    @Test fun aPhotoICloudNoLongerHasIsRemovedNotAFullRead() = runBlocking {
        val known = KnownCloudRecords { if (it == "master-1") listOf("asset-1") else emptyList() }
        val masterChange = """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"syncToken":"next","moreComing":false,"records":[
            {"recordName":"master-1","recordType":"CPLMaster","fields":{}}]}]}"""
        val missingAsset = ScriptedLookups(masterChange) { _, _ ->
            """[{"recordName":"asset-1","serverErrorCode":"NOT_FOUND","reason":"Record not found"}]"""
        }
        val gone = LiveICloudCatalogSource(missingAsset, { SESSION }).changes("saved-token", known)
        assertTrue("asset-1" in gone.deletedRecordNames)
        assertTrue(gone.upserts.isEmpty())
        assertEquals("next", gone.nextToken)

        // An asset whose master iCloud no longer has is gone with it.
        val assetChange = masterChange.replace("""{"recordName":"master-1","recordType":"CPLMaster","fields":{}}""",
            """{"recordName":"asset-1","recordType":"CPLAsset","fields":{"masterRef":{"value":{"recordName":"master-2"}}}}""")
        val missingMaster = ScriptedLookups(assetChange) { names, _ ->
            assertEquals(listOf("master-2"), names)
            """[{"recordName":"master-2","serverErrorCode":"NOT_FOUND"}]"""
        }
        assertEquals(setOf("asset-1"), LiveICloudCatalogSource(missingMaster, { SESSION }).changes("saved-token", known).deletedRecordNames)
    }

    /**
     * A lookup iCloud answers with any other error, or a photo that does not parse, is read once more, every record
     * looked up afresh. If that fails too the page is put off, keeping the token, rather than reading the whole library.
     */
    @Test fun anIncompletePageIsTriedOnceMoreThenPutOff() = runBlocking {
        val library = Json.parseToJsonElement(PHOTO_PAGE).jsonObject["records"]!!.jsonArray
        // The feed's asset has no date, so it does not parse; looked up afresh, it does.
        val change = """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"syncToken":"next","moreComing":false,"records":[
            {"recordName":"asset-1","recordType":"CPLAsset","fields":{"masterRef":{"value":{"recordName":"master-1"}}}}]}]}"""
        val retried = ScriptedLookups(change) { names, _ -> library.filter { it.jsonObject["recordName"]!!.jsonPrimitive.content in names }.toString() }
        assertEquals(listOf("asset-1"), LiveICloudCatalogSource(retried, { SESSION }).changes("saved-token", KnownCloudRecords.NONE)
            .upserts.map { it.assetRecordName })
        // The feed, the master, then the asset and master afresh.
        assertEquals(4, retried.requests)

        val failing = ScriptedLookups(change) { names, _ -> names.joinToString(",", "[", "]") {
            """{"recordName":"$it","serverErrorCode":"INTERNAL_ERROR"}""" } }
        val error = runCatching { LiveICloudCatalogSource(failing, { SESSION }).changes("saved-token", KnownCloudRecords.NONE) }.exceptionOrNull()
        assertTrue("$error", error is me.lvca.alba.engine.source.CatalogChangesDeferred)
    }

    /**
     * An expired sign-in (HTTP 401 or 421, or CloudKit's AUTHENTICATION_REQUIRED) expires the session so it is renewed;
     * it never reads the library again. Only a change token iCloud no longer accepts does that.
     */
    @Test fun anExpiredSignInRenewsTheSessionInsteadOfReadingTheLibraryAgain() = runBlocking {
        val cases = listOf(
            401 to "{}",
            421 to """{"error":"Misdirected Request"}""",
            200 to """{"zones":[{"zoneID":{"zoneName":"PrimarySync"},"serverErrorCode":"AUTHENTICATION_REQUIRED"}]}""",
            401 to """{"serverErrorCode":"AUTHENTICATION_FAILED"}""",
        )
        for ((code, body) in cases) {
            var rejected: AppleSessionSnapshot? = null
            val source = LiveICloudCatalogSource(ChangesTransport(code, body), { SESSION }, onSessionRejected = { rejected = it })
            val error = runCatching { source.changes("saved-token", KnownCloudRecords.NONE) }.exceptionOrNull()
            assertTrue("HTTP $code $body: $error", error is AppleProtocolException)
            assertEquals("HTTP $code $body", AppleProtocolError.SESSION_EXPIRED, (error as AppleProtocolException).error)
            assertEquals("HTTP $code $body", SESSION, rejected)
        }
    }

    /** Answers changes/zone with [changes], and each records/lookup with [answer] for its names and attempt number. */
    private class ScriptedLookups(private val changes: String, private val answer: (List<String>, Int) -> String) : FakeAppleTransport() {
        var requests = 0
        private var lookups = 0
        override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse {
            requests += 1
            if (request.url.contains("/changes/zone")) return ok(changes)
            val names = Json.parseToJsonElement(requireNotNull(request.body)).jsonObject["records"]!!.jsonArray
                .map { it.jsonObject["recordName"]!!.jsonPrimitive.content }
            return ok("""{"records":${answer(names, ++lookups)}}""")
        }
    }

    /** Answers changes/zone with [changes], and records/lookup with the named records from [library]. */
    private class ChangesAndLookupTransport(private val changes: String, private val library: JsonArray) : FakeAppleTransport() {
        var requests = 0
        override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse {
            requests += 1
            if (request.url.contains("/changes/zone")) return ok(changes)
            assertTrue(request.url, request.url.contains("/records/lookup"))
            val names = Json.parseToJsonElement(requireNotNull(request.body)).jsonObject["records"]!!.jsonArray
                .map { it.jsonObject["recordName"]!!.jsonPrimitive.content }
            val found = library.filter { it.jsonObject["recordName"]!!.jsonPrimitive.content in names }
            return ok(JsonObject(mapOf("records" to JsonArray(found))).toString())
        }
    }

    private class ChangesTransport(private val code: Int, private val body: String) : FakeAppleTransport() {
        override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse {
            assertTrue(request.url.contains("/changes/zone"))
            assertEquals("text/plain;charset=UTF-8", request.headers["Content-Type"])
            return AppleHttpResponse(code, emptyMap(), body)
        }
    }

    @Test fun scrollingUsesTheSmallThumbnailAndOpeningUsesTheFullJpeg() = runBlocking {
        val page = PHOTO_PAGE.replace("\"resJPEGMedRes\":", """
            "resJPEGThumbRes":{"value":{"downloadURL":"$THUMB_URL"}},
            "resJPEGFullRes":{"value":{"downloadURL":"$FULL_URL"}},
            "resJPEGMedRes":
        """.trimIndent())
        val transport = FakePhotosTransport(firstPage = page)
        val source = LiveICloudCatalogSource(transport, { SESSION })
        val media = source.fetchPage(null, 10).records.single()
        source.writePreview(media.id, ByteArrayOutputStream())
        assertEquals(listOf(THUMB_URL), transport.streamedUrls)
        source.writeDisplay(media.id, ByteArrayOutputStream())
        assertEquals(listOf(THUMB_URL, FULL_URL), transport.streamedUrls)
    }

    @Test fun missingThumbnailNeverSilentlyDownloadsTheOriginalWhileScrolling() = runBlocking {
        val page = PHOTO_PAGE.replace("\"resJPEGMedRes\"", "\"unavailableDerivative\"")
        val transport = FakePhotosTransport(firstPage = page)
        val source = LiveICloudCatalogSource(transport, { SESSION })
        val media = source.fetchPage(null, 10).records.single()
        assertTrue(runCatching { source.writePreview(media.id, ByteArrayOutputStream()) }.isFailure)
        assertTrue(transport.streamedUrls.isEmpty())
        source.writeDisplay(media.id, ByteArrayOutputStream())
        assertEquals(listOf(ORIGINAL_URL), transport.streamedUrls)
    }

    @Test fun recentlyDeletedIsSeparateFromTheLibraryAndHandlesClearedRestoreFlags() = runBlocking {
        val trashedPage = PHOTO_PAGE.replace("\"assetDate\":", "\"isDeleted\":{\"value\":1},\"assetDate\":")
        val parser = CloudKitPhotoResponseParser()
        assertTrue(parser.parse(trashedPage).photos.isEmpty())
        assertTrue(parser.parse(trashedPage, includeTrashed = true).photos.single().isTrashed)
        val restored = trashedPage.replace("\"isDeleted\":{\"value\":1}", "\"isDeleted\":null")
        assertFalse(parser.parse(restored).photos.single().isTrashed)
        val purged = trashedPage.replace("\"assetDate\":", "\"isExpunged\":{\"value\":1},\"assetDate\":")
        assertTrue(parser.parse(purged, includeTrashed = true).photos.isEmpty())
        val transport = FakePhotosTransport(firstPage = trashedPage)
        val source = LiveICloudCatalogSource(transport, { SESSION }, isAuthorized = { true })
        assertTrue(source.recentlyDeleted().single().isTrashed)
        assertTrue(transport.photoQueries.single().contains("CPLAssetAndMasterDeletedByExpungedDate"))
    }

    /**
     * A trashed CPLAsset carries `dateExpunged`, 30 days after it was deleted. iCloud kept listing three items a day past
     * that date while iCloud.com counted them out (136 listed, 133 shown), and its "N days left" counts down to it.
     */
    @Test fun recentlyDeletedKnowsWhenEachItemGoesAndLeavesOutItemsPastIt() = runBlocking {
        val now = 1_795_000_000_000L
        val day = 86_400_000L
        fun trashed(expires: Long) = PHOTO_PAGE.replace("\"assetDate\":",
            "\"isDeleted\":{\"value\":1},\"dateExpunged\":{\"value\":$expires,\"type\":\"TIMESTAMP\"},\"assetDate\":")
        val pending = LiveICloudCatalogSource(FakePhotosTransport(firstPage = trashed(now + 11 * day)), { SESSION },
            isAuthorized = { true }, clock = { now })
        assertEquals(now + 11 * day, pending.recentlyDeleted().single().expiresAtEpochMillis)
        val overdue = LiveICloudCatalogSource(FakePhotosTransport(firstPage = trashed(now - 60_000)), { SESSION },
            isAuthorized = { true }, clock = { now })
        assertTrue(overdue.recentlyDeleted().isEmpty())
        // The library never carries an expiry: only trashed assets go away on a date.
        assertNull(CloudKitPhotoResponseParser().parse(PHOTO_PAGE).photos.single().expiresAtEpochMillis)
    }

    @Test fun hiddenPhotosDeletedElsewhereStayInRecentlyDeleted() = runBlocking {
        val page = PHOTO_PAGE.replace("\"assetDate\":", "\"isDeleted\":{\"value\":1},\"isHidden\":{\"value\":1},\"assetDate\":")
        val source = LiveICloudCatalogSource(FakePhotosTransport(firstPage = page), { SESSION }, isAuthorized = { true })
        val deleted = source.recentlyDeleted().single()
        assertTrue(deleted.isTrashed && deleted.isHidden)
    }

    @Test fun incompleteRecentlyDeletedDoesNotSilentlyEraseTheCachedTrash() = runBlocking {
        val transport = FakePhotosTransport(firstPage = PHOTO_PAGE.replace("\"master-1\",", "\"missing-master\","))
        val source = LiveICloudCatalogSource(transport, { SESSION }, isAuthorized = { true })
        assertTrue(runCatching { source.recentlyDeleted() }.isFailure)
    }
    @Test
    fun `pages Personal Library and streams signed preview and original URLs`() = runBlocking {
        val transport = FakePhotosTransport()
        val savedSessions = mutableListOf<AppleSessionSnapshot>()
        val source = LiveICloudCatalogSource(
            transport = transport,
            sessionProvider = { SESSION },
            onSessionUpdated = savedSessions::add,
        )

        val first = source.fetchPage(cursor = null, limit = 1)

        assertEquals(1, first.records.size)
        val media = first.records.single()
        assertTrue(media.id.startsWith("icloud:"))
        assertFalse(media.id.contains(SESSION.accountName))
        assertEquals("IMG_0001.JPG", media.fileName)
        assertEquals(4_032, media.width)
        assertEquals(3_024, media.height)
        assertEquals(1_777_777_777_000L, media.capturedAtEpochMillis)
        assertEquals("sync-token-1", first.changeToken)
        assertNotNull(first.nextCursor)

        val preview = ByteArrayOutputStream()
        source.writePreview(media.id, preview)
        val original = ByteArrayOutputStream()
        source.writeOriginal(media.id, original)

        assertEquals("preview", preview.toString(Charsets.UTF_8.name()))
        assertEquals("original", original.toString(Charsets.UTF_8.name()))
        assertEquals(
            listOf(PREVIEW_URL, ORIGINAL_URL),
            transport.streamedUrls,
        )

        val second = source.fetchPage(first.nextCursor, limit = 1)
        assertTrue(second.records.isEmpty())
        assertNull(second.nextCursor)
        assertEquals(2, transport.photoQueries.size)
        assertTrue(transport.photoQueries.first().contains("\"resultsLimit\":2"))
        assertTrue(transport.photoQueries.first().contains("\"value\":0"))
        assertTrue(transport.photoQueries.last().contains("\"value\":1"))
        assertTrue(savedSessions.isNotEmpty())
    }

    @Test
    fun `stops before CloudKit when protected web access is disabled`() = runBlocking {
        val transport = FakePhotosTransport(webAccessDisabled = true)
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })

        val error = runCatching { source.fetchPage(null, 10) }.exceptionOrNull()

        assertTrue(error is AppleProtocolException)
        assertEquals(AppleProtocolError.WEB_ACCESS_DISABLED, (error as AppleProtocolException).error)
        assertTrue(transport.photoQueries.isEmpty())
    }

    @Test
    fun `rank paging advances past filtered videos instead of truncating the library`() = runBlocking {
        val transport = FakePhotosTransport(firstPage = VIDEO_AND_PHOTO_PAGE)
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })

        val first = source.fetchPage(null, limit = 2)
        assertEquals(1, first.records.size)
        assertNotNull(first.nextCursor)

        source.fetchPage(first.nextCursor, limit = 2)
        assertTrue(transport.photoQueries.last().contains("\"value\":2"))
    }

    @Test
    fun `continuation keeps its original start rank`() = runBlocking {
        val transport = FakePhotosTransport(firstPage = CONTINUED_PHOTO_PAGE)
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })

        val first = source.fetchPage(null, limit = 2)
        val second = source.fetchPage(first.nextCursor, limit = 2)

        assertNull(second.nextCursor)
        assertTrue(transport.photoQueries.last().contains("\"continuationMarker\":\"next-fragment\""))
        assertTrue(transport.photoQueries.last().contains("\"value\":0"))
    }

    @Test
    fun `completed refresh releases stale signed download references`() = runBlocking {
        val transport = FakePhotosTransport()
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })
        val first = source.fetchPage(null, limit = 1)
        val oldMediaId = first.records.single().id
        source.fetchPage(first.nextCursor, limit = 1)

        val emptyRefresh = source.fetchPage(null, limit = 1)
        assertTrue(emptyRefresh.records.isEmpty())
        val error = runCatching {
            source.writePreview(oldMediaId, ByteArrayOutputStream())
        }.exceptionOrNull()

        assertTrue(error is AppleProtocolException)
        assertEquals(AppleProtocolError.PHOTOS_UNAVAILABLE, (error as AppleProtocolException).error)
        assertTrue(transport.streamedUrls.isEmpty())
    }

    @Test
    fun `a library Apple is still indexing with nothing to read yet is a preparing error with its progress`() = runBlocking {
        val transport = FakePhotosTransport(indexingRecords = indexingRecord("RUNNING", progress = "42"))
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION })

        val error = runCatching { source.fetchPage(null, limit = 1) }.exceptionOrNull()

        assertEquals(AppleProtocolError.LIBRARY_PREPARING, (error as AppleProtocolException).error)
        assertEquals(42, (error as LibraryPreparingException).progress)
        assertEquals("The main feed was probed for one record name", 1, transport.probes.size)
        assertTrue(transport.probes.single().contains("\"resultsLimit\":1"))
        assertTrue("No photo page is read while indexing runs", transport.photoQueries.isEmpty())
    }

    @Test
    fun `a RUNNING state on a library that already answers is advisory and the library is read`() = runBlocking {
        val advisories = mutableListOf<LibraryIndexing>()
        // Apple starts a new indexing job at 0% on a library iCloud.com reads in full.
        val transport = FakePhotosTransport(indexingRecords = indexingRecord("RUNNING", progress = "0"),
            probeRecords = """{"records":[{"recordName":"asset-1","recordType":"CPLAsset"}]}""")
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION }, onIndexingAdvisory = { advisories += it })

        val page = source.fetchPage(null, limit = 1)

        assertEquals(1, page.records.size)
        assertEquals(listOf(0), advisories.map { it.progress })
    }

    @Test
    fun `a RUNNING state never holds back a library Alba already stores`() = runBlocking {
        val prefixes = mutableListOf<String>()
        val transport = FakePhotosTransport(indexingRecords = indexingRecord("RUNNING", progress = "0"))
        val source = LiveICloudCatalogSource(transport, sessionProvider = { SESSION },
            hasStoredLibrary = { prefix -> prefixes += prefix; true })

        val page = source.fetchPage(null, limit = 1)

        assertEquals(1, page.records.size)
        assertEquals(listOf("icloud:${source.accountLabel}:"), prefixes)
        assertTrue("A stored library needs no probe", transport.probes.isEmpty())
    }

    @Test
    fun `an index error from the probe means the library is still preparing, other failures are the read's`() = runBlocking {
        val indexError = """{"records":[],"serverErrorCode":"BAD_REQUEST",""" +
            """"reason":"No index with requested name: CPLAssetAndMasterByAssetDateWithoutHiddenOrDeleted"}"""
        val preparing = LiveICloudCatalogSource(FakePhotosTransport(indexingRecords = indexingRecord("RUNNING", progress = null),
            probeRecords = indexError, probeCode = 400), sessionProvider = { SESSION })
        assertTrue(runCatching { preparing.fetchPage(null, limit = 1) }.exceptionOrNull() is LibraryPreparingException)

        val failing = LiveICloudCatalogSource(FakePhotosTransport(indexingRecords = indexingRecord("RUNNING", progress = null),
            probeRecords = "{}", probeCode = 500), sessionProvider = { SESSION })
        val error = runCatching { failing.fetchPage(null, limit = 1) }.exceptionOrNull()
        assertFalse(error is LibraryPreparingException)
        assertEquals(AppleProtocolError.NETWORK, (error as AppleProtocolException).error)
    }

    @Test
    fun `a library whose indexing FAILED is read in full and reported, as iCloud com does`() = runBlocking {
        val failures = mutableListOf<LibraryIndexing>()
        // The shape Apple returned live for a library iCloud.com shows in full.
        val failed = """
            {"records":[{"recordName":"CheckIndexingState","recordType":"CheckIndexingState","fields":{
              "state":{"value":"FAILED","type":"STRING"},
              "progress":{"value":100,"type":"INT64"},
              "indexJobId":{"value":"00000000-0000-0000-0000-000000000000","type":"STRING"},
              "error":{"value":"CKCloudDBException:No index with requested name: CPLContainerRelationNotHiddenOrDeletedByAddedDate","type":"STRING"}
            }}]}
        """.trimIndent()
        val source = LiveICloudCatalogSource(FakePhotosTransport(indexingRecords = failed), sessionProvider = { SESSION },
            onIndexingAdvisory = { failures += it })

        val page = source.fetchPage(null, limit = 1)

        assertEquals(1, page.records.size)
        assertEquals(1, failures.size)
        assertEquals(100, failures.single().progress)
        assertTrue(failures.single().missingIndex)
    }

    @Test
    fun `a finished library or one without an indexing record is read`() = runBlocking {
        for (records in listOf(indexingRecord("FINISHED", progress = "100"), """{"records":[]}""", "{}")) {
            val source = LiveICloudCatalogSource(FakePhotosTransport(indexingRecords = records), sessionProvider = { SESSION })
            assertEquals(records, 1, source.fetchPage(null, limit = 1).records.size)
        }
    }

    @Test
    fun `indexing state and progress parse defensively`() {
        fun parse(json: String) = LibraryIndexing.parse(kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonObject)

        val running = parse(indexingRecord("RUNNING", progress = "\"37.5\""))!!
        assertEquals(37, running.progress)
        assertTrue(running.inProgress)
        // Out of range or not a number is no progress; the state alone still says indexing runs.
        assertNull(parse(indexingRecord("RUNNING", progress = "140"))!!.progress)
        assertNull(parse(indexingRecord("RUNNING", progress = "\"soon\""))!!.progress)
        assertTrue(parse(indexingRecord("RUNNING", progress = null))!!.inProgress)
        // Apple can answer RUNNING for a library already complete.
        assertFalse(parse(indexingRecord("RUNNING", progress = "100"))!!.inProgress)
        assertFalse(parse(indexingRecord("FINISHED", progress = null))!!.inProgress)
        val failed = parse(indexingRecord("FAILED", progress = "100"))!!
        assertTrue(failed.failed)
        assertFalse(failed.inProgress)
        assertFalse("A FAILED state without Apple's missing-index text", failed.missingIndex)
        assertNull(parse("{}"))
        assertNull(parse("""{"records":[{"fields":{}}]}""")!!.state)
    }

    private fun indexingRecord(state: String, progress: String?): String =
        """{"records":[{"recordType":"CheckIndexingState","fields":{"state":{"value":"$state"}""" +
            (progress?.let { ""","progress":{"value":$it}""" } ?: "") + "}}]}"

    private class FakePhotosTransport(
        private val webAccessDisabled: Boolean = false,
        private val firstPage: String = PHOTO_PAGE,
        private val indexingRecords: String = """{"records":[{"fields":{"state":{"value":"FINISHED"}}}]}""",
        private val probeRecords: String = """{"records":[]}""",
        private val probeCode: Int = 200,
    ) : FakeAppleTransport() {
        val photoQueries = mutableListOf<String>()
        val probes = mutableListOf<String>()
        val streamedUrls = mutableListOf<String>()
        private var page = 0

        override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse = when {
                request.url.contains("requestWebAccessState") -> ok(
                    "{\"isICDRSDisabled\":$webAccessDisabled}",
                )

                request.body.orEmpty().contains("CheckIndexingState") -> ok(indexingRecords)

                request.body.orEmpty().contains("\"desiredKeys\":[\"recordName\"]") -> {
                    probes += request.body.orEmpty()
                    AppleHttpResponse(probeCode, emptyMap(), probeRecords)
                }

                request.url.contains("/records/query") -> {
                    photoQueries += request.body.orEmpty()
                    ok(if (page++ == 0) firstPage else EMPTY_PAGE)
                }

                request.url.contains("/records/lookup") -> ok("""{"records":[{"recordName":"asset-1","serverErrorCode":"NOT_FOUND"}]}""")
                else -> error("Unexpected request: ${request.method} ${request.url}")
            }

        override suspend fun stream(url: String, output: OutputStream) {
            streamedUrls += url
            output.write(
                when (url) {
                    PREVIEW_URL -> "preview"
                    ORIGINAL_URL -> "original"
                    THUMB_URL -> "thumbnail"
                    FULL_URL -> "full jpeg"
                    else -> error("Unexpected stream URL")
                }.toByteArray(),
            )
        }
    }

    private companion object {
        const val PREVIEW_URL = "https://p01-content.icloud.com/download/preview"
        const val ORIGINAL_URL = "https://p01-content.icloud.com/download/original"
        const val THUMB_URL = "https://p01-content.icloud.com/download/thumb"
        const val FULL_URL = "https://p01-content.icloud.com/download/full"
        val SESSION = testSession(dsid = "123456789")
        const val NOW = 1_800_000_000_000L
        const val DAY = 86_400_000L
        val PHOTO_PAGE =
            """
            {
              "syncToken":"sync-token-1",
              "records":[
                {
                  "recordName":"master-1",
                  "recordType":"CPLMaster",
                  "recordChangeTag":"master-tag",
                  "fields":{
                    "filenameEnc":{"value":"SU1HXzAwMDEuSlBH"},
                    "itemType":{"value":"public.jpeg"},
                    "resOriginalWidth":{"value":4032},
                    "resOriginalHeight":{"value":3024},
                    "resJPEGMedRes":{"value":{"downloadURL":"$PREVIEW_URL","size":1234}},
                    "resOriginalRes":{"value":{"downloadURL":"$ORIGINAL_URL","size":5678}}
                  }
                },
                {
                  "recordName":"asset-1",
                  "recordType":"CPLAsset",
                  "recordChangeTag":"asset-tag",
                  "fields":{
                    "masterRef":{"value":{"recordName":"master-1"}},
                    "assetDate":{"value":1777777777000}
                  }
                }
              ]
            }
            """.trimIndent()
        val VIDEO_AND_PHOTO_PAGE =
            """
            {
              "syncToken":"sync-token-video",
              "records":[
                {
                  "recordName":"video-master",
                  "recordType":"CPLMaster",
                  "recordChangeTag":"video-master-tag",
                  "fields":{
                    "filenameEnc":{"value":"VklEXzAwMDEuTU9W"},
                    "itemType":{"value":"com.apple.quicktime-movie"},
                    "resOriginalRes":{"value":{"downloadURL":"$ORIGINAL_URL"}}
                  }
                },
                {
                  "recordName":"video-asset",
                  "recordType":"CPLAsset",
                  "recordChangeTag":"video-asset-tag",
                  "fields":{"masterRef":{"value":{"recordName":"video-master"}}}
                },
                ${PHOTO_PAGE.substringAfter("\"records\":[").substringBeforeLast("]")}
              ]
            }
            """.trimIndent()
        val CONTINUED_PHOTO_PAGE = PHOTO_PAGE.replace(
            "\"syncToken\":\"sync-token-1\"",
            "\"syncToken\":\"sync-token-1\",\"continuationMarker\":\"next-fragment\"",
        )
        const val EMPTY_PAGE = "{\"syncToken\":\"sync-token-2\",\"records\":[]}"
    }
}
