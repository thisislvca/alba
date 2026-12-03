package me.lvca.alba.engine.companion

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.lvca.alba.engine.model.AutomaticBackupPolicy
import me.lvca.alba.engine.model.BackupChange
import me.lvca.alba.engine.model.BackupNetwork
import me.lvca.alba.engine.model.BackupProgress
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupSettings
import me.lvca.alba.engine.model.PhoneMetadata
import me.lvca.alba.engine.model.PhotoCompanionException
import me.lvca.alba.engine.model.ProtocolArea
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.TransferFailureReason
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.engine.model.UserSelectedPhoto
import me.lvca.alba.engine.model.WakeReason
import me.lvca.alba.engine.source.UnsupportedUploadException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Automatic backup coverage, skipped items, retry, network settings and iCloud storage full, on an in-memory journal. */
class BackupJournalTest : BackupHarness() {
    private var elapsed = 5_000_000L
    private var network = BackupNetwork.UNMETERED
    private var settings = BackupSettings()
    private val remoteStatus = TestProtocolStatus()
    private var charging = true

    /** When set, the network turns metered on the check after this many more. */
    private var meteredAfterChecks: Int? = null

    init {
        policy = object : AutomaticBackupPolicy {
            override fun isUnmetered() = network() == BackupNetwork.UNMETERED
            override fun network(): BackupNetwork {
                meteredAfterChecks?.let { left ->
                    if (left == 0) { network = BackupNetwork.METERED; meteredAfterChecks = null } else meteredAfterChecks = left - 1
                }
                return network
            }
            override fun settings() = settings
            override fun isCharging() = charging
        }
    }

    @Before
    fun pickedPhotosHaveBytes() {
        phone.pickedBytes = bytes(0)
    }

    @Test
    fun refusedFormatsAreReportedAsSkippedAndDoNotHoldUpLaterItems() = runBlocking {
        phone.items += item(1, "animated.webp", "image/webp", refuse = UnsupportedUploadException.ANIMATED)
        phone.items += item(2, "clip.avif", "image/avif")
        phone.items += item(3, "camera.jpg", "image/jpeg")
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        val rows = photos.observeTransfers().first().associateBy { it.displayName }
        assertEquals(TransferViewState.UNSUPPORTED, rows.getValue("animated.webp").state)
        assertEquals(StoredMessage.UPLOAD_ANIMATED_UNSUPPORTED.code, rows.getValue("animated.webp").message)
        assertEquals(StoredMessage.UPLOAD_AVIF_UNSUPPORTED.code, rows.getValue("clip.avif").message)
        assertTrue(rows.getValue("clip.avif").retryable && rows.getValue("clip.avif").automatic)
        assertEquals(TransferViewState.VERIFIED, rows.getValue("camera.jpg").state)

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("A later pass must not report the same item twice", 3, photos.observeTransfers().first().size)
    }

    @Test
    fun formatsICloudWebDoesNotTakeAreSkippedWithWhyAndARawSaysItsJpegBacksUp() = runBlocking {
        val camera = "device-folder:external:camera"
        phone.items += item(1, "PXL_20240501_101010123.RAW-02.ORIGINAL.dng", "image/x-adobe-dng").copy(deviceFolderId = camera)
        phone.items += item(2, "20240502_090000.dng", "image/x-adobe-dng").copy(deviceFolderId = camera)
        phone.items += item(3, "party.gif", "image/gif")
        phone.items += item(4, "old-phone.3gp", "video/3gpp")
        phone.items += item(5, "scan.tif", "image/tiff")
        phone.items += item(6, "PXL_20240501_101010123.RAW-01.COVER.jpg", "image/jpeg").copy(deviceFolderId = camera)
        // Its JPEG is on the phone but outside what backup covers, so the RAW must not say that JPEG backs up.
        phone.uncovered += item(7, "20240502_090000.jpg", "image/jpeg").copy(deviceFolderId = camera)
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        val rows = photos.observeTransfers().first().associateBy { it.displayName }
        assertEquals(StoredMessage.UPLOAD_RAW_NOT_ACCEPTED_JPEG_BACKS_UP.code, rows.getValue("PXL_20240501_101010123.RAW-02.ORIGINAL.dng").message)
        assertEquals(TransferViewState.VERIFIED, rows.getValue("PXL_20240501_101010123.RAW-01.COVER.jpg").state)
        assertEquals(StoredMessage.UPLOAD_RAW_NOT_ACCEPTED.code, rows.getValue("20240502_090000.dng").message)
        assertEquals(StoredMessage.UPLOAD_GIF_NOT_ACCEPTED.code, rows.getValue("party.gif").message)
        assertEquals(StoredMessage.UPLOAD_VIDEO_FORMAT_NOT_ACCEPTED.code, rows.getValue("old-phone.3gp").message)
        assertEquals(StoredMessage.UPLOAD_TIFF_NOT_ACCEPTED.code, rows.getValue("scan.tif").message)
        listOf("PXL_20240501_101010123.RAW-02.ORIGINAL.dng", "20240502_090000.dng", "party.gif", "old-phone.3gp", "scan.tif")
            .forEach { assertEquals(it, TransferViewState.UNSUPPORTED, rows.getValue(it).state) }
        assertEquals("Only the JPEG is uploaded", 1, icloud.uploadStarts)
    }

    @Test
    fun itemsAnEarlierVersionSkippedForTheirFormatAreJudgedAgainByTodaysRules() = runBlocking {
        // An earlier version skipped these with its generic reason; a mif1 HEIF with HEVC images now uploads.
        phone.items += item(1, "party.gif", "image/gif")
        phone.items += item(2, "pixel.heif", "image/heif", refuse = UnsupportedUploadException.MESSAGE)
        phone.items += item(3, "broken.jpg", "image/jpeg", refuse = UnsupportedUploadException.INVALID)
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        database.openHelper.writableDatabase.execSQL(
            "UPDATE transfers SET message = ? WHERE state = 'UNSUPPORTED' AND message = ?",
            arrayOf(UnsupportedUploadException.MESSAGE, UnsupportedUploadException.GIF),
        )
        val before = photos.observeTransfers().first().associateBy { it.displayName }
        assertEquals(UnsupportedUploadException.MESSAGE, before.getValue("party.gif").message)
        assertEquals(UnsupportedUploadException.MESSAGE, before.getValue("pixel.heif").message)

        // New rules come with a new discovery checkpoint, so every covered item is read again.
        phone.refusals.remove(phone.items[1].contentUri)
        database.openHelper.writableDatabase.execSQL("DELETE FROM media_store_checkpoints")
        photos.wake(WakeReason.USER_REQUESTED)

        val rows = photos.observeTransfers().first()
        val byName = rows.associateBy { it.displayName }
        assertEquals("A reason is updated in place, never reported twice", 3, rows.size)
        assertEquals(StoredMessage.UPLOAD_GIF_NOT_ACCEPTED.code, byName.getValue("party.gif").message)
        assertEquals(TransferViewState.UNSUPPORTED, byName.getValue("party.gif").state)
        assertEquals(TransferViewState.VERIFIED, byName.getValue("pixel.heif").state)
        // A skip that is not about the format is left as it was.
        assertEquals(UnsupportedUploadException.INVALID, byName.getValue("broken.jpg").message)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun backupWaitsForWifiUnlessTheUserAllowsMobileData() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        network = BackupNetwork.METERED

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(0, icloud.uploadStarts)

        settings = settings.copy(whileRoaming = true)
        network = BackupNetwork.ROAMING
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("Roaming alone never spends mobile data", 0, icloud.uploadStarts)

        settings = settings.copy(photosOnMobileData = true)
        network = BackupNetwork.METERED
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
    }

    @Test
    fun backupWaitsForTheChargerOnlyWhenTheUserChoseIt() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        settings = settings.copy(onlyWhileCharging = true)
        charging = false

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(0, icloud.uploadStarts)
        assertTrue("Nothing is staged off the charger either", photos.observeTransfers().first().isEmpty())
        val manual = photos.uploadSelected(UserSelectedPhoto("content://picker/one", "one.jpg"))
        photos.runUserUploads()
        assertEquals("A photo the user picked does not wait for the charger", TransferViewState.VERIFIED,
            photos.observeTransfers().first().single { it.id == manual.id }.state)

        charging = true
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single { it.displayName == "camera.jpg" }.state)
    }

    @Test
    fun aVerifiedUploadCarriesThePhonesFavouriteAndCaptionIntoICloudOnce() = runBlocking {
        phone.items += item(1, "liked.jpg", "image/jpeg")
        phone.items += item(2, "plain.jpg", "image/jpeg")
        phone.metadata["content://media/external/images/media/1"] = PhoneMetadata(favorite = true, caption = "Lake at dawn")
        val photos = enrolled()

        repeat(3) { photos.wake(WakeReason.USER_REQUESTED) }

        assertTrue(photos.observeTransfers().first().all { it.state == TransferViewState.VERIFIED })
        assertEquals("Both are verified by their receipts; no original is downloaded", 0, icloud.downloads)
        assertEquals("Only the item with something to carry is edited, once", 1, icloud.applied.size)
        val (asset, metadata) = icloud.applied.single()
        assertTrue(asset.startsWith("asset:"))
        assertEquals(PhoneMetadata(favorite = true, caption = "Lake at dawn"), metadata)
    }

    @Test
    fun anAssetICloudAlreadyHadIsNotReFavourited() = runBlocking {
        phone.items += item(1, "liked.jpg", "image/jpeg")
        phone.metadata["content://media/external/images/media/1"] = PhoneMetadata(favorite = true, caption = "Lake at dawn")
        icloud.duplicate = true
        val photos = enrolled()

        repeat(3) { photos.wake(WakeReason.USER_REQUESTED) }

        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals("The user may have un-favourited it in iCloud on purpose", 0, icloud.metadataAttempts)
    }

    @Test
    fun aFailedMetadataEditNeitherFailsNorRepeatsTheUpload() = runBlocking {
        phone.items += item(1, "liked.jpg", "image/jpeg")
        phone.metadata["content://media/external/images/media/1"] = PhoneMetadata(favorite = true)
        icloud.metadataFails = true
        val photos = enrolled()

        repeat(3) { photos.wake(WakeReason.USER_REQUESTED) }

        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals(1, icloud.uploadStarts)
        assertEquals("The edit is tried once, when the upload is verified", 1, icloud.metadataAttempts)
    }

    @Test
    fun storageFullPausesEveryUploadUntilTheUserRetries() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        icloud.storageFull = true

        photos.wake(WakeReason.USER_REQUESTED)

        val waiting = photos.observeTransfers().first().single()
        assertEquals(StoredMessage.ICLOUD_STORAGE_FULL.code, waiting.message)
        assertNotNull(photos.observeBackup().first().storageFullSinceEpochMillis)
        assertEquals(StoredMessage.ICLOUD_STORAGE_FULL.code, photos.observeBackup().first().message)
        assertEquals(1, icloud.uploadStarts)

        icloud.storageFull = false
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("A paused upload is not resumed by the next pass", 1, icloud.uploadStarts)

        photos.backup.retryAfterStorageFull()
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(2, icloud.uploadStarts)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertNull(photos.observeBackup().first().storageFullSinceEpochMillis)
    }

    @Test
    fun accessGrantedWhileAlbaRunsLiftsThePermissionPauseItWasShowing() = runBlocking {
        val photos = enrolled()
        val needsAccess = StoredMessage.BACKUP_PAUSED_ALLOW_FULL_PHOTO_AND_MEDIA_LOCATION_ACCESS.code
        phone.backupAccess = false
        val messages = Channel<String?>(Channel.UNLIMITED)
        val watching = launch(Dispatchers.Default) { photos.observeBackup().collect { messages.send(it.message) } }
        assertEquals(needsAccess, withTimeout(5_000) { messages.receive() })

        // Granting does not restart Alba as revoking does, so nothing else would make the status read access again.
        phone.backupAccess = true
        photos.backup.accessChanged()
        withTimeout(5_000) { while (messages.receive() == needsAccess) Unit }
        watching.cancel()
    }

    @Test
    fun aRemoteUploadPauseKeepsBackupPendingAndItResumesOnceItClears() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        remoteStatus.pause(ProtocolArea.UPLOADS)

        photos.wake(WakeReason.USER_REQUESTED)
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals("Nothing is sent while uploads are paused", 0, icloud.uploadStarts)
        assertTrue("Nothing fails while uploads are paused",
            photos.observeTransfers().first().all { it.state == TransferViewState.WAITING })
        val paused = photos.observeBackup().first()
        assertEquals("pause", paused.protocolPause?.id)
        assertEquals(StoredMessage.BACKUP_PAUSED_FOR_AN_ICLOUD_CHANGE.code, paused.message)
        assertEquals(BackupProgress(backedUp = 0, eligible = 1, pending = 1), photos.backup.backupProgress())

        remoteStatus.clear()
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(1, icloud.uploadStarts)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertNull(photos.observeBackup().first().protocolPause)
    }

    @Test
    fun aRemoteUploadPauseKeepsTheUsersUploadsQueued() = runBlocking {
        val photos = companion()
        remoteStatus.pause(ProtocolArea.UPLOADS)
        photos.uploadSelected(UserSelectedPhoto("content://picker/one", "one.jpg"))

        // The transfer job ends rather than failing or retrying in a loop; the upload waits in the queue.
        photos.runUserUploads()
        assertEquals(0, icloud.uploadStarts)
        assertEquals(TransferViewState.WAITING, photos.observeTransfers().first().single().state)
        assertTrue(photos.hasPendingUserUploads())

        remoteStatus.clear()
        photos.runUserUploads()
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
    }

    @Test
    fun aPauseOfAnotherAreaDoesNotStopUploads() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        remoteStatus.pause(ProtocolArea.LIBRARY_EDITS, ProtocolArea.SHARED_ALBUMS)

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertNull(photos.observeBackup().first().protocolPause)
    }

    @Test
    fun onlyItemsThatSentNothingCanBeRetried() = runBlocking {
        val photos = companion()
        val ticket = photos.uploadSelected(UserSelectedPhoto("content://picker/one", "one.jpg"))
        photos.cancelUserUploads()
        val canceled = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.NEEDS_ATTENTION, canceled.state)
        assertTrue(canceled.retryable)

        photos.backup.retryTransfer(ticket.id)
        val retried = photos.observeTransfers().first().single()
        assertFalse("The retry replaces the canceled row", retried.id == ticket.id)
        photos.runUserUploads()
        val verified = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.VERIFIED, verified.state)
        assertFalse(verified.retryable)

        try {
            photos.backup.retryTransfer(verified.id)
            fail("A sent upload must never be retried blindly")
        } catch (refused: PhotoCompanionException.Refused) {
            assertEquals(StoredMessage.ONLY_ITEMS_THAT_SENT_NOTHING_CAN_BE_RETRIED, refused.reason)
        }
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun anOlderConsentKeepsItsScopeAndAsksAgain() = runBlocking {
        phone.items += item(1, "camera.png", "image/png")
        val photos = enrolled(scope = BackupScope.CAMERA_JPEGS)
        photos.wake(WakeReason.USER_REQUESTED)
        assertFalse(photos.observeBackup().first().disclosureCurrent)
        assertEquals(BackupScope.CAMERA_JPEGS, phone.lastScope)

        val current = enrolled(photos, BackupScope.CAMERA_MEDIA)
        assertTrue(current.observeBackup().first().disclosureCurrent)
    }

    @Test
    fun freeUpSpaceRechecksTheBatchAndLeavesOutItemsThatNoLongerMatch() = runBlocking {
        phone.items += item(1, "one.jpg", "image/jpeg")
        phone.items += item(2, "two.jpg", "image/jpeg")
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        photos.wake(WakeReason.USER_REQUESTED)
        phone.items.forEach { record -> database.catalogDao().upsertItems(listOf(deviceRow(record))) }

        val candidates = photos.backup.freeUpSpaceCandidates()
        assertEquals(phone.items.map { it.id }, candidates.mediaIds)
        assertEquals(phone.items.sumOf { it.byteCount }, candidates.byteCount)

        phone.changed += phone.items[1].contentUri
        val progress = mutableListOf<Pair<Int, Int>>()
        val proposal = photos.prepareTrash(candidates.mediaIds.toSet(), allowPartial = true) { done, total -> progress += done to total }
        assertNull(proposal.blockedReason)
        assertEquals(setOf(phone.items[0].id), proposal.eligibleMediaIds)
        assertEquals(listOf(0 to 2, 1 to 2, 2 to 2), progress)

        val strict = photos.prepareTrash(candidates.mediaIds.toSet())
        assertEquals(StoredMessage.THE_CURRENT_LOCAL_AND_ICLOUD_ORIGINALS_NO_LONGER_MATCH.code, strict.blockedReason)
    }

    @Test
    fun aLongBatchIsSplitSoNoCheckIsOlderThanTheConsentWindow() = runBlocking {
        (1L..3L).forEach { phone.items += item(it, "$it.jpg", "image/jpeg") }
        val photos = enrolled()
        repeat(3) { photos.wake(WakeReason.USER_REQUESTED) }
        phone.items.forEach { record -> database.catalogDao().upsertItems(listOf(deviceRow(record))) }
        // Each check takes 40 s, so the third would start after the batch's checking budget.
        phone.onHash = { clock += 40_000; elapsed += 40_000 }
        val started = clock
        val startedElapsed = elapsed

        val first = photos.prepareTrash(phone.items.map { it.id }.toSet(), allowPartial = true)
        assertEquals(phone.items.take(2).map { it.id }.toSet(), first.eligibleMediaIds)
        assertEquals(listOf(phone.items[2].id), first.unchecked)
        assertEquals("The window runs from the first check", started + 120_000, first.expiresAtEpochMillis)

        clock = started + 121_000
        elapsed = startedElapsed + 121_000
        try {
            photos.beginTrash(first.id)
            fail("A check older than the consent window must not reach Android")
        } catch (refused: PhotoCompanionException.Refused) {
            assertEquals(StoredMessage.TRASH_PROPOSAL_EXPIRED, refused.reason)
        }
    }

    @Test
    fun settingTheWallClockBackDoesNotReviveAnOldCheck() = runBlocking {
        phone.items += item(1, "one.jpg", "image/jpeg")
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        database.catalogDao().upsertItems(listOf(deviceRow(phone.items.single())))
        val proposal = photos.prepareTrash(setOf(phone.items.single().id), allowPartial = true)

        elapsed += 121_000
        clock -= 3_600_000
        try {
            photos.beginTrash(proposal.id)
            fail("The consent window is measured on a clock that never moves back")
        } catch (refused: PhotoCompanionException.Refused) {
            assertEquals(StoredMessage.TRASH_PROPOSAL_EXPIRED, refused.reason)
        }
    }

    @Test
    fun aPhoneFileWhoseRevisionCannotBeReadStaysOnThePhone() = runBlocking {
        phone.items += item(1, "one.jpg", "image/jpeg")
        phone.items += item(2, "two.jpg", "image/jpeg")
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        photos.wake(WakeReason.USER_REQUESTED)
        phone.items.forEach { record -> database.catalogDao().upsertItems(listOf(deviceRow(record))) }
        val proposal = photos.prepareTrash(phone.items.map { it.id }.toSet(), allowPartial = true)

        phone.revisionUnknown += phone.items[1].contentUri
        assertEquals(setOf(phone.items[0].id), photos.beginTrash(proposal.id).mediaIds)
    }

    @Test
    fun aPhoneFileEditedAfterItsCheckIsLeftOutOfTheTrashRequest() = runBlocking {
        phone.items += item(1, "one.jpg", "image/jpeg")
        phone.items += item(2, "two.jpg", "image/jpeg")
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        photos.wake(WakeReason.USER_REQUESTED)
        phone.items.forEach { record -> database.catalogDao().upsertItems(listOf(deviceRow(record))) }
        val proposal = photos.prepareTrash(phone.items.map { it.id }.toSet(), allowPartial = true)
        assertEquals(2, proposal.eligibleMediaIds.size)

        phone.editedAfterCheck += phone.items[1].contentUri
        val handoff = photos.beginTrash(proposal.id)
        assertEquals(setOf(phone.items[0].id), handoff.mediaIds)
    }

    @Test
    fun aFileThatNeverReadsIsSkippedAfterRepeatedFailures() = runBlocking {
        phone.items += item(1, "broken.jpg", "image/jpeg")
        phone.items += item(2, "fine.jpg", "image/jpeg")
        phone.unreadable += phone.items[0].contentUri
        val photos = enrolled()

        repeat(2) { runCatching { photos.wake(WakeReason.USER_REQUESTED) } }
        assertTrue("Early failures retry the same item", photos.observeTransfers().first().isEmpty())
        runCatching { photos.wake(WakeReason.USER_REQUESTED) }
        photos.wake(WakeReason.USER_REQUESTED)

        val rows = photos.observeTransfers().first().associateBy { it.displayName }
        assertEquals(TransferViewState.UNSUPPORTED, rows.getValue("broken.jpg").state)
        assertEquals(StoredMessage.UPLOAD_STAGE_FAILED.code, rows.getValue("broken.jpg").message)
        assertEquals(TransferViewState.VERIFIED, rows.getValue("fine.jpg").state)
    }

    @Test
    fun aRetriedBackupItemStaysUnderTheNetworkSettings() = runBlocking {
        phone.items += item(1, "late.webp", "image/webp", refuse = UnsupportedUploadException.ANIMATED)
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        val skipped = photos.observeTransfers().first().single()
        phone.refusals.clear()
        network = BackupNetwork.METERED

        photos.backup.retryTransfer(skipped.id)
        photos.wake(WakeReason.USER_REQUESTED)
        val retried = photos.observeTransfers().first().single()
        assertTrue(retried.automatic)
        assertEquals("Mobile data is still off for backup", 0, icloud.uploadStarts)
    }

    @Test
    fun progressCountsVerifiedItemsAgainstEverythingBackupCovers() = runBlocking {
        // One pass uploads three at once; the fourth is queued behind them.
        (1L..4L).forEach { phone.items += item(it, "$it.jpg", "image/jpeg") }
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)

        val progress = photos.backup.backupProgress()
        assertEquals(3, progress.backedUp)
        assertEquals(4, progress.eligible)
    }

    @Test
    fun anUploadInterruptedBeforeRegistrationStartsAFreshAttemptAfterABackoff() = runBlocking {
        phone.items += item(1, "video.mp4", "image/jpeg")
        val photos = enrolled()
        icloud.dropAt += "BYTES_SENDING"

        photos.wake(WakeReason.USER_REQUESTED)
        val waiting = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.WAITING, waiting.state)
        assertEquals(StoredMessage.UPLOAD_INTERRUPTED_TRYING_AGAIN.code, waiting.message)

        val idle = photos.wake(WakeReason.BACKGROUND)
        assertEquals("The fresh attempt waits out its backoff", 1, icloud.uploadStarts)
        assertEquals("A background run knows when to come back", clock + Reconciler.retryBackoffMillis(0), idle.nextWorkAtEpochMillis)

        clock += Reconciler.retryBackoffMillis(0)
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(2, icloud.uploadStarts)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        val transferId = photos.observeTransfers().first().single().id.value
        val attempts = database.query("SELECT attemptId, predecessorAttemptId FROM upload_attempts WHERE transferId = ?", arrayOf(transferId)).use { rows ->
            buildList { while (rows.moveToNext()) add(rows.getString(0) to rows.getString(1)) }
        }
        assertEquals(2, attempts.size)
        assertEquals("The fresh attempt names the one it replaces", attempts.first { it.second == null }.first, attempts.first { it.second != null }.second)
        assertEquals("Nothing is suppressed", 0, database.query("SELECT COUNT(*) FROM upload_suppressions", null).use { it.moveToFirst(); it.getInt(0) })
    }

    @Test
    fun automaticRetriesBackOffToADailyCapAndNeverGiveUp() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        repeat(6) { icloud.dropAt += "BYTES_SENDING" }

        val waits = mutableListOf<Long>()
        repeat(6) { tries ->
            photos.wake(WakeReason.USER_REQUESTED)
            val waiting = photos.observeTransfers().first().single()
            assertEquals(TransferViewState.WAITING, waiting.state)
            assertEquals(TransferFailureReason.WAITING_TO_RETRY, waiting.failureReason)
            assertEquals(StoredMessage.UPLOAD_INTERRUPTED_TRYING_AGAIN.code, waiting.message)
            val nextTry = requireNotNull(waiting.nextTryAtEpochMillis)
            waits += nextTry - clock
            assertEquals(tries + 1, icloud.uploadStarts)
            clock = nextTry - 1
            photos.wake(WakeReason.USER_REQUESTED)
            assertEquals("Nothing starts before its next try", tries + 1, icloud.uploadStarts)
            clock = nextTry
        }
        assertEquals("1, 5, 15 and 60 minutes, then daily", listOf(1L, 5, 15, 60, 24 * 60, 24 * 60).map { it * 60_000L }, waits)

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals("Each try was a fresh attempt", 7, icloud.uploadStarts)
    }

    @Test
    fun retryNowSkipsTheBackoff() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        icloud.dropAt += "BYTES_SENDING"
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(1, icloud.uploadStarts)

        assertEquals(1, photos.backup.retryWaitingNow())
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(2, icloud.uploadStarts)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
    }

    @Test
    fun retryingAnItemICloudRefusedReleasesTheOldStagedCopy() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        icloud.rejectStatus = 415
        photos.wake(WakeReason.USER_REQUESTED)
        icloud.rejectStatus = null
        val stopped = photos.observeTransfers().first().single()
        assertEquals(TransferFailureReason.FORMAT_NOT_SUPPORTED, stopped.failureReason)

        // Retried at once, before any later pass could release the stopped item's copy.
        photos.backup.retryTransfer(stopped.id)

        val unreleased = database.query("SELECT COUNT(*) FROM staged_sources WHERE releasedAtEpochMillis IS NULL", null)
            .use { it.moveToFirst(); it.getInt(0) }
        assertEquals("Only the new transfer's copy is kept", 1, unreleased)
        val files = java.io.File(context.filesDir, "upload_staging").listFiles().orEmpty().filter { it.name.endsWith(".original") }
        assertEquals(1, files.size)
    }

    @Test
    fun aNetworkChangeAfterAnUploadWasArmedReleasesItWithoutWaiting() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        // The network turns metered between arming the attempt and sending it: the check before arming still sees Wi-Fi,
        // the one after it sees mobile data. Nothing left the phone.
        icloud.onCaptureChangeToken = { meteredAfterChecks = 1 }
        photos.wake(WakeReason.USER_REQUESTED)
        icloud.onCaptureChangeToken = {}

        val waiting = photos.observeTransfers().first().single()
        assertEquals(TransferViewState.WAITING, waiting.state)
        assertEquals("Nothing was sent", 0, icloud.uploadStarts)
        assertEquals("Nothing is suppressed", 0, database.query("SELECT COUNT(*) FROM upload_suppressions", null).use { it.moveToFirst(); it.getInt(0) })

        network = BackupNetwork.UNMETERED
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun pendingWorkLeavesOutItemsBackupCannotDoOnItsOwn() = runBlocking {
        (1L..12L).forEach { phone.items += item(it, "$it.avif", "image/avif") }
        (20L..23L).forEach { phone.items += item(it, "$it.jpg", "image/jpeg") }
        val photos = enrolled()
        assertEquals("Nothing discovered yet: all of it is to do", 16, photos.backup.backupProgress().pending)

        val startedAt = clock
        photos.wake(WakeReason.USER_REQUESTED)

        val progress = photos.backup.backupProgress()
        assertEquals(16, progress.eligible)
        assertEquals("Twelve unsupported items are skipped, not pending; three uploaded at once, one photo is left", 1, progress.pending)
        assertEquals(3, photos.backup.verifiedSince(startedAt))
    }

    @Test
    fun anUploadThatMayHaveBeenRegisteredIsCheckedAndNeverSentAgain() = runBlocking {
        phone.items += item(1, "camera.jpg", "image/jpeg")
        val photos = enrolled()
        // The connection drops after the registration was sent, so it may be in iCloud.
        icloud.dropAt += "REGISTERING"

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(TransferViewState.CHECKING_ICLOUD, photos.observeTransfers().first().single().state)
        clock += RECONCILIATION_DEADLINE_MILLIS
        photos.wake(WakeReason.USER_REQUESTED)
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.UNRESOLVED, photos.observeTransfers().first().single().state)
        assertEquals(1, icloud.uploadStarts)
    }

    @Test
    fun iCloudIsGivenTheCaptureTimeRatherThanWhenTheFileWasLastModified() = runBlocking {
        phone.items += item(1, "taken.jpg", "image/jpeg").also { phone.dateTaken[it.contentUri] = 1_600_000_000_000L }
        phone.items += item(2, "undated.jpg", "image/jpeg")
        val photos = enrolled()

        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }

        assertEquals(
            listOf(Triple("taken.jpg", 1_600_000_000_000L, null), Triple("undated.jpg", TestPhone.MODIFIED_AT, null)),
            icloud.preparedDates,
        )
    }

    @Test
    fun existingPhotosBackUpNewestFirstAfterWhatIsNew() = runBlocking {
        phone.existing += item(10, "old.jpg", "image/jpeg", capturedAt = 100)
        phone.existing += item(11, "newest-existing.jpg", "image/jpeg", capturedAt = 300)
        phone.existing += item(12, "middle.jpg", "image/jpeg", capturedAt = 200)
        phone.items += item(1, "new.jpg", "image/jpeg")
        val photos = enrolled(includeExisting = true)
        assertTrue(photos.observeBackup().first().includesExisting)

        repeat(5) { photos.wake(WakeReason.USER_REQUESTED) }

        assertEquals(listOf("new.jpg", "newest-existing.jpg", "middle.jpg", "old.jpg"), icloud.uploadedNames)
        assertTrue(photos.observeTransfers().first().all { it.state == TransferViewState.VERIFIED })
        assertEquals(BackupProgress(4, 4), photos.backup.backupProgress())
    }

    @Test
    fun onlyNewItemsBackUpUntilTheUserIncludesExistingOnes() = runBlocking {
        phone.existing += item(10, "old.jpg", "image/jpeg", capturedAt = 100)
        phone.items += item(1, "new.jpg", "image/jpeg")
        val photos = enrolled()

        repeat(3) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals(listOf("new.jpg"), icloud.uploadedNames)
        assertEquals("Progress counts only what backup covers", 1, photos.backup.backupProgress().eligible)

        val widened = photos.changeBackup(BackupChange.IncludeExisting)
        assertTrue(widened.includesExisting)
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals(listOf("new.jpg", "old.jpg"), icloud.uploadedNames)
        assertEquals(2, photos.backup.backupProgress().backedUp)
    }

    @Test
    fun anExistingCopyOfBytesAlreadyBackedUpIsNotUploadedAgain() = runBlocking {
        phone.items += item(1, "IMG_1.jpg", "image/jpeg")
        phone.existing += item(10, "IMG_1 (copy).jpg", "image/jpeg", capturedAt = 100).also { phone.bytes[it.contentUri] = bytes(1) }
        phone.existing += item(11, "other.jpg", "image/jpeg", capturedAt = 50)
        val photos = enrolled(includeExisting = true)

        repeat(4) { photos.wake(WakeReason.USER_REQUESTED) }

        assertEquals(listOf("IMG_1.jpg", "other.jpg"), icloud.uploadedNames)
    }

    @Test
    fun anExistingItemRedatedPastTheCursorDuringTheReadIsStillBackedUp() = runBlocking {
        phone.existing += item(10, "newest.jpg", "image/jpeg", capturedAt = 300)
        // A pass uploads three and queues three more, so the read is still going after the first pass.
        val middles = (1L..5L).map { "middle-$it.jpg" }
        middles.forEachIndexed { index, name -> phone.existing += item(11L + index, name, "image/jpeg", capturedAt = 290L - index * 10) }
        phone.existing += item(19, "oldest.jpg", "image/jpeg", capturedAt = 100)
        val photos = enrolled(includeExisting = true)
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(setOf("newest.jpg", "middle-1.jpg", "middle-2.jpg"), icloud.uploadedNames.toSet())

        // Edited to a capture time newer than where the read is: it is now behind the cursor.
        val index = phone.existing.indexOfFirst { it.fileName == "oldest.jpg" }
        phone.existing[index] = phone.existing[index].copy(capturedAtEpochMillis = 400)
        repeat(6) { photos.wake(WakeReason.USER_REQUESTED) }

        assertEquals((listOf("newest.jpg", "oldest.jpg") + middles).toSet(), icloud.uploadedNames.toSet())
        assertEquals(7, icloud.uploadedNames.size)
        val reads = phone.existingPagesRead
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals("A complete scan is not read again", reads, phone.existingPagesRead)
    }

    @Test
    fun aLargeExistingLibraryIsReadAFewPagesAPassAndResumesWhereItStopped() = runBlocking {
        // Nothing here can be staged, so each pass reads its page budget and saves where it got to.
        (100L..399L).forEach { phone.existing += item(it, "$it.avif", "image/avif", capturedAt = it) }
        val photos = enrolled(includeExisting = true)

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(10, phone.existingPagesRead)
        assertEquals(200, photos.observeTransfers().first().size)

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("The second pass starts after the first one's last item", 15, phone.existingPagesRead)
        assertEquals(300, photos.observeTransfers().first().size)
        assertEquals(0, icloud.uploadStarts)
    }

    override fun companion() = companion(elapsedRealtime = { elapsed }, protocolStatus = remoteStatus)

    private fun item(id: Long, name: String, mime: String, refuse: String? = null, capturedAt: Long = NOW + id) =
        phone.record(id, name, bytes(id), capturedAt, mime).also { if (refuse != null) phone.refusals[it.contentUri] = refuse }

    private companion object {
        fun bytes(id: Long) = byteArrayOf(-1, -40, -1, 1, 2, 3, id.toByte())
    }
}
