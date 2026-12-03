package me.lvca.alba.app.fixture

import android.content.Context
import me.lvca.alba.app.di.GraphOverrides
import me.lvca.alba.engine.model.ProtocolStatusGate
import me.lvca.alba.protocol.account.AppleSessionSnapshot
import me.lvca.alba.protocol.account.AppleSessionStore
import me.lvca.alba.protocol.account.ICloudAccountManager
import me.lvca.alba.protocol.account.PersistedCookie
import me.lvca.alba.protocol.fixture.FixtureICloudCatalogSource
import me.lvca.alba.protocol.network.AppleHttpRequest
import me.lvca.alba.protocol.network.AppleHttpResponse
import me.lvca.alba.protocol.network.AppleHttpTransport
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Collections

/**
 * A verified iCloud account that never reaches Apple, for tests, store screenshots and the benchmark and profile builds.
 * Its library is the fixture catalog, read through the real repository; Apple only ever validates and ends its session.
 * Any other request to Apple fails where it is made and is kept in [transport] for the test to report.
 *
 * [signedIn] starts with the session saved, as for a returning user; otherwise the account is signed out until
 * [signIn].
 */
class FixtureAccount(context: Context, signedIn: Boolean = false) {
    val sessionStore = FixtureSessionStore(SESSION.takeIf { signedIn })
    val transport = FixtureAppleTransport()
    val catalog = FixtureICloudCatalogSource(
        includeSharedAlbums = true,
        openPhoto = { index -> context.assets.open(if (index in setOf(19, 20)) "demo/ocean.webp" else "demo/${index.toString().padStart(2, '0')}.webp") },
        openVideo = { context.assets.open("fixture_video.mp4") },
        uploadDirectory = File(context.cacheDir, "fixture-imports").apply { deleteRecursively(); mkdirs() },
    )

    /** Runs the graph on this account. No remote protocol status: nothing pauses its edits. */
    val overrides: GraphOverrides
        get() = GraphOverrides(cloudCatalog = catalog, sessionStore = sessionStore, transport = transport, protocolStatus = ProtocolStatusGate.Open)

    /** Saves the session and restores it, as the app does at start-up for a returning user. */
    suspend fun signIn(accountManager: ICloudAccountManager) {
        sessionStore.save(SESSION)
        accountManager.restore(force = true)
    }

    companion object {
        /** A session with iCloud Photos, so the account is verified. */
        val SESSION = AppleSessionSnapshot(
            accountName = "fixture@example.com",
            clientId = "fixture-client",
            accountCountryCode = "ITA",
            sessionId = "fixture-session",
            sessionToken = "fixture-token",
            trustToken = null,
            dsid = "1000",
            webservices = mapOf("ckdatabasews" to "https://p01-ckdatabasews.icloud.com"),
            cookies = emptyList(),
        )
    }
}

/** Keeps the session in memory, so each application starts from what its test chose. */
class FixtureSessionStore(@Volatile private var saved: AppleSessionSnapshot?) : AppleSessionStore {
    override suspend fun load() = saved

    override suspend fun save(snapshot: AppleSessionSnapshot) {
        saved = snapshot
    }

    override suspend fun clear() {
        saved = null
    }
}

/**
 * Apple for the fixture account: it validates the session (or, once [sessionAccepted] is false, rejects it and its
 * renewal, as when it expired) and ends it, and nothing else. A request for anything else (the library, uploads,
 * sign-in) means the app went to Apple where the fixture catalog should have answered. It fails, and stays in
 * [unexpected] for [verifyNoUnexpectedRequests].
 */
class FixtureAppleTransport : AppleHttpTransport {
    private val refused = Collections.synchronizedList(mutableListOf<String>())

    /** Requests the fixture account refused, in order. */
    val unexpected: List<String> get() = synchronized(refused) { refused.toList() }

    /** Whether Apple still accepts the session; false makes the next restore find it expired. */
    @Volatile var sessionAccepted = true

    override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse {
        val endpoint = request.url.substringBefore('?')
        return when {
            endpoint == "$SETUP_ENDPOINT/validate" && sessionAccepted -> AppleHttpResponse(HTTP_OK, emptyMap(), VALIDATED_ACCOUNT)
            endpoint in RENEWAL && !sessionAccepted -> AppleHttpResponse(HTTP_SESSION_EXPIRED, emptyMap(), "{}")
            endpoint == "$SETUP_ENDPOINT/logout" -> AppleHttpResponse(HTTP_OK, emptyMap(), "{}")
            else -> refuse("${request.method} $endpoint")
        }
    }

    override suspend fun openRange(url: String, position: Long, length: Long) = refuse("range $url")

    override suspend fun stream(url: String, output: OutputStream) = refuse("stream $url")

    override suspend fun executeRawUpload(url: String, headers: Map<String, String>, contentLength: Long, openBodyOnce: () -> InputStream) =
        refuse("upload $url")

    override fun snapshotCookies() = emptyList<PersistedCookie>()

    override fun restore(snapshot: AppleSessionSnapshot) = Unit

    override fun clear() = Unit

    /** Fails if the app asked Apple for anything the fixture account does not answer. */
    fun verifyNoUnexpectedRequests() {
        val requests = unexpected
        if (requests.isNotEmpty()) throw AssertionError("The fixture account was asked to reach Apple: $requests")
    }

    private fun refuse(request: String): Nothing {
        refused += request
        throw AssertionError("The fixture account does not reach Apple: $request")
    }

    private companion object {
        const val HTTP_OK = 200
        const val HTTP_SESSION_EXPIRED = 421
        const val SETUP_ENDPOINT = "https://setup.icloud.com/setup/ws/1"

        /** Validating a session, then logging in again with its tokens when validation fails. */
        val RENEWAL = setOf("$SETUP_ENDPOINT/validate", "$SETUP_ENDPOINT/accountLogin")
        val VALIDATED_ACCOUNT = """
            {"dsInfo":{"dsid":"${FixtureAccount.SESSION.dsid}","hsaVersion":2},"hsaTrustedBrowser":true,
            "webservices":{"ckdatabasews":{"url":"${FixtureAccount.SESSION.webservices.getValue("ckdatabasews")}"}}}
        """.trimIndent()
    }
}
