package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import app.submarine.FloatingControlVisibility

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

/** Keep the tail anchored through media and reaction layout changes without starting a scroll gesture. */
internal suspend fun LazyListState.followGrowingTail(index:Int,following:()->Boolean) {
    snapshotFlow {
        layoutInfo.takeIf { following() && !isScrollInProgress && canScrollForward }
    }.collect { layout ->
        if(layout!=null && following() && !isScrollInProgress && canScrollForward) requestScrollToItem(index)
    }
}

private val latestButtonShadowSpace=8.dp

/** Keep the shadow inside the transient animation layer without changing the button's anchor. */
private fun Modifier.roomForLatestButtonShadow():Modifier = layout { measurable,constraints ->
    val inset=latestButtonShadowSpace.roundToPx()
    val extra=inset*2
    val child=measurable.measure(constraints.offset(horizontal=extra,vertical=extra))
    layout((child.width-extra).coerceAtLeast(0),(child.height-extra).coerceAtLeast(0)) {
        child.placeRelative(-inset,-inset)
    }
}

@Composable internal fun LatestMessagesButton(visible:Boolean,pending:Int,compact:Boolean,modifier:Modifier,jump:()->Unit) {
    val obstacles=LocalPlayerObstacles.current
    val expanded by androidx.compose.animation.core.animateFloatAsState(
        if(compact) 0f else 1f,tween(220),label="Latest messages button width")
    val layoutDirection=LocalLayoutDirection.current
    val padding=ButtonDefaults.ContentPadding
    val left=padding.calculateStartPadding(layoutDirection)
    val right=padding.calculateEndPadding(layoutDirection)
    val text=if(pending>0) "К новым · $pending" else ""
    val style=MaterialTheme.typography.labelLarge
    val measurer=rememberTextMeasurer()
    val textWidth=if(text.isEmpty()) 0.dp else with(LocalDensity.current) {
        remember(measurer,style,text) { measurer.measure(text,style,softWrap=false,maxLines=1).size.width }.toDp()+1.dp
    }
    val regularWidth=left+right+24.dp+if(pending>0) textWidth+6.dp else 0.dp
    val endInset=lerp(10.dp,right,expanded)
    val startInset=lerp(0.dp,left,expanded)
    val label=if(pending>0) "К новым сообщениям · $pending" else "К последним сообщениям"
    FloatingControlVisibility(visible,modifier.roomForLatestButtonShadow()) {
        DisposableEffect(obstacles) { onDispose { obstacles?.scrollBounds=null } }
        Box(Modifier.padding(latestButtonShadowSpace)) {
        FilledTonalButton(onClick=jump,contentPadding=PaddingValues(0.dp),
            modifier=Modifier.height(48.dp).width(lerp(44.dp,regularWidth,expanded)).cardBackdrop(24.dp)
                .onGloballyPositioned { obstacles?.scrollBounds=it.boundsInWindow() },
            colors=ButtonDefaults.filledTonalButtonColors(containerColor=frostedTint(MaterialTheme.colorScheme.floatingSurface),
                contentColor=MaterialTheme.colorScheme.onSurface),
            elevation=ButtonDefaults.buttonElevation(defaultElevation=6.dp)) {
            BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
                if(pending>0 && expanded>0f) {
                    val available=(maxWidth-startInset-endInset-30.dp).coerceAtLeast(0.dp)
                    Text(text,Modifier.align(Alignment.CenterStart).padding(start=startInset).width(available)
                        .clearAndSetSemantics {}.graphicsLayer { alpha=expanded },
                        style=style,maxLines=1,softWrap=false,overflow=TextOverflow.Clip)
                }
                Box(Modifier.align(Alignment.CenterEnd).padding(end=endInset),contentAlignment=Alignment.Center) {
                    if(pending>0 && expanded<1f) {
                        BadgedBox(badge={
                            Badge(Modifier.clearAndSetSemantics {}.graphicsLayer { alpha=1f-expanded }) { Text(pending.toString()) }
                        }) { Icon(Icons.Outlined.ArrowDownward,label,Modifier.size(24.dp)) }
                    } else Icon(Icons.Outlined.ArrowDownward,label,Modifier.size(24.dp))
                }
            }
        }
        }
    }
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
