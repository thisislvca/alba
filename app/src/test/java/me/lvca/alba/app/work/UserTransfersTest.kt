package me.lvca.alba.app.work

import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import me.lvca.alba.app.UserTransferForegroundService
import me.lvca.alba.app.platform.NetworkStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class UserTransfersTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun setUp() {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @Test
    fun manualTransfersAreExpeditedAndFallBackWhenQuotaIsExhausted() {
        val request = userTransferWorkRequest(wifiOnly = false)

        assertTrue(request.workSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, request.workSpec.outOfQuotaPolicy)
        assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
    }

    @Test
    fun availableNetworkStartsTheForegroundTransferWithoutQueueingDuplicateWork() {
        val starts = mutableListOf<Intent>()

        scheduler(NetworkStatus(online = true, metered = false), starts).enqueue(wifiOnly = true)

        assertEquals(UserTransferForegroundService::class.java.name, starts.single().component?.className)
        assertTrue(starts.single().getBooleanExtra(EXTRA_WIFI_ONLY, false))
        assertTrue(work().isEmpty())
    }

    @Test
    fun offlineTransfersWaitForConnectivityInWorkManager() {
        val starts = mutableListOf<Intent>()

        scheduler(NetworkStatus(online = false, metered = true), starts).enqueue(wifiOnly = false)

        assertTrue(starts.isEmpty())
        assertEquals(NetworkType.CONNECTED, work().single().constraints.requiredNetworkType)
    }

    @Test
    fun wifiOnlyTransfersWaitOnAMeteredNetwork() {
        val starts = mutableListOf<Intent>()

        scheduler(NetworkStatus(online = true, metered = true), starts).enqueue(wifiOnly = true)

        assertTrue(starts.isEmpty())
        assertEquals(NetworkType.UNMETERED, work().single().constraints.requiredNetworkType)
    }

    @Test
    fun rejectedForegroundStartKeepsTheWorkManagerFallback() {
        val scheduler = UserTransferScheduler(context, { NetworkStatus(online = true, metered = false) }) {
            throw IllegalStateException("Background start rejected")
        }

        scheduler.enqueue(wifiOnly = false)

        assertEquals(NetworkType.CONNECTED, work().single().constraints.requiredNetworkType)
    }

    private fun scheduler(network: NetworkStatus, starts: MutableList<Intent>) =
        UserTransferScheduler(context, { network }, starts::add)

    private fun work() = WorkManager.getInstance(context).getWorkInfosForUniqueWork("mela-user-transfers").get()
}
