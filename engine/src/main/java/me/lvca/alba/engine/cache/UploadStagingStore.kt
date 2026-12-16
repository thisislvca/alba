package me.lvca.alba.engine.cache

import android.content.Context
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import me.lvca.alba.engine.OneShotFileSource
import me.lvca.alba.engine.model.OneShotUploadSource
import me.lvca.alba.engine.sha256Hex
import me.lvca.alba.engine.source.CaptureTime
import me.lvca.alba.engine.source.CaptureTimes
import me.lvca.alba.engine.source.DeviceOriginalEvidence
import me.lvca.alba.engine.source.ExactOriginalEvidence
import me.lvca.alba.engine.source.UploadMediaFormat
import me.lvca.alba.engine.source.UploadMediaValidator
import me.lvca.alba.engine.toHex
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

data class StagedUploadFile(
    val path: String,
    val byteCount: Long,
    val sha256Hex: String,
)

data class StagedExactOriginal(
    val ownedFileToken: String,
    val byteCount: Long,
    val sha256Hex: String,
    val evidence: ExactOriginalEvidence,
    /** Read from the staged bytes, which are never changed; null when nothing dates the item. */
    val captureTime: CaptureTime? = null,
)

/** The staged bytes are gone or no longer match their recorded size and digest. Reading again cannot fix it. */
class StagedOriginalUnavailableException(message: String) : IllegalArgumentException(message)

class UploadStagingStore(
    context: Context,
    private val availableBytes: (() -> Long)? = null,
) {
    private val root = File(context.applicationContext.filesDir, "upload_staging").apply {
        check(isDirectory || mkdirs()) { "Could not create private upload staging" }
    }
    private val canonicalRoot = root.canonicalFile

    suspend fun stage(
        transferId: String,
        writer: suspend (OutputStream) -> DeviceOriginalEvidence,
    ): StagedUploadFile = withContext(Dispatchers.IO) {
        val destination = File(canonicalRoot, "${sha256Hex(transferId)}.bin")
        val temporary = File(canonicalRoot, "${sha256Hex(transferId)}.tmp")

        try {
            val evidence = FileOutputStream(temporary).use { output ->
                val result = writer(StorageWriteGuard(output, currentCoroutineContext(), { availableBytes?.invoke() ?: canonicalRoot.usableSpace }))
                output.flush()
                output.fd.sync()
                result
            }
            try {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    temporary.toPath(),
                    destination.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
            StagedUploadFile(
                path = destination.absolutePath,
                byteCount = evidence.byteCount,
                sha256Hex = evidence.sha256Hex,
            )
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
    }

    /**
     * Stages the bytes [writer] writes as an exact original. Its capture time is read from the staged bytes, unless
     * [captureTime] gives it: a converted copy keeps its original's, never the time it was converted.
     */
    suspend fun stageExact(
        captureTime: CaptureTime? = null,
        writer: suspend (OutputStream) -> ExactOriginalEvidence,
    ): StagedExactOriginal = withContext(Dispatchers.IO) {
        val token = "${UUID.randomUUID()}.original"
        val destination = File(canonicalRoot, token)
        val temporary = File(canonicalRoot, "$token.tmp")
        check(!destination.exists()) { "Upload stage token collision" }

        try {
            val evidence = FileOutputStream(temporary).use { output ->
                val result = writer(StorageWriteGuard(output, currentCoroutineContext(), { availableBytes?.invoke() ?: canonicalRoot.usableSpace }))
                output.flush()
                output.fd.sync()
                result
            }
            require(evidence.byteCount == temporary.length()) {
                "Exact-original byte count changed while staging"
            }
            val stagedDigest = temporary.inputStream().use(::sha256)
            require(stagedDigest == evidence.sha256Hex) {
                "Exact-original digest changed while staging"
            }
            val header = ByteArray(minOf(temporary.length(), 4096L).toInt())
            java.io.DataInputStream(temporary.inputStream()).use { it.readFully(header) }
            val format = UploadMediaFormat.detect(header)
            require(evidence.formatValidated && evidence.mimeType == format.mimeType) { "Staged media format changed" }
            UploadMediaValidator.validate(temporary, format)
            val staged = captureTime
                ?: CaptureTimes.read(temporary, format.mimeType, evidence.dateTakenEpochMillis, evidence.lastModifiedAtEpochMillis)
            moveAtomically(temporary, destination)
            syncDirectory()
            StagedExactOriginal(
                ownedFileToken = token,
                byteCount = evidence.byteCount,
                sha256Hex = stagedDigest,
                evidence = evidence,
                captureTime = staged,
            )
        } catch (error: Throwable) {
            temporary.delete()
            destination.delete()
            throw error
        }
    }

    suspend fun openVerified(
        ownedFileToken: String,
        expectedByteCount: Long,
        expectedSha256Hex: String,
    ): OneShotUploadSource = withContext(Dispatchers.IO) {
        val file = ownedTokenFile(ownedFileToken)
            ?: throw StagedOriginalUnavailableException("Upload staging token is not owned by Alba")
        if (!file.isFile || !file.canRead()) throw StagedOriginalUnavailableException("Staged original is missing")
        if (file.length() != expectedByteCount) throw StagedOriginalUnavailableException("Staged original byte count changed")
        val actualDigest = file.inputStream().use(::sha256)
        if (actualDigest != expectedSha256Hex) throw StagedOriginalUnavailableException("Staged original digest changed")
        OneShotFileSource(file, expectedByteCount, expectedSha256Hex)
    }

    /**
     * A private folder for one conversion's scratch files (the original's bytes and the converted copy before it is
     * staged), emptied first: only one conversion runs at a time.
     */
    fun conversionWorkspace(): File = File(canonicalRoot.parentFile, "upload_conversion").apply {
        deleteRecursively()
        check(mkdirs() || isDirectory) { "Could not create the conversion folder" }
    }

    /** Bytes free where originals are staged. */
    fun freeBytes(): Long = availableBytes?.invoke() ?: canonicalRoot.usableSpace

    fun deleteOwned(ownedFileToken: String): Boolean {
        val file = ownedTokenFile(ownedFileToken) ?: return false
        return !file.exists() || file.delete()
    }

    fun sweepOrphans(
        retainedTokens: Set<String>,
        minimumAgeMillis: Long = ORPHAN_GRACE_MILLIS,
    ): Int {
        require(minimumAgeMillis >= 0L)
        var removed = 0
        val staleCutoff = System.currentTimeMillis() - minimumAgeMillis
        canonicalRoot.listFiles().orEmpty().forEach { file ->
            val owned = file.parentFile == canonicalRoot
            val retained = file.name in retainedTokens
            val oldEnoughToBeOrphaned = file.lastModified() <= staleCutoff
            if (owned && !retained && oldEnoughToBeOrphaned && file.delete()) removed += 1
        }
        return removed
    }

    fun isReadable(path: String?): Boolean = ownedFile(path)?.let { it.isFile && it.canRead() } == true

    private fun ownedFile(path: String?): File? {
        if (path == null) return null
        val file = runCatching { File(path).canonicalFile }.getOrNull() ?: return null
        return file.takeIf { it.parentFile == canonicalRoot }
    }

    private fun ownedTokenFile(token: String): File? {
        if (!token.matches(OWNED_TOKEN_PATTERN)) return null
        val file = runCatching { File(canonicalRoot, token).canonicalFile }.getOrNull() ?: return null
        return file.takeIf { it.parentFile == canonicalRoot }
    }

    private fun moveAtomically(temporary: File, destination: File) {
        try {
            Files.move(
                temporary.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temporary.toPath(), destination.toPath())
        }
    }

    private fun syncDirectory() {
        runCatching {
            val descriptor = Os.open(canonicalRoot.absolutePath, OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(descriptor)
            } finally {
                Os.close(descriptor)
            }
        }
    }

    private fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().toHex()
    }

    private companion object {
        val OWNED_TOKEN_PATTERN = Regex("[0-9a-fA-F-]{36}\\.(?:jpeg|original)")
        const val ORPHAN_GRACE_MILLIS = 60L * 60L * 1_000L
    }
}
