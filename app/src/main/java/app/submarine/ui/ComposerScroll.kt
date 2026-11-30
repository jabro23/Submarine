package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.dp

/** Apply the viewport delta in the same measure pass as the composer resize. */
internal fun Modifier.followComposer(list: LazyListState): Modifier = layout { measurable, constraints ->
    Snapshot.withoutReadObservation {
        val previous = list.layoutInfo
        val delta = previous.viewportSize.height - constraints.maxHeight
        if (delta != 0 && previous.viewportSize.height > 0 && !list.isScrollInProgress) {
            val last = previous.visibleItemsInfo.lastOrNull()
            val visibleEnd = previous.viewportEndOffset - previous.afterContentPadding
            if (last != null && last.index == previous.totalItemsCount - 1 &&
                last.offset + last.size - visibleEnd <= 72.dp.roundToPx()) {
                list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + delta)
            }
        }
    }
    val child = measurable.measure(constraints)
    layout(child.width, child.height) { child.placeRelative(0, 0) }
}

/** Keep the tail anchored while a newly appended bubble expands over several layout passes. */
internal suspend fun LazyListState.followGrowingTail(index:Int,following:()->Boolean) {
    val start=withFrameNanos { it }
    do {
        if(!following() || isScrollInProgress) return
        if(canScrollForward) requestScrollToItem(index)
        val now=withFrameNanos { it }
    } while(now-start<350_000_000L)
}

/** Follow normal IME animation frames directly. Some keyboards report their entire height in one update. */
@Composable internal fun composerImeHeight(): Dp {
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val navigation = WindowInsets.navigationBars
    fun height() = with(density) { (ime.getBottom(this) - navigation.getBottom(this)).coerceAtLeast(0).toDp() }
    val animated = remember(density, ime, navigation) { Animatable(height(), Dp.VectorConverter) }
    LaunchedEffect(animated) {
        var previous = animated.value
        snapshotFlow { height() }.collectLatest { next ->
            val distance = kotlin.math.abs((next - previous).value)
            previous = next
            if (distance > 120f) animated.animateTo(next, tween(220))
            else animated.snapTo(next)
        }
    }
    return animated.value
}