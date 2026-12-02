package me.lvca.alba.engine.repository

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import me.lvca.alba.engine.OneShotFileSource
import me.lvca.alba.engine.model.OneShotUploadSource
import me.lvca.alba.engine.source.UploadMediaFormat
import me.lvca.alba.engine.source.UploadMediaValidator
import me.lvca.alba.engine.toHex
import java.io.File
import java.security.MessageDigest

internal data class PreparedSharedUpload(val format: UploadMediaFormat, val source: OneShotUploadSource)

/** Owns blocking validation and hashing for both shared contribution and save-to-library. */
internal suspend fun prepareSharedUpload(file: File): PreparedSharedUpload = withContext(Dispatchers.IO) {
    val format = UploadMediaFormat.detect(file.inputStream().use { it.readPrefix(4096) })
    UploadMediaValidator.validate(file, format)
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    PreparedSharedUpload(format, OneShotFileSource(file, file.length(), digest.digest().toHex()))
}

private fun java.io.InputStream.readPrefix(limit: Int): ByteArray {
    require(limit >= 0)
    val buffer = ByteArray(limit)
    var offset = 0
    while (offset < limit) {
        val count = read(buffer, offset, limit - offset)
        if (count < 0) break
        if (count == 0) continue
        offset += count
    }
    return if (offset == limit) buffer else buffer.copyOf(offset)
}
