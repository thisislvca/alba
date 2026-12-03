package me.lvca.alba.app.transfers

import android.net.Uri
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import me.lvca.alba.app.R
import me.lvca.alba.app.messages.UserMessages
import me.lvca.alba.app.messages.localizedStoredMessage
import me.lvca.alba.app.platform.BackupPreferences
import me.lvca.alba.engine.companion.BatchAction
import me.lvca.alba.engine.companion.GalleryBatchActions
import me.lvca.alba.engine.model.BackupChange
import me.lvca.alba.engine.model.BackupDraft
import me.lvca.alba.engine.model.BackupDraftId
import me.lvca.alba.engine.model.BackupLibrarySummary
import me.lvca.alba.engine.model.BackupScope
import me.lvca.alba.engine.model.BackupSetupEffect
import me.lvca.alba.engine.model.BackupView
import me.lvca.alba.engine.model.DeviceFolder
import me.lvca.alba.engine.model.PhotoCompanion
import me.lvca.alba.engine.model.TransferId
import me.lvca.alba.engine.model.TransferView

/** Starts the platform job that runs queued transfers. */
fun interface TransferScheduler {
    fun schedule()

    /** Stops the user's uploads and downloads. An upload already sent goes to read-only verification. */
    suspend fun cancel() = Unit
}

/** Uploads and automatic backup: the durable queue to the user's iCloud library, through the photo companion. */
internal class Uploads(
    private val photos: PhotoCompanion,
    private val batches: GalleryBatchActions,
    private val scheduler: TransferScheduler,
    private val messages: UserMessages,
    /** Backup settings and prompt answers. */
    val preferences: BackupPreferences,
) {
    val transfers: Flow<List<TransferView>> = photos.observeTransfers()
    val backup: Flow<BackupView> = photos.observeBackup()

    /** Uploads phone media the user picked or shared to Alba. */
    suspend fun uploadPicked(uris: List<Uri>) {
        batches.enqueue(BatchAction.PICKER_UPLOAD, uris.map(Uri::toString))
        scheduler.schedule()
    }

    /** Uploads phone photos that the gallery already shows. */
    suspend fun uploadGalleryMedia(mediaIds: List<String>) {
        batches.enqueue(BatchAction.UPLOAD, mediaIds)
        scheduler.schedule()
    }

    suspend fun beginBackup(): BackupDraft = photos.beginBackupEnrollment(BackupScope.CURRENT)

    /**
     * Whether setup starts with "Back up all" chosen: yes for backup turned on afresh, as in Google Photos; someone
     * agreeing again keeps what they chose before, so a new-only choice stays new-only unless they change it.
     */
    suspend fun includesExistingByDefault(): Boolean =
        photos.observeBackup().first().let { !it.enabled || it.includesExisting }

    /** What "Back up all" would upload, for the setup to show; null when it cannot be counted. */
    suspend fun libraryToBackUp(): BackupLibrarySummary? {
        // Backup turned on afresh starts with the screenshots folders, as finishBackup adds them.
        val turningOn = !photos.observeBackup().first().enabled
        val folders = preferences.settings.value.deviceFolders + if (turningOn) setOf(DeviceFolder.SCREENSHOTS) else emptySet()
        return photos.backup.libraryToBackUp(folders)
    }

    suspend fun acceptBackup(draftId: BackupDraftId): BackupSetupEffect =
        photos.acceptBackupDisclosure(draftId).also { effect ->
            if (effect is BackupSetupEffect.Refused) messages.show(localizedStoredMessage(effect.reason))
        }

    suspend fun finishBackup(draftId: BackupDraftId, includeExisting: Boolean) {
        val turningOn = !photos.observeBackup().first().enabled
        val view = photos.finishBackupEnrollment(draftId, includeExisting)
        // Backup turned on afresh starts with the screenshots folders; agreeing again keeps the folders already chosen.
        if (turningOn && view.enabled) preferences.update { it.copy(deviceFolders = it.deviceFolders + DeviceFolder.SCREENSHOTS) }
        messages.show(localizedStoredMessage(view.message))
    }

    suspend fun disableBackup() {
        messages.show(localizedStoredMessage(photos.changeBackup(BackupChange.Disable).message))
    }

    suspend fun continuePastUnresolved(transferId: TransferId) {
        photos.continuePastUnresolved(transferId)
        messages.show(R.string.message_that_uncertain_item_stays_blocked_alba_can_continue_with_other_photos)
        scheduler.schedule()
    }

    /** Stages again an item that sent nothing. */
    suspend fun retry(transferId: TransferId) {
        photos.backup.retryTransfer(transferId)
    }

    /** Retries every item [retry] accepts; returns how many. */
    suspend fun retryAll(): Int = photos.backup.retryAllTransfers()
}
