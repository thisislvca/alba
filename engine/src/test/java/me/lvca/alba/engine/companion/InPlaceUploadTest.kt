package me.lvca.alba.engine.companion

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.engine.model.WakeReason
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * A MediaStore original is uploaded from where it is, hashed as it is read, with no private copy. An original edited
 * after it was queued, or while it was being sent, never reaches iCloud in that state: the upload stops before its last
 * bytes, and the item is read again and uploads its new version.
 */
class InPlaceUploadTest : BackupHarness() {
    private val stagingDirectory get() = File(context.filesDir, "upload_staging")

    @Before
    fun readInPlace() {
        phone.readsInPlace = true
    }

    @Test
    fun aMediaStoreOriginalUploadsFromWhereItIsWithoutAPrivateCopy() = runBlocking {
        val item = phone.add(1)
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals("Nothing was copied into private storage", emptyList<String>(), stagingDirectory.list().orEmpty().toList())
        assertEquals("Read once to queue it and once as it was sent", 2, phone.inPlaceOpens[item.contentUri])
        assertArrayEquals(phone.bytes[item.contentUri], icloud.stored.values.single())
        assertEquals(0, icloud.downloads)
    }

    @Test
    fun anOriginalEditedWhileItIsSentStopsBeforeItsLastBytesAndItsNewVersionUploads() = runBlocking {
        val item = phone.add(1)
        val original = phone.bytes.getValue(item.contentUri)
        val edited = TestPhone.jpeg(id = 9, size = 11)
        // The second open is the upload: the photo is edited while its bytes are being read for the request.
        phone.onOpenedInPlace = { uri, opens -> if (opens == 2) phone.edit(uri, edited) }
        val photos = enrolled()

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals("The first version was never registered", 0, icloud.registrations)
        assertEquals("Its upload was let go as never registered", "SOURCE_CHANGED", uncertaintyReasons().single())
        assertEquals(TransferViewState.WAITING, photos.observeTransfers().first().single().state)

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals(1, icloud.registrations)
        assertArrayEquals("iCloud has the new version", edited, icloud.stored.values.single())
        assertTrue(icloud.stored.values.none { it.contentEquals(original) })
    }

    @Test
    fun anOriginalEditedAfterItWasQueuedIsReadAgainBeforeItUploads() = runBlocking {
        (1L..4L).forEach { phone.add(it) }
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        // The fourth was queued while the first three uploaded; it is edited before its turn.
        val fourth = phone.items.last()
        assertEquals(TransferViewState.WAITING, photos.observeTransfers().first().single { it.displayName == fourth.fileName }.state)
        val edited = TestPhone.jpeg(id = 40, size = 9)
        phone.edit(fourth.contentUri, edited)

        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }

        assertTrue(photos.observeTransfers().first().all { it.state == TransferViewState.VERIFIED })
        assertEquals(4, icloud.registrations)
        assertTrue("The edited version is what reached iCloud", icloud.stored.values.any { it.contentEquals(edited) })
    }

    private fun uncertaintyReasons() = strings("SELECT reason FROM upload_uncertainties")
}
