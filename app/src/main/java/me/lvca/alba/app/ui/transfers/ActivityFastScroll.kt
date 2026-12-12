package me.lvca.alba.app.ui.transfers

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import me.lvca.alba.app.R
import kotlin.math.roundToInt

@Composable
internal fun ActivityFastScroll(state: LazyListState, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val requests = remember(state) { Channel<Int>(Channel.CONFLATED) }
    DisposableEffect(requests) { onDispose { requests.close() } }
    LaunchedEffect(state, requests) {
        for (index in requests) state.scrollToItem(index)
    }

    val layout = state.layoutInfo
    val visibleItems = layout.visibleItemsInfo.size.coerceAtLeast(1)
    val maxFirstIndex = (layout.totalItemsCount - visibleItems).coerceAtLeast(1)
    val first = layout.visibleItemsInfo.firstOrNull()
    val scrollFraction = ((state.firstVisibleItemIndex +
        (first?.size?.takeIf { it > 0 }?.let { state.firstVisibleItemScrollOffset.toFloat() / it } ?: 0f)) /
        maxFirstIndex.toFloat()).coerceIn(0f, 1f)
    val currentMaxFirstIndex by rememberUpdatedState(maxFirstIndex)
    val currentScrollFraction by rememberUpdatedState(scrollFraction)
    var dragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableFloatStateOf(0f) }
    var trackHeight by remember { mutableIntStateOf(0) }
    val thumbSize = with(LocalDensity.current) { 48.dp.roundToPx() }
    val travel = (trackHeight - thumbSize).coerceAtLeast(1)
    val thumbFraction = if (dragging) dragFraction else scrollFraction
    val thumbOffset = (thumbFraction * travel).roundToInt()
    val label = stringResource(R.string.activity_fast_scroll)

    if (layout.totalItemsCount > visibleItems) {
        Box(
            modifier.fillMaxHeight().width(48.dp).padding(vertical = 12.dp)
                .onSizeChanged { trackHeight = it.height }
                .semantics {
                    contentDescription = label
                    progressBarRangeInfo = androidx.compose.ui.semantics.ProgressBarRangeInfo(
                        thumbFraction, 0f..1f,
                    )
                    setProgress { fraction ->
                        scope.launch {
                            state.scrollToItem((fraction.coerceIn(0f, 1f) * currentMaxFirstIndex).roundToInt())
                        }
                        true
                    }
                }
                .testTag("activity-fast-scroll")
                .pointerInput(state, travel) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        down.consume()
                        scope.launch { state.stopScroll() }
                        dragFraction = currentScrollFraction
                        dragging = true
                        try {
                            verticalDrag(down.id) { change ->
                                dragFraction = (dragFraction + change.positionChange().y / travel).coerceIn(0f, 1f)
                                requests.trySend((dragFraction * currentMaxFirstIndex).roundToInt())
                                change.consume()
                            }
                        } finally {
                            dragging = false
                        }
                    }
                },
        ) {
            Box(
                Modifier.align(Alignment.TopEnd).offset { IntOffset(0, thumbOffset) }
                    .size(width = 16.dp, height = 48.dp)
                    .testTag("activity-fast-scroll-thumb"),
            ) {
                Surface(
                    modifier = Modifier.align(Alignment.Center).size(width = 4.dp, height = 40.dp),
                    shape = RoundedCornerShape(2.dp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .7f),
                ) {}
            }
        }
    }
}
