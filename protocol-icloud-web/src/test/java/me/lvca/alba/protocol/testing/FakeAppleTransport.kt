package me.lvca.alba.protocol.testing

import me.lvca.alba.protocol.account.AppleSessionSnapshot
import me.lvca.alba.protocol.account.PersistedCookie
import me.lvca.alba.protocol.network.AppleHttpRequest
import me.lvca.alba.protocol.network.AppleHttpResponse
import me.lvca.alba.protocol.network.AppleHttpTransport
import java.io.OutputStream

/** A transport for tests: overrides only what a test needs. It holds [cookies], keeps no session and streams nothing. */
open class FakeAppleTransport(private val cookies: List<PersistedCookie> = emptyList()) : AppleHttpTransport {
    override suspend fun execute(request: AppleHttpRequest): AppleHttpResponse = error("Not used")

    override suspend fun stream(url: String, output: OutputStream): Unit = error("Not used")

    override fun snapshotCookies(): List<PersistedCookie> = cookies

    override fun restore(snapshot: AppleSessionSnapshot) = Unit

    override fun clear() = Unit

    protected fun ok(body: String) = AppleHttpResponse(200, emptyMap(), body)
}

const val TEST_CKDATABASE = "https://p01-ckdatabasews.icloud.com"

/** A signed-in session for tests; pass only the values a test depends on. */
fun testSession(
    dsid: String = "123",
    webservices: Map<String, String> = mapOf("ckdatabasews" to TEST_CKDATABASE),
    accountName: String = "test@example.com",
    trustToken: String? = null,
    accountCountryCode: String = "IT",
    cookies: List<PersistedCookie> = emptyList(),
    displayName: String? = null,
) = AppleSessionSnapshot(
    accountName = accountName,
    clientId = "client",
    accountCountryCode = accountCountryCode,
    sessionId = "session",
    sessionToken = "token",
    trustToken = trustToken,
    dsid = dsid,
    webservices = webservices,
    cookies = cookies,
    displayName = displayName,
)
