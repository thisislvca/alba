package me.lvca.alba.engine.companion

import me.lvca.alba.engine.database.AccountEntity
import me.lvca.alba.engine.database.RemoteAssetPairEntity
import me.lvca.alba.engine.model.AccountBinding
import me.lvca.alba.engine.model.RemotePairCandidate
import me.lvca.alba.engine.model.RemoteRecordRef
import me.lvca.alba.engine.sha256Hex
import me.lvca.alba.engine.toHex
import java.io.OutputStream
import java.security.MessageDigest

internal fun AccountEntity.toBinding() = AccountBinding(accountId, authEpoch, operationFence)

/** The stable id of [pair] under [binding]'s account. */
internal fun remotePairId(binding: AccountBinding, pair: RemotePairCandidate): String =
    sha256Hex(listOf(binding.accountId, pair.master.name, pair.asset.name).joinToString("\u0000"))

/** [this] pair as observed under [binding] at [observedAt], in the personal library's PrimarySync zone. */
internal fun RemotePairCandidate.toPairEntity(binding: AccountBinding, observedAt: Long) = RemoteAssetPairEntity(
    remotePairId = remotePairId(binding, this),
    accountId = binding.accountId,
    observedAuthEpoch = binding.authEpoch,
    databaseScope = RemoteAssetPairEntity.PRIVATE_DATABASE_SCOPE,
    zoneName = "PrimarySync",
    masterRecordName = master.name,
    masterChangeTag = master.changeTag,
    masterDeleted = masterDeleted,
    assetRecordName = asset.name,
    assetChangeTag = asset.changeTag,
    assetDeleted = assetDeleted,
    relationIsCurrent = relationIsCurrent,
    originalResourceIdentity = originalResourceIdentity,
    hydratedAtEpochMillis = observedAt,
)

internal fun RemoteAssetPairEntity.toCandidate() = RemotePairCandidate(
    master = RemoteRecordRef(masterRecordName, masterChangeTag),
    asset = RemoteRecordRef(assetRecordName, assetChangeTag),
    relationIsCurrent = relationIsCurrent,
    masterDeleted = masterDeleted,
    assetDeleted = assetDeleted,
    originalResourceIdentity = originalResourceIdentity,
)

internal class HashingOutputStream : OutputStream() {
    private val digest = MessageDigest.getInstance("SHA-256")
    var byteCount: Long = 0
        private set

    override fun write(value: Int) {
        digest.update(value.toByte())
        byteCount += 1
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        digest.update(buffer, offset, length)
        byteCount += length
    }

    fun sha256Hex(): String = (digest.clone() as MessageDigest).digest().toHex()
}
