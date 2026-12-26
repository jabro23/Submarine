package app.submarine.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.*
import androidx.compose.ui.composed
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.platform.LocalDensity
import kotlinx.coroutines.delay
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.first

internal class ScrolledBackdrop(val layer:GraphicsLayer) {
    var origin by mutableStateOf(Offset.Unspecified)
}
internal val LocalScrolledBackdrop=staticCompositionLocalOf<ScrolledBackdrop?> { null }

@Composable internal fun rememberScrolledBackdrop(enabled:Boolean=LocalCardBackdrop.current!=null):ScrolledBackdrop? {
    if(!enabled) return null
    val layer=rememberGraphicsLayer()
    return remember(layer) { ScrolledBackdrop(layer) }
}

internal val ScrolledBackdrop?.overlap get()=if(this==null) 0.dp else 52.dp

@Composable internal fun conversationPanelOverlap(transparent:Boolean):Dp =
    when {
        !transparent -> 0.dp
        LocalBlurRadius.current>0f && LocalGlassStyle.current!=app.submarine.core.GlassStyle.CLASSIC -> 52.dp
        else -> 26.dp
    }

internal fun composerHistoryOverlap(overlap:Dp):Dp = if(overlap>0.dp) overlap+12.dp else 0.dp

internal class ConversationHeaderEdge {
    var bottom by mutableFloatStateOf(Float.NaN)
    var height by mutableFloatStateOf(0f)
}

internal fun Modifier.measureConversationHeader(edge:ConversationHeaderEdge):Modifier =
    onGloballyPositioned {
        edge.height=it.size.height.toFloat()
        edge.bottom=it.localToScreen(Offset(0f,edge.height)).y
    }

@Composable internal fun conversationHeaderOverlap(overlap:Dp,floating:Boolean,edge:ConversationHeaderEdge):Dp =
    if(floating && overlap>=52.dp) with(LocalDensity.current) { maxOf(overlap,edge.height.toDp()+8.dp) } else overlap

@Composable internal fun Modifier.messageHeaderShade(edge:ConversationHeaderEdge?,shape:Shape):Modifier {
    if(edge==null) return this
    var top by remember { mutableFloatStateOf(Float.NaN) }
    return onGloballyPositioned { top=it.localToScreen(Offset.Zero).y }.drawWithCache {
        val feather=9.dp.toPx()
        val shade=Brush.verticalGradient(listOf(Color.Black,Color.Transparent),startY=0f,endY=feather)
        val outline=Path().apply { addOutline(shape.createOutline(size,layoutDirection,this@drawWithCache)) }
        onDrawWithContent {
            drawContent()
            val crossing=edge.bottom-top
            if(crossing>0f && crossing<size.height) {
                val opacity=(minOf(crossing,size.height-crossing)/feather).coerceIn(0f,1f)*.10f
                clipPath(outline) {
                    translate(top=crossing) {
                        drawRect(shade,size=Size(size.width,minOf(feather,size.height-crossing)),alpha=opacity)
                    }
                }
            }
        }
    }
}

/** Give each edge room behind its panel while preserving the visible viewport height. */
internal fun Modifier.underlapScrollPanels(backdrop:ScrolledBackdrop?,bottom:Boolean=true):Modifier =
    underlapScrollPanels(backdrop.overlap,bottom)

internal fun Modifier.underlapScrollPanels(overlap:Dp,bottom:Boolean=true,topOverlap:Dp=overlap,
    bottomOverlap:Dp=if(bottom) overlap else 0.dp):Modifier {
    if(topOverlap==0.dp && bottomOverlap==0.dp) return this
    return layout { measurable,constraints ->
        val topInset=topOverlap.roundToPx()
        val extendedHeight=constraints.maxHeight+topInset+bottomOverlap.roundToPx()
        val child=measurable.measure(constraints.copy(minHeight=extendedHeight,maxHeight=extendedHeight))
        layout(child.width,constraints.maxHeight) { child.placeRelative(0,-topInset) }
    }
}

internal fun Modifier.captureScrolledBackdrop(backdrop:ScrolledBackdrop?,header:ConversationHeaderEdge?=null,
    cardBounds:()->Rect?={ null }):Modifier {
    if(backdrop==null) return this
    return onGloballyPositioned { backdrop.origin=it.localToScreen(Offset.Zero) }.drawWithCache {
        val radius=CornerRadius(18.dp.toPx())
        val noticeOutline=Path()
        onDrawWithContent {
            backdrop.layer.record { this@onDrawWithContent.drawContent() }
            val origin=backdrop.origin
            val top=if(origin.isSpecified && header?.bottom?.isFinite()==true)
                (header.bottom-origin.y).coerceIn(0f,size.height) else 0f
            val covered=if(origin.isSpecified) cardBounds()?.translate(-origin) else null
            if(top==0f && (covered==null || covered.isEmpty)) drawLayer(backdrop.layer)
            else clipRect(top=top) {
                if(covered!=null && !covered.isEmpty) {
                    noticeOutline.reset()
                    noticeOutline.addRoundRect(RoundRect(covered,radius))
                    clipPath(noticeOutline,ClipOp.Difference) { drawLayer(backdrop.layer) }
                } else drawLayer(backdrop.layer)
            }
        }
    }
}

@Composable internal fun Modifier.drawScrolledBackdrop(backdrop:ScrolledBackdrop?,shape:Shape=RectangleShape,
    minimumBlur:Dp=0.dp):Modifier {
    if(backdrop==null) return this
    val layer=rememberGraphicsLayer()
    val strength=LocalBlurRadius.current.coerceAtMost(7f)
    val style=LocalGlassStyle.current
    var origin by remember(backdrop) { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned { origin=it.localToScreen(Offset.Zero) }.drawWithCache {
        val pass=panelBackdropPass(size,density,strength.dp.toPx(),style,minimumBlur.toPx())
        layer.renderEffect=pass.effect
        val bleed=pass.bleed.toFloat()
        val outline=Path().apply { addOutline(shape.createOutline(size,layoutDirection,this@drawWithCache)) }
        onDrawWithContent {
            val source=backdrop.origin
            val panel=origin
            if(source.isSpecified && panel.isSpecified && size.width>0f && size.height>0f) {
                layer.record(this,layoutDirection,pass.viewport) {
                    translate(source.x-panel.x+bleed,source.y-panel.y+bleed) { drawLayer(backdrop.layer) }
                }
                clipPath(outline) { translate(-bleed,-bleed) { drawLayer(layer) } }
            }
            drawContent()
        }
    }
}

@Composable internal fun rememberChatShortcutScroll(chatKey:String):ScrollState = key(chatKey) {
    val context=LocalContext.current
    val positions=remember(context) { context.getSharedPreferences("chat-shortcut-scroll",0) }
    val saved=remember { positions.getInt(chatKey,0).coerceAtLeast(0) }
    val scroll=rememberScrollState(saved)
    var demoEnded by remember { mutableStateOf(false) }
    LaunchedEffect(scroll,demoEnded) {
        if(demoEnded) return@LaunchedEffect
        snapshotFlow { scroll.maxValue }.first { it in 1 until Int.MAX_VALUE }
        try {
            scroll.animateScrollTo(0,tween(220))
            delay(100)
            scroll.animateScrollTo(scroll.maxValue,tween(420))
            delay(100)
            scroll.animateScrollTo(saved.coerceAtMost(scroll.maxValue),tween(300))
        } finally {
            demoEnded=true
        }
    }
    LaunchedEffect(scroll,demoEnded) {
        if(!demoEnded) {
            scroll.interactionSource.interactions.first { it is DragInteraction.Start }
            demoEnded=true
        }
    }
    LaunchedEffect(scroll, demoEnded) {
        if(demoEnded) snapshotFlow {
            scroll.value.takeUnless { scroll.isScrollInProgress || scroll.maxValue==0 }
        }.collect { offset ->
            if(offset!=null) positions.edit().putInt(chatKey,offset).apply()
        }
    }
    scroll
}

internal fun Modifier.horizontalEdgeFade(scroll:ScrollableState):Modifier = scrollEdgeFade(scroll,vertical=false)

internal fun Modifier.verticalEdgeFade(scroll:ScrollableState):Modifier = scrollEdgeFade(scroll,vertical=true)

private fun Modifier.scrollEdgeFade(scroll:ScrollableState,vertical:Boolean):Modifier = composed {
    val start by animateFloatAsState(if(scroll.canScrollBackward) 1f else 0f,tween(160),label="shortcutStart")
    val end by animateFloatAsState(if(scroll.canScrollForward) 1f else 0f,tween(160),label="shortcutEnd")
    graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithCache {
        val length=if(vertical) size.height else size.width
        val edge=minOf(12.dp.toPx(),length/2)
        val rtl=!vertical && layoutDirection==androidx.compose.ui.unit.LayoutDirection.Rtl
        fun gradient(atStart:Boolean):Brush {
            val colors=if(atStart) listOf(Color.Black,Color.Transparent) else listOf(Color.Transparent,Color.Black)
            val from=if(atStart) 0f else length-edge
            val to=if(atStart) edge else length
            return if(vertical) Brush.verticalGradient(colors,from,to) else Brush.horizontalGradient(colors,from,to)
        }
        val leading=gradient(true)
        val trailing=gradient(false)
        onDrawWithContent {
            val first=if(rtl) end else start
            val last=if(rtl) start else end
            drawContent()
            if(edge>0 && first>0) drawRect(leading,alpha=first,blendMode=BlendMode.DstOut)
            if(edge>0 && last>0) drawRect(trailing,alpha=last,blendMode=BlendMode.DstOut)
        }
    }
}

private data class ScrollPosition(val before: Boolean,val after: Boolean,val start: Float,val extent: Float,val moving: Boolean,
    val firstItemOffset:Int?=null,val remainingPixels:Int?=null)

fun Modifier.scrollDecoration(state: ScrollState,fadeEdges:Boolean=true,transparentEdges:Boolean=false): Modifier =
    scrollDecoration(fadeEdges=fadeEdges,transparentEdges=transparentEdges) {
    val total = (state.maxValue.toLong() + state.viewportSize).coerceAtLeast(1).toFloat()
    ScrollPosition(state.canScrollBackward,state.canScrollForward,state.value/total,state.viewportSize/total,state.isScrollInProgress)
}

internal fun lazyScrollItemCoordinate(index:Int,offset:Int,size:Int,viewportEdge:Int,before:Int,after:Int):Float {
    val start=offset-before
    val length=(size+before+after).coerceAtLeast(1)
    return index+((viewportEdge-start).toFloat()/length).coerceIn(0f,1f)
}

fun Modifier.scrollDecoration(state: LazyListState,transparentEdges: Boolean = false,bottomFade:Dp=22.dp,bottomStrength:Float=1f,
    topFade:Dp=22.dp,topFadePlateau:Float=.44f,bottomFadePlateau:Float=.44f,topFadeRamp:Dp=0.dp,smoothBottom:Boolean=false): Modifier =
    scrollDecoration(transparentEdges,bottomFade,bottomStrength,topFade,topFadePlateau,bottomFadePlateau,topFadeRamp=topFadeRamp,smoothBottom=smoothBottom) {
    val layout = state.layoutInfo
    val first = layout.visibleItemsInfo.firstOrNull()
    val last = layout.visibleItemsInfo.lastOrNull()
    val count = layout.totalItemsCount.coerceAtLeast(1)
    fun coordinate(item:androidx.compose.foundation.lazy.LazyListItemInfo,edge:Int):Float {
        val before=if(item.index==0) layout.beforeContentPadding else 0
        val after=if(item.index==count-1) layout.afterContentPadding else layout.mainAxisItemSpacing
        return lazyScrollItemCoordinate(item.index,item.offset,item.size,edge,before,after)
    }
    val start=first?.let { coordinate(it,layout.viewportStartOffset) } ?: 0f
    val end=last?.let { coordinate(it,layout.viewportEndOffset) } ?: count.toFloat()
    ScrollPosition(state.canScrollBackward,state.canScrollForward,start/count,((end-start)/count).coerceIn(0f,1f),state.isScrollInProgress,
        state.firstVisibleItemScrollOffset.takeIf { state.firstVisibleItemIndex==0 && topFadeRamp>0.dp },
        last?.takeIf { it.index==count-1 }?.let {
            (it.offset+it.size+layout.afterContentPadding-layout.viewportEndOffset).coerceAtLeast(0)
        })
}

fun Modifier.scrollDecoration(state: LazyGridState): Modifier = scrollDecoration {
    val layout = state.layoutInfo
    val first = layout.visibleItemsInfo.firstOrNull()
    val last = layout.visibleItemsInfo.lastOrNull()
    val count = layout.totalItemsCount.coerceAtLeast(1).toFloat()
    ScrollPosition(state.canScrollBackward,state.canScrollForward,(first?.index ?: 0)/count,((last?.index ?: 0)-(first?.index ?: 0)+1)/count,state.isScrollInProgress)
}

private fun Modifier.scrollDecoration(transparentEdges:Boolean=false,bottomFade:Dp=22.dp,bottomStrength:Float=1f,
    topFade:Dp=22.dp,topFadePlateau:Float=.44f,bottomFadePlateau:Float=.44f,fadeEdges:Boolean=true,topFadeRamp:Dp=0.dp,
    smoothBottom:Boolean=false,position:()->ScrollPosition):Modifier = composed {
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
    val fade = minOf(topFade.toPx(),size.height/4)
    val fadeRamp=topFadeRamp.toPx()
    val bottomHeight=minOf(bottomFade.toPx(),size.height/4)
    val edge=if(transparentEdges) Color.Black else surface
    val clear=edge.copy(alpha=0f)
    val coveredEdge=if(transparentEdges) bottomFadePlateau else 0f
    val topCoveredEdge=if(transparentEdges) topFadePlateau else 0f
    val top=Brush.verticalGradient(0f to edge,topCoveredEdge to edge,1f to clear,startY=0f,endY=fade)
    val bottomEdge=edge.copy(alpha=bottomStrength)
    val bottom=Brush.verticalGradient(0f to clear,1f-coveredEdge*bottomStrength to bottomEdge,1f to bottomEdge,startY=size.height-bottomHeight,endY=size.height)
    val blend=if(transparentEdges) BlendMode.DstOut else BlendMode.SrcOver
    onDrawWithContent {
    drawContent()
    val p=position()
    if(fadeEdges && fade>0 && p.before) {
        val strength=if(fadeRamp>0f) p.firstItemOffset?.let { (it/fadeRamp).coerceIn(0f,1f) } ?: 1f else 1f
        drawRect(top,size=Size(size.width,fade),alpha=strength,blendMode=blend)
    }
    val strength=when {
        !p.after -> 0f
        smoothBottom && p.remainingPixels!=null -> {
            val fraction=(p.remainingPixels/96.dp.toPx()).coerceIn(0f,1f)
            fraction*fraction*(3f-2f*fraction)
        }
        else -> 1f
    }
    if(fadeEdges && bottomHeight>0 && strength>0f) {
        drawRect(bottom,topLeft=Offset(0f,size.height-bottomHeight),size=Size(size.width,bottomHeight),
            alpha=strength,blendMode=blend)
    }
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
