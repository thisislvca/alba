package me.lvca.alba.app.testing

import androidx.compose.runtime.State
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import me.lvca.alba.app.DiagnosticsConsent
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.account.SessionState
import me.lvca.alba.app.actions.MediaWork
import me.lvca.alba.app.gallery.GalleryState
import me.lvca.alba.app.transfers.TransferState
import me.lvca.alba.app.ui.ActivityClearAction
import me.lvca.alba.app.ui.AlbaActions
import me.lvca.alba.app.ui.AlbaApp
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.engine.model.TransferId

/** Shows the production app UI for the given state, with test actions that report the callbacks a test observes. */
internal fun ComposeContentTestRule.setAlbaContent(
    gallery: GalleryState,
    session: SessionState,
    transfers: TransferState = TransferState(),
    onPhotos: () -> Unit = {},
    onPick: () -> Unit = {},
    onTrash: (String) -> Unit = {},
    onContinue: (TransferId) -> Unit = {},
    onOpenAccount: () -> Unit = {},
    darkTheme: Boolean = false,
    onRetry: (TransferId) -> Unit = {},
    mediaWork: MediaWork = MediaWork(),
    onRequestPreview: (String) -> Unit = {},
    onClearActivity: (ActivityClearAction) -> Unit = {},
) = setAlbaContent(gallery, { session }, transfers, onPhotos, onPick, onTrash, onContinue, onOpenAccount, darkTheme, onRetry,
    mediaWork, onRequestPreview, onClearActivity)

/** As above, with a [session] read on each composition, for tests that change it while the UI is shown. */
internal fun ComposeContentTestRule.setAlbaContent(
    gallery: GalleryState,
    session: () -> SessionState,
    transfers: TransferState = TransferState(),
    onPhotos: () -> Unit = {},
    onPick: () -> Unit = {},
    onTrash: (String) -> Unit = {},
    onContinue: (TransferId) -> Unit = {},
    onOpenAccount: () -> Unit = {},
    darkTheme: Boolean = false,
    onRetry: (TransferId) -> Unit = {},
    mediaWork: MediaWork = MediaWork(),
    onRequestPreview: (String) -> Unit = {},
    onClearActivity: (ActivityClearAction) -> Unit = {},
) {
    setContent {
        AlbaTheme(darkTheme = darkTheme) {
            AlbaApp(
                gallery = gallery,
                session = session(),
                transfers = transfers,
                phoneStorage = PhoneStorageState(),
                mediaWork = mediaWork,
                previewRetryVersion = 0,
                message = null,
                diagnostics = DiagnosticsConsent(),
                actions = testAlbaActions(requestDevicePhotos = onPhotos, pickUpload = onPick,
                    continuePastUnresolved = onContinue, moveVerifiedPhotoToTrash = onTrash,
                    openAccount = onOpenAccount, retryTransfer = onRetry, requestPreview = onRequestPreview,
                    clearActivity = onClearActivity),
            )
        }
    }
}

/** As above, with transfer state that the test can replace while Activity is open. */
internal fun ComposeContentTestRule.setAlbaContent(
    gallery: GalleryState,
    session: SessionState,
    transfers: State<TransferState>,
) {
    setContent {
        AlbaTheme(darkTheme = false) {
            AlbaApp(
                gallery = gallery,
                session = session,
                transfers = transfers.value,
                phoneStorage = PhoneStorageState(),
                mediaWork = MediaWork(),
                previewRetryVersion = 0,
                message = null,
                diagnostics = DiagnosticsConsent(),
                actions = testAlbaActions(),
            )
        }
    }
}

/**
 * Shows the production app UI for [gallery], which the test's [actions] change as the view model would, for tests that
 * select photos, open them or move between collections.
 */
internal fun ComposeContentTestRule.setAlbaContent(
    gallery: State<GalleryState>,
    session: SessionState,
    actions: AlbaActions,
    transfers: TransferState = TransferState(),
) {
    setContent {
        AlbaTheme(darkTheme = false) {
            AlbaApp(
                gallery = gallery.value,
                session = session,
                transfers = transfers,
                phoneStorage = PhoneStorageState(),
                mediaWork = MediaWork(),
                previewRetryVersion = 0,
                message = null,
                diagnostics = DiagnosticsConsent(),
                actions = actions,
            )
        }
    }
}
