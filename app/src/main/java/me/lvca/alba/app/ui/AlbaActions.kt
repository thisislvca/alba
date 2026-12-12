package me.lvca.alba.app.ui

import me.lvca.alba.app.account.SignInDraft
import me.lvca.alba.app.messages.UndoAction
import me.lvca.alba.engine.companion.BatchAction
import me.lvca.alba.engine.model.BackupSettings
import me.lvca.alba.engine.model.CacheLimit
import me.lvca.alba.engine.model.GalleryMedia
import me.lvca.alba.engine.model.GalleryQuery
import me.lvca.alba.engine.model.LocalMediaCategory
import me.lvca.alba.engine.model.SHARED_POST_PREVIEW_PHOTOS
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

/** Joining or declining shared albums. */
interface InvitationActions {
    suspend fun pendingSharedInvitations(): List<SharedInvitation>
    suspend fun resolveSharedInvitation(url: String): SharedInvitation
    suspend fun respondSharedInvitation(invitationId: String, accept: Boolean)

    /** The person has looked at their pending invitations, which clears the badge. */
    fun markInvitationsRead() {}
}

/** Reading and changing a shared album. */
interface SharedActions {
    suspend fun sharedActivity(albumId: String, rank: Int): SharedActivityPage
    suspend fun sharedPostDiscussion(postId: String): SharedDiscussion
    suspend fun sharedPostPhotos(postId: String): List<String>

    /** Previews of a page of posts in one read. */
    suspend fun sharedPostPreviews(postIds: List<String>): Map<String, SharedPostPreview> =
        postIds.associateWith { id -> sharedPostPhotos(id).let { SharedPostPreview(it.take(SHARED_POST_PREVIEW_PHOTOS), it.size) } }
    suspend fun sharedManagement(albumId: String): SharedAlbumManagement
    suspend fun sharedDiscussion(id: String): SharedDiscussion
    suspend fun changeSharedAlbum(albumId: String, command: SharedCommand)

    /** Turns the Shared Album activity notifications on or off. */
    fun setSharedActivityNotifications(enabled: Boolean) {}

    /** Alba asked Android for notification permission. */
    fun sharedNotificationsAsked() {}

    /** The gallery opened what a notification asked for. */
    fun consumeSharedOpen() {}
}

/** Alba's own storage on this phone. */
interface StorageActions {
    fun checkPhoneStorage()
    fun clearLocalMedia(category: LocalMediaCategory)
    fun setThumbnailBudget(budget: ThumbnailBudget)
    fun setCacheLimit(limit: CacheLimit)
}

/** Browsing the library: the query, the selection, previews and opening photos. */
interface BrowseActions {
    fun changeQuery(query: GalleryQuery)
    fun toggleSelection(mediaId: String)
    fun selectItems(mediaIds: Set<String>, selected: Boolean)
    fun selectAllShown()
    fun clearSelection()
    fun openMedia(mediaId: String)
    fun requestPreview(mediaId: String)
    fun prefetchPreviews(mediaIds: List<String>)
    fun refresh()

    /** Refreshes from a pull-down; the pull indicator shows only while the refresh it started runs. */
    fun pullToRefresh() = refresh()
    fun requestDevicePhotos()
    fun openAccount()

    /** Asks the user to unlock with their fingerprint, face or screen lock, then opens the Hidden album. */
    fun openHidden()

    /** Shows every photo of a burst in place of its key photo, or stacks it again. */
    fun expandBurst(burstId: String, expanded: Boolean)

    /** Opens the Backup page: status, the queue, failed items with Retry, and settings. */
    fun openBackup()

    /** Opens the Permissions page: what Alba needs from Android, each with the one tap that allows it. */
    fun openPermissions()
}

/** Changes to the user's library. Removals ask the user to confirm first. */
interface LibraryEditActions {
    fun setFavorite(mediaId: String, favorite: Boolean)
    fun setFavorites(mediaIds: List<String>, favorite: Boolean)
    fun createAlbum(name: String)
    fun createAlbumWithPhotos(name: String, mediaIds: List<String>)
    fun renameAlbum(albumId: String, name: String)
    fun deleteAlbum(albumId: String)
    fun addToAlbum(albumId: String, mediaIds: List<String>)
    fun confirmRemoveFromAlbum(albumId: String, mediaIds: List<String>)
    fun confirmCloudTrash(mediaIds: List<String>, trashed: Boolean)

    /** Moves iCloud photos into or out of the Hidden album, with Undo. */
    fun setHidden(mediaIds: List<String>, hidden: Boolean)

    /** One confirmation for a selection of phone and iCloud items: each goes to its own trash. */
    fun confirmMixedTrash(items: List<GalleryMedia>)

    /** Asks Android to move phone copies to its trash, or to restore them from it. */
    fun trashOnPhone(items: List<GalleryMedia>, restore: Boolean)

    /** Posts [mediaIds] to a shared album, with [caption] where the album supports captions. */
    fun contributeToSharedAlbum(albumId: String, mediaIds: List<String>, caption: String = "")
    fun createSharedAlbum(name: String, generation: SharedAlbumGeneration)
}

/** What Clear all does with the current Activity entries. */
enum class ActivityClearAction { CLEAR_ALL, CANCEL_AND_CLEAR, CLEAR_COMPLETED }

/** The upload queue and "Free up space", shared by the gallery, the viewer and the Backup page. */
interface QueueActions {
    /** Clears Activity, optionally stopping user transfers first; backup verification records stay intact. */
    fun clearActivity(action: ActivityClearAction = ActivityClearAction.CLEAR_ALL) {}

    /** Items waiting out a retry backoff start now. */
    fun retryWaitingNow() {}

    /** Removes stopped items that sent nothing from the list, such as files no longer on the phone. */
    fun dismissFailedTransfers(transferIds: List<TransferId>) {}

    /** Refreshes the library, so uploads that could not be confirmed are looked for again. */
    fun checkICloudNow() {}

    /** The user opened an item whose upload is uncertain: settle it by its bytes if an exact copy is in iCloud. */
    fun checkUncertain(transferId: TransferId) {}

    fun continuePastUnresolved(transferId: TransferId)

    /** Stages again an item that sent nothing to Apple. */
    fun retryTransfer(transferId: TransferId)
    fun retryAllTransfers()

    /** Stops the user's uploads. */
    fun cancelUploads()

    /** Re-checks backed-up phone items as a batch, then asks Android to move them to its trash. */
    fun freeUpSpace(mediaIds: List<String>)
}

/** Getting media in and out: batches, uploads and sharing. */
interface TransferActions : QueueActions {
    fun runBatch(action: BatchAction)
    fun retryBatch(batchId: String)
    fun cancelDownloadBatch(batchId: String)
    fun pickUpload()
    fun requestUpload(mediaId: String)
    fun share(items: List<GalleryMedia>)
    fun cancelShare()
}

/** What the photo viewer does with the open photo. */
interface ViewerActions {
    fun closeMedia()
    suspend fun loadViewer(mediaId: String)
    suspend fun openPlayback(mediaId: String, position: Long, length: Long): MediaRead
    fun edit(media: GalleryMedia)
    fun saveToGallery(media: GalleryMedia)
    fun exportOriginal(media: GalleryMedia)
    fun exportLivePhoto(media: GalleryMedia)

    /** Shares a Live Photo's motion clip as a video. */
    fun shareLiveVideo(media: GalleryMedia)

    /** Saves a Live Photo's motion clip to the phone gallery as a video. */
    fun saveLiveVideo(media: GalleryMedia)
    fun keepOriginalOffline(mediaId: String)
    fun removeCachedOriginal(mediaId: String)
    fun cancelOfflineDownload()
    fun moveVerifiedPhotoToTrash(mediaId: String)

    /** Hands a copy of the original to another app (wallpaper, contact photo, viewer, editor) or to printing. */
    fun useElsewhere(media: GalleryMedia, use: ExternalUse)
}

/** What another app or the system does with a copy of a photo or video from the viewer. */
enum class ExternalUse {
    /** ACTION_ATTACH_DATA: wallpaper, contact photo and similar. */
    USE_AS,

    /** ACTION_VIEW in a chooser. */
    OPEN_WITH,

    /** ACTION_EDIT in a chooser. */
    EDIT_IN,

    /** Android's print framework, for photos. */
    PRINT,
}

/** Starting backup, or fixing what stops it, from wherever its status shows: the Backup page and the Activity sheet. */
interface BackupStartActions {
    /** Starts backup setup: the disclosure, then the permissions it needs. Agreeing again keeps what backup covers. */
    fun enableAutomaticBackup()

    /** The user says iCloud has space again. */
    fun retryAfterStorageFull()
}

/** The account screen: sign-in, connection, backup and diagnostics. */
interface AccountActions : BackupStartActions {
    /** The password being typed, kept in memory across rotation but never in saved state. */
    val signInDraft: SignInDraft

    fun closeAccount()

    /** Asks for photo access through Android's prompt, or opens Alba's settings once Android no longer shows it. */
    fun requestDevicePhotos()
    fun signIn(appleId: String, password: String)
    fun submitTwoFactor(code: String)
    fun resendTwoFactor()

    /** Asks Apple to text the verification code to the trusted phone number instead. */
    fun sendCodeBySms()

    /** Leaves the code step for the Apple Account and password, keeping any saved account. */
    fun cancelTwoFactor()

    /** The user edited the sign-in or code form, so its error no longer applies. */
    fun clearSignInProblem()
    fun signOut()
    fun checkConnection()
    fun retryRestore()
    fun disableAutomaticBackup()

    /** Backup also covers what was on the phone before it was turned on. */
    fun includeExistingInBackup()

    /** The account screen showed a page something outside it asked for. */
    fun accountPageShown()
    fun setBackupSettings(settings: BackupSettings)
    fun loadDeviceFolders()
    fun refreshBackupStatus()
    fun loadFreeUpSpace()
    fun setDiagnosticsEnabled(enabled: Boolean)
}

/** Everything the gallery, its sheets and its dialogs can do. */
interface GalleryScreenActions : BrowseActions, LibraryEditActions, TransferActions, SharedActions, InvitationActions, BackupStartActions {
    /** Reads the local original while a transfer preview plays a video. */
    suspend fun openPlayback(mediaId: String, position: Long, length: Long): MediaRead
}

/** Everything the photo viewer can do. */
interface MediaScreenActions : BrowseActions, LibraryEditActions, TransferActions, ViewerActions, SharedActions

/** Everything the account screen and its pages can do. */
interface AccountScreenActions : AccountActions, StorageActions, QueueActions

/** Every action Alba's screens can take. */
interface AlbaActions : GalleryScreenActions, MediaScreenActions, AccountScreenActions {
    fun dismissMessage()

    /** Reverses what an undoable message reported, from its Undo action. */
    fun undo(action: UndoAction)
}
