package me.lvca.alba.engine.companion

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import me.lvca.alba.engine.cache.InsufficientStorageException
import me.lvca.alba.engine.database.BatchItemEntity
import me.lvca.alba.engine.database.LibraryDao
import me.lvca.alba.engine.database.toModel
import me.lvca.alba.engine.model.BatchItem
import me.lvca.alba.engine.model.BatchItemState
import me.lvca.alba.engine.model.OfflineMediaStore
import me.lvca.alba.engine.model.PhotoCompanion
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.model.UserSelectedPhoto
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

enum class BatchAction { KEEP_OFFLINE, REMOVE_CACHE, UPLOAD, PICKER_UPLOAD, SAVE_TO_PHONE }

class GalleryBatchActions(private val dao: LibraryDao, private val gallery: OfflineMediaStore,
    private val photos: PhotoCompanion,
    private val saveToPhone: suspend (String) -> Unit = { error("Saving to phone is unavailable") },
    private val account: () -> String) {
    private val gate = Mutex()
    private val enqueueGate = Mutex()
    private val downloads = Semaphore(2)
    private val uploads = Mutex()
    @Volatile private var activeRun: Job? = null
    private val activeBatches = ConcurrentHashMap<String, Job>()
    val activeAccount: String get() = account()
    suspend fun cancelDownload(id: String) {
        // Persist cancellation before stopping the running job, including queued rows.
        if (dao.cancelDownloadBatch(id, account()) > 0) activeBatches[id]?.cancelAndJoin()
    }
    suspend fun cancelOfflineDownloads() {
        dao.pendingBatches().filter { it.account == account() && it.action == BatchAction.KEEP_OFFLINE.name }
            .map { it.batchId }.distinct().forEach { cancelDownload(it) }
    }
    suspend fun cancelActive() {
        val running = activeRun
        // Persist the stop before interrupting work, including a large queued batch.
        // Finishing items cannot overwrite STOPPED because their update is conditional.
        dao.stopPendingBatches()
        running?.cancelAndJoin()
    }
    fun observe(): Flow<List<BatchItem>> = dao.observeBatches().map { rows -> rows.map { it.toModel() } }
    suspend fun enqueue(action: BatchAction, ids: Collection<String>): String = enqueueGate.withLock {
        val id = UUID.randomUUID().toString()
        val owner = account()
        val now = System.currentTimeMillis()
        val latest = dao.latestBatchCreatedAt()
        val createdAt = if (latest >= now && latest < Long.MAX_VALUE) latest + 1 else maxOf(now, latest)
        dao.putBatches(ids.distinct().map { BatchItemEntity(id, it, owner, action.name, BatchItemState.WAITING.name, null, createdAt) })
        id
    }
    suspend fun retry(id: String) {
        dao.putBatches(dao.failedBatch(id).filter { it.account == account() }
            .map { it.copy(state = BatchItemState.WAITING.name, message = null, activityDismissed = false) })
    }
    suspend fun hasPending(localOnly: Boolean = false): Boolean = dao.pendingBatches(1, localOnly).isNotEmpty()

    suspend fun runPending(limit: Int = 64, localOnly: Boolean = false): Boolean = gate.withLock {
        require(limit in 1..256)
        val pending = dao.pendingBatches(limit, localOnly)
        val groups = pending.groupBy { it.batchId }
        val largeUpload = if (localOnly) null else groups.entries.firstNotNullOfOrNull { (id, rows) ->
            val action = BatchAction.valueOf(rows.first().action)
            val isUpload = action == BatchAction.UPLOAD || action == BatchAction.PICKER_UPLOAD
            if (isUpload && dao.batchItems(id).size > LARGE_BATCH_THRESHOLD) id else null
        }
        coroutineScope {
            activeRun = coroutineContext[Job]
            try {
                if (largeUpload != null && groups.keys.first() == largeUpload) {
                    runLargeUploadStage(largeUpload, limit)
                } else {
                    val groupsBeforeLarge = groups.entries.takeWhile { it.key != largeUpload }
                    groupsBeforeLarge.forEach { (id, rows) ->
                        runRows(id, rows)
                        val action = BatchAction.valueOf(rows.first().action)
                        if (largeUpload != null && (action == BatchAction.UPLOAD || action == BatchAction.PICKER_UPLOAD) &&
                            photos.hasPendingUserUploads()
                        ) {
                            photos.runUserUploads()
                            if (photos.hasPendingUserUploads()) {
                                throw IOException("Earlier uploads are still waiting; keeping this batch in order")
                            }
                        }
                    }
                }
            } finally { activeRun = null }
        }
        hasPending(localOnly)
    }

    private suspend fun runLargeUploadStage(batchId: String, limit: Int) {
        val rows = dao.batchItems(batchId)
        val plan = requireNotNull(uploadRampPlan(batchId, rows.size))
        val firstStageIds = rows.take(plan.firstStageItemCount).mapTo(hashSetOf()) { it.mediaId }
        val pendingStates = setOf(BatchItemState.WAITING.name, BatchItemState.RUNNING.name)
        val firstStagePending = rows.filter { it.mediaId in firstStageIds && it.state in pendingStates }
        val isFirstStage = firstStagePending.isNotEmpty()
        val stageRows = (if (isFirstStage) firstStagePending else rows.filter {
            it.mediaId !in firstStageIds && it.state in pendingStates
        }).take(limit)
        val concurrency = if (isFirstStage) plan.firstStageConcurrency else MAX_UPLOADS_IN_FLIGHT

        if (photos.hasPendingUserUploads()) {
            photos.runUserUploads(plan.firstStageConcurrency)
            if (photos.hasPendingUserUploads()) {
                throw IOException("Earlier uploads are still waiting; keeping this batch in order")
            }
        }
        runRows(batchId, stageRows)
        photos.runUserUploads(concurrency)
        if (photos.hasPendingUserUploads()) throw IOException("This upload stage is still waiting; keeping the next stage queued")
    }

    private suspend fun runRows(batchId: String, rows: List<BatchItemEntity>) = coroutineScope {
        if (rows.isEmpty()) return@coroutineScope
        val job = launch(start = CoroutineStart.LAZY) {
            val next = AtomicInteger()
            repeat(minOf(2, rows.size)) { launch {
                while (true) {
                    val index = next.getAndIncrement()
                    if (index >= rows.size) break
                    downloads.withPermit { runItem(rows[index]) }
                }
            } }
        }
        activeBatches[batchId] = job
        job.invokeOnCompletion { activeBatches.remove(batchId, job) }
        job.start()
        job.join()
    }

    private suspend fun runItem(row: BatchItemEntity) {
        if (row.account != account()) {
            dao.finishPendingBatch(row.batchId, row.mediaId, BatchItemState.STOPPED.name, StoredMessage.ACCOUNT_CHANGED.code)
            return
        }
        val action = BatchAction.valueOf(row.action)
        val isUpload = action == BatchAction.UPLOAD || action == BatchAction.PICKER_UPLOAD
        if ((isUpload || action == BatchAction.SAVE_TO_PHONE) && row.state == BatchItemState.RUNNING.name) {
            dao.finishPendingBatch(row.batchId, row.mediaId, BatchItemState.NEEDS_ATTENTION.name, if (isUpload)
                StoredMessage.CHECK_THE_UPLOAD_QUEUE_BEFORE_SELECTING_THIS_ITEM_AGAIN.code else StoredMessage.CHECK_PHONE_GALLERY_BEFORE_RETRY.code)
            return
        }
        if (dao.startBatchItem(row.batchId, row.mediaId) == 0) return
        try {
            when (action) {
                BatchAction.KEEP_OFFLINE -> gallery.keepOriginalOffline(row.mediaId)
                BatchAction.REMOVE_CACHE -> gallery.removeCachedOriginal(row.mediaId)
                BatchAction.SAVE_TO_PHONE -> saveToPhone(row.mediaId)
                BatchAction.UPLOAD, BatchAction.PICKER_UPLOAD -> uploads.withLock {
                    check(row.account == account()) { StoredMessage.ACCOUNT_CHANGED.code }
                    if (action == BatchAction.UPLOAD) photos.uploadDeviceMedia(row.mediaId)
                    else photos.uploadSelected(UserSelectedPhoto(row.mediaId))
                }
            }
            dao.finishPendingBatch(row.batchId, row.mediaId, BatchItemState.DONE.name, if (isUpload) StoredMessage.QUEUED.code else null)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            val message = if (error is me.lvca.alba.engine.source.UnsupportedUploadException) requireNotNull(error.message)
                else if (error is InsufficientStorageException) requireNotNull(error.message)
                else if (isUpload) StoredMessage.UPLOAD_STAGE_FAILED.code else StoredMessage.COULD_NOT_COMPLETE_THIS_ITEM.code
            dao.finishPendingBatch(row.batchId, row.mediaId, BatchItemState.FAILED.name, message)
            if (error is InsufficientStorageException) dao.failWaitingBatch(row.batchId, message)
        }
    }
}

internal data class UploadRampPlan(
    val firstStagePercent: Int,
    val firstStageItemCount: Int,
    val firstStageConcurrency: Int,
)

internal fun uploadRampPlan(batchId: String, itemCount: Int): UploadRampPlan? {
    if (itemCount <= LARGE_BATCH_THRESHOLD) return null
    val seed = UUID.nameUUIDFromBytes(batchId.toByteArray()).leastSignificantBits
    val percent = Random(seed).nextInt(50, 76)
    val firstStageCount = ((itemCount.toLong() * percent + 99) / 100).toInt()
    return UploadRampPlan(percent, firstStageCount, (percent * MAX_UPLOADS_IN_FLIGHT / 100).coerceAtLeast(1))
}

private const val LARGE_BATCH_THRESHOLD = 25
