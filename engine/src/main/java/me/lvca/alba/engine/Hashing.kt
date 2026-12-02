package me.lvca.alba.engine

import me.lvca.alba.engine.model.OneShotUploadSource
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/** Lowercase hex, as SHA-256 digests are stored and compared. */
internal fun ByteArray.toHex(): String = joinToString(separator = "") { byte -> "%02x".format(byte) }

/** SHA-256 of [value]'s UTF-8 bytes, in hex: a stable, file-name-safe key. */
internal fun sha256Hex(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).toHex()

/** [file] as an upload body that can be read once, with its already verified size and hash. */
internal class OneShotFileSource(
    private val file: File,
    override val byteCount: Long,
    override val sha256Hex: String,
) : OneShotUploadSource {
    private val opened = AtomicBoolean(false)

    override fun openOnce(): InputStream {
        check(opened.compareAndSet(false, true)) { "Upload source may be opened only once" }
        return file.inputStream()
    }
}
