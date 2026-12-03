package me.lvca.alba.fixture

import java.io.InputStream

/**
 * The fixture library's bundled photos and video, Java resources of this module, so they load the same way under
 * Robolectric, in device tests and in the benchmark build. Their sources and licence are in THIRD_PARTY_NOTICES.md.
 */
object FixtureMedia {
    /** The photo for fixture [index]; the video and the Live Photo (19 and 20) show the same coast as their still. */
    fun photo(index: Int): InputStream = open(if (index in setOf(19, 20)) "photos/ocean.webp" else "photos/%02d.webp".format(index))

    /** The clip behind the fixture video and the Live Photo's motion. */
    fun video(): InputStream = open("video.mp4")

    private fun open(path: String): InputStream =
        requireNotNull(FixtureMedia::class.java.getResourceAsStream("/fixture/$path")) { "Missing fixture media: $path" }
}
