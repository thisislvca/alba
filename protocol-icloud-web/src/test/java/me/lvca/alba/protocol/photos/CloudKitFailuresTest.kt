package me.lvca.alba.protocol.photos

import me.lvca.alba.engine.source.ThrottledFailure
import me.lvca.alba.protocol.auth.AppleProtocolError
import me.lvca.alba.protocol.auth.AppleSharedAlbumsThrottledException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudKitFailuresTest {
    @Test
    fun sharedAlbumsSheddingLoadStayUnavailableButCanBeWaitedOn() {
        listOf(429, 503).forEach { code ->
            val error = CloudKitFailures.SHARED_ALBUMS.error(code, retryAfterMillis = 7_000L)
            assertTrue(error is AppleSharedAlbumsThrottledException)
            assertEquals(AppleProtocolError.PHOTOS_UNAVAILABLE, error.error)
            assertEquals(7_000L, (error as ThrottledFailure).retryAfterMillis)
        }
        assertFalse(CloudKitFailures.SHARED_ALBUMS.error(403) is ThrottledFailure)
    }
}
