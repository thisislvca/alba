package me.lvca.alba.app.ui.gallery

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import me.lvca.alba.app.R
import me.lvca.alba.app.ui.designsystem.AlbaFloatingDefaults
import me.lvca.alba.app.ui.designsystem.AlbaIcons
import me.lvca.alba.app.ui.designsystem.theme.AlbaTheme
import me.lvca.alba.app.ui.designsystem.theme.floating
import me.lvca.alba.app.ui.viewer.reduceGalleryMotion

internal enum class GalleryTab(val title: Int) { LIBRARY(R.string.gallery_photos), COLLECTIONS(R.string.collections), SEARCH(R.string.search) }

/**
 * One glyph per destination, shared by the floating capsule and the navigation rail: outlined, and filled while it is
 * the [selected] destination.
 */
@Composable
internal fun GalleryTab.icon(selected: Boolean = false): Painter = rememberVectorPainter(when (this) {
    GalleryTab.LIBRARY -> if (selected) AlbaIcons.PhotoLibraryFilled else AlbaIcons.PhotoLibrary
    GalleryTab.COLLECTIONS -> if (selected) AlbaIcons.PhotoAlbumFilled else AlbaIcons.PhotoAlbum
    GalleryTab.SEARCH -> AlbaIcons.Search
})

/**
 * The phone's bottom navigation: Material's [HorizontalFloatingToolbar] in Alba's neutral floating colours, with a
 * toggle button per destination (its icon, plus its name while selected) and Search as the toolbar's floating action
 * button. It steps aside while the keyboard is open, as Photos' bottom navigation does.
 */
@Composable
internal fun FloatingGalleryNavigation(tab: GalleryTab, navigate: (GalleryTab) -> Unit, modifier: Modifier = Modifier) {
    val floating = AlbaTheme.floating
    val reducedMotion = reduceGalleryMotion()
    val motion = MaterialTheme.motionScheme
    val reveal = if (reducedMotion) EnterTransition.None else fadeIn(motion.defaultEffectsSpec()) +
        slideInVertically(motion.defaultSpatialSpec()) { it / 2 }
    val hide = if (reducedMotion) ExitTransition.None else fadeOut(motion.fastEffectsSpec())
    val searchSelected = tab == GalleryTab.SEARCH
    Box(modifier.fillMaxWidth().padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
        AnimatedVisibility(!keyboardOpen(), enter = reveal, exit = hide) {
            HorizontalFloatingToolbar(expanded = true,
                floatingActionButton = {
                    // Photos' search glyph keeps the strong ink whether or not Search is the destination.
                    FloatingToolbarDefaults.StandardFloatingActionButton(onClick = { navigate(GalleryTab.SEARCH) },
                        modifier = Modifier.semantics {
                            role = Role.Tab
                            selected = searchSelected
                            // The toolbar never collapses, so its collapse action has nothing to do.
                            customActions = emptyList()
                        }.testTag("tab-SEARCH"),
                        shape = CircleShape, containerColor = if (searchSelected) floating.active else floating.container,
                        contentColor = floating.onActive) {
                        Icon(GalleryTab.SEARCH.icon(), stringResource(R.string.search))
                    }
                },
                // Like a surface, the bar takes the touches that land between its buttons rather than passing them on.
                modifier = Modifier.semantics { isTraversalGroup = true }.pointerInput(Unit) {}.testTag("gallery-destination-capsule"),
                colors = FloatingToolbarDefaults.standardFloatingToolbarColors(toolbarContainerColor = floating.container,
                    toolbarContentColor = floating.content),
                contentPadding = PaddingValues(horizontal = AlbaFloatingDefaults.ToolbarPadding),
                expandedShadowElevation = AlbaFloatingDefaults.ToolbarShadow,
                collapsedShadowElevation = AlbaFloatingDefaults.ToolbarShadow) {
                // No ripple or state layer: the checked container answers the tap, and a second highlight left under the
                // finger would read as another selection.
                CompositionLocalProvider(LocalRippleConfiguration provides null) {
                    Row(Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(AlbaFloatingDefaults.ToolbarItemSpacing),
                        verticalAlignment = Alignment.CenterVertically) {
                        GalleryDestination(GalleryTab.LIBRARY, tab == GalleryTab.LIBRARY, navigate)
                        GalleryDestination(GalleryTab.COLLECTIONS, tab == GalleryTab.COLLECTIONS, navigate)
                    }
                }
            }
        }
    }
}

/** A destination's toggle button: its icon and name, on a stadium in the neutral active colour while [selected]. */
@Composable
private fun GalleryDestination(destination: GalleryTab, selected: Boolean, navigate: (GalleryTab) -> Unit) {
    val floating = AlbaTheme.floating
    val title = stringResource(destination.title)
    ToggleButton(checked = selected, onCheckedChange = { navigate(destination) },
        // A tab rather than a switch: it is selected, never "on", and tapping the selected one keeps it.
        modifier = Modifier.testTag("tab-${destination.name}").clearAndSetSemantics {
            role = Role.Tab
            this.selected = selected
            contentDescription = title
            onClick { navigate(destination); true }
        },
        shapes = ToggleButtonShapes(shape = CircleShape, pressedShape = ToggleButtonDefaults.pressedShape, checkedShape = CircleShape),
        colors = ToggleButtonDefaults.colors(containerColor = Color.Transparent, contentColor = floating.content,
            checkedContainerColor = floating.active, checkedContentColor = floating.onActive),
        contentPadding = PaddingValues(start = 12.dp, end = 16.dp)) {
        Icon(destination.icon(selected), null, Modifier.size(ToggleButtonDefaults.IconSize))
        Spacer(Modifier.width(ToggleButtonDefaults.IconSpacing))
        // Past 1.5x the names stop growing, so both still fit beside Search on a 360dp phone at the largest text sizes.
        val style = LocalTextStyle.current
        val capped = with(LocalDensity.current) {
            style.copy(fontSize = minOf(style.fontSize.toDp(), MaxLabelSize).toSp(), lineHeight = minOf(style.lineHeight.toDp(), MaxLabelLine).toSp())
        }
        Text(title, maxLines = 1, style = capped)
    }
}

/** A label large's 14sp size and 20sp line at 1.5x, in dp so the text size setting cannot grow them further. */
private val MaxLabelSize = 21.dp
private val MaxLabelLine = 30.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun keyboardOpen(): Boolean = WindowInsets.isImeVisible
