package me.lvca.alba.protocol.photos

import kotlinx.coroutines.runBlocking
import me.lvca.alba.protocol.account.AppleSessionSnapshot
import me.lvca.alba.protocol.network.AppleHttpResponse
import me.lvca.alba.protocol.testing.FakeAppleTransport
import me.lvca.alba.protocol.testing.testSession
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudKitClientTest {
    @Test fun persistingAnOlderCallKeepsTheSessionTokenAnOverlappingCallSaved() = runBlocking {
        val started = SESSION.copy(sessionToken = "token-1")
        var saved: AppleSessionSnapshot = started
        val client = CloudKitClient(NoTransport, { saved }, { saved = it }, {})

        // Call A rotates the token and saves it while call B, which started from the same session, is still running.
        saved = started.copy(sessionToken = "token-2")
        client.persist(started, AppleHttpResponse(200, emptyMap(), "{}"))

        assertEquals("token-2", saved.sessionToken)
    }

    @Test fun persistingAfterAnAccountChangeDoesNotMixSessions() = runBlocking {
        val started = SESSION.copy(sessionToken = "token-1")
        var saved: AppleSessionSnapshot = SESSION.copy(dsid = "other", sessionToken = "other-token")
        val client = CloudKitClient(NoTransport, { saved }, { saved = it }, {})

        client.persist(started, null)

        assertEquals("123456789", saved.dsid)
        assertEquals("token-1", saved.sessionToken)
    }

    private object NoTransport : FakeAppleTransport()

    private companion object {
        val SESSION = testSession(dsid = "123456789")
    }
}
