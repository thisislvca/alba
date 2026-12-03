package me.lvca.alba.engine.companion

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.database.CatalogCheckpointEntity
import me.lvca.alba.engine.database.CatalogItemEntity
import me.lvca.alba.engine.database.DisplayLink
import me.lvca.alba.engine.database.TransferEntity
import me.lvca.alba.engine.database.TransferState
import me.lvca.alba.engine.model.AccountBinding
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.engine.model.WakeReason
import me.lvca.alba.engine.source.DeviceMediaRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Automatic backup finds phone items already in the iCloud library by exact bytes, and uploads anything less certain. */
class ExistingCopyBackupTest : BackupHarness() {
    private var catalogAccount: String? = ACCOUNT
    private var refreshRequests = 0

    init {
        clock = NOW
    }

    @Test
    fun anItemWhoseExactBytesAreInICloudIsLinkedWithoutUploading() = runBlocking {
        val phone = phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        val row = photos.single()
        assertEquals(TransferViewState.VERIFIED, row.state)
        assertTrue(row.alreadyInICloud)
        assertEquals(StoredMessage.ALREADY_IN_ICLOUD.code, row.message)
        assertEquals("Nothing is uploaded", 0, icloud.uploadStarts)
        assertEquals("Only the one candidate is downloaded", listOf("asset-one"), icloud.libraryDownloads)
        assertEquals(1, photos.backup.backupProgress().backedUp)
        // Linked like a verified upload: a current proof against the library item, which Free up space re-checks.
        val proof = requireNotNull(database.verificationDao().findCurrentProof(phone.id, ACCOUNT))
        assertEquals(sha256(bytes(1)), proof.sha256Hex)
        assertEquals("master-one", database.verificationDao().findRemotePair(proof.remotePairId)?.masterRecordName)

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("The item is not looked up or uploaded again", 0, icloud.uploadStarts)
        assertEquals(1, icloud.libraryDownloads.size)

        assertEquals(listOf(phone.id), photos.backup.freeUpSpaceCandidates().mediaIds)
        assertEquals("Free up space re-reads both copies", setOf(phone.id), photos.prepareTrash(setOf(phone.id)).eligibleMediaIds)
        assertEquals(2, icloud.libraryDownloads.size)
    }

    @Test
    fun theSameNameSizeAndDateWithDifferentBytesUploads() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(9), capturedAt = CAPTURED)
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        val row = photos.single()
        assertEquals(TransferViewState.VERIFIED, row.state)
        assertFalse(row.alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
        assertEquals(1, icloud.libraryDownloads.size)
    }

    @Test
    fun twoExactCopiesInICloudAreAmbiguousAndUpload() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        libraryItem("two", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
        assertNull(database.verificationDao().findRemotePair(remotePairId(BINDING, icloud.libraryItem("one"))))
    }

    @Test
    fun tooManyLookAlikesUploadWithoutDownloadingAny() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        (1..3).forEach { libraryItem("n$it", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED) }
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(1, icloud.uploadStarts)
        assertTrue(icloud.libraryDownloads.isEmpty())
    }

    @Test
    fun aLibraryItemNoLongerInTheLibraryIsNotAMatch() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        icloud.recentlyDeleted += "asset-one"
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
        assertTrue("A deleted item's original is never downloaded", icloud.libraryDownloads.isEmpty())
    }

    @Test
    fun aLargerICloudOriginalStopsDownloadingAtThePhoneFilesSize() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        // The catalog lists the phone file's size, but iCloud now serves a longer original.
        libraryItem("one", "IMG_0001.HEIC", bytes(1) + ByteArray(4096), capturedAt = CAPTURED, listedSize = bytes(1).size.toLong())
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
        assertTrue(icloud.bytesStreamed <= bytes(1).size)
    }

    @Test
    fun anUnsyncedLibraryHoldsBackupUntilItIsReadThenMatches() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        val waiting = photos.single()
        assertEquals(TransferViewState.WAITING, waiting.state)
        assertEquals(StoredMessage.CHECKING_ICLOUD_LIBRARY_FIRST.code, waiting.message)
        assertEquals(0, icloud.uploadStarts)
        assertTrue("A library read is asked for", refreshRequests > 0)

        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        clock += ExistingCopyCheck.LIBRARY_RETRY_MILLIS
        photos.wake(WakeReason.USER_REQUESTED)

        assertTrue(photos.single().alreadyInICloud)
        assertEquals(0, icloud.uploadStarts)
    }

    @Test
    fun aLibraryStillUnreadADayAfterBackupWasTurnedOnNoLongerHoldsItBack() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(0, icloud.uploadStarts)

        clock += ExistingCopyCheck.FIRST_SYNC_WAIT_MILLIS
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.VERIFIED, photos.single().state)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun aStaleLibraryIsStillCheckedAndAskedToRefresh() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog(refreshedAt = NOW - 3 * CatalogLibraryIndex.DEFAULT_MAX_AGE_MILLIS)
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertTrue(photos.single().alreadyInICloud)
        assertTrue(refreshRequests > 0)
    }

    @Test
    fun aCatalogOfAnotherAccountIsNeverUsed() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        catalogAccount = "someone-else"
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
        assertTrue(icloud.lookups.isEmpty())
    }

    @Test
    fun aFailedICloudReadRetriesThenUploadsOnceItHasWaitedLongEnough() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        icloud.failDownloads = true
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(StoredMessage.CHECKING_ICLOUD_LIBRARY_FIRST.code, photos.single().message)
        assertEquals(0, icloud.uploadStarts)

        clock += ExistingCopyCheck.CHECK_FAILURE_WINDOW_MILLIS
        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun aPhoneItemFoundInICloudMergesWithItsICloudCopyInTheGallery() = runBlocking {
        val phone = phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(
            listOf(DisplayLink(cloudId = "icloud:$NAMESPACE:asset-one", deviceId = phone.id, accountId = ACCOUNT)),
            database.catalogDao().observeDisplayLinks().first(),
        )
    }

    @Test
    fun anUploadedPhoneItemMergesWithItsICloudCopyOnceTheLibraryListsIt() = runBlocking {
        val phone = phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.VERIFIED, photos.single().state)
        assertEquals(1, icloud.uploadStarts)
        assertTrue(database.catalogDao().observeDisplayLinks().first().isEmpty())

        // The next library sync brings in the asset the upload created.
        val pair = requireNotNull(database.verificationDao().findCurrentProof(phone.id, ACCOUNT))
            .let { requireNotNull(database.verificationDao().findRemotePair(it.remotePairId)) }
        database.catalogDao().upsertMetadata(listOf(CatalogItemEntity(
            mediaId = "icloud:$NAMESPACE:${pair.assetRecordName}", fileName = phone.fileName, capturedAtEpochMillis = CAPTURED,
            width = 10, height = 10, origin = "ICLOUD", sourceRevision = "${pair.masterChangeTag}:${pair.assetChangeTag}",
            localUri = null, previewCachePath = null, originalCachePath = null, accentStartArgb = 0, accentEndArgb = 0,
            lastSeenScanId = "scan", masterRecordName = pair.masterRecordName, assetRecordName = pair.assetRecordName,
        )))

        assertEquals(
            listOf(DisplayLink("icloud:$NAMESPACE:${pair.assetRecordName}", phone.id, ACCOUNT)),
            database.catalogDao().observeDisplayLinks().first(),
        )
    }

    @Test
    fun aLargerOriginalIsNoMatchEvenWhenTheTransportWrapsTheRefusal() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1) + ByteArray(64), capturedAt = CAPTURED, listedSize = bytes(1).size.toLong())
        icloud.wrapWriteErrors = true
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals("Decided once, then uploaded, not retried as a failed read", 1, icloud.uploadStarts)
        assertEquals(1, icloud.libraryDownloads.size)
        assertEquals(ExistingCopyCheck.RESULT_NOT_FOUND, transferRow().existingCopyCheck)
    }

    @Test
    fun aDownloadCutShortThatIsAPrefixOfThePhoneFileIsNoMatch() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        icloud.truncatedTo["asset-one"] = bytes(1).size - 1
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun anOriginalThatChangesBetweenLookupAndDownloadIsNoMatch() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        icloud.identityChanges += "asset-one"
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun anExpungedLibraryItemIsNeverOffered() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        icloud.expunged += "asset-one"
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertFalse(photos.single().alreadyInICloud)
        assertEquals(1, icloud.uploadStarts)
        assertTrue(icloud.libraryDownloads.isEmpty())
    }

    @Test
    fun theLeaseIsExtendedForEachDownload() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        var leasedUntil: Long? = null
        icloud.onStream = { leasedUntil = transferRow().leaseExpiresAtEpochMillis }
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(NOW + ExistingCopyCheck.COMPARE_LEASE_MILLIS, leasedUntil)
        assertTrue(photos.single().alreadyInICloud)
    }

    @Test
    fun aLeaseLostDuringTheDownloadLinksNothingAndLeavesTheTransferToItsHolder() = runBlocking {
        val phone = phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        icloud.onStream = { database.openHelper.writableDatabase.execSQL("UPDATE transfers SET leaseToken = 'another-pass'") }
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        val row = transferRow()
        assertEquals(TransferState.READY, row.state)
        assertEquals("another-pass", row.leaseToken)
        assertNull(row.existingCopyCheck)
        assertNull(database.verificationDao().findCurrentProof(phone.id, ACCOUNT))
        assertEquals(0, icloud.uploadStarts)
    }

    @Test
    fun theFailureWindowRunsFromTheFirstFailedReadNotFromWhenTheItemWasQueued() = runBlocking {
        phoneItem(1, "IMG_0001.HEIC")
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("Queued while the library is unread", StoredMessage.CHECKING_ICLOUD_LIBRARY_FIRST.code, photos.single().message)

        clock += 2 * ExistingCopyCheck.CHECK_FAILURE_WINDOW_MILLIS
        syncedCatalog(refreshedAt = clock)
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        icloud.failDownloads = true
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals("One failed read of an item queued long ago does not settle it", 0, icloud.uploadStarts)
        assertEquals(clock, transferRow().existingCopyFirstFailureAtEpochMillis)

        icloud.failDownloads = false
        clock += ExistingCopyCheck.CHECK_RETRY_MILLIS
        photos.wake(WakeReason.USER_REQUESTED)

        assertTrue(photos.single().alreadyInICloud)
        assertEquals(0, icloud.uploadStarts)
    }

    @Test
    fun theUsersOwnUploadIsNeverSkipped() = runBlocking {
        val phone = phoneItem(1, "IMG_0001.HEIC")
        syncedCatalog()
        libraryItem("one", "IMG_0001.HEIC", bytes(1), capturedAt = CAPTURED)
        database.catalogDao().upsertMetadata(listOf(deviceRow(phone)))
        val photos = companion()

        photos.uploadDeviceMedia(phone.id)
        photos.runUserUploads()

        assertEquals(1, icloud.uploadStarts)
        assertTrue("The user's own upload is not looked up in the library", icloud.lookups.isEmpty())
    }

    private suspend fun DefaultPhotoCompanion.single(): TransferView = observeTransfers().first().single()

    private suspend fun transferRow(): TransferEntity = database.transferDao()
        .findTransfer(database.transferDao().observeTransfers().first().single().transferId)!!

    override fun companion() =
        companion(cloudLibrary = CatalogLibraryIndex(database, { NAMESPACE }, { catalogAccount }, { refreshRequests += 1 }, { clock }))

    private suspend fun phoneItem(id: Long, name: String): DeviceMediaRecord {
        val item = phone.add(id, name, bytes(id), capturedAt = CAPTURED)
        phone.dateTaken[item.contentUri] = CAPTURED
        database.catalogDao().upsertMetadata(listOf(deviceRow(item)))
        return item
    }

    private fun deviceRow(item: DeviceMediaRecord) = deviceRow(item, item.byteCount)

    private suspend fun syncedCatalog(refreshedAt: Long = NOW) {
        database.catalogDao().upsertCheckpoint(CatalogCheckpointEntity("icloud:$NAMESPACE", "token", refreshedAt))
    }

    private suspend fun libraryItem(name: String, fileName: String, original: ByteArray, capturedAt: Long, listedSize: Long = original.size.toLong()) {
        icloud.library["asset-$name"] = original
        database.catalogDao().upsertMetadata(listOf(CatalogItemEntity(
            mediaId = "icloud:$NAMESPACE:asset-$name", fileName = fileName, capturedAtEpochMillis = capturedAt, width = 10,
            height = 10, origin = "ICLOUD", sourceRevision = "tag:tag", localUri = null, previewCachePath = null,
            originalCachePath = null, accentStartArgb = 0, accentEndArgb = 0, lastSeenScanId = "scan",
            masterRecordName = "master-$name", assetRecordName = "asset-$name", byteCount = listedSize,
        )))
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val CAPTURED = 1_700_000_000_000L
        const val ACCOUNT = TestICloud.ACCOUNT
        const val NAMESPACE = "ns"
        val BINDING = AccountBinding(ACCOUNT, 1, 1)

        fun bytes(id: Long) = byteArrayOf(-1, -40, -1, 1, 2, 3, id.toByte())
    }
}
