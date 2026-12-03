package me.lvca.alba.app.ui.designsystem

import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.ui.designsystem.theme.AlbaSpacing

/** Shared measures, shapes and colours of [AlbaListGroup]'s segments, on top of Material's [ListItemDefaults]. */
internal object AlbaListDefaults {
    /** The gap between segments, through which the page shows: Material's segmented-list gap. */
    val SegmentGap = ListItemDefaults.SegmentedGap

    /** One padding for every row and segment, on both sides: Material's list item start and end padding. */
    val Padding = AlbaSpacing.lg

    /** The space Material's list item leaves between its leading content and its text. */
    val LeadingGap = 12.dp

    /** The box [AlbaListRow] centres its leading content in by default, so titles align across rows. */
    val LeadingSize = 40.dp

    /** The space Material's list item leaves between its text and its trailing content. */
    val TrailingGap = 16.dp

    /**
     * The inner corners of a segment: Material's segmented list item shape. The group's outer corners come from
     * [MaterialTheme.shapes.large], Material's segmented-list container shape.
     */
    val segmentShape: Shape @Composable get() = ListItemDefaults.shapes().shape

    /**
     * A segment's shapes: Material's, which keep small corners at rest and round fully while pressed or focused. A
     * checked switch row or a selected row keeps the resting shape, as it keeps its colours (see [colors]). The
     * [AlbaListGroup] clips the first and last segments' outer corners, as [ListItemDefaults.segmentedShapes] would,
     * because a group's rows are any composables (some conditional) and none knows its index.
     */
    @Composable
    fun segmentShapes(): ListItemShapes = ListItemDefaults.shapes(selectedShape = segmentShape)

    /** The shapes of a row outside a group: [shape] in every state, so a row inside a card or a dialog stays still. */
    fun plainShapes(shape: Shape): ListItemShapes = ListItemShapes(shape, shape, shape, shape, shape, shape)

    /**
     * The colours of an Alba row, on Material's segmented list item colours. [containerColor] is the group's
     * ([albaGroupColor]) inside an [AlbaListGroup] and transparent elsewhere. The title and leading content take
     * [contentColor], LocalContentColor where the row is drawn, so a caller can recolour a row (the error colour for
     * Leave, the viewer's ink) by providing a different content colour. The supporting text and trailing content keep
     * Material's onSurfaceVariant. A row looks the same when disabled or selected: callers that dim a disabled row do it
     * themselves, and a selected row shows its radio button or check.
     */
    @Composable
    fun colors(containerColor: Color = albaGroupColor(), contentColor: Color = LocalContentColor.current): ListItemColors {
        val stock = ListItemDefaults.segmentedColors()
        return ListItemDefaults.segmentedColors(
            containerColor = containerColor,
            contentColor = contentColor,
            leadingContentColor = contentColor,
            disabledContainerColor = containerColor,
            disabledContentColor = contentColor,
            disabledLeadingContentColor = contentColor,
            disabledTrailingContentColor = stock.trailingContentColor,
            disabledOverlineContentColor = stock.overlineContentColor,
            disabledSupportingContentColor = stock.supportingContentColor,
            selectedContainerColor = containerColor,
            selectedContentColor = contentColor,
            selectedLeadingContentColor = contentColor,
            selectedTrailingContentColor = stock.trailingContentColor,
            selectedOverlineContentColor = stock.overlineContentColor,
            selectedSupportingContentColor = stock.supportingContentColor,
        )
    }
}
