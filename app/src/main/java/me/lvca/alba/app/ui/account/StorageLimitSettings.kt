package me.lvca.alba.app.ui.account

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.R
import me.lvca.alba.app.account.OfflinePhotosStatus
import me.lvca.alba.app.account.OfflinePhotosWait
import me.lvca.alba.app.account.PhoneStorageState
import me.lvca.alba.app.ui.countLabel
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaListItem
import me.lvca.alba.app.ui.designsystem.AlbaListRow
import me.lvca.alba.app.ui.designsystem.AlbaListValue
import me.lvca.alba.app.ui.designsystem.AlbaMeter
import me.lvca.alba.app.ui.designsystem.AlbaMeterSegment
import me.lvca.alba.app.ui.designsystem.AlbaOutsideListGroup
import me.lvca.alba.app.ui.designsystem.AlbaStatusChip
import me.lvca.alba.app.ui.designsystem.AlbaTone
import me.lvca.alba.app.ui.designsystem.color
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing
import me.lvca.alba.engine.model.CacheLimit
import me.lvca.alba.engine.model.ThumbnailBudget
import java.text.NumberFormat

/**
 * The two stores of media on the phone: "Offline photos", the thumbnail budget that keeps photos browsable without a
 * connection, and the cache for full-size photos and videos. Each is one row with its value at the end, and opens a
 * single-choice dialog; offline photos shows its progress as a percentage and a bar under its row. They are rows of
 * the [me.lvca.alba.app.ui.designsystem.AlbaListGroup] the caller puts them in.
 */
@Composable
internal fun StorageLimitSettings(
    state: PhoneStorageState,
    enabled: Boolean,
    chooseBudget: (ThumbnailBudget) -> Unit,
    chooseCacheLimit: (CacheLimit) -> Unit,
) {
    var choosing by rememberSaveable { mutableStateOf<String?>(null) }
    val offline = state.offlinePhotos?.takeIf { it.progress.libraryCount > 0 }
    // One row per setting: what it is, how it stands as supporting text, and the chosen value at the end.
    AlbaListRow(
        title = stringResource(R.string.offline_photos),
        onClick = { choosing = BUDGET },
        enabled = enabled,
        trailing = { AlbaListValue(state.thumbnailBudget.label()) },
        modifier = Modifier.testTag("offline-photos-setting"),
    )
    offline?.let { OfflinePhotosProgress(it) }
    offline?.let { status -> status.suggestedBudget?.let { OfflinePhotosSuggestion(status, it, enabled, chooseBudget) } }
    AlbaListRow(
        title = stringResource(R.string.media_cache),
        subtitle = state.usage?.let { stringResource(R.string.media_cache_usage, Formatter.formatShortFileSize(LocalContext.current, it.cacheBytes)) },
        subtitleModifier = Modifier.testTag("media-cache-usage"),
        onClick = { choosing = CACHE },
        enabled = enabled,
        trailing = { AlbaListValue(state.cacheLimit.label()) },
        modifier = Modifier.testTag("media-cache-setting"),
    )
    when (choosing) {
        BUDGET -> LimitDialog(R.string.offline_photos, R.string.offline_photos_explanation, "offline-photos",
            ThumbnailBudget.entries, state.thumbnailBudget, { it.label() }, { choosing = null }, chooseBudget)
        CACHE -> LimitDialog(R.string.media_cache, R.string.media_cache_explanation, "media-cache",
            CacheLimit.entries, state.cacheLimit, { it.label() }, { choosing = null }, chooseCacheLimit)
    }
}

/**
 * How far "Offline photos" has got, as a big percentage over a bar, with the counts under it ("8,400 of 12,606
 * available offline") and, when it waits, why as a chip: Wi-Fi and charging, or low storage.
 */
@Composable
private fun OfflinePhotosProgress(status: OfflinePhotosStatus) {
    val progress = status.progress
    val fraction = (progress.savedCount.toFloat() / progress.libraryCount).coerceIn(0f, 1f)
    val counts = stringResource(R.string.offline_photos_progress, countLabel(progress.savedCount), countLabel(progress.libraryCount))
    val percent = NumberFormat.getPercentInstance(LocalConfiguration.current.locales[0]).format(fraction.toDouble())
    AlbaListItem(Modifier.testTag("offline-photos-status"), verticalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(AlbaSpacing.sm)) {
            Text(percent, Modifier.testTag("offline-photos-percent"), style = MaterialTheme.typography.headlineSmall)
            Text(counts, Modifier.weight(1f).padding(bottom = AlbaSpacing.xs).testTag("offline-photos-progress"),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val tone = when (status.wait) {
            null -> if (progress.complete) AlbaTone.GOOD else AlbaTone.ACTIVE
            OfflinePhotosWait.WIFI_AND_CHARGING -> AlbaTone.WAITING
            OfflinePhotosWait.STORAGE_LOW -> AlbaTone.PROBLEM
        }
        AlbaMeter(listOf(AlbaMeterSegment(fraction, tone.color())), counts, Modifier.testTag("offline-photos-bar"), height = 8.dp)
        status.wait?.let { wait ->
            AlbaStatusChip(stringResource(when (wait) {
                OfflinePhotosWait.WIFI_AND_CHARGING -> R.string.offline_photos_waiting
                OfflinePhotosWait.STORAGE_LOW -> R.string.offline_photos_storage_low
            }), tone, icon = if (wait == OfflinePhotosWait.STORAGE_LOW) AlbaIcons.PhoneAndroid else AlbaIcons.BatteryCharging,
                labelModifier = Modifier.testTag("offline-photos-wait"))
        }
    }
}

/** When the budget is too small for the library: how much it needs, and a larger budget in one tap. */
@Composable
private fun OfflinePhotosSuggestion(status: OfflinePhotosStatus, suggested: ThumbnailBudget, enabled: Boolean,
    chooseBudget: (ThumbnailBudget) -> Unit) {
    AlbaListItem {
        Text(stringResource(R.string.offline_photos_needs, Formatter.formatShortFileSize(LocalContext.current, status.libraryBytes)),
            Modifier.testTag("offline-photos-suggestion"), style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = { chooseBudget(suggested) }, enabled = enabled, modifier = Modifier.testTag("offline-photos-raise")) {
            Text(if (suggested == ThumbnailBudget.NO_LIMIT) stringResource(R.string.offline_photos_remove_limit)
            else stringResource(R.string.offline_photos_raise, suggested.label()))
        }
    }
}

@Composable
private fun <T : Enum<T>> LimitDialog(
    title: Int,
    explanation: Int,
    tag: String,
    options: List<T>,
    current: T,
    label: @Composable (T) -> String,
    dismiss: () -> Unit,
    choose: (T) -> Unit,
) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(title)) },
        // Material's spacing: the body, then the options 16dp below it, and the dialog's own padding after them.
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(explanation))
                AlbaOutsideListGroup {
                    Column(Modifier.selectableGroup().testTag("$tag-options")) {
                        options.forEach { option ->
                            AlbaListRow(
                                title = label(option),
                                selected = option == current,
                                onClick = { dismiss(); if (option != current) choose(option) },
                                leading = { RadioButton(selected = option == current, onClick = null) },
                                leadingSize = null,
                                contentPadding = PaddingValues(vertical = 4.dp),
                                minHeight = 48.dp,
                                modifier = Modifier.testTag("$tag-${option.name}"),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun ThumbnailBudget.label(): String = stringResource(
    when (this) {
        ThumbnailBudget.GB_1 -> R.string.storage_limit_1_gb
        ThumbnailBudget.GB_2 -> R.string.storage_limit_2_gb
        ThumbnailBudget.GB_4 -> R.string.storage_limit_4_gb
        ThumbnailBudget.NO_LIMIT -> R.string.storage_limit_none
    },
)

@Composable
private fun CacheLimit.label(): String = stringResource(
    when (this) {
        CacheLimit.MB_250 -> R.string.storage_limit_250_mb
        CacheLimit.MB_500 -> R.string.storage_limit_500_mb
        CacheLimit.GB_1 -> R.string.storage_limit_1_gb
        CacheLimit.GB_2 -> R.string.storage_limit_2_gb
    },
)

private const val BUDGET = "budget"
private const val CACHE = "cache"
