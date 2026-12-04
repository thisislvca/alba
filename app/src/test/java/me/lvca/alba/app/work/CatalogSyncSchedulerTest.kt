package me.lvca.alba.app.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.NetworkType
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * The first library read continues as background work that waits for a connection and is never queued twice, and the
 * library refreshes every few hours while Alba is closed.
 */
@RunWith(AndroidJUnit4::class)
class CatalogSyncSchedulerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @Test
    fun schedulingTwiceKeepsOneReadThatWaitsForTheNetworkAndCancelStopsIt() {
        val scheduler = WorkManagerCatalogSyncScheduler(context)
        scheduler.schedule(expedited = true)
        val first = work().single()
        scheduler.schedule(expedited = true)

        val queued = work().single()
        assertEquals(first.id, queued.id)
        assertEquals(NetworkType.CONNECTED, queued.constraints.requiredNetworkType)
        assertEquals(WorkInfo.State.ENQUEUED, queued.state)

        scheduler.cancel()
        assertEquals(WorkInfo.State.CANCELLED, work().single().state)
    }

    @Test
    fun aLibraryStillIndexingIsCheckedAgainAfterTheReadThatAskedAndCancelStopsBoth() {
        val scheduler = WorkManagerCatalogSyncScheduler(context)
        scheduler.schedule(expedited = false)
        scheduler.recheckPreparing(check = 1, refresh = false)

        // The check waits for the read that asked for it, then for its delay: new work, with retries of its own.
        val recheck = work().single { it.state == WorkInfo.State.BLOCKED }
        assertEquals(2, work().size)
        assertEquals(TimeUnit.MINUTES.toMillis(CatalogSyncWorker.PREPARING_RECHECK_MINUTES), recheck.initialDelayMillis)
        assertEquals(NetworkType.CONNECTED, recheck.constraints.requiredNetworkType)

        scheduler.cancel()
        assertTrue(work().all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun keepingFreshQueuesOnePeriodicRefreshThatCancelAndSignOutStop() {
        val scheduler = WorkManagerCatalogSyncScheduler(context)
        scheduler.keepFresh(true)
        val first = periodic().single()
        scheduler.keepFresh(true)

        val queued = periodic().single()
        assertEquals(first.id, queued.id)
        assertEquals(TimeUnit.HOURS.toMillis(CatalogSyncWorker.PERIODIC_REFRESH_HOURS), queued.periodicityInfo?.repeatIntervalMillis)
        assertEquals(NetworkType.CONNECTED, queued.constraints.requiredNetworkType)
        assertTrue(queued.constraints.requiresBatteryNotLow())

        scheduler.cancel()
        assertEquals(WorkInfo.State.CANCELLED, periodic().single().state)

        scheduler.keepFresh(true)
        assertEquals(WorkInfo.State.ENQUEUED, periodic().single().state)
        scheduler.keepFresh(false)
        assertEquals(WorkInfo.State.CANCELLED, periodic().single().state)
    }

    @Test
    fun thePeriodicRefreshSkipsALibraryRefreshedInTheLastHour() {
        val now = 1_800_000_000_000L
        assertFalse(CatalogSyncWorker.refreshedRecently(null, now))
        assertTrue(CatalogSyncWorker.refreshedRecently(now - TimeUnit.MINUTES.toMillis(59), now))
        assertFalse(CatalogSyncWorker.refreshedRecently(now - TimeUnit.MINUTES.toMillis(61), now))
        // A refresh time ahead of the clock does not count: the clock may have changed.
        assertFalse(CatalogSyncWorker.refreshedRecently(now + 1_000, now))
    }

    private fun periodic() = WorkManager.getInstance(context).getWorkInfosForUniqueWork("alba-library-refresh").get()

    private fun work() = WorkManager.getInstance(context).getWorkInfosForUniqueWork("alba-catalog-sync").get()
}
