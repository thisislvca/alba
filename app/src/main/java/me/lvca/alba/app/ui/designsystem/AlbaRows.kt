package me.lvca.alba.app.ui.designsystem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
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
    leadingSize: Dp? = 40.dp,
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
    val supportingContent: (@Composable () -> Unit)? = if (subtitle == null && supporting == null) null else {
        {
            Column(verticalArrangement = Arrangement.spacedBy(AlbaSpacing.xxs)) {
                subtitle?.let { Text(it, subtitleModifier) }
                supporting?.invoke()
            }
        }
    }
    val headline: @Composable () -> Unit = { Text(title) }
    when {
        onClick == null -> SegmentedListItem(shapes, rowModifier, enabled, leadingContent, trailing, null, supportingContent,
            colors = colors, contentPadding = contentPadding, content = headline)
        selected != null -> SegmentedListItem(selected, onClick, shapes, rowModifier, enabled, leadingContent, trailing, null,
            supportingContent, colors = colors, contentPadding = contentPadding, content = headline)
        else -> SegmentedListItem(onClick, shapes, rowModifier.semantics { role = Role.Button }, enabled, leadingContent, trailing,
            null, supportingContent, colors = colors, contentPadding = contentPadding, content = headline)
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
