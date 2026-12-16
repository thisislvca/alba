package me.lvca.alba.app.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.countLabel
import me.lvca.alba.app.ui.designsystem.AlbaBottomSheet
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.AlbaListGroup
import me.lvca.alba.app.ui.designsystem.AlbaListRow
import me.lvca.alba.app.ui.designsystem.AlbaOutsideListGroup
import me.lvca.alba.app.ui.designsystem.AlbaSheetBody
import me.lvca.alba.app.ui.designsystem.AlbaSwitchRow
import me.lvca.alba.engine.model.ConversionGroupKind
import me.lvca.alba.engine.model.ConversionSummary
import me.lvca.alba.engine.model.UnsupportedFilesMode

/** The format of the converted copy: one iCloud accepts. */
internal enum class ConversionTarget { HEIC, MP4, PNG }

/** The format each group's copies take. HEIC falls back to a JPEG on a phone without an HEVC encoder. */
internal val ConversionGroupKind.target: ConversionTarget get() = when (this) {
    ConversionGroupKind.RAW_DNG, ConversionGroupKind.AVIF -> ConversionTarget.HEIC
    ConversionGroupKind.ANIMATED_GIF, ConversionGroupKind.VIDEOS -> ConversionTarget.MP4
    ConversionGroupKind.STILL_IMAGES -> ConversionTarget.PNG
}

/** One group in the prompt: how many items it holds and whether they are converted. */
internal data class ConversionGroup(val kind: ConversionGroupKind, val count: Int, val convert: Boolean = true)

/**
 * The "Upload converted copies?" prompt, from fixed state: the groups Alba can convert on the phone, and how many items
 * it cannot convert at all (RAW formats other than DNG), which stay on the phone.
 */
internal data class ConvertPromptState(val groups: List<ConversionGroup>, val unconvertible: Int = 0)

/** The prompt for what the engine read from the skipped files' bytes, its groups in a fixed order. */
internal fun ConversionSummary.toPromptState() = ConvertPromptState(
    groups = ConversionGroupKind.entries.mapNotNull { kind -> counts[kind]?.takeIf { it > 0 }?.let { ConversionGroup(kind, it) } },
    unconvertible = unconvertible,
)

/** The id of [this] in test tags: raw-dng, animated-gif and so on. */
internal val ConversionGroupKind.tagId: String get() = name.lowercase().replace('_', '-')

/**
 * Asks before uploading converted copies of files iCloud refuses: one switch per group with the format its copy takes,
 * the files that cannot be converted on the phone, and what the copies cost in iCloud storage. The originals never
 * change. [convert] gets the groups left on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConvertFormatsSheet(state: ConvertPromptState, convert: (Set<ConversionGroupKind>) -> Unit, dismiss: () -> Unit) {
    AlbaBottomSheet(onDismissRequest = dismiss, modifier = Modifier.testTag("convert-formats-sheet")) {
        ConvertFormatsBody(state, convert, dismiss)
    }
}

@Composable
private fun ConvertFormatsBody(state: ConvertPromptState, convert: (Set<ConversionGroupKind>) -> Unit, dismiss: () -> Unit) {
    var chosen by rememberSaveable(state) { mutableStateOf(state.groups.filter { it.convert }.map { it.kind }.toSet()) }
    val count = state.groups.filter { it.kind in chosen }.sumOf { it.count }
    AlbaSheetBody(stringResource(R.string.convert_sheet_title), dismiss) {
        Text(stringResource(R.string.convert_sheet_intro), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        AlbaListGroup(Modifier.testTag("convert-groups")) {
            state.groups.filter { it.count > 0 }.forEach { group ->
                AlbaSwitchRow(
                    title = stringResource(R.string.label_with_detail, group.kind.label(), countLabel(group.count)),
                    checked = group.kind in chosen,
                    onCheckedChange = { on -> chosen = if (on) chosen + group.kind else chosen - group.kind },
                    modifier = Modifier.testTag("convert-group-${group.kind.tagId}"),
                    subtitle = group.kind.target.label(),
                )
            }
        }
        if (state.unconvertible > 0) AlbaListGroup(Modifier.testTag("convert-unconvertible")) {
            AlbaListRow(
                title = stringResource(R.string.label_with_detail, stringResource(R.string.convert_group_other_raw),
                    countLabel(state.unconvertible)),
                onClick = null,
                subtitle = stringResource(R.string.convert_stays_on_phone),
            )
        }
        Text(stringResource(R.string.convert_storage_note), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("convert-storage-note"))
        Button(onClick = { convert(chosen) }, enabled = count > 0, modifier = Modifier.fillMaxWidth().testTag("convert-confirm")) {
            Text(if (count > 0) stringResource(R.string.convert_confirm, countLabel(count)) else stringResource(R.string.convert_confirm_none))
        }
        TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth().testTag("convert-not-now")) {
            Text(stringResource(R.string.not_now))
        }
    }
}

@Composable
private fun ConversionGroupKind.label(): String = stringResource(
    when (this) {
        ConversionGroupKind.RAW_DNG -> R.string.convert_group_raw_dng
        ConversionGroupKind.ANIMATED_GIF -> R.string.convert_group_animated_gif
        ConversionGroupKind.STILL_IMAGES -> R.string.convert_group_still_images
        ConversionGroupKind.AVIF -> R.string.convert_group_avif
        ConversionGroupKind.VIDEOS -> R.string.convert_group_videos
    },
)

@Composable
private fun ConversionTarget.label(): String = stringResource(
    when (this) {
        ConversionTarget.HEIC -> R.string.convert_target_heic
        ConversionTarget.MP4 -> R.string.convert_target_mp4
        ConversionTarget.PNG -> R.string.convert_target_png
    },
)

/** The option's id in test tags: ask, convert, keep-on-phone. */
internal val UnsupportedFilesMode.tagId: String get() = name.lowercase().replace('_', '-')

/**
 * "Files iCloud doesn't accept": a single choice in a dialog, laid out like [MotionPhotosSetting], each option saying
 * what it does in one line.
 */
@Composable
internal fun UnsupportedFilesSetting(current: UnsupportedFilesMode, choose: (UnsupportedFilesMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    AlbaListRow(stringResource(R.string.backup_unsupported_files), { open = true }, Modifier.testTag("unsupported-files-setting"),
        subtitle = current.label(), leading = { Icon(AlbaIcons.HideImage, null, tint = MaterialTheme.colorScheme.primary) })
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.backup_unsupported_files)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(stringResource(R.string.backup_unsupported_files_intro))
                AlbaOutsideListGroup {
                    Column(Modifier.selectableGroup().testTag("unsupported-files-options")) {
                        UnsupportedFilesMode.entries.forEach { option ->
                            AlbaListRow(
                                title = option.label(),
                                subtitle = option.detail(),
                                selected = option == current,
                                onClick = { open = false; if (option != current) choose(option) },
                                leading = { RadioButton(selected = option == current, onClick = null) },
                                leadingSize = null,
                                contentPadding = PaddingValues(vertical = 4.dp),
                                minHeight = 48.dp,
                                modifier = Modifier.testTag("unsupported-files-option-${option.tagId}"),
                            )
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun UnsupportedFilesMode.label(): String = stringResource(
    when (this) {
        UnsupportedFilesMode.ASK -> R.string.backup_unsupported_ask
        UnsupportedFilesMode.CONVERT -> R.string.backup_unsupported_convert
        UnsupportedFilesMode.KEEP_ON_PHONE -> R.string.backup_unsupported_keep
    },
)

@Composable
private fun UnsupportedFilesMode.detail(): String = stringResource(
    when (this) {
        UnsupportedFilesMode.ASK -> R.string.backup_unsupported_ask_detail
        UnsupportedFilesMode.CONVERT -> R.string.backup_unsupported_convert_detail
        UnsupportedFilesMode.KEEP_ON_PHONE -> R.string.backup_unsupported_keep_detail
    },
)
