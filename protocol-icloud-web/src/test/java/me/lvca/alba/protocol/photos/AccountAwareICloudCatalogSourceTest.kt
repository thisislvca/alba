package me.lvca.alba.protocol.photos

import kotlinx.coroutines.runBlocking
import me.lvca.alba.engine.source.CloudCatalogSource
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.lang.reflect.Proxy

class AccountAwareICloudCatalogSourceTest {
    @Test fun signedOutCatalogNeverReachesTheAccountsSource() = runBlocking {
        val live = Proxy.newProxyInstance(CloudCatalogSource::class.java.classLoader, arrayOf(CloudCatalogSource::class.java)) { _, method, _ ->
            throw AssertionError("Signed-out mode reached cloud source: ${method.name}")
        } as CloudCatalogSource
        val source = AccountAwareICloudCatalogSource(live) { null }
        assertTrue(source.fetchPage(null, 100).records.isEmpty())
        assertTrue(source.collections().collections.isEmpty())
        assertTrue(source.sharedAlbums().records.isEmpty())
        assertNull(source.accountProfile())
        assertNull(source.writeAccountId)
        assertTrue(runCatching { source.writeOriginal("icloud:account:1", ByteArrayOutputStream()) }.isFailure)
    }
}
