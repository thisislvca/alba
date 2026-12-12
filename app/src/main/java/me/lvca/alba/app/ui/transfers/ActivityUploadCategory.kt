package me.lvca.alba.app.ui.transfers

import me.lvca.alba.engine.model.TransferView
import me.lvca.alba.engine.model.TransferViewState

internal enum class ActivityUploadCategory(val tag: String) {
    IN_PROGRESS("in-progress"),
    SUCCESSFUL("successful"),
    FAILED("failed"),
}

private val ActivityInProgressStates = setOf(
    TransferViewState.WAITING,
    TransferViewState.UPLOADING,
    TransferViewState.CHECKING_ICLOUD,
)

private val ActivityFailedStates = setOf(
    TransferViewState.UNRESOLVED,
    TransferViewState.SKIPPED,
    TransferViewState.NEEDS_SIGN_IN,
    TransferViewState.NEEDS_ATTENTION,
    TransferViewState.UNSUPPORTED,
)

/** Categorizes once per queue update, rather than filtering the whole queue on every recomposition. */
internal fun activityTransfersByCategory(transfers: List<TransferView>): Map<ActivityUploadCategory, List<TransferView>> =
    ActivityUploadCategory.entries.associateWith { category ->
        transfers.filter { it.state.inActivityCategory(category) }
    }

private fun TransferViewState.inActivityCategory(category: ActivityUploadCategory): Boolean = when (category) {
    ActivityUploadCategory.IN_PROGRESS -> this in ActivityInProgressStates
    ActivityUploadCategory.SUCCESSFUL -> this == TransferViewState.VERIFIED
    ActivityUploadCategory.FAILED -> this in ActivityFailedStates
}
