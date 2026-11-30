package app.submarine.ui

import androidx.compose.animation.core.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DoneAll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.submarine.core.*

/** Only animate messages appended while this conversation is on screen. */
@Composable internal fun <T> rememberAppendedTail(chat:String,rows:List<T>,key:(T)->String):Pair<Set<String>,Long> {
    val tail=rows.lastOrNull()?.let(key)
    val previous=remember(chat) { arrayOf(tail) }
    val batch=remember(chat,tail) {
        val index=rows.indexOfLast { key(it)==previous[0] }
        val ids=if(index>=0) rows.subList(index+1,rows.size).map(key).toSet() else emptySet()
        ids to android.os.SystemClock.uptimeMillis()
    }
    SideEffect { previous[0]=tail }
    return batch
}

@Composable internal fun Modifier.expandJoinedRow(id:String,seam:Boolean,batch:Pair<Set<String>,Long>):Modifier {
    val animate=remember(id) { seam && id in batch.first && android.os.SystemClock.uptimeMillis()-batch.second<600 }
    if(!animate) return this
    val reveal=remember(id) { Animatable(0f) }
    LaunchedEffect(id) { reveal.animateTo(1f,tween(220)) }
    return this.clipToBounds().layout { child,constraints ->
        val row=child.measure(constraints)
        layout(row.width,(row.height*reveal.value).roundToInt()) { row.placeRelative(0,0) }
    }
}

@Composable fun DeliveryMark(label:String, mode:String) {
    val read = label == "прочитано"
    val pending = label == "в очереди"
    val uploaded = label == "на Диске"
    val green = Color(0xff269b53)
    if(mode == "Расширенный" || label == "локально") {
        Text(label,maxLines=1,softWrap=false,style=MaterialTheme.typography.labelSmall)
    } else if(mode == "Пузырьки") {
        val opacity = if(pending || uploaded) rememberInfiniteTransition(label="delivery").animateFloat(
            initialValue=0.35f,targetValue=1f,animationSpec=infiniteRepeatable(tween(1000),RepeatMode.Reverse),label="opacity") else remember { mutableFloatStateOf(1f) }
        Box(Modifier.size(9.dp).semantics { contentDescription=label }.alpha(opacity.value).background(if(read) green else if(pending) Color.Gray else Color(0xffd69c22),CircleShape))
    } else {
        val size = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp().coerceAtMost(16.dp) }
        val color=if(read) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        if(pending || uploaded) Canvas(Modifier.size(size).semantics { contentDescription=label }) {
            val side = this.size.minDimension * (if (pending) 0.90f else 0.94f)
            val x=(this.size.width-side)/2
            val y=(this.size.height-side)/2
            if(pending) {
                val stroke=side*0.13f
                drawCircle(color,radius=side*0.425f,center=Offset(x+side/2,y+side/2),style=androidx.compose.ui.graphics.drawscope.Stroke(stroke))
                val center=Offset(x+side/2,y+side/2)
                drawLine(color,Offset(center.x,y+side*0.26f),center,stroke*0.82f,StrokeCap.Round)
                drawLine(color,center,Offset(x+side*0.67f,y+side*0.59f),stroke*0.82f,StrokeCap.Round)
            } else {
            val path=Path().apply {
                moveTo(x+side*0.10f,y+side*0.52f)
                lineTo(x+side*0.38f,y+side*0.77f)
                lineTo(x+side*0.90f,y+side*0.23f)
            }
            drawPath(path,color,style=androidx.compose.ui.graphics.drawscope.Stroke(width=side*0.14f,cap=StrokeCap.Round,join=StrokeJoin.Round))
            }
        } else Icon(
            imageVector = Icons.Outlined.DoneAll,
            contentDescription = label,
            modifier = Modifier.size(size),
            tint = color
        )
    }
}

@Composable internal fun MessageMenuDialog(title:String,preview:String,close:()->Unit,content:@Composable ColumnScope.()->Unit) {
    androidx.compose.ui.window.Dialog(onDismissRequest=close,properties=androidx.compose.ui.window.DialogProperties(dismissOnClickOutside=true)) {
        Surface(shape=androidx.compose.foundation.shape.RoundedCornerShape(28.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
            Column(Modifier.widthIn(max=320.dp).verticalScroll(rememberScrollState()).padding(12.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text(title,Modifier.weight(1f).padding(start=4.dp),style=MaterialTheme.typography.titleMedium)
                    IconButton(onClick=close) {Icon(Icons.Outlined.Close,"Закрыть",Modifier.size(20.dp))}
                }
                if(preview.isNotBlank()) Row(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
                    Spacer(Modifier.size(3.dp,24.dp).background(MaterialTheme.colorScheme.primary,CircleShape))
                    Text(preview,Modifier.padding(start=8.dp),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                content()

            }
        }
    }
}

@Composable internal fun QuickCommand(label:String,icon:androidx.compose.ui.graphics.vector.ImageVector,danger:Boolean=false,action:()->Unit) {
    Surface(onClick=action,shape=androidx.compose.foundation.shape.RoundedCornerShape(15.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().heightIn(min=46.dp).padding(horizontal=14.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            Icon(icon,null,Modifier.size(21.dp),tint=if(danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            Text(label,style=MaterialTheme.typography.labelLarge,color=if(danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
    }
}

@Composable fun ReactionPicker(selected:String?=null,pick:(String)->Unit) {
    Surface(shape=androidx.compose.foundation.shape.RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainerHighest) {
        LazyRow(Modifier.fillMaxWidth(),contentPadding=PaddingValues(4.dp),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
            items(reactionChoices,key={it}) { emoji ->
                Surface(onClick={pick(emoji)},shape=CircleShape,color=if(emoji in selected.reactionSet()) MaterialTheme.colorScheme.primaryContainer else Color.Transparent) {
                    Box(Modifier.sizeIn(minWidth=40.dp,minHeight=44.dp),contentAlignment=Alignment.Center) { Text(emoji,style=MaterialTheme.typography.titleLarge) }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class,ExperimentalLayoutApi::class)
@Composable fun ReactionList(actors:Map<String,String>,name:(String)->String,photo:(String)->String={""},onTap:(String)->Unit) {
    var inspect by remember { mutableStateOf<String?>(null) }
    val byEmoji=remember(actors) {
        val grouped=linkedMapOf<String,MutableList<String>>()
        actors.forEach { (actor,choices) -> choices.reactionSet().forEach { grouped.getOrPut(it){mutableListOf()}.add(actor) } }
        grouped
    }
    val scroll=rememberScrollState()
    val fadeEnd=animateFloatAsState(if(scroll.canScrollForward) 1f else 0f,tween(160),label="reactionFade")
    val fadeStart=animateFloatAsState(if(scroll.canScrollBackward) 1f else 0f,tween(160),label="reactionStartFade")
    if(byEmoji.isNotEmpty()) Row(Modifier.animateContentSize(tween(180)).graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val edge=minOf(14.dp.toPx(),size.width/3)
        if(edge>0 && fadeEnd.value>0) drawRect(Brush.horizontalGradient(listOf(Color.Black,Color.Black.copy(alpha=1f-fadeEnd.value)),size.width-edge,size.width),blendMode=BlendMode.DstIn)
        if(edge>0 && fadeStart.value>0) drawRect(Brush.horizontalGradient(listOf(Color.Black.copy(alpha=1f-fadeStart.value),Color.Black),0f,edge),blendMode=BlendMode.DstIn)
    }.horizontalScroll(scroll),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
        byEmoji.forEach { (emoji,people) -> key(emoji) {
            val reveal=remember { Animatable(0f) }
            LaunchedEffect(Unit) { reveal.animateTo(1f,tween(160)) }
            Surface(shape=CircleShape,color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.animateContentSize().graphicsLayer { alpha=reveal.value }) {
                Text(if(people.size==1) emoji else "$emoji ${people.size}",Modifier.combinedClickable(onClick={onTap(emoji)},onLongClick={inspect=emoji}).padding(horizontal=4.dp),maxLines=1,style=MaterialTheme.typography.labelSmall.copy(fontSize=MaterialTheme.typography.labelSmall.fontSize*0.92f))
            }
        } }
    }
    inspect?.let { emoji ->
        val people=byEmoji[emoji].orEmpty().sortedBy(name)
        AlertDialog(onDismissRequest={inspect=null},shape=androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
            title={ Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Surface(shape=CircleShape,color=MaterialTheme.colorScheme.primaryContainer) {
                    Box(Modifier.size(48.dp),contentAlignment=Alignment.Center){ Text(emoji,style=MaterialTheme.typography.headlineSmall) }
                }
                Column { Text("Кто отреагировал",style=MaterialTheme.typography.titleMedium)
                    Text("Участники · "+people.size,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant) }
            } },text={
                androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max=340.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    items(people.size,key={people[it]}) { index ->
                        val actor=people[index]
                        val label=name(actor).ifBlank {"Участник"}
                        Surface(shape=androidx.compose.foundation.shape.RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Row(Modifier.fillMaxWidth().padding(10.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                                app.submarine.Avatar(label,photo=photo(actor),size=36.dp)
                                Text(label,style=MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            },confirmButton={FilledTonalButton(onClick={inspect=null}) {Text("Закрыть")}})
    }
}

@Composable internal fun ChatHeaderName(name:String,modifier:Modifier=Modifier,color:Color=LocalContentColor.current) {
    var clipped by remember(name) { mutableStateOf(false) }
    val rtl=androidx.compose.ui.platform.LocalLayoutDirection.current==androidx.compose.ui.unit.LayoutDirection.Rtl
    val fade=if(!clipped) Modifier else Modifier.graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithCache {
        val length=minOf(24.dp.toPx(),size.width*.45f)
        val mask=if(rtl) Brush.horizontalGradient(listOf(Color.Transparent,Color.Black),0f,length)
            else Brush.horizontalGradient(listOf(Color.Black,Color.Transparent),size.width-length,size.width)
        onDrawWithContent { drawContent(); if(length>0f) drawRect(mask,blendMode=BlendMode.DstIn) }
    }
    Text(name.replace('\n',' ').replace('\r',' '),Modifier.fillMaxWidth().then(fade).then(modifier),color=color,style=MaterialTheme.typography.titleMedium,
        maxLines=1,softWrap=false,overflow=androidx.compose.ui.text.style.TextOverflow.Clip,onTextLayout={clipped=it.didOverflowWidth})
}

@Composable fun ContactSubtitle(text: String) = key(text) {
    val scroll = rememberScrollState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val pixelsPerSecond = with(LocalDensity.current) { 36.dp.toPx() }
    val overflow = scroll.maxValue
    LaunchedEffect(scroll, overflow, pixelsPerSecond, lifecycle) {
        // Before the first measure ScrollState uses Int.MAX_VALUE as its unknown range.
        if (overflow <= 0 || overflow == Int.MAX_VALUE) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            scroll.scrollTo(0)
            while (true) {
                delay(1000)
                val duration = (1000f * overflow / pixelsPerSecond).toInt().coerceAtLeast(250)
                scroll.animateScrollTo(overflow, tween(duration, easing = LinearEasing))
                delay(650)
                scroll.animateScrollTo(0, tween(320, easing = FastOutSlowInEasing))
            }
        }
    }
    val edgeFade = if (overflow in 1 until Int.MAX_VALUE) Modifier
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val edge = minOf(18.dp.toPx(), size.width / 3)
            val left = minOf(edge, scroll.value.toFloat())
            val right = minOf(edge, (scroll.maxValue - scroll.value).toFloat())
            if (left > 0) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), 0f, left), blendMode = BlendMode.DstIn)
            if (right > 0) drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), size.width - right, size.width), blendMode = BlendMode.DstIn)
        } else Modifier
    Text(text, edgeFade.horizontalScroll(scroll, enabled = false), maxLines = 1, softWrap = false,
        style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
}
@Composable internal fun messageBubbleShape(style:BubbleStyle,mine:Boolean,width:Int?,above:Int?,below:Int?,outgoingCallBelow:Boolean=false,
    joinAbove:Boolean=false,joinBelow:Boolean=false): androidx.compose.foundation.shape.RoundedCornerShape {
    val grouped=style==BubbleStyle.GROUPED
    val density=androidx.compose.ui.platform.LocalDensity.current
    fun freeCorner(neighbour:Int?)=if(!grouped || neighbour==null || width==null) 18.dp else
        with(density) { (width-neighbour).toDp().coerceIn(6.dp,18.dp) }
    val topFraction by animateFloatAsState(if(joinAbove) 1f else 0f,tween(220),label="Upper seam")
    val bottomFraction by animateFloatAsState(if(joinBelow) 1f else 0f,tween(220),label="Lower seam")
    val topOuter=(if(grouped && above!=null) 6.dp else 18.dp)*(1f-topFraction)
    val bottomOuter=(when {
        style==BubbleStyle.ROUND -> 18.dp
        !grouped -> 0.dp
        outgoingCallBelow -> 18.dp
        else -> 6.dp
    })*(1f-bottomFraction)
    fun inside(neighbour:Int?,fraction:Float):androidx.compose.ui.unit.Dp {
        if(width!=null && neighbour!=null && width!=neighbour) {
            return if(grouped) with(density) { kotlin.math.abs(width-neighbour).toDp().coerceIn(8.dp,18.dp) } else 18.dp
        }
        val rest=freeCorner(neighbour)
        return rest*(1f-fraction)
    }
    val topInner=inside(above,topFraction)
    val bottomInner=inside(below,bottomFraction)
    return androidx.compose.foundation.shape.RoundedCornerShape(
        topStart=if(mine) topInner else topOuter, topEnd=if(mine) topOuter else topInner,
        bottomStart=if(mine) bottomInner else bottomOuter, bottomEnd=if(mine) bottomOuter else bottomInner
    )
}

@Composable internal fun MessageBubbleContent(
    modifier:Modifier,
    spacing:androidx.compose.ui.unit.Dp,
    timestamp:String,
    delivery:String?,
    mode:String,
    reflow:Boolean=false,
    showFooterTime:Boolean=true,
    runWidth:Int=0,
    naturalWidth:((Int)->Unit)?=null,
    saveGif:(()->Unit)?=null,
    reactions:(@Composable ()->Unit)?=null,
    body:@Composable ColumnScope.()->Unit
) {
    val compact=mode=="Галочки" && delivery!=null && delivery!="локально"
    val extended=delivery!=null && mode=="Расширенный" && delivery!="локально"
    val textWidths=if(extended) {
        val measurer=rememberTextMeasurer()
        val style=MaterialTheme.typography.labelSmall
        remember(measurer,style) { listOf("в очереди","на Диске","доставлено","прочитано").associateWith { measurer.measure(it,style,maxLines=1).size.width } }
    } else emptyMap()
    val longestStatus=textWidths.values.maxOrNull() ?: 0
    val alignRight=LocalMessageTextRight.current
    val textSpace=animateIntAsState(textWidths[delivery] ?: 0,tween(250,easing=FastOutSlowInEasing),label="deliveryTextSpace")
    androidx.compose.ui.layout.Layout(modifier=modifier,content={
        Column(verticalArrangement=Arrangement.spacedBy(spacing),content=body)
        Text(timestamp,style=MaterialTheme.typography.labelSmall)
        if(delivery!=null) DeliveryMark(delivery,mode)
        if(saveGif!=null || reactions!=null) Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) { if(saveGif!=null) GifSaveButton(saveGif,compact=reactions!=null); reactions?.invoke() }
    }) { children,constraints ->
        val loose=constraints.copy(minWidth=0,minHeight=0)
        val padding=8.dp.roundToPx()
        val inner=loose.copy(maxWidth=(loose.maxWidth-2*padding).coerceAtLeast(0))
        val target=if(reflow && runWidth>0) (runWidth-2*padding).coerceIn(0,inner.maxWidth) else inner.maxWidth
        val content=children[0].measure(inner.copy(maxWidth=target))
        val time=children[1].measure(inner)
        val gap=if(delivery==null) 0 else (if(compact) 2.dp else 5.dp).roundToPx()
        // The check and gap fit inside the two existing horizontal insets, even at large font scales.
        val maxIcon=minOf(loose.maxWidth,16.dp.roundToPx())
        val markBounds=when {
            compact -> loose.copy(maxWidth=maxIcon)
            extended -> inner.copy(maxWidth=minOf(textSpace.value,(inner.maxWidth-time.width-gap).coerceAtLeast(0)))
            else -> inner
        }
        val mark=if(delivery!=null) children[2].measure(markBounds) else null
        val afterTime=if(extended) markBounds.maxWidth+gap else (mark?.width ?: 0)+gap
        // Only the timestamp follows the animated label. Bubble and reaction widths stay fixed.
        val reservedAfterTime=if(extended) minOf(longestStatus,(inner.maxWidth-time.width-gap).coerceAtLeast(0))+gap else afterTime
        val footerGap=if(saveGif!=null || reactions!=null) 4.dp.roundToPx() else 0
        val action=if(saveGif!=null || reactions!=null) children.last().measure(inner.copy(maxWidth=(inner.maxWidth-time.width-reservedAfterTime-footerGap).coerceAtLeast(0))) else null
        val measured=(2*padding+maxOf(content.width,time.width+reservedAfterTime+(action?.width ?: 0)+footerGap)).coerceIn(constraints.minWidth,constraints.maxWidth)
        if(reflow) {
            val intrinsic=children[0].maxIntrinsicWidth(inner.maxHeight).coerceAtMost(inner.maxWidth)
            naturalWidth?.invoke(maxOf(measured,2*padding+intrinsic).coerceAtMost(constraints.maxWidth))
        } else naturalWidth?.invoke(measured)
        val width=maxOf(measured,runWidth.coerceAtMost(constraints.maxWidth))
        val timeX=width-padding-afterTime-time.width
        val footerHeight=if(showFooterTime) maxOf(time.height,mark?.height ?: 0,action?.height ?: 0) else action?.height ?: 0
        val top=content.height+if(footerHeight>0) spacing.roundToPx() else 0
        layout(width,top+footerHeight) {
            content.placeRelative(if(alignRight) width-padding-content.width else padding,0)
            action?.placeRelative(padding,top+(footerHeight-action.height)/2)
            if(showFooterTime) time.placeRelative(timeX,top+(footerHeight-time.height)/2)
            if(showFooterTime) mark?.placeRelative(width-padding-mark.width,top+(footerHeight-mark.height)/2)
        }
    }
}
