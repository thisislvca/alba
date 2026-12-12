package me.lvca.alba.app.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.job.JobWorkItem
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.CancelTransfersReceiver
import me.lvca.alba.app.MainActivity
import me.lvca.alba.app.R
import me.lvca.alba.app.UserTransferForegroundService
import me.lvca.alba.app.UserTransferJobService
import me.lvca.alba.app.UserTransferWorker
import me.lvca.alba.app.platform.NetworkStatus
import me.lvca.alba.app.platform.currentNetworkStatus
import me.lvca.alba.engine.companion.BatchAction
import java.io.IOException

private const val TRANSFER_JOB_ID = 1701
internal const val TRANSFER_NOTIFICATION_ID = 1702
private const val TRANSFER_CHANNEL = "photo-transfers"

// Named before the Alba rename and stored on devices; keep it.
private const val TRANSFER_WORK = "mela-user-transfers"
internal const val EXTRA_WIFI_ONLY = "me.lvca.alba.WIFI_ONLY"

internal class UserTransferScheduler(
    private val context: Context,
    private val currentNetwork: () -> NetworkStatus = {
        context.getSystemService(ConnectivityManager::class.java).currentNetworkStatus()
    },
    private val startForegroundService: (Intent) -> Unit = { intent ->
        context.startForegroundService(intent)
        Unit
    },
) {
    /** Starts the user's transfers; with [wifiOnly] they wait for an unmetered network. */
    fun enqueue(wifiOnly: Boolean = false) {
        if (Build.VERSION.SDK_INT >= 34) {
            val job = JobInfo.Builder(TRANSFER_JOB_ID, ComponentName(context, UserTransferJobService::class.java))
                .setUserInitiated(true)
                .setRequiredNetworkType(if (wifiOnly) JobInfo.NETWORK_TYPE_UNMETERED else JobInfo.NETWORK_TYPE_ANY)
                .build()
            // Enqueue wakes a running job without replacing/cancelling its current download.
            check(context.getSystemService(JobScheduler::class.java).enqueue(job, JobWorkItem(Intent())) == JobScheduler.RESULT_SUCCESS) {
                "Could not start transfers. Open Alba and try again."
            }
        } else {
            // Before Android 14, expedited WorkManager requests can still sit deferred after a Share closes the
            // activity. While the network already satisfies the request, a foreground service starts the user's work
            // now and keeps it alive after Home. Otherwise WorkManager waits for the requested network as before.
            val network = currentNetwork()
            if (canStartUserTransferImmediately(network, wifiOnly)) {
                try {
                    startForegroundService(Intent(context, UserTransferForegroundService::class.java)
                        .putExtra(EXTRA_WIFI_ONLY, wifiOnly))
                    return
                } catch (e: IllegalStateException) {
                    // Includes ForegroundServiceStartNotAllowedException when a sync worker calls from the background.
                    Log.w(TRANSFER_WORK, "Foreground service start failed, falling back to WorkManager", e)
                } catch (e: SecurityException) {
                    Log.w(TRANSFER_WORK, "Foreground service start was not permitted, falling back to WorkManager", e)
                }
            }
            enqueueUserTransferWork(context, wifiOnly)
        }
    }
}

internal fun enqueueUserTransferWork(context: Context, wifiOnly: Boolean) {
    val workManager = WorkManager.getInstance(context)
    // A run still waiting for its network is replaced, so a new answer to "Use mobile data?" takes effect
    // instead of queueing behind a Wi-Fi-only request. A running transfer is appended to, never cut short.
    val waiting = workManager.getWorkInfosForUniqueWork(TRANSFER_WORK).get().any { it.state == WorkInfo.State.ENQUEUED }
    workManager.enqueueUniqueWork(TRANSFER_WORK, if (waiting) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.APPEND_OR_REPLACE,
        userTransferWorkRequest(wifiOnly))
}

/** A foreground run needs connectivity now, and an unmetered one when the user chose Wi-Fi-only. */
internal fun canStartUserTransferImmediately(network: NetworkStatus, wifiOnly: Boolean): Boolean =
    network.online && (!wifiOnly || !network.metered)

internal fun userTransferWorkRequest(wifiOnly: Boolean): OneTimeWorkRequest =
    OneTimeWorkRequestBuilder<UserTransferWorker>()
        .setConstraints(Constraints.Builder()
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
        // A manual transfer should not wait for the app to return to the foreground on versions without transfer jobs.
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        .build()

internal suspend fun runUserTransfers(app: AlbaApplication) {
    val graph = app.graph
    graph.accountManager.restore()
    when (graph.accountManager.backgroundSessionDecision()) {
        BackgroundSessionDecision.PAUSE -> return
        BackgroundSessionDecision.RETRY -> throw IOException("Account verification is unavailable")
        BackgroundSessionDecision.RUN -> Unit
    }
    val startedAt = System.currentTimeMillis()
    coroutineScope {
        // Determinate progress: what this run has finished out of everything it holds.
        val progress = launch {
            combine(graph.photos.observeTransfers(), graph.batches.observe()) { _, batches -> batches }.collectLatest { batches ->
                val uploads = graph.photos.backup.userUploadProgress(startedAt)
                val downloads = batches.filter { it.action in DownloadActions && (it.status.isPending || it.createdAt >= startedAt) }
                val done = uploads.done + downloads.count { !it.status.isPending }
                val total = uploads.total + downloads.size
                if (total > 0 && canPost(app)) {
                    app.getSystemService(NotificationManager::class.java)
                        .notify(TRANSFER_NOTIFICATION_ID, transferNotification(app, done, total, uploadsOnly = downloads.isEmpty()))
                }
            }
        }
        try {
            while (graph.batches.runPending()) currentCoroutineContext().ensureActive()
            // Uploads use the durable journal and the per-account concurrency cap.
            graph.photos.runUserUploads()
        } finally {
            progress.cancel()
        }
    }
    // A full iCloud stops the run; say so once rather than leaving the queue silently waiting.
    graph.backupNotifications.report(graph.photos, signInNeeded = false)
}

private val DownloadActions = setOf(BatchAction.KEEP_OFFLINE.name, BatchAction.SAVE_TO_PHONE.name)

internal fun transferNotification(context: Context, done: Int = 0, total: Int = 0, uploadsOnly: Boolean = true): Notification {
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(TRANSFER_CHANNEL, context.getString(R.string.transfer_channel), NotificationManager.IMPORTANCE_LOW))
    val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), flags)
    val cancel = PendingIntent.getBroadcast(context, 0, Intent(context, CancelTransfersReceiver::class.java), flags)
    return NotificationCompat.Builder(context, TRANSFER_CHANNEL)
        .setSmallIcon(android.R.drawable.stat_sys_download)
        .setContentTitle(when {
            total == 0 -> context.getString(R.string.transfer_notification_title)
            uploadsOnly -> context.getString(R.string.transfer_notification_uploading, done.coerceAtMost(total), total)
            else -> context.getString(R.string.transfer_notification_progress, done.coerceAtMost(total), total)
        })
        .setContentText(context.getString(R.string.transfer_notification_body))
        .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
        .setProgress(total, done.coerceAtMost(total), total == 0)
        .addAction(0, context.getString(R.string.transfer_cancel), cancel)
        .build()
}

internal suspend fun cancelUserTransfers(context: Context) {
    val graph = (context.applicationContext as AlbaApplication).graph
    // An upload can be staged while batch cancellation joins its coroutine.
    // Stop the existing upload queue, then close that staging window as well.
    try {
        graph.photos.cancelUserUploads()
        graph.batches.cancelActive()
        graph.photos.cancelUserUploads()
    } finally {
        context.getSystemService(JobScheduler::class.java).cancel(TRANSFER_JOB_ID)
        WorkManager.getInstance(context).cancelUniqueWork(TRANSFER_WORK)
        context.stopService(Intent(context, UserTransferForegroundService::class.java))
    }
}
