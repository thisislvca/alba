package me.lvca.alba.engine.model

enum class LocalMediaCategory { VIEWERS, PREVIEWS, ORIGINALS }

data class LocalMediaStorage(
    val previewBytes: Long,
    val viewerBytes: Long,
    val originalBytes: Long,
    val availableBytes: Long,
    /** Thumbnails of the offline set, within [previewBytes]. */
    val offlineThumbnailBytes: Long = 0,
    /** The cache under its limit: full-size images and thumbnails of photos outside the offline set. */
    val cacheBytes: Long = 0,
) {
    val totalBytes: Long get() = previewBytes + viewerBytes + originalBytes
}
