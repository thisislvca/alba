package me.lvca.alba.app.ui.gallery

internal fun thumbnailSizeBucket(longestSidePx: Int): Int = when {
    longestSidePx <= 0 -> 0
    longestSidePx <= 256 -> 256
    longestSidePx <= 512 -> 512
    longestSidePx <= 1_024 -> 1_024
    else -> 2_048
}
