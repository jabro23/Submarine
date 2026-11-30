package app.submarine.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import androidx.compose.ui.composed
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer

private data class ScrollPosition(val before: Boolean,val after: Boolean,val start: Float,val extent: Float,val moving: Boolean)

fun Modifier.scrollDecoration(state: ScrollState): Modifier = scrollDecoration {
    val total = (state.maxValue.toLong() + state.viewportSize).coerceAtLeast(1).toFloat()
    ScrollPosition(state.canScrollBackward,state.canScrollForward,state.value/total,state.viewportSize/total,state.isScrollInProgress)
}

fun Modifier.scrollDecoration(state: LazyListState,transparentEdges: Boolean = false): Modifier = scrollDecoration(transparentEdges) {
    val layout = state.layoutInfo
    val first = layout.visibleItemsInfo.firstOrNull()
    val last = layout.visibleItemsInfo.lastOrNull()
    val count = layout.totalItemsCount.coerceAtLeast(1).toFloat()
    val start = first?.let { it.index + ((layout.viewportStartOffset-it.offset).toFloat()/it.size.coerceAtLeast(1)).coerceIn(0f,1f) } ?: 0f
    val end = last?.let { it.index + ((layout.viewportEndOffset-it.offset).toFloat()/it.size.coerceAtLeast(1)).coerceIn(0f,1f) } ?: count
    ScrollPosition(state.canScrollBackward,state.canScrollForward,start/count,((end-start)/count).coerceIn(0f,1f),state.isScrollInProgress)
}

fun Modifier.scrollDecoration(state: LazyGridState): Modifier = scrollDecoration {
    val layout = state.layoutInfo
    val first = layout.visibleItemsInfo.firstOrNull()
    val last = layout.visibleItemsInfo.lastOrNull()
    val count = layout.totalItemsCount.coerceAtLeast(1).toFloat()
    ScrollPosition(state.canScrollBackward,state.canScrollForward,(first?.index ?: 0)/count,((last?.index ?: 0)-(first?.index ?: 0)+1)/count,state.isScrollInProgress)
}

private fun Modifier.scrollDecoration(transparentEdges: Boolean = false,position: ()->ScrollPosition): Modifier = composed {
    val moving by remember { derivedStateOf { position().moving } }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(moving) {
        if(moving) visible = true else { delay(1000); visible = false }
    }
    val alpha by animateFloatAsState(if(visible) 0.85f else 0f,tween(if(visible) 100 else 350),label = "scrollIndicator")
    val surface = androidx.compose.material3.MaterialTheme.colorScheme.background
    val indicator = androidx.compose.material3.MaterialTheme.colorScheme.primary
    val layer = if(transparentEdges) Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen } else Modifier
    then(layer).drawWithCache {
    val fade = minOf(22.dp.toPx(),size.height/4)
    val edge=if(transparentEdges) Color.Black else surface
    val clear=edge.copy(alpha=0f)
    val top=Brush.verticalGradient(listOf(edge,clear),0f,fade)
    val bottom=Brush.verticalGradient(listOf(clear,edge),size.height-fade,size.height)
    val blend=if(transparentEdges) BlendMode.DstOut else BlendMode.SrcOver
    onDrawWithContent {
    drawContent()
    val p=position()
    if(fade>0 && p.before) drawRect(top,size=Size(size.width,fade),blendMode=blend)
    if(fade>0 && p.after) drawRect(bottom,topLeft=Offset(0f,size.height-fade),size=Size(size.width,fade),blendMode=blend)
    if(alpha > 0f && (p.before || p.after) && size.height > 0) {
        val inset = 8.dp.toPx()
        val track = (size.height-inset*2).coerceAtLeast(1f)
        val thumb = (track*p.extent).coerceIn(minOf(28.dp.toPx(),track),track)
        val progress = if(!p.before) 0f else if(!p.after) 1f else (p.start/(1-p.extent).coerceAtLeast(0.001f)).coerceIn(0f,1f)
        drawRoundRect(indicator.copy(alpha = alpha),Offset(size.width-5.dp.toPx(),inset+(track-thumb)*progress),Size(3.dp.toPx(),thumb),CornerRadius(3.dp.toPx()))
    }
    }
}

}
