package me.lvca.alba.protocol.fixture

import java.io.InputStream

/** The shipped demo catalog, for tests that never decode a bundled photo. */
internal fun demoSource(includeSharedAlbums: Boolean = false, openVideo: (() -> InputStream)? = null) =
    FixtureICloudCatalogSource(includeSharedAlbums, openPhoto = { error("This test reads no demo photo") }, openVideo = openVideo)
