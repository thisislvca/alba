package me.lvca.alba.app.testing

import me.lvca.alba.app.AlbaDependencies
import me.lvca.alba.app.account.SignInDraft
import me.lvca.alba.app.di.AlbaGraph
import me.lvca.alba.app.messages.UndoAction
import me.lvca.alba.app.transfers.TransferScheduler
import me.lvca.alba.app.ui.ActivityClearAction
import me.lvca.alba.app.ui.AlbaActions
import me.lvca.alba.app.ui.ExternalUse
import me.lvca.alba.engine.companion.BatchAction
import me.lvca.alba.engine.model.BackupSettings
import me.lvca.alba.engine.model.CacheLimit
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.model.GalleryQuery
import me.lvca.alba.engine.model.LocalMediaCategory
import me.lvca.alba.engine.model.SharedActivityPage
import me.lvca.alba.engine.model.SharedAlbumGeneration
import me.lvca.alba.engine.model.SharedAlbumManagement
import me.lvca.alba.engine.model.SharedCommand
import me.lvca.alba.engine.model.SharedDiscussion
import me.lvca.alba.engine.model.SharedInvitation
import me.lvca.alba.engine.model.SharedPostPreview
import me.lvca.alba.engine.model.ThumbnailBudget
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.source.MediaRead

/**
 * The app's real collaborators for a ViewModel under test, minus the platform side effects a test must not trigger:
 * no network callback, and no transfer or library-read job scheduled with Android.
 */
internal fun testDependencies(graph: AlbaGraph): AlbaDependencies =
    AlbaDependencies.from(graph).copy(network = kotlinx.coroutines.flow.flowOf(null), charging = kotlinx.coroutines.flow.flowOf(null),
        transferScheduler = TransferScheduler {},
        catalogSync = me.lvca.alba.app.work.CatalogSyncScheduler.NONE, sharedActivity = graph.sharedActivity.withoutScheduling())

/** Test fixtures explicitly opt into the callbacks they observe; every other action does nothing. Never used in production. */
internal fun testAlbaActions(
    sharedActivity: suspend (String, Int) -> SharedActivityPage = { _, _ -> error("Unavailable") },
    sharedPostDiscussion: suspend (String) -> SharedDiscussion = { error("Unavailable") },
    sharedPostPhotos: suspend (String) -> List<String> = { emptyList() },
    sharedPostPreviews: (suspend (List<String>) -> Map<String, SharedPostPreview>)? = null,
    setSharedActivityNotifications: (Boolean) -> Unit = {},
    sharedNotificationsAsked: () -> Unit = {},
    consumeSharedOpen: () -> Unit = {},
    pendingSharedInvitations: suspend () -> List<SharedInvitation> = { emptyList() },
    resolveSharedInvitation: suspend (String) -> SharedInvitation = { error("Unavailable") },
    respondSharedInvitation: suspend (String, Boolean) -> Unit = { _, _ -> error("Unavailable") },
    sharedManagement: suspend (String) -> SharedAlbumManagement = { error("Unavailable") },
    sharedDiscussion: suspend (String) -> SharedDiscussion = { error("Unavailable") },
    changeSharedAlbum: suspend (String, SharedCommand) -> Unit = { _, _ -> error("Unavailable") },
    clearLocalMedia: (LocalMediaCategory) -> Unit = {},
    setThumbnailBudget: (ThumbnailBudget) -> Unit = {},
    setCacheLimit: (CacheLimit) -> Unit = {},
    checkConnection: () -> Unit = {},
    signIn: (String, String) -> Unit = { _, _ -> },
    closeAccount: () -> Unit = {},
    submitTwoFactor: (String) -> Unit = {},
    requestDevicePhotos: () -> Unit = {},
    pickUpload: () -> Unit = {},
    continuePastUnresolved: (TransferId) -> Unit = {},
    moveVerifiedPhotoToTrash: (String) -> Unit = {},
    openAccount: () -> Unit = {},
    requestPreview: (String) -> Unit = {},
    openHidden: () -> Unit = {},
    setHidden: (List<String>, Boolean) -> Unit = { _, _ -> },
    expandBurst: (String, Boolean) -> Unit = { _, _ -> },
    retryTransfer: (TransferId) -> Unit = {},
    retryAllTransfers: () -> Unit = {},
    cancelUploads: () -> Unit = {},
    freeUpSpace: (List<String>) -> Unit = {},
    setBackupSettings: (BackupSettings) -> Unit = {},
    openBackup: () -> Unit = {},
    openPermissions: () -> Unit = {},
    retryAfterStorageFull: () -> Unit = {},
    retryWaitingNow: () -> Unit = {},
    clearActivity: (ActivityClearAction) -> Unit = {},
    dismissFailedTransfers: (List<TransferId>) -> Unit = {},
    checkICloudNow: () -> Unit = {},
    enableAutomaticBackup: () -> Unit = {},
    includeExistingInBackup: () -> Unit = {},
    signOut: () -> Unit = {},
    sendCodeBySms: () -> Unit = {},
    resendTwoFactor: () -> Unit = {},
    cancelTwoFactor: () -> Unit = {},
    confirmMixedTrash: (List<GalleryMedia>) -> Unit = {},
    useElsewhere: (GalleryMedia, ExternalUse) -> Unit = { _, _ -> },
    refresh: () -> Unit = {},
    cancelShare: () -> Unit = {},
): AlbaActions {
    // Renamed so the overrides below cannot resolve to themselves.
    val onSharedActivity = sharedActivity; val onSharedPostDiscussion = sharedPostDiscussion; val onSharedPostPhotos = sharedPostPhotos
    val onSharedPostPreviews = sharedPostPreviews; val onSetNotifications = setSharedActivityNotifications
    val onNotificationsAsked = sharedNotificationsAsked; val onConsumeOpen = consumeSharedOpen
    val onPendingInvitations = pendingSharedInvitations; val onResolveInvitation = resolveSharedInvitation; val onRespondInvitation = respondSharedInvitation
    val onSharedManagement = sharedManagement; val onSharedDiscussion = sharedDiscussion; val onChangeSharedAlbum = changeSharedAlbum
    val onSetThumbnailBudget = setThumbnailBudget; val onSetCacheLimit = setCacheLimit
    val onClearLocalMedia = clearLocalMedia; val onCheckConnection = checkConnection; val onSubmitTwoFactor = submitTwoFactor
    val onSignIn = signIn; val onCloseAccount = closeAccount
    val onRequestDevicePhotos = requestDevicePhotos; val onPickUpload = pickUpload; val onContinue = continuePastUnresolved
    val onMoveVerifiedPhotoToTrash = moveVerifiedPhotoToTrash; val onOpenAccount = openAccount
    val onRequestPreview = requestPreview
    val onOpenHidden = openHidden; val onSetHidden = setHidden; val onExpandBurst = expandBurst
    val onRetry = retryTransfer; val onRetryAll = retryAllTransfers; val onCancelUploads = cancelUploads; val onFreeUp = freeUpSpace
    val onSettings = setBackupSettings; val onOpenBackup = openBackup; val onOpenPermissions = openPermissions; val onRetryStorage = retryAfterStorageFull
    val onEnableBackup = enableAutomaticBackup
    val onRetryWaitingNow = retryWaitingNow; val onDismissFailed = dismissFailedTransfers; val onCheckICloudNow = checkICloudNow
    val onClearActivity = clearActivity
    val onSignOut = signOut; val onSendCodeBySms = sendCodeBySms; val onResend = resendTwoFactor
    val onCancelTwoFactor = cancelTwoFactor; val onConfirmMixedTrash = confirmMixedTrash
    val onUseElsewhere = useElsewhere; val onIncludeExisting = includeExistingInBackup; val onRefresh = refresh
    val onCancelShare = cancelShare
    return object : AlbaActions {
        override fun retryTransfer(transferId: TransferId) = onRetry(transferId)
        override fun retryAllTransfers() = onRetryAll()
        override fun cancelUploads() = onCancelUploads()
        override fun freeUpSpace(mediaIds: List<String>) = onFreeUp(mediaIds)
        override fun setBackupSettings(settings: BackupSettings) = onSettings(settings)
        override fun openBackup() = onOpenBackup()
        override fun openPermissions() = onOpenPermissions()
        override fun retryAfterStorageFull() = onRetryStorage()
        override fun retryWaitingNow() = onRetryWaitingNow()
        override fun clearActivity(action: ActivityClearAction) = onClearActivity(action)
        override fun dismissFailedTransfers(transferIds: List<TransferId>) = onDismissFailed(transferIds)
        override fun checkICloudNow() = onCheckICloudNow()
        override fun includeExistingInBackup() = onIncludeExisting()
        override fun accountPageShown() = Unit
        override fun loadDeviceFolders() = Unit
        override fun refreshBackupStatus() = Unit
        override fun loadFreeUpSpace() = Unit
        override suspend fun sharedActivity(albumId: String, rank: Int) = onSharedActivity(albumId, rank)
        override suspend fun sharedPostDiscussion(postId: String) = onSharedPostDiscussion(postId)
        override suspend fun sharedPostPhotos(postId: String) = onSharedPostPhotos(postId)
        override suspend fun sharedPostPreviews(postIds: List<String>): Map<String, SharedPostPreview> =
            onSharedPostPreviews?.invoke(postIds) ?: super.sharedPostPreviews(postIds)
        override fun setSharedActivityNotifications(enabled: Boolean) = onSetNotifications(enabled)
        override fun sharedNotificationsAsked() = onNotificationsAsked()
        override fun consumeSharedOpen() = onConsumeOpen()
        override suspend fun pendingSharedInvitations() = onPendingInvitations()
        override suspend fun resolveSharedInvitation(url: String) = onResolveInvitation(url)
        override suspend fun respondSharedInvitation(invitationId: String, accept: Boolean) = onRespondInvitation(invitationId, accept)
        override suspend fun sharedManagement(albumId: String) = onSharedManagement(albumId)
        override suspend fun sharedDiscussion(id: String) = onSharedDiscussion(id)
        override suspend fun changeSharedAlbum(albumId: String, command: SharedCommand) = onChangeSharedAlbum(albumId, command)
        override fun clearLocalMedia(category: LocalMediaCategory) = onClearLocalMedia(category)
        override fun setThumbnailBudget(budget: ThumbnailBudget) = onSetThumbnailBudget(budget)
        override fun setCacheLimit(limit: CacheLimit) = onSetCacheLimit(limit)
        override fun checkConnection() = onCheckConnection()
        override fun submitTwoFactor(code: String) = onSubmitTwoFactor(code)
        override fun requestDevicePhotos() = onRequestDevicePhotos()
        override fun pickUpload() = onPickUpload()
        override fun continuePastUnresolved(transferId: TransferId) = onContinue(transferId)
        override fun moveVerifiedPhotoToTrash(mediaId: String) = onMoveVerifiedPhotoToTrash(mediaId)

        override fun dismissMessage() = Unit
        override fun undo(action: UndoAction) = Unit
        override fun changeQuery(query: GalleryQuery) = Unit
        override fun toggleSelection(mediaId: String) = Unit
        override fun selectItems(mediaIds: Set<String>, selected: Boolean) = Unit
        override fun selectAllShown() = Unit
        override fun clearSelection() = Unit
        override fun openMedia(mediaId: String) = Unit
        override fun requestPreview(mediaId: String) = onRequestPreview(mediaId)
        override fun prefetchPreviews(mediaIds: List<String>) = Unit
        override fun refresh() = onRefresh()
        override fun openAccount() = onOpenAccount()
        override fun openHidden() = onOpenHidden()
        override fun expandBurst(burstId: String, expanded: Boolean) = onExpandBurst(burstId, expanded)
        override fun setHidden(mediaIds: List<String>, hidden: Boolean) = onSetHidden(mediaIds, hidden)
        override fun setFavorite(mediaId: String, favorite: Boolean) = Unit
        override fun setFavorites(mediaIds: List<String>, favorite: Boolean) = Unit
        override fun createAlbum(name: String) = Unit
        override fun createAlbumWithPhotos(name: String, mediaIds: List<String>) = Unit
        override fun renameAlbum(albumId: String, name: String) = Unit
        override fun deleteAlbum(albumId: String) = Unit
        override fun addToAlbum(albumId: String, mediaIds: List<String>) = Unit
        override fun confirmRemoveFromAlbum(albumId: String, mediaIds: List<String>) = Unit
        override fun confirmCloudTrash(mediaIds: List<String>, trashed: Boolean) = Unit
        override fun trashOnPhone(items: List<GalleryMedia>, restore: Boolean) = Unit
        override fun contributeToSharedAlbum(albumId: String, mediaIds: List<String>, caption: String) = Unit
        override fun createSharedAlbum(name: String, generation: SharedAlbumGeneration) = Unit
        override fun runBatch(action: BatchAction) = Unit
        override fun retryBatch(batchId: String) = Unit
        override fun cancelDownloadBatch(batchId: String) = Unit
        override fun requestUpload(mediaId: String) = Unit
        override fun share(items: List<GalleryMedia>) = Unit
        override fun cancelShare() = onCancelShare()
        override fun closeMedia() = Unit
        override suspend fun loadViewer(mediaId: String) = Unit
        override suspend fun openPlayback(mediaId: String, position: Long, length: Long): MediaRead = error("Unavailable")
        override fun edit(media: GalleryMedia) = Unit
        override fun saveToGallery(media: GalleryMedia) = Unit
        override fun exportOriginal(media: GalleryMedia) = Unit
        override fun exportLivePhoto(media: GalleryMedia) = Unit
        override fun shareLiveVideo(media: GalleryMedia) = Unit
        override fun saveLiveVideo(media: GalleryMedia) = Unit
        override fun keepOriginalOffline(mediaId: String) = Unit
        override fun removeCachedOriginal(mediaId: String) = Unit
        override fun cancelOfflineDownload() = Unit
        override fun closeAccount() = onCloseAccount()
        override fun signIn(appleId: String, password: String) = onSignIn(appleId, password)
        override fun resendTwoFactor() = onResend()
        override fun sendCodeBySms() = onSendCodeBySms()
        override fun cancelTwoFactor() = onCancelTwoFactor()
        override fun clearSignInProblem() = Unit
        override val signInDraft = SignInDraft()
        override fun confirmMixedTrash(items: List<GalleryMedia>) = onConfirmMixedTrash(items)
        override fun useElsewhere(media: GalleryMedia, use: ExternalUse) = onUseElsewhere(media, use)
        override fun signOut() = onSignOut()
        override fun retryRestore() = Unit
        override fun enableAutomaticBackup() = onEnableBackup()
        override fun disableAutomaticBackup() = Unit
        override fun setDiagnosticsEnabled(enabled: Boolean) = Unit
        override fun checkPhoneStorage() = Unit
    }
}
