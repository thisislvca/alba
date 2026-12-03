package me.lvca.alba.app.di

import android.content.Context
import kotlinx.coroutines.flow.map
import me.lvca.alba.app.BuildConfig
import me.lvca.alba.app.account.AccountPhotoStore
import me.lvca.alba.app.demo.DemoMediaImporter
import me.lvca.alba.app.diagnostics.DiagnosticAttribute
import me.lvca.alba.app.diagnostics.DiagnosticOperation
import me.lvca.alba.app.diagnostics.DiagnosticOutcome
import me.lvca.alba.app.diagnostics.SentryAlbaDiagnostics
import me.lvca.alba.app.platform.AndroidAutomaticBackupPolicy
import me.lvca.alba.app.platform.AppearancePreferences
import me.lvca.alba.app.platform.BackupPreferences
import me.lvca.alba.app.platform.GalleryExporter
import me.lvca.alba.app.platform.LiveProtocolStatus
import me.lvca.alba.app.platform.OnboardingPreferences
import me.lvca.alba.app.platform.PhotoEditStore
import me.lvca.alba.app.platform.StorageLimitPreferences
import me.lvca.alba.app.platform.chargingStatus
import me.lvca.alba.app.platform.networkStatus
import me.lvca.alba.app.sharing.SharedActivityStore
import me.lvca.alba.app.transfers.TransferScheduler
import me.lvca.alba.app.work.BackupNotifications
import me.lvca.alba.app.work.CatalogSyncScheduler
import me.lvca.alba.app.work.OfflinePhotosScheduler
import me.lvca.alba.app.work.SharedActivitySchedule
import me.lvca.alba.app.work.UserTransferScheduler
import me.lvca.alba.app.work.WorkManagerCatalogSyncScheduler
import me.lvca.alba.app.work.WorkManagerOfflinePhotosScheduler
import me.lvca.alba.app.work.WorkManagerWakeupScheduler
import me.lvca.alba.app.work.cancelSharedActivityNotifications
import me.lvca.alba.app.work.cancelUserTransfers
import me.lvca.alba.app.work.offlinePhotosFailure
import me.lvca.alba.engine.cache.MediaFileCache
import me.lvca.alba.engine.cache.UploadStagingStore
import me.lvca.alba.engine.companion.CatalogLibraryIndex
import me.lvca.alba.engine.companion.DefaultPhotoCompanion
import me.lvca.alba.engine.companion.GalleryBatchActions
import me.lvca.alba.engine.database.AlbaDatabase
import me.lvca.alba.engine.database.RoomUploadCheckpointStore
import me.lvca.alba.engine.model.MaintenanceWakeup
import me.lvca.alba.engine.model.ProtocolStatusGate
import me.lvca.alba.engine.model.StoredMessage
import me.lvca.alba.engine.repository.DefaultGalleryRepository
import me.lvca.alba.engine.repository.OfflineThumbnailFill
import me.lvca.alba.engine.source.AndroidMediaStoreSource
import me.lvca.alba.engine.source.CloudCatalogSource
import me.lvca.alba.protocol.account.AndroidEncryptedSessionStore
import me.lvca.alba.protocol.account.AppleSessionStore
import me.lvca.alba.protocol.account.ICloudAccountManager
import me.lvca.alba.protocol.account.ICloudAccountState
import me.lvca.alba.protocol.auth.AppleAuthenticationService
import me.lvca.alba.protocol.fixture.FixtureICloudCatalogSource
import me.lvca.alba.protocol.network.AppleHttpTransport
import me.lvca.alba.protocol.network.OkHttpAppleTransport
import me.lvca.alba.protocol.photos.AccountAwareICloudCatalogSource
import me.lvca.alba.protocol.photos.EncryptedUploadJournal
import me.lvca.alba.protocol.photos.LibraryIndexing
import me.lvca.alba.protocol.photos.LiveICloudCatalogSource
import me.lvca.alba.protocol.photos.LiveICloudPhotoProtocol
import me.lvca.alba.protocol.status.RemoteProtocolStatus
import java.io.File

/**
 * What tests, store screenshots and benchmarks put in place of the graph's connections to Apple, to run the whole app
 * on an account that never reaches Apple. Each one left null is the real one; the app itself passes none.
 */
class GraphOverrides(
    /** The signed-in account's library, in place of iCloud's. */
    val cloudCatalog: CloudCatalogSource? = null,
    val sessionStore: AppleSessionStore? = null,
    /** Every request to Apple: sign-in, the session's validation, and the library's uploads and edits. */
    val transport: AppleHttpTransport? = null,
    val protocolStatus: ProtocolStatusGate? = null,
)

class AlbaGraph(context: Context, val diagnostics: SentryAlbaDiagnostics, overrides: GraphOverrides = GraphOverrides()) {
    private val appContext = context.applicationContext
    val database = AlbaDatabase.create(appContext)
    private val uploadJournal = EncryptedUploadJournal(
        RoomUploadCheckpointStore(database),
    )
    private val transport = overrides.transport ?: OkHttpAppleTransport()
    private val authentication = AppleAuthenticationService(transport, telemetry = diagnostics)
    val accountManager = ICloudAccountManager(
        authentication = authentication,
        sessionStore = overrides.sessionStore ?: AndroidEncryptedSessionStore(appContext),
        telemetry = diagnostics,
        demoMode = OnboardingPreferences(appContext),
        onLocalSignOut = ::clearSignedOutData,
    )
    private val mediaStore = AndroidMediaStoreSource(appContext)

    /**
     * Alba's remote protocol status (status/protocol-status.json on main), which can pause uploads and edits for some
     * app versions while an iCloud change is investigated. A build without a status URL never pauses.
     */
    val protocolStatus: ProtocolStatusGate = LiveProtocolStatus(
        remote = overrides.protocolStatus ?: BuildConfig.PROTOCOL_STATUS_URL.takeIf { it.isNotBlank() }?.let { url ->
            RemoteProtocolStatus.create(url, File(appContext.noBackupFilesDir, "protocol-status"), BuildConfig.VERSION_NAME)
        } ?: ProtocolStatusGate.Open,
        demo = accountManager.state.map { it == ICloudAccountState.Demo },
        isDemo = { accountManager.state.value == ICloudAccountState.Demo },
    )
    val backupPreferences = BackupPreferences(appContext)
    val storageLimits = StorageLimitPreferences(appContext)
    internal val appearance = AppearancePreferences(appContext)
    internal val backupNotifications = BackupNotifications(appContext, backupPreferences)
    private val liveCatalog = LiveICloudCatalogSource(
        transport = transport,
        isAuthorized = { accountManager.authorizedSession != null },
        sessionProvider = { accountManager.session.value },
        onSessionUpdated = accountManager::updateSession,
        onSessionRejected = accountManager::rejectSession,
        sharedJournal = uploadJournal,
        onIndexingAdvisory = ::recordIndexingAdvisory,
        hasStoredLibrary = { prefix -> database.catalogSyncDao().hasCloudItemsWithPrefix(prefix) },
    )
    val demoCatalog = FixtureICloudCatalogSource(
        includeSharedAlbums = true,
        openPhoto = { index -> appContext.assets.open(if (index in setOf(19, 20)) "demo/ocean.webp" else "demo/${index.toString().padStart(2, '0')}.webp") },
        openVideo = { appContext.assets.open("fixture_video.mp4") },
        uploadDirectory = File(appContext.cacheDir, "demo-imports").apply { deleteRecursively(); mkdirs() },
    )
    private val cloudCatalog = AccountAwareICloudCatalogSource(demoCatalog, overrides.cloudCatalog ?: liveCatalog,
        { accountManager.state.value == ICloudAccountState.Demo }) { accountManager.session.value }
    val galleryRepository = DefaultGalleryRepository(
        database = database,
        cloudSource = cloudCatalog,
        deviceSource = mediaStore,
        cache = MediaFileCache(appContext, cacheLimitBytes = { storageLimits.cacheLimit.value.bytes }),
        protocolStatus = protocolStatus,
        thumbnailBudget = { storageLimits.thumbnailBudget.value },
        diagnostics = diagnostics.refresh,
    )

    /** Saves the offline set's thumbnails; the worker runs it, and changing the budget stops it first. */
    val offlineFill = OfflineThumbnailFill(galleryRepository, classify = ::offlinePhotosFailure)
    val offlinePhotos: OfflinePhotosScheduler = WorkManagerOfflinePhotosScheduler(appContext)
    val exporter = GalleryExporter(appContext, galleryRepository)
    val sharedActivity = SharedActivityStore(appContext) { enabled -> SharedActivitySchedule.apply(appContext, enabled) }

    /** The account's photo and name, in app-private storage that is not backed up. */
    val accountPhotos = AccountPhotoStore(File(appContext.noBackupFilesDir, "account-photo"))
    private suspend fun clearSignedOutData() {
        sharedActivity.clear()
        accountPhotos.clear()
        cancelSharedActivityNotifications(appContext)
        offlinePhotos.cancel()
        offlineFill.stopAndJoin()
        storageLimits.setStorageLow(false)
        batches.cancelActive()
        galleryRepository.clearCloudCatalog()
        exporter.clearShares()
    }

    val catalogSync: CatalogSyncScheduler = WorkManagerCatalogSyncScheduler(appContext)

    val photos = DefaultPhotoCompanion(
        database = database,
        originals = mediaStore,
        staging = UploadStagingStore(appContext),
        protocol = LiveICloudPhotoProtocol(
            transport = transport,
            sessionProvider = { accountManager.session.value },
            isAuthorized = { accountManager.authorizedSession != null },
            onSessionUpdated = accountManager::updateSession,
            onSessionRejected = accountManager::rejectSession,
            uploadJournal = uploadJournal,
            metadataEditor = liveCatalog.uploadMetadataEditor,
            diagnostics = diagnostics.backup,
        ),
        diagnostics = diagnostics.backup,
        scheduler = WorkManagerWakeupScheduler(appContext) { backupPreferences.settings.value },
        automaticBackupPolicy = AndroidAutomaticBackupPolicy(appContext, backupPreferences),
        protocolStatus = protocolStatus,
        // Backup skips what the synced library already holds byte for byte; the demo library never stands in for iCloud.
        cloudLibrary = CatalogLibraryIndex(
            database = database,
            namespace = { cloudCatalog.accountLabel },
            accountId = { cloudCatalog.writeAccountId },
            refresh = { catalogSync.scheduleRefresh(unmeteredOnly = !backupPreferences.settings.value.usesMobileData) },
        ),
    )
    val maintenance: MaintenanceWakeup = photos
    val batches = GalleryBatchActions(database.libraryDao(), galleryRepository, photos,
        saveToPhone = { id ->
            val media = galleryRepository.findMedia(id)
                ?: error(StoredMessage.THE_PHOTO_IS_NO_LONGER_AVAILABLE.code)
            exporter.saveToGallery(media)
        }) { cloudCatalog.accountLabel }
    val photoEdits = PhotoEditStore(appContext, galleryRepository)
    val demoImporter = DemoMediaImporter(appContext, accountManager, demoCatalog)
    val transferScheduler = object : TransferScheduler {
        override fun schedule() = UserTransferScheduler(appContext).enqueue(wifiOnly = backupPreferences.manualTransfersWaitForWifi)
        override suspend fun cancel() = cancelUserTransfers(appContext)
    }
    val network = networkStatus(appContext)
    val charging = chargingStatus(appContext)

    /**
     * Apple's indexing state did not hold the read back: it FAILED, or it runs for a library that already answers. Only
     * fixed values cross into diagnostics: which of those, whether Apple named a missing index, and its progress.
     */
    private fun recordIndexingAdvisory(indexing: LibraryIndexing) {
        val reason = when {
            !indexing.failed -> "indexing_running_readable"
            indexing.missingIndex -> "indexing_missing_index"
            else -> "indexing_failed"
        }
        diagnostics.start(DiagnosticOperation.LIBRARY_INDEXING, mapOf(DiagnosticAttribute.REASON to reason))
            .finish(if (indexing.failed) DiagnosticOutcome.FAILED else DiagnosticOutcome.SUCCESS,
                listOfNotNull(indexing.progress?.let { DiagnosticAttribute.INDEXING_PROGRESS to it }).toMap())
    }
}
