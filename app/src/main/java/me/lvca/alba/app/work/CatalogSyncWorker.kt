package me.lvca.alba.app.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import me.lvca.alba.app.AlbaApplication
import me.lvca.alba.app.R
import me.lvca.alba.app.diagnostics.DiagnosticAttribute
import me.lvca.alba.app.diagnostics.DiagnosticOperation
import me.lvca.alba.app.diagnostics.DiagnosticOutcome
import me.lvca.alba.app.messages.appleProtocolError
import me.lvca.alba.engine.source.CatalogScanAbandoned
import me.lvca.alba.protocol.auth.AppleProtocolError
import java.util.concurrent.TimeUnit

/** Keeps an unfinished first read of the iCloud library going when Alba is not on screen, and the library fresh. */
interface CatalogSyncScheduler {
    /** Continues the read in the background; [expedited] asks Android to start it now, when its quota allows. */
    fun schedule(expedited: Boolean)

    /** Stops background reading, as when the account is signed out. */
    fun cancel()

    /**
     * Brings the library up to date in the background even when no first read is under way: backup asks for this before it
     * decides whether a phone item is already in iCloud.
     */
    fun scheduleRefresh(unmeteredOnly: Boolean) = schedule(expedited = false)

    /**
     * Checks again in a while whether Apple finished indexing the library, as check number [check]. It runs after the
     * work that asks for it, and counts no retries, so a library that takes hours to index never uses up the retries
     * real failures get.
     */
    fun recheckPreparing(check: Int, refresh: Boolean) = Unit

    /**
     * Keeps the signed-in library fresh while Alba is not open, every few hours, or stops doing so when [enabled] is false.
     * [cancel] stops it too.
     */
    fun keepFresh(enabled: Boolean) = Unit

    companion object {
        /** Schedules nothing, for tests. */
        val NONE = object : CatalogSyncScheduler {
            override fun schedule(expedited: Boolean) = Unit
            override fun cancel() = Unit
        }
    }
}

internal class WorkManagerCatalogSyncScheduler(context: Context) : CatalogSyncScheduler {
    private val workManager by lazy { WorkManager.getInstance(context.applicationContext) }

    override fun schedule(expedited: Boolean) = enqueue(expedited, refresh = false, unmeteredOnly = false)

    /**
     * Backup's refresh only reads library metadata, but it runs because of backup, so it follows backup's network choice:
     * with backup on Wi-Fi only it waits for an unmetered network, like the uploads it decides about.
     */
    override fun scheduleRefresh(unmeteredOnly: Boolean) = enqueue(expedited = false, refresh = true, unmeteredOnly = unmeteredOnly)

    private fun enqueue(expedited: Boolean, refresh: Boolean, unmeteredOnly: Boolean) {
        val request = OneTimeWorkRequestBuilder<CatalogSyncWorker>()
            .setInputData(androidx.work.workDataOf(CatalogSyncWorker.KEY_REFRESH to refresh))
            // A lost connection pauses the read; Android starts it again once the phone is back online.
            .setConstraints(Constraints.Builder().setRequiredNetworkType(if (unmeteredOnly) NetworkType.UNMETERED else NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .apply { if (expedited) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .build()
        // KEEP: a read already queued or running continues from its saved page rather than starting again.
        workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    override fun recheckPreparing(check: Int, refresh: Boolean) {
        val request = OneTimeWorkRequestBuilder<CatalogSyncWorker>()
            .setInputData(androidx.work.workDataOf(CatalogSyncWorker.KEY_REFRESH to refresh, CatalogSyncWorker.KEY_PREPARING_CHECK to check))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setInitialDelay(CatalogSyncWorker.PREPARING_RECHECK_MINUTES, TimeUnit.MINUTES)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        // Asked for by the running read, so it follows that read under the same name; cancelling the name stops both.
        workManager.enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /**
     * A refresh every [CatalogSyncWorker.PERIODIC_REFRESH_HOURS] hours on any connection, with the battery not low. It
     * reads only library metadata and no setting limits that to Wi-Fi: backup's Wi-Fi-only choice covers backup's own
     * refresh ([scheduleRefresh]) and uploads, not the library on screen.
     */
    override fun keepFresh(enabled: Boolean) {
        if (!enabled) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            return
        }
        val request = PeriodicWorkRequestBuilder<CatalogSyncWorker>(CatalogSyncWorker.PERIODIC_REFRESH_HOURS, TimeUnit.HOURS)
            .setInputData(androidx.work.workDataOf(CatalogSyncWorker.KEY_REFRESH to true, CatalogSyncWorker.KEY_PERIODIC to true))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()
        // KEEP: scheduling again, as every time the account is verified, keeps the existing cadence instead of restarting it.
        workManager.enqueueUniquePeriodicWork(PERIODIC_WORK_NAME, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    override fun cancel() {
        workManager.cancelUniqueWork(WORK_NAME)
        workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
    }

    private companion object {
        const val WORK_NAME = "alba-catalog-sync"
        const val PERIODIC_WORK_NAME = "alba-library-refresh"
        const val BACKOFF_SECONDS = 30L
    }
}

/**
 * Continues the first library read from its saved page. The read itself is the repository's, so this worker and a
 * refresh on screen never run it twice: whichever comes second waits, then finds nothing left to read.
 */
class CatalogSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as AlbaApplication
        val accounts = app.graph.accountManager
        // An expired sign-in stops here; signing in again starts a refresh, which continues the read. So does a read that
        // kept failing: the next refresh on screen continues it and schedules this work again.
        if (accounts.backgroundSessionDecision() == BackgroundSessionDecision.PAUSE || runAttemptCount >= MAX_ATTEMPTS) {
            return Result.success()
        }
        val span = app.diagnostics.start(DiagnosticOperation.GALLERY_REFRESH, mapOf(DiagnosticAttribute.REASON to "catalog_scan"))
        val outcome = runCatching { resume(app) }
        val error = outcome.exceptionOrNull()
        return when {
            error is CancellationException -> {
                span.finish(DiagnosticOutcome.CANCELLED)
                throw error
            }
            error != null -> {
                span.finish(DiagnosticOutcome.FAILED, error = error)
                // A read that cannot finish as it is was discarded with its rows kept; trying again would not help.
                if (error is CatalogScanAbandoned) return Result.success()
                // Apple is still indexing the library: check again on a steady cadence, as new work with retries of its own.
                if (error.appleProtocolError() == AppleProtocolError.LIBRARY_PREPARING) {
                    val check = inputData.getInt(KEY_PREPARING_CHECK, 0) + 1
                    if (check <= MAX_PREPARING_CHECKS) app.graph.catalogSync.recheckPreparing(check, inputData.getBoolean(KEY_REFRESH, false))
                    return Result.success()
                }
                // A lost connection or throttling tries again later from the saved page; an expired sign-in waits.
                if (accounts.backgroundSessionDecision() == BackgroundSessionDecision.PAUSE) Result.success() else Result.retry()
            }
            else -> outcome.getOrThrow().also { span.finish(DiagnosticOutcome.SUCCESS) }
        }
    }

    private suspend fun resume(app: AlbaApplication): Result {
        app.graph.accountManager.restore()
        return when (app.graph.accountManager.backgroundSessionDecision()) {
            BackgroundSessionDecision.RETRY -> Result.retry()
            BackgroundSessionDecision.PAUSE -> Result.success()
            BackgroundSessionDecision.RUN -> {
                val repository = app.graph.galleryRepository
                // With no first read to continue, a refresh asked for by backup, or the periodic one, reads what changed
                // since the last. The periodic one skips a library refreshed a moment ago, on screen or by backup.
                if (repository.resumeCatalogScan() == null && inputData.getBoolean(KEY_REFRESH, false) && !skipsAsRecent(repository)) {
                    repository.refresh(includeDeviceMedia = false)
                }
                Result.success()
            }
        }
    }

    /** This is the periodic refresh, and the library finished one in the last [RECENT_REFRESH_MINUTES]. */
    private suspend fun skipsAsRecent(repository: me.lvca.alba.engine.model.GalleryRepository): Boolean =
        inputData.getBoolean(KEY_PERIODIC, false) && refreshedRecently(repository.observeLastRefresh().first())

    /** Before Android 12 an expedited job runs as a foreground service, which needs a notification. */
    override suspend fun getForegroundInfo(): ForegroundInfo {
        // The same quiet channel as photo transfers; creating an existing channel changes nothing.
        val channel = NotificationChannel(SYNC_CHANNEL, applicationContext.getString(R.string.transfer_channel),
            NotificationManager.IMPORTANCE_LOW)
        applicationContext.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(applicationContext, SYNC_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(applicationContext.getString(R.string.catalog_scan_notification))
            .setOngoing(true).setOnlyAlertOnce(true).setProgress(0, 0, true)
            .build()
        return ForegroundInfo(CATALOG_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    companion object {
        /** Input: refresh the library when there is no first read to continue. */
        const val KEY_REFRESH = "refresh"

        /** Input: this is the periodic refresh, which skips a library refreshed in the last [RECENT_REFRESH_MINUTES]. */
        const val KEY_PERIODIC = "periodic"

        /** How often the library refreshes in the background while Alba is closed. */
        internal const val PERIODIC_REFRESH_HOURS = 6L

        /** A periodic refresh this soon after the last one would find nothing new. */
        internal const val RECENT_REFRESH_MINUTES = 60L

        /** Whether a refresh that finished at [lastRefresh] (epoch millis) was in the last [RECENT_REFRESH_MINUTES]. */
        internal fun refreshedRecently(lastRefresh: Long?, now: Long = System.currentTimeMillis()): Boolean =
            lastRefresh != null && now - lastRefresh in 0 until TimeUnit.MINUTES.toMillis(RECENT_REFRESH_MINUTES)

        /** Input: how many times this work has checked a library Apple is still indexing. */
        const val KEY_PREPARING_CHECK = "preparingCheck"

        /** How long to wait before checking again whether Apple finished indexing. */
        internal const val PREPARING_RECHECK_MINUTES = 15L

        /**
         * A day of checks. Indexing a large library takes hours; past this, opening Alba checks again and starts over.
         */
        private const val MAX_PREPARING_CHECKS = 96
        private const val CATALOG_NOTIFICATION_ID = 1712

        /** About a day of exponential backoff from 30 seconds, capped by WorkManager at five hours. */
        private const val MAX_ATTEMPTS = 10
        private const val SYNC_CHANNEL = "photo-transfers"
    }
}
