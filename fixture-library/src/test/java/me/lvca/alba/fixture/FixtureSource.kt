package me.lvca.alba.fixture

import java.io.InputStream

/** The fixture catalog, for tests that never decode a bundled photo. */
internal fun fixtureSource(includeSharedAlbums: Boolean = false, openVideo: () -> InputStream = FixtureMedia::video) =
    FixtureICloudCatalogSource(includeSharedAlbums, openPhoto = { error("This test reads no fixture photo") }, openVideo = openVideo)
