package me.lvca.alba.app

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.lvca.alba.app.work.EXTRA_WIFI_ONLY
import me.lvca.alba.app.work.TRANSFER_NOTIFICATION_ID
import me.lvca.alba.app.work.enqueueUserTransferWork
import me.lvca.alba.app.work.runUserTransfers
import me.lvca.alba.app.work.transferNotification

private const val TAG = "UserTransferFg"

/**
 * Before Android 14's user-initiated jobs, expedited WorkManager requests can still be deferred after the activity
 * closes. This service starts while Alba is visible, posts the transfer notification immediately, and keeps the user's
 * work alive after Home. Repeated starts request one follow-up drain instead of running upload passes concurrently.
 */
class UserTransferForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var run: Job? = null
    private var runAgain = false
    private var wifiOnly = false

    override fun onCreate() {
        super.onCreate()
        startForeground(TRANSFER_NOTIFICATION_ID, transferNotification(this),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wifiOnly = intent?.getBooleanExtra(EXTRA_WIFI_ONLY, false) == true
        if (run?.isActive == true) {
            // Another Share arrived while this run was draining. Do not run two upload passes concurrently.
            runAgain = true
            return START_REDELIVER_INTENT
        }
        run = scope.launch {
            try {
                do {
                    runAgain = false
                    try {
                        withContext(Dispatchers.IO) { runUserTransfers(application as AlbaApplication) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Match CoroutineWorker's retry path, including the network constraint the user selected.
                        Log.w(TAG, "Transfer failed, scheduling WorkManager retry")
                        withContext(Dispatchers.IO) { enqueueUserTransferWork(this@UserTransferForegroundService, wifiOnly) }
                        return@launch
                    }
                } while (runAgain)
            } finally {
                stopSelf()
            }
        }
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
