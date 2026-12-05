package me.lvca.alba.app.fixture

import android.content.Context
import me.lvca.alba.app.di.GraphOverrides
import me.lvca.alba.engine.model.ProtocolStatusGate
import me.lvca.alba.fixture.FixtureAppleTransport
import me.lvca.alba.fixture.FixtureICloudCatalogSource
import me.lvca.alba.fixture.FixtureSession
import me.lvca.alba.fixture.FixtureSessionStore
import me.lvca.alba.protocol.account.ICloudAccountManager
import java.io.File

/**
 * A verified iCloud account that never reaches Apple, for tests, store screenshots and the benchmark and profile builds.
 * Its library is the fixture catalog (`:fixture-library`), read through the real repository; Apple only ever validates
 * and ends its session. Any other request to Apple fails where it is made and is kept in [transport] for the test to
 * report.
 *
 * [signedIn] starts with the session saved, as for a returning user; otherwise the account is signed out until
 * [signIn]. [generatedItems] adds that many generated photos to its library, to measure a large one.
 */
class FixtureAccount(context: Context, signedIn: Boolean = false, generatedItems: Int = 0) {
    val sessionStore = FixtureSessionStore(FixtureSession.SNAPSHOT.takeIf { signedIn })
    val transport = FixtureAppleTransport()
    val catalog = FixtureICloudCatalogSource(
        includeSharedAlbums = true,
        uploadDirectory = File(context.cacheDir, "fixture-imports").apply { deleteRecursively(); mkdirs() },
        generatedItems = generatedItems,
    )

    /** Runs the graph on this account. No remote protocol status: nothing pauses its edits. */
    val overrides: GraphOverrides
        get() = GraphOverrides(cloudCatalog = catalog, sessionStore = sessionStore, transport = transport, protocolStatus = ProtocolStatusGate.Open)

    /** Saves the session and restores it, as the app does at start-up for a returning user. */
    suspend fun signIn(accountManager: ICloudAccountManager) {
        sessionStore.save(FixtureSession.SNAPSHOT)
        accountManager.restore(force = true)
    }
}
