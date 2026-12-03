package me.lvca.alba.app.ui.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import me.lvca.alba.app.ui.designsystem.theme.AlbaIconSize
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing

/**
 * Alba's list row, on Material's segmented list item: an optional [leading] slot, a title with an optional subtitle in
 * Material's supporting text style, and an optional [trailing] slot. Pass [selected] for a radio-style row inside a
 * selectableGroup; otherwise the row is a button, or plain when [onClick] is null (its trailing slot holding the
 * action). Inside an [AlbaListGroup] it draws itself as a segment on the group's colour; elsewhere (a card, a dialog, a
 * sheet, the viewer) its container is transparent and it keeps [shape].
 *
 * The title and leading icon take LocalContentColor, so a caller can dim a disabled row or recolour it
 * for the viewer by providing a different content colour. See [AlbaListDefaults.colors].
 *
 * A wide [trailing] control, such as a button at a large text size, moves under the title and supporting text when it
 * would leave the text narrower than the title's longest word or about a dozen characters, or make the title wrap in
 * under half the row, so words never break mid-word.
 */
@Composable
internal fun AlbaListRow(
    title: String,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    /** Goes on the subtitle's text, so a test can find the supporting text alone (in the unmerged tree: the row merges it). */
    subtitleModifier: Modifier = Modifier,
    /** Drawn under the title in place of a text subtitle, such as a status dot and one word. */
    supporting: (@Composable () -> Unit)? = null,
    enabled: Boolean = true,
    selected: Boolean? = null,
    leading: (@Composable () -> Unit)? = null,
    /** The box the leading content is centred in, so titles align across rows; null lets it size itself. */
    leadingSize: Dp? = AlbaListDefaults.LeadingSize,
    trailing: (@Composable () -> Unit)? = null,
    /** The row's shape outside a group. Rows inside an [AlbaCard] keep the card's shape and stay rectangular. */
    shape: Shape = RectangleShape,
    contentPadding: PaddingValues = ListItemDefaults.ContentPadding,
    /** The space between the leading content and the text: Material's 12dp, or more. */
    gap: Dp = AlbaListDefaults.LeadingGap,
    /** Unspecified keeps Material's heights: 56dp for one line, 72dp for two, 88dp for three. */
    minHeight: Dp = Dp.Unspecified,
) {
    val grouped = LocalInAlbaListGroup.current
    val shapes = if (grouped) AlbaListDefaults.segmentShapes() else AlbaListDefaults.plainShapes(shape)
    val colors = AlbaListDefaults.colors(containerColor = if (grouped) albaGroupColor() else Color.Transparent)
    val rowModifier = Modifier.fillMaxWidth().then(if (minHeight.isSpecified) Modifier.heightIn(min = minHeight) else Modifier)
        .then(modifier)
    val extraGap = (gap - AlbaListDefaults.LeadingGap).coerceAtLeast(0.dp)
    val leadingContent: (@Composable () -> Unit)? = leading?.let {
        {
            Box(Modifier.padding(end = extraGap).then(if (leadingSize != null) Modifier.size(leadingSize) else Modifier),
                contentAlignment = Alignment.Center) { it() }
        }
    }
    val placement = rememberTrailingPlacement(title, contentPadding,
        leadingWidth = if (leading != null) (leadingSize ?: AlbaListDefaults.LeadingSize) + gap else 0.dp)
    val stacked = trailing != null && placement.stacked
    val measuredTrailing: (@Composable () -> Unit)? = trailing?.let { content ->
        { Box(Modifier.onSizeChanged { placement.trailingWidth = it.width }) { content() } }
    }
    val supportingContent: (@Composable () -> Unit)? = if (subtitle == null && supporting == null && !stacked) null else {
        {
            Column(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xxs)) {
                subtitle?.let { Text(it, subtitleModifier) }
                supporting?.invoke()
                if (stacked) Box(Modifier.padding(top = AlbaSpacing.xs)) { measuredTrailing?.invoke() }
            }
        }
    }
    val end = if (stacked) null else measuredTrailing
    val measuredRow = rowModifier.onSizeChanged { placement.rowWidth = it.width }
    val headline: @Composable () -> Unit = { Text(title) }
    when {
        onClick == null -> SegmentedListItem(shapes, measuredRow, enabled, leadingContent, end, null, supportingContent,
            colors = colors, contentPadding = contentPadding, content = headline)
        selected != null -> SegmentedListItem(selected, onClick, shapes, measuredRow, enabled, leadingContent, end, null,
            supportingContent, colors = colors, contentPadding = contentPadding, content = headline)
        else -> SegmentedListItem(onClick, shapes, measuredRow.semantics { role = Role.Button }, enabled, leadingContent, end,
            null, supportingContent, colors = colors, contentPadding = contentPadding, content = headline)
    }
}

/** A title that has to wrap needs at least this share of the row, or its status line breaks words too. */
private const val WRAPPED_TITLE_SHARE = 0.5f

/**
 * About a dozen characters of body text, in ems of [BodyTextSize]. Measured from body text size rather than as one large
 * sp length, because Android 14 scales large sp values less than body text (non-linear font scaling).
 */
private const val MIN_TEXT_EMS = 7.25f
private val BodyTextSize = 16.sp

/**
 * Whether [AlbaListRow]'s trailing control goes under its text. Both widths are measured after layout, and neither
 * depends on where the control sits, so the choice settles after one frame and stays.
 */
@Stable
private class TrailingPlacement(private val reserved: Int, private val title: TitleWidths, private val minText: Int) {
    var rowWidth by mutableIntStateOf(0)
    var trailingWidth by mutableIntStateOf(0)
    val stacked: Boolean
        get() {
            if (rowWidth <= 0 || trailingWidth <= 0) return false
            val room = rowWidth - reserved - trailingWidth
            return room < maxOf(title.longestWord, minText) || (room < title.line && room < rowWidth * WRAPPED_TITLE_SHARE)
        }
}

/** A title's width on one line, and the width of its longest word. */
private data class TitleWidths(val line: Int, val longestWord: Int)

@Composable
private fun rememberTrailingPlacement(title: String, contentPadding: PaddingValues, leadingWidth: Dp): TrailingPlacement {
    val titleWidths = titleWidths(title, MaterialTheme.typography.bodyLarge)
    val direction = LocalLayoutDirection.current
    val density = LocalDensity.current
    val reserved = with(density) {
        (contentPadding.calculateStartPadding(direction) + contentPadding.calculateEndPadding(direction) + leadingWidth +
            AlbaListDefaults.TrailingGap).roundToPx()
    }
    // Room for a short status line ("Not allowed", "Non consentito") at the current text size.
    val minText = with(density) { (BodyTextSize.toPx() * MIN_TEXT_EMS).toInt() }
    return remember(reserved, titleWidths, minText) { TrailingPlacement(reserved, titleWidths, minText) }
}

/** [text]'s widths in [style], at the current font size. */
@Composable
private fun titleWidths(text: String, style: TextStyle): TitleWidths {
    val measurer = rememberTextMeasurer()
    return remember(text, style, measurer) {
        fun width(part: String) = measurer.measure(part, style, maxLines = 1, softWrap = false).size.width
        TitleWidths(line = width(text), longestWord = text.split(' ', '\n').filter { it.isNotEmpty() }.maxOfOrNull(::width) ?: 0)
    }
}

/** A setting's current value at the end of its row, such as "1 GB" or a count. */
@Composable
internal fun AlbaListValue(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Tags every [AlbaChevron], so tests can check a grouped list draws none. */
internal const val ALBA_CHEVRON_TAG = "alba-chevron"

/** The trailing "opens another page" affordance of a browsing row. Settings rows in an [AlbaListGroup] have none. */
@Composable
internal fun AlbaChevron(modifier: Modifier = Modifier) {
    Icon(AlbaIcons.ChevronRight, null, modifier.testTag(ALBA_CHEVRON_TAG), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * An explanatory row with an accent icon: onboarding and About use these to describe features. It is Material's plain
 * segmented list item with the title in titleMedium and the icon at the top, beside the first line.
 */
@Composable
internal fun AlbaFeatureRow(icon: ImageVector, title: String, body: String, modifier: Modifier = Modifier) {
    val grouped = LocalInAlbaListGroup.current
    SegmentedListItem(
        shapes = if (grouped) AlbaListDefaults.segmentShapes() else AlbaListDefaults.plainShapes(RectangleShape),
        modifier = modifier.fillMaxWidth(),
        leadingContent = {
            Icon(icon, null, Modifier.padding(top = AlbaSpacing.xxs).size(AlbaIconSize.standard), tint = MaterialTheme.colorScheme.primary)
        },
        supportingContent = { Text(body, Modifier.padding(top = AlbaSpacing.xs)) },
        verticalAlignment = Alignment.Top,
        colors = AlbaListDefaults.colors(containerColor = if (grouped) albaGroupColor() else Color.Transparent),
        contentPadding = PaddingValues(AlbaListDefaults.Padding),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
    }
}

/** A labelled value, such as a connection detail or a photo's camera. */
@Composable
internal fun AlbaFact(label: String, value: String, modifier: Modifier = Modifier,
    labelColor: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xs)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = labelColor)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@AlbaPreviews
@Composable
private fun AlbaListRowPreview() = AlbaPreviewSurface {
    AlbaCard {
        AlbaListRow("Videos", onClick = {}, subtitle = "128 items", leading = { Icon(AlbaIcons.Info, null) },
            trailing = { AlbaChevron() })
        AlbaDivider(Modifier.padding(start = 68.dp))
        AlbaListRow("Favorites", onClick = {}, leading = { Icon(AlbaIcons.Info, null) }, trailing = { AlbaChevron() })
    }
    AlbaCard {
        AlbaListRow("Selected option", onClick = {}, selected = true, leading = { Icon(AlbaIcons.Info, null) })
    }
}

@AlbaPreviews
@Composable
private fun AlbaFeatureRowPreview() = AlbaPreviewSurface {
    AlbaListGroup(title = "Features") {
        AlbaFeatureRow(AlbaIcons.Info, "Your whole library", "Browse every photo and album without downloading originals.")
        AlbaFeatureRow(AlbaIcons.Info, "Offline copies", "Keep the originals you choose on this phone.")
    }
    AlbaFact("Network", "Unmetered internet")
}
