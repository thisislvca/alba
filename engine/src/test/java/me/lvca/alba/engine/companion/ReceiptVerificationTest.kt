package me.lvca.alba.engine.companion

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.database.TransferState
import me.lvca.alba.engine.database.VerificationProofEntity
import me.lvca.alba.engine.model.AutomaticBackupPolicy
import me.lvca.alba.engine.model.TransferViewState
import me.lvca.alba.engine.model.UserSelectedPhoto
import me.lvca.alba.engine.model.WakeReason
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * An upload is backed up when Apple's receipt for the exact bytes sent matches the new CPLMaster in iCloud's change
 * feed: same size, same checksum, and a fingerprint equal to that checksum. Nothing is downloaded on that path.
 */
class ReceiptVerificationTest : BackupHarness() {
    @Test
    fun aReceiptMatchBacksUpWithoutDownloadingTheOriginal() = runBlocking {
        val photos = companion()
        val original = phone.add(1)
        photos.uploadSelected(UserSelectedPhoto(original.contentUri, original.fileName))

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferViewState.VERIFIED, photos.observeTransfers().first().single().state)
        assertEquals("The receipt is enough; the original is never downloaded", 0, icloud.downloads)
        assertEquals(VerificationProofEntity.METHOD_RECEIPT, proofMethods().single())
        val bytes = phone.bytes.getValue(original.contentUri)
        val acceptance = database.query("SELECT receiptByteCount, receiptFileChecksum, sentByteCount, sentSha256Hex FROM upload_acceptances", null)
            .use { cursor -> cursor.moveToFirst(); List(4) { cursor.getString(it) } }
        assertEquals(
            "The receipt and the hash of the bytes as they were sent are kept with the acceptance",
            listOf(bytes.size.toString(), TestICloud.checksum(bytes), bytes.size.toString(), sha256(bytes)),
            acceptance,
        )
    }

    @Test
    fun aSizeThatDiffersFromTheReceiptIsNoMatch() = runBlocking {
        icloud.recordAs = { it.copy(originalByteCount = it.originalByteCount!! + 1) }
        expectNoMatch()
    }

    @Test
    fun aChecksumThatDiffersFromTheReceiptIsNoMatch() = runBlocking {
        icloud.recordAs = { it.copy(originalFileChecksum = "apple:other") }
        expectNoMatch()
    }

    @Test
    fun aFingerprintThatDiffersFromTheReceiptIsNoMatch() = runBlocking {
        icloud.recordAs = { it.copy(originalFingerprint = "apple:other") }
        expectNoMatch()
    }

    @Test
    fun twoRecordsMatchingTheReceiptAreAmbiguousAndNeverUploadedAgain() = runBlocking {
        val photos = companion()
        val original = phone.add(1)
        val bytes = phone.bytes.getValue(original.contentUri)
        // Another client uploaded the same bytes meanwhile: its master carries the same size and checksum.
        icloud.extraPairs += icloud.pairLike(bytes, "master:other")
        photos.uploadSelected(UserSelectedPhoto(original.contentUri, original.fileName))

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferState.AMBIGUOUS, state())
        assertEquals(0, icloud.downloads)
        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals(1, icloud.registrations)
    }

    @Test
    fun aLostRegistrationResponseIsMatchedByTheReceiptInTheJournal() = runBlocking {
        val photos = companion()
        val original = phone.add(1)
        icloud.lostResponses = 1
        photos.uploadSelected(UserSelectedPhoto(original.contentUri, original.fileName))

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferState.VERIFIED, state())
        assertEquals(0, icloud.downloads)
        assertEquals(VerificationProofEntity.METHOD_RECEIPT, proofMethods().single())
        assertEquals(1, icloud.registrations)
    }

    @Test
    fun anUploadWithNoReceiptFallsBackToTheByteCheck() = runBlocking {
        // An attempt from before receipts were kept has none: its candidates are downloaded and compared.
        icloud.receiptFor = { null }
        val photos = companion()
        val original = phone.add(1)
        photos.uploadSelected(UserSelectedPhoto(original.contentUri, original.fileName))

        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals(TransferState.VERIFIED, state())
        assertEquals(1, icloud.downloads)
        assertEquals(VerificationProofEntity.METHOD_BYTES, proofMethods().single())
    }

    private suspend fun expectNoMatch() {
        val photos = companion()
        val original = phone.add(1)
        photos.uploadSelected(UserSelectedPhoto(original.contentUri, original.fileName))

        photos.wake(WakeReason.USER_REQUESTED)
        assertEquals("No match is not verified", TransferState.READ_FAILURE, state())

        clock += RECONCILIATION_DEADLINE_MILLIS
        photos.wake(WakeReason.USER_REQUESTED)

        assertEquals("Unmatched by the deadline goes to the existing uncertainty handling", TransferState.NOT_OBSERVED, state())
        assertEquals(0, proofMethods().size)
        assertEquals("Never downloaded, and never uploaded again", 0 to 1, icloud.downloads to icloud.registrations)
    }

    override fun companion() = companion(policy = AutomaticBackupPolicy { false })
}
