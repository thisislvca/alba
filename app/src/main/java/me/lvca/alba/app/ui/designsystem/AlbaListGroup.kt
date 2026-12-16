package me.lvca.alba.app.ui.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing

/** True inside an [AlbaListGroup], where rows draw themselves as segments. */
internal val LocalInAlbaListGroup = compositionLocalOf { false }

/**
 * Clears [LocalInAlbaListGroup] for [content], so rows in a dialog or menu opened from a group's row sit on the
 * dialog's own surface instead of drawing themselves as the group's segments.
 */
@Composable
internal fun AlbaOutsideListGroup(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalInAlbaListGroup provides false, content = content)
}

/** Draws a row or block as one segment of the [AlbaListGroup] it is in; does nothing outside a group. */
@Composable
internal fun Modifier.albaListSegment(): Modifier =
    if (LocalInAlbaListGroup.current) fillMaxWidth().background(albaGroupColor(), AlbaListDefaults.segmentShape) else this

/**
 * Android 16's grouped list: an optional [title] header in labelLarge and the primary colour, then [content]'s rows,
 * each its own rounded segment on [albaGroupColor], separated by Material's segmented-list gap instead of dividers.
 * The rows are Material's segmented list items. The group rounds its outer corners with the theme's large shape (the
 * corners [androidx.compose.material3.ListItemDefaults.segmentedShapes] gives a list's ends); segments keep Material's
 * small inner corners. There are no chevrons: a row that opens a page looks like any other row. Use [AlbaListRow],
 * [AlbaSwitchRow], [AlbaFeatureRow] and, for anything else, [AlbaListItem].
 */
@Composable
internal fun AlbaListGroup(modifier: Modifier = Modifier, title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth()) {
        title?.let { AlbaListHeader(it) }
        Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large), verticalArrangement = Arrangement.spacedBy(AlbaListDefaults.SegmentGap)) {
            CompositionLocalProvider(LocalInAlbaListGroup provides true) { content() }
        }
    }
}

/**
 * A grouped list's section header, for a group or for a note that sits between the header and its group. It is also
 * the one heading for every other in-page section (Collections' and Search's media types, matching albums, the library's
 * shared albums), so sections read alike everywhere. [inset] aligns it with the rows' text; a header whose caller
 * already pads it to the content's edge passes false.
 */
@Composable
internal fun AlbaListHeader(text: String, modifier: Modifier = Modifier, inset: Boolean = true) {
    val padding = if (inset) AlbaListDefaults.Padding else 0.dp
    Text(text, modifier.fillMaxWidth().padding(start = padding, end = padding, bottom = AlbaSpacing.sm)
        .semantics { heading() }.testTag(ALBA_SECTION_HEADER_TAG), style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary)
}

/** Tags every [AlbaListHeader], so tests can check a section uses the shared heading. */
internal const val ALBA_SECTION_HEADER_TAG = "alba-section-header"

/** A segment of an [AlbaListGroup] holding content that is not a row: a status, a note, a button. */
@Composable
internal fun AlbaListItem(
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(AlbaListDefaults.Padding),
    verticalArrangement: Arrangement.Vertical = Arrangement.spacedBy(AlbaSpacing.sm),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.albaListSegment().padding(contentPadding), verticalArrangement = verticalArrangement, content = content)
}

/**
 * A setting that is on or off: Material's toggleable segmented list item with the stock switch at its end. The whole
 * row toggles and reads as one switch; the switch itself is not a second target. [modifier] goes on the toggleable row,
 * so a test tag there finds the switch's state. [icon] leads the row, in the primary colour, so a list of settings
 * scans by glyph. Inside an [AlbaListGroup] it draws itself as a segment.
 */
@Composable
internal fun AlbaSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val grouped = LocalInAlbaListGroup.current
    // Material's toggleable item reads as a checkbox; the outer semantics make it the switch it shows.
    SegmentedListItem(
        checked = checked,
        onCheckedChange = onCheckedChange,
        shapes = if (grouped) AlbaListDefaults.segmentShapes() else AlbaListDefaults.plainShapes(RectangleShape),
        modifier = Modifier.fillMaxWidth().semantics { role = Role.Switch }.then(modifier),
        enabled = enabled,
        colors = AlbaListDefaults.colors(containerColor = if (grouped) albaGroupColor() else Color.Transparent),
        // The glyph sits in the same 40dp box as an [AlbaListRow]'s leading icon, so titles line up across both kinds.
        leadingContent = icon?.let {
            {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                    Icon(it, null, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        },
        supportingContent = subtitle?.let { { Text(it) } },
        trailingContent = { Switch(checked, onCheckedChange = null, enabled = enabled) },
    ) {
        Text(title)
    }
}
