package me.lvca.alba.engine.companion

import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.database.VerificationProofEntity
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.WakeReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Backed up by receipt is not enough to delete a phone copy. Free up space downloads each iCloud original right before
 * Android's trash request and compares every byte; only items that pass are offered, and their proof becomes a byte
 * proof. An item whose iCloud original differs stays on the phone, flagged, and is never offered again.
 */
class FreeUpSpaceByteCheckTest : BackupHarness() {
    @Test
    fun theByteCheckRunsRightBeforeDeletionAndOnlyItemsThatPassAreOffered() = runBlocking {
        val good = phone.add(1)
        val bad = phone.add(2)
        val photos = enrolled()
        repeat(2) { photos.wake(WakeReason.USER_REQUESTED) }
        assertEquals("Both are backed up by their receipts", listOf("RECEIPT", "RECEIPT"), proofs().map { it.method })
        assertEquals("Nothing was downloaded to back them up", 0, icloud.downloads)
        listOf(good, bad).forEach { database.catalogDao().upsertItems(listOf(deviceRow(it))) }
        assertEquals(setOf(good.id, bad.id), photos.backup.freeUpSpaceCandidates().mediaIds.toSet())

        // iCloud now serves something else for the second photo's original.
        val badMaster = icloud.registered.single { icloud.stored[it.master.name].contentEquals(phone.bytes[bad.contentUri]) }.master.name
        icloud.serveAs = { bytes -> if (bytes.contentEquals(icloud.stored[badMaster])) bytes.copyOf().also { it[it.lastIndex]++ } else bytes }

        val proposal = photos.prepareTrash(setOf(good.id, bad.id), allowPartial = true)

        assertEquals("Each item is downloaded and compared before deletion", 2, icloud.downloads)
        assertEquals(setOf(good.id), proposal.eligibleMediaIds)
        assertEquals(StoredMessage.THE_CURRENT_LOCAL_AND_ICLOUD_ORIGINALS_NO_LONGER_MATCH.code, proposal.refusals[bad.id])
        val handoff = photos.beginTrash(proposal.id)
        assertEquals("Only the item that passed goes to Android's trash request", setOf(good.id), handoff.mediaIds)

        val byMedia = proofs().associateBy { it.mediaId }
        assertEquals("A passing item's proof is upgraded", VerificationProofEntity.METHOD_BYTES, byMedia.getValue(good.id).method)
        assertEquals(NOW, byMedia.getValue(good.id).byteCheckedAtEpochMillis)
        assertNull(byMedia.getValue(good.id).invalidatedAtEpochMillis)
        assertEquals("A failing item is flagged", VerificationProofEntity.BYTE_CHECK_FAILED, byMedia.getValue(bad.id).invalidationReason)
        assertEquals("and never offered for deletion again", listOf(good.id), photos.backup.freeUpSpaceCandidates().mediaIds)
    }

    @Test
    fun anICloudReadThatFailsKeepsThePhoneCopyWithoutFlaggingIt() = runBlocking {
        val item = phone.add(1)
        val photos = enrolled()
        photos.wake(WakeReason.USER_REQUESTED)
        icloud.serveAs = { throw java.io.IOException("connection reset") }

        val proposal = photos.prepareTrash(setOf(item.id), allowPartial = true)

        assertEquals(emptySet<String>(), proposal.eligibleMediaIds)
        assertEquals(StoredMessage.COULD_NOT_REACH_ICLOUD_TO_CHECK.code, proposal.refusals[item.id])
        val proof = proofs().single()
        assertNull("A failed read says nothing about the copies", proof.invalidatedAtEpochMillis)
        assertEquals(VerificationProofEntity.METHOD_RECEIPT, proof.method)
    }

    private fun proofs(): List<VerificationProofEntity> = strings("SELECT proofId FROM verification_proofs ORDER BY mediaId")
        .map { runBlocking { requireNotNull(database.verificationDao().findProof(it)) } }
}
