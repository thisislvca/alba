package me.lvca.alba.app.ui.designsystem

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FloatingToolbarDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.ui.designsystem.theme.AlbaIconSize
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.designsystem.theme.floating

/**
 * Measures of Alba's floating surfaces: the M3 Expressive floating toolbar and the floating menu, matched to
 * Google Photos 7.94 (its overflow menu is about 227dp wide with 48dp rows and 24dp leading icons).
 */
internal object AlbaFloatingDefaults {
    val ToolbarHeight = 64.dp
    val ToolbarPadding = 8.dp
    val ToolbarItemSpacing = 4.dp
    val ToolbarShadow = 3.dp

    /** Floating surfaces keep this far from the gesture area, like Photos' navigation. */
    val BottomMargin = 16.dp

    val MenuMinWidth = 227.dp
    val MenuMaxWidth = 280.dp
    val MenuItemPadding = 16.dp
    val MenuIconSize = AlbaIconSize.standard
    val MenuGroupPadding = 8.dp
    val MenuShadow = 3.dp

    /** Floating bars rise in on the theme's fast spatial spring and fade on its fast effects spring; reduced motion snaps. */
    @Composable
    fun enter(reducedMotion: Boolean): EnterTransition = if (reducedMotion) EnterTransition.None else
        MaterialTheme.motionScheme.let { slideInVertically(it.fastSpatialSpec()) { height -> height } + fadeIn(it.fastEffectsSpec()) }

    @Composable
    fun exit(reducedMotion: Boolean): ExitTransition = if (reducedMotion) ExitTransition.None else
        MaterialTheme.motionScheme.let { slideOutVertically(it.fastSpatialSpec()) { height -> height } + fadeOut(it.fastEffectsSpec()) }
}

/**
 * Material's [HorizontalFloatingToolbar] in Alba's neutral floating colours: a 64dp stadium with a soft shadow, holding
 * icon buttons [ToolbarItemSpacing][AlbaFloatingDefaults.ToolbarItemSpacing] apart. Content defaults to [contentColor].
 * Like a surface, the bar takes the touches that land between its buttons rather than passing them to the grid below.
 */
@Composable
internal fun AlbaFloatingToolbar(
    modifier: Modifier = Modifier,
    contentColor: Color = AlbaTheme.floating.onToolbar,
    content: @Composable RowScope.() -> Unit,
) {
    HorizontalFloatingToolbar(expanded = true,
        modifier = modifier.semantics { isTraversalGroup = true }.pointerInput(Unit) {},
        colors = FloatingToolbarDefaults.standardFloatingToolbarColors(toolbarContainerColor = AlbaTheme.floating.toolbar,
            toolbarContentColor = contentColor),
        contentPadding = PaddingValues(horizontal = AlbaFloatingDefaults.ToolbarPadding),
        expandedShadowElevation = AlbaFloatingDefaults.ToolbarShadow,
        collapsedShadowElevation = AlbaFloatingDefaults.ToolbarShadow) {
        Row(horizontalArrangement = Arrangement.spacedBy(AlbaFloatingDefaults.ToolbarItemSpacing),
            verticalAlignment = Alignment.CenterVertically, content = content)
    }
}

/**
 * Alba's one floating menu, used for every overflow: Material's [DropdownMenu] in Alba's menu shape and container
 * colour, at least as wide as Photos' menu. It opens from its anchor (the layout it sits in), below it or above when
 * there is no room, dismisses on an outside tap or back, and grows on the theme's fast spatial spring, which the
 * system's animation scale turns off when motion is reduced. Group items with [AlbaMenuDivider].
 */
@Composable
internal fun AlbaMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismissRequest,
        modifier = modifier.widthIn(min = AlbaFloatingDefaults.MenuMinWidth, max = AlbaFloatingDefaults.MenuMaxWidth),
        shape = MaterialTheme.shapes.medium, containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp, shadowElevation = AlbaFloatingDefaults.MenuShadow, content = content)
}

/**
 * One menu row: Material's [DropdownMenuItem] with a 24dp [leadingIcon], the [text] in body large and an optional
 * [trailingIcon]. Disabled rows keep their place in Material's disabled colours.
 */
@Composable
internal fun AlbaMenuItem(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    leadingIcon: (@Composable () -> Unit)? = null,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    DropdownMenuItem(text = { Text(text, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        onClick = onClick, modifier = modifier, enabled = enabled,
        leadingIcon = leadingIcon?.let { icon -> { MenuIcon(icon) } },
        trailingIcon = trailingIcon?.let { icon -> { MenuIcon(icon) } },
        contentPadding = PaddingValues(horizontal = AlbaFloatingDefaults.MenuItemPadding))
}

@Composable
private fun MenuIcon(icon: @Composable () -> Unit) {
    Box(Modifier.size(AlbaFloatingDefaults.MenuIconSize), contentAlignment = Alignment.Center) { icon() }
}

/** Separates groups of related items, as Photos' menus do. */
@Composable
internal fun AlbaMenuDivider() {
    HorizontalDivider(Modifier.padding(vertical = AlbaFloatingDefaults.MenuGroupPadding), color = MaterialTheme.colorScheme.outlineVariant)
}
