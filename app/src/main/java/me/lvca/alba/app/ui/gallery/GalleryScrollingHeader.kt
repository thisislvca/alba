@file:OptIn(ExperimentalLayoutApi::class)

package me.lvca.alba.app.ui.gallery

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import me.lvca.alba.app.ui.designsystem.theme.galleryOverlay
import me.lvca.alba.app.ui.monthLabel
import me.lvca.alba.app.ui.monthNameLabel
import me.lvca.alba.app.ui.viewer.reduceGalleryMotion
import java.time.YearMonth
import kotlin.math.roundToInt

/** Follow the nested scroll directly. Only the remaining header occupies space above the grid. */
@OptIn(ExperimentalMaterial3Api::class)
internal fun Modifier.scrollingGalleryHeader(state: TopAppBarState, enabled: Boolean): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val header = measurable.measure(constraints)
        val limit = -header.height.toFloat()
        if (state.heightOffsetLimit != limit) state.heightOffsetLimit = limit
        val offset = if (enabled) state.heightOffset.roundToInt().coerceIn(-header.height, 0) else 0
        layout(header.width, (header.height + offset).coerceAtLeast(0)) {
            header.placeRelative(0, offset)
        }
    }

/**
 * Photos pass under the system icons once the header scrolls away. Like Google Photos, a strong tint in the header's
 * [color] keeps the icons readable while the photos stay faintly visible, and joins the header when it returns.
 */
@Composable
internal fun GalleryStatusBarScrim(color: () -> Color, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBarsIgnoringVisibility)
        .drawBehind { drawRect(color().copy(alpha = GalleryFeel.STATUS_SCRIM_ALPHA)) }
        .testTag("gallery-status-scrim"))
}

/**
 * Whether [state] is scrolling or [scrubbing] (the fast scroller's thumb is held), or either stopped less than
 * [holdMillis] ago. Like Google Photos, the floating date shows only then: it appears with a drag, fling or scrub and
 * hides about a second after the grid comes to rest. A jump made by code (restoring a position, returning from the
 * viewer) is no scroll here, so it never shows the date by itself.
 */
@Composable
internal fun rememberRecentlyScrolled(state: ScrollableState, holdMillis: Long = GalleryFeel.DATE_PILL_HOLD_MILLIS,
    scrubbing: () -> Boolean = { false }): State<Boolean> {
    val recent = remember(state) { mutableStateOf(false) }
    val scrubbingNow by rememberUpdatedState(scrubbing)
    LaunchedEffect(state, holdMillis) {
        snapshotFlow { state.isScrollInProgress || scrubbingNow() }.collectLatest { scrolling ->
            if (scrolling) recent.value = true
            else if (recent.value) {
                delay(holdMillis)
                recent.value = false
            }
        }
    }
    return recent
}

/**
 * Fades a date header out as it slides under the status bar. The status-bar scrim is only mostly opaque, so photos
 * stay faintly visible under the clock as in Google Photos, but a date's text there would ghost over the clock.
 * Placement updates the fade without recomposing, so it costs nothing while scrolling.
 */
@Composable
internal fun Modifier.fadeUnderStatusBar(): Modifier {
    val statusBar = WindowInsets.statusBarsIgnoringVisibility.getTop(LocalDensity.current)
    if (statusBar == 0) return this
    var top by remember { mutableFloatStateOf(Float.NaN) }
    var height by remember { mutableFloatStateOf(0f) }
    return onPlaced { coordinates ->
        top = coordinates.positionInRoot().y
        height = coordinates.size.height.toFloat()
    }.graphicsLayer { alpha = statusBarFade(top, height, statusBar.toFloat()) }
}

/** How visible a header from [top] to [top] + [height] is with the status bar's bottom edge at [statusBarBottom]. */
internal fun statusBarFade(top: Float, height: Float, statusBarBottom: Float): Float =
    if (top.isNaN() || height <= 0f) 1f else ((top + height - statusBarBottom) / height).coerceIn(0f, 1f)

/**
 * Whether a real month header is on screen within [clearancePx] of the grid's top, given each visible month header's
 * top and bottom in viewport pixels. The floating date would then repeat or cover it.
 */
internal fun monthHeaderNearTop(headers: List<Pair<Int, Int>>, clearancePx: Float): Boolean =
    headers.any { (top, bottom) -> bottom > 0 && top < clearancePx }

/**
 * The date ([monthAtTop]) floats above the photo timeline, independent of the header's visibility, while the grid scrolls and a
 * moment after ([recentlyScrolled], see [rememberRecentlyScrolled]), and never while [switching] tabs.
 */
@Composable
internal fun FloatingGridDate(monthAtTop: YearMonth?, dates: () -> Unit,
    modifier: Modifier = Modifier, recentlyScrolled: () -> Boolean = { true }, switching: () -> Boolean = { false }) {
    // Never over the blank frames of a tab switch: it goes at once rather than fading with the page.
    if (switching()) return
    val reducedMotion = reduceGalleryMotion()
    // Read here, so scrolling starting and stopping recomposes only the date. It then fades out, or snaps with reduced motion.
    val month = monthAtTop.takeIf { recentlyScrolled() }
    val reveal by animateFloatAsState(if (month != null) 1f else 0f,
        animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastEffectsSpec(), label = "scroll-date-reveal")
    var lastMonth by remember { mutableStateOf(month) }
    SideEffect { if (month != null) lastMonth = month }
    val monthDescription = lastMonth?.let { monthLabel(it) }.orEmpty()
    val lift = with(LocalDensity.current) { 6.dp.toPx() }
    BoxWithConstraints(modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)
        .testTag("floating-grid-controls")) {
        val pillWidth = (maxWidth - 112.dp).coerceAtMost(172.dp)
        if (reveal > 0f && lastMonth != null) {
            Surface(onClick = dates, enabled = month != null, shape = CircleShape,
                color = MaterialTheme.colorScheme.galleryOverlay, contentColor = MaterialTheme.colorScheme.onSurface,
                shadowElevation = 2.dp, modifier = Modifier.align(Alignment.TopCenter).width(pillWidth)
                    .graphicsLayer { alpha = reveal; translationY = if (reducedMotion) 0f else -lift * (1f - reveal) }
                    .then(if (month == null) Modifier.clearAndSetSemantics {} else Modifier)
                    .testTag("floating-date-button")) {
                Crossfade(lastMonth, modifier = Modifier.clearAndSetSemantics {
                    contentDescription = monthDescription
                }, animationSpec = if (reducedMotion) snap() else MaterialTheme.motionScheme.fastEffectsSpec(), label = "scroll-month") { date ->
                    if (date != null) Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(monthNameLabel(date), style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(date.year.toString(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1)
                    }
                }
            }
        }
    }
}
