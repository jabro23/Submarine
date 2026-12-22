package app.submarine.ui

import androidx.compose.material.icons.outlined.Language

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.imageResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.core.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.ui.geometry.Offset
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Edit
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
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import app.submarine.core.*

/** Animate late insertions inside the current window too, but never a history prepend. */
internal fun addedHistoryKeys(before:List<String>,after:List<String>):Set<String> {
    if(after.size<=before.size || before.isEmpty()) return emptySet()
    val anchor=after.indexOf(before.first())
    if(anchor<0) return emptySet()
    val old=before.toHashSet()
    return after.subList(anchor+1,after.size).filterTo(hashSetOf()) { it !in old }
}

@Composable internal fun <T> rememberAppendedTail(chat:String,rows:List<T>,key:(T)->String):Pair<Set<String>,Long> {
    val keys=remember(rows) { rows.map(key) }
    val previous=remember(chat) { arrayOf(keys) }
    val batch=remember(chat,keys) {
        val added=if(previous[0].isEmpty()) keys.toSet() else addedHistoryKeys(previous[0],keys)
        added to android.os.SystemClock.uptimeMillis()
    }
    SideEffect { previous[0]=keys }
    return batch
}

@Composable internal fun Modifier.expandNewRow(id:String,batch:Pair<Set<String>,Long>):Modifier {
    val animate=remember(id) { id in batch.first && android.os.SystemClock.uptimeMillis()-batch.second<600 }
    if(!animate) return this
    val reveal=remember(id) { Animatable(0f) }
    val edgeFade=remember(id) { Animatable(1f) }
    LaunchedEffect(id) {
        launch { reveal.animateTo(1f,tween(220)) }
        launch {
            delay(120)
            edgeFade.animateTo(0f,tween(220,easing=FastOutSlowInEasing))
        }
    }
    return revealMessageRow(progress={ reveal.value },edgeFade={ edgeFade.value })
}

/** Reveal the row height while feathering its moving lower edge into the history. */
internal fun Modifier.revealMessageRow(progress:()->Float,edgeFade:()->Float):Modifier =
    graphicsLayer {
        val fraction=progress().coerceIn(0f,1f)
        clip=true
        alpha=(fraction/.25f).coerceAtMost(1f)
        compositingStrategy=if(fraction<1f || edgeFade()>0f) CompositingStrategy.Offscreen else CompositingStrategy.Auto
    }.drawWithCache {
        val edge=minOf(22.dp.toPx(),size.height)
        val mask=if(edge>0f) Brush.verticalGradient(
            listOf(Color.Transparent,Color.Black),startY=size.height-edge,endY=size.height) else null
        onDrawWithContent {
            drawContent()
            val strength=edgeFade().coerceIn(0f,1f)
            if(mask!=null && strength>0f) drawRect(mask,alpha=strength,blendMode=BlendMode.DstOut)
        }
    }.layout { child,constraints ->
        val row=child.measure(constraints)
        val height=(row.height*progress().coerceIn(0f,1f)).roundToInt()
        layout(row.width,height) { row.placeRelative(0,0) }
    }

@Composable fun DeliveryMark(label:String?, mode:String,style:androidx.compose.ui.text.TextStyle=MaterialTheme.typography.labelSmall,
    showTransport:Boolean=true) {
    val read = label == "прочитано"
    val pending = label == "в очереди"
    val direct = label == "через WebRTC"
    val diskSending = label == "отправляется через Диск"
    val uploaded = label == "на Диске"
    val partial = label == "частично"
    val displayed = when(label) {
        "прочитано" -> stringResource(LocalizedStrings.delivery_read)
        "в очереди" -> stringResource(LocalizedStrings.delivery_pending)
        "на Диске" -> stringResource(LocalizedStrings.delivery_uploaded)
        "через WebRTC" -> stringResource(LocalizedStrings.delivery_direct_in_transit)
        "отправляется через Диск" -> stringResource(LocalizedStrings.delivery_disk_in_transit)
        "локально" -> stringResource(LocalizedStrings.delivery_local)
        "доставлено" -> stringResource(LocalizedStrings.delivery_delivered)
        "частично" -> stringResource(LocalizedStrings.delivery_partial)
        else -> label.orEmpty()
    }
    val green = Color(0xff269b53)
    if(mode == "Расширенный" || label == "локально") {
        val labels=listOf(stringResource(LocalizedStrings.delivery_read),stringResource(LocalizedStrings.delivery_pending),
            stringResource(LocalizedStrings.delivery_uploaded),stringResource(LocalizedStrings.delivery_direct_in_transit),
            stringResource(LocalizedStrings.delivery_disk_in_transit),stringResource(LocalizedStrings.delivery_delivered),
            stringResource(LocalizedStrings.delivery_partial))
        val measurer=androidx.compose.ui.text.rememberTextMeasurer()
        val width=with(LocalDensity.current) { labels.maxOf { measurer.measure(it,style,softWrap=false,maxLines=1).size.width }.toDp() }
        Box(if(mode=="Расширенный" && label!="локально") Modifier.widthIn(min=width) else Modifier,contentAlignment=Alignment.CenterEnd) {
            Text(displayed,maxLines=1,softWrap=false,style=style)
        }
    } else if(mode == "Пузырьки") {
        val opacity = if(pending || direct || diskSending) rememberInfiniteTransition(label="delivery").animateFloat(
            initialValue=0.35f,targetValue=1f,animationSpec=infiniteRepeatable(tween(1000),RepeatMode.Reverse),label="opacity") else remember { mutableFloatStateOf(1f) }
        val color=when {
            read -> green
            pending -> Color.Gray
            uploaded || diskSending || partial -> Color(0xffd69c22)
            label == "доставлено" -> if(MaterialTheme.colorScheme.surface.luminance()>.5f) Color(0xff7947d0) else Color(0xffb793f6)
            else -> Color(0xff29b6f6)
        }
        Box(Modifier.size(9.dp).semantics { contentDescription=displayed }.alpha(opacity.value).background(color,CircleShape))
    } else {
        val size = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp().coerceAtMost(16.dp) }
        val color=when {
            read -> green
            diskSending -> Color(0xffd69c22)
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
        if(direct && showTransport) Icon(Icons.Outlined.Language,displayed,Modifier.size(size),tint=Color(0xff29b6f6))
        else if(pending || uploaded || diskSending || direct || partial) Canvas(Modifier.size(size).semantics { contentDescription=displayed }) {
            val clock=pending || diskSending || direct
            val side=this.size.minDimension * if(clock) 0.72f else 0.76f
            val x=(this.size.width-side)/2
            val y=(this.size.height-side)/2
            if(clock) {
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
            contentDescription = displayed,
            modifier = Modifier.size(size),
            tint = color
        )
    }
}

private val LocalMenuAction=staticCompositionLocalOf<((()->Unit)->Unit)?> { null }

@Composable internal fun MessageMenuDialog(title:String,preview:String,close:()->Unit,
    historyBackdrop:ScrolledBackdrop?,content:@Composable ColumnScope.()->Unit) {
    MediaDialogWithAction(close,blurBehind=false) { _,dismiss ->
        val shape=androidx.compose.foundation.shape.RoundedCornerShape(28.dp)
        val surface=MaterialTheme.colorScheme.surfaceContainer
        val contrast=if(surface.luminance()<.5f) Color.Black else Color.White
        val tint=if(LocalCardBackdrop.current!=null) lerp(surface,contrast,.18f).copy(alpha=.80f) else surface
        Surface(modifier=Modifier.popupBackdrop(shape,historyBackdrop,minimumBlur=10.dp),
            shape=shape,color=tint) {
            Column(Modifier.widthIn(max=320.dp).verticalScroll(rememberScrollState()).padding(12.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text(title,Modifier.weight(1f).padding(start=4.dp),style=MaterialTheme.typography.titleMedium)
                    IconButton(onClick={dismiss(null)}) {Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close),Modifier.size(20.dp))}
                }
                if(preview.isNotBlank()) Row(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
                    Spacer(Modifier.size(3.dp,24.dp).background(MaterialTheme.colorScheme.primary,CircleShape))
                    Text(preview,Modifier.padding(start=8.dp),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                CompositionLocalProvider(LocalMenuAction provides { action -> dismiss(action) }) { content() }

            }
        }
    }
}

@Composable internal fun QuickCommand(label:String,icon:androidx.compose.ui.graphics.vector.ImageVector,danger:Boolean=false,action:()->Unit) {
    val runAction=LocalMenuAction.current
    val backdrop=if(runAction==null) Modifier.cardBackdrop(15.dp) else Modifier
    Surface(onClick={if(runAction==null) action() else runAction(action)},modifier=backdrop,shape=androidx.compose.foundation.shape.RoundedCornerShape(15.dp),color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Row(Modifier.fillMaxWidth().heightIn(min=46.dp).padding(horizontal=14.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            Icon(icon,null,Modifier.size(21.dp),tint=if(danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            Text(label,style=MaterialTheme.typography.labelLarge,color=if(danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        }
    }
}

internal val LocalLargeReactions=staticCompositionLocalOf { true }

@Composable fun ReactionPicker(selected:String?=null,pick:(String)->Unit) {
    val emojiStyle=if(LocalLargeReactions.current) MaterialTheme.typography.titleLarge else MaterialTheme.typography.titleMedium
    val runAction=LocalMenuAction.current
    val scroll=rememberLazyListState()
    val shape=androidx.compose.foundation.shape.RoundedCornerShape(20.dp)
    Surface(modifier=Modifier.clip(shape),shape=shape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHighest)) {
        LazyRow(Modifier.fillMaxWidth().horizontalEdgeFade(scroll),state=scroll,contentPadding=PaddingValues(horizontal=10.dp,vertical=4.dp),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
            items(reactionChoices,key={it}) { emoji ->
                Surface(onClick={if(runAction==null) pick(emoji) else runAction { pick(emoji) }},shape=CircleShape,color=if(emoji in selected.reactionSet()) MaterialTheme.colorScheme.primaryContainer else Color.Transparent) {
                    Box(Modifier.sizeIn(minWidth=40.dp,minHeight=44.dp),contentAlignment=Alignment.Center) { Text(emoji,style=emojiStyle) }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class,ExperimentalLayoutApi::class)
@Composable fun ReactionList(actors:Map<String,String>,name:(String)->String,photo:(String)->String={""},visible:Boolean=true,onTap:(String)->Unit) {
    val labelStyle=MaterialTheme.typography.labelMedium
    val emojiStyle=if(LocalLargeReactions.current) labelStyle.copy(fontSize=labelStyle.fontSize*1.25f) else labelStyle
    var inspect by remember { mutableStateOf<String?>(null) }
    val byEmoji=remember(actors) {
        val grouped=linkedMapOf<String,MutableList<String>>()
        actors.forEach { (actor,choices) -> choices.reactionSet().forEach { grouped.getOrPut(it){mutableListOf()}.add(actor) } }
        grouped
    }
    val scroll=rememberScrollState()
    val overflows=scroll.maxValue in 1 until Int.MAX_VALUE
    LaunchedEffect(visible,overflows) {
        if(visible && overflows) {
            delay(180)
            val start=scroll.value
            scroll.animateScrollTo(scroll.maxValue,tween(320))
            delay(230)
            scroll.animateScrollTo(start,tween(300))
        }
    }
    val fadeEnd=animateFloatAsState(if(scroll.canScrollForward) 1f else 0f,tween(160),label="reactionFade")
    val fadeStart=animateFloatAsState(if(scroll.canScrollBackward) 1f else 0f,tween(160),label="reactionStartFade")
    if(byEmoji.isNotEmpty()) Row(Modifier.graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val edge=minOf(14.dp.toPx(),size.width/3)
        if(edge>0 && fadeEnd.value>0) drawRect(Brush.horizontalGradient(listOf(Color.Black,Color.Black.copy(alpha=1f-fadeEnd.value)),size.width-edge,size.width),blendMode=BlendMode.DstIn)
        if(edge>0 && fadeStart.value>0) drawRect(Brush.horizontalGradient(listOf(Color.Black.copy(alpha=1f-fadeStart.value),Color.Black),0f,edge),blendMode=BlendMode.DstIn)
    }.horizontalScroll(scroll),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
        byEmoji.forEach { (emoji,people) -> key(emoji) {
            val reveal=remember { Animatable(0f) }
            LaunchedEffect(Unit) { reveal.animateTo(1f,tween(160)) }
            Surface(shape=CircleShape,color=MaterialTheme.colorScheme.surfaceVariant,modifier=Modifier.animateContentSize().graphicsLayer { alpha=reveal.value }) {
                Text(if(people.size==1) emoji else "$emoji ${people.size}",Modifier.combinedClickable(onClick={onTap(emoji)},onLongClick={inspect=emoji}).padding(horizontal=5.dp,vertical=1.dp),maxLines=1,style=emojiStyle)
            }
        } }
    }
    inspect?.let { emoji ->
        val people=byEmoji[emoji].orEmpty().sortedBy(name)
        FrostedAlertDialog(onDismissRequest={inspect=null},shape=androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
            title={ Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                Surface(shape=CircleShape,color=MaterialTheme.colorScheme.primaryContainer) {
                    Box(Modifier.size(48.dp),contentAlignment=Alignment.Center){ Text(emoji,style=MaterialTheme.typography.headlineSmall) }
                }
                Column { Text(stringResource(LocalizedStrings.ui_who_reacted),style=MaterialTheme.typography.titleMedium)
                    Text(stringResource(LocalizedStrings.ui_participants)+people.size,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant) }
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
            },confirmButton={FilledTonalButton(onClick={inspect=null}) {Text(stringResource(LocalizedStrings.ui_close))}})
    }
}

@Composable private fun headerTrailingFade(clipped:Boolean):Modifier {
    if(!clipped) return Modifier
    val rtl=androidx.compose.ui.platform.LocalLayoutDirection.current==androidx.compose.ui.unit.LayoutDirection.Rtl
    return Modifier.graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithCache {
        val length=minOf(24.dp.toPx(),size.width*.45f)
        val mask=if(rtl) Brush.horizontalGradient(listOf(Color.Transparent,Color.Black),0f,length)
            else Brush.horizontalGradient(listOf(Color.Black,Color.Transparent),size.width-length,size.width)
        onDrawWithContent { drawContent(); if(length>0f) drawRect(mask,blendMode=BlendMode.DstIn) }
    }
}

@Composable internal fun ChatHeaderName(name:String,modifier:Modifier=Modifier,color:Color=LocalContentColor.current,
    alert:ConversationAlert?=null,compact:Boolean=false) {
    var clipped by remember(name) { mutableStateOf(false) }
    val fade=headerTrailingFade(clipped)
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
        Text(name.replace('\n',' ').replace('\r',' '),Modifier.weight(1f,fill=false).then(fade).then(modifier),
            color=color,style=MaterialTheme.typography.titleMedium.withHeaderLineHeight(compact),maxLines=1,softWrap=false,
            overflow=androidx.compose.ui.text.style.TextOverflow.Clip,onTextLayout={clipped=it.didOverflowWidth})
        ConversationAlertIcon(alert,Modifier.padding(start=5.dp))
    }
}

@Composable fun ContactSubtitle(text:String,style:androidx.compose.ui.text.TextStyle=MaterialTheme.typography.labelSmall,
    color:Color=MaterialTheme.colorScheme.primary,compact:Boolean=false,fadeOverflow:Boolean=false) {
    if(fadeOverflow) {
        var clipped by remember(text) { mutableStateOf(false) }
        Text(text,headerTrailingFade(clipped),maxLines=1,softWrap=false,
            overflow=androidx.compose.ui.text.style.TextOverflow.Clip,onTextLayout={clipped=it.didOverflowWidth},
            style=style.withHeaderLineHeight(compact),color=color)
    } else ScrollingContactSubtitle(text,style,color,compact)
}

@Composable private fun ScrollingContactSubtitle(text:String,style:androidx.compose.ui.text.TextStyle,color:Color,
    compact:Boolean) = key(text) {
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
    Text(text, Modifier.horizontalEdgeFade(scroll).horizontalScroll(scroll, enabled = false), maxLines = 1, softWrap = false,
        style=style.withHeaderLineHeight(compact),color=color)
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

@Composable private fun CircleMetadata(content:@Composable RowScope.()->Unit) {
    Surface(shape=CircleShape,color=MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal=7.dp,vertical=3.dp),verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(3.dp),content=content)
    }
}

internal enum class MessageTransportMarker { DIRECT, YANDEX, YGGDRASIL }

internal fun MessageRoute.marker():MessageTransportMarker? = when(this) {
    MessageRoute.LAN,MessageRoute.WEBRTC -> MessageTransportMarker.DIRECT
    MessageRoute.YGGDRASIL -> MessageTransportMarker.YGGDRASIL
    MessageRoute.DISK -> MessageTransportMarker.YANDEX
    MessageRoute.WEBRTC_RELAY -> null
}

internal fun outgoingTransportMarker(route:MessageRoute?,uploaded:Boolean,directlySent:Boolean,yggSent:Boolean=false):MessageTransportMarker? =
    if(route!=null) route.marker() else if(uploaded) MessageTransportMarker.YANDEX else if(yggSent) MessageTransportMarker.YGGDRASIL
    else if(directlySent) MessageTransportMarker.DIRECT else null

@Composable internal fun MessageTransportIcon(marker:MessageTransportMarker) {
    when(marker) {
        MessageTransportMarker.DIRECT -> Icon(Icons.Outlined.Language,stringResource(LocalizedStrings.direct_transfer),
            Modifier.size(12.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
        MessageTransportMarker.YGGDRASIL -> YggdrasilRouteIcon(12.dp)
        MessageTransportMarker.YANDEX -> {
            val label=stringResource(LocalizedStrings.through_yandex_disk)
            val letterSize=with(LocalDensity.current) { 9.dp.toSp() }
            Box(Modifier.size(12.dp).background(Color(0xffd93626),CircleShape)
                .clearAndSetSemantics { contentDescription=label },contentAlignment=Alignment.Center) {
                Text("Я",color=Color.White,fontSize=letterSize,lineHeight=letterSize,
                    fontWeight=androidx.compose.ui.text.font.FontWeight.Bold,maxLines=1,softWrap=false)
            }
        }
    }
}

@Composable internal fun YggdrasilRouteIcon(iconSize:androidx.compose.ui.unit.Dp) {
    val label=stringResource(LocalizedStrings.through_yggdrasil)
    val tree=ImageBitmap.imageResource(app.submarine.R.drawable.ic_yggdrasil_delivery)
    Canvas(Modifier.size(iconSize).clearAndSetSemantics { contentDescription=label }) {
        // The supplied artwork has transparent padding around the tree.
        drawImage(tree,srcOffset=IntOffset(416,414),srcSize=IntSize(416,416),
            dstSize=IntSize(size.width.roundToInt(),size.height.roundToInt()),filterQuality=FilterQuality.Medium)
    }
}

@Composable internal fun AnimatedTransportMarker(marker:MessageTransportMarker?,reserve:Boolean=false) {
    var last by remember { mutableStateOf(marker) }
    SideEffect { if(marker!=null) last=marker }
    Box(if(reserve) Modifier.size(12.dp) else Modifier,contentAlignment=Alignment.Center) {
        AnimatedVisibility(marker!=null,enter=fadeIn(tween(160)),exit=fadeOut(tween(140))) {
            val visible=marker ?: last ?: return@AnimatedVisibility
            Crossfade(visible,animationSpec=tween(160),label="Message transport") { MessageTransportIcon(it) }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class,ExperimentalAnimatableApi::class)
@Composable internal fun MessageBubbleContent(
    modifier:Modifier,
    spacing:androidx.compose.ui.unit.Dp,
    timestamp:String?,
    delivery:String?,
    mode:String,
    mine:Boolean=delivery!=null,
    edited:Boolean=false,
    reactionsBelowMedia:Boolean=false,
    showFooterTime:Boolean=true,
    runWidth:Int=0,
    naturalWidth:((Int)->Unit)?=null,
    saveGif:(()->Unit)?=null,
    floatingMetadata:Boolean=false,
    animateHeight:Boolean=true,
    transport:MessageTransportMarker?=null,
    showTransport:Boolean=true,
    reactions:(@Composable ()->Unit)?=null,
    body:@Composable ColumnScope.()->Unit
) {
    val reserveTransport=showTransport && mine && delivery!="локально"
    val extended=mode=="Расширенный" && mine
    if(floatingMetadata) {
        // Keep the padding inside the animated clip so the focused porthole can grow into it.
        Column(Modifier.animateContentSize(tween(225)).then(modifier).padding(horizontal=4.dp),
            verticalArrangement=Arrangement.spacedBy(4.dp)) {
            Column(verticalArrangement=Arrangement.spacedBy(spacing),content=body)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp),verticalArrangement=Arrangement.spacedBy(4.dp),
                modifier=Modifier.align(if(mine) Alignment.End else Alignment.Start)) {
                if(edited) CircleMetadata {
                    Icon(Icons.Outlined.Edit,stringResource(LocalizedStrings.ui_edited),Modifier.size(12.dp))
                }
                if(timestamp!=null || delivery!=null || extended) CircleMetadata {
                    AnimatedTransportMarker(transport,reserveTransport)
                    if(extended) {
                        DeliveryMark(delivery,mode,showTransport=showTransport)
                        if(timestamp!=null) Text("·",style=MaterialTheme.typography.labelSmall)
                    }
                    if(timestamp!=null) Text(timestamp,style=MaterialTheme.typography.labelSmall)
                    if(delivery!=null && mode!="Расширенный") DeliveryMark(delivery,mode,showTransport=showTransport)
                }
            }
            if(reactions!=null) Box(Modifier.padding(top=6.dp,bottom=3.dp)) { reactions() }
        }
        return
    }
    val style=MaterialTheme.typography.labelSmall
    val scope=rememberCoroutineScope()
    val bubbleHeight=remember { DeferredTargetAnimation(Int.VectorConverter) }
    val bubbleWidth=remember { DeferredTargetAnimation(Int.VectorConverter) }
    val footerY=remember { DeferredTargetAnimation(Int.VectorConverter) }
    val editY=remember { DeferredTargetAnimation(Int.VectorConverter) }
    val actionsY=remember { DeferredTargetAnimation(Int.VectorConverter) }
    val hasActions=saveGif!=null || reactions!=null
    // Reserve both width and footer height before a receipt determines the route.
    // In a joined run, receiving the route must not move any existing bubble.
    val showTime=showFooterTime || edited || reserveTransport || transport!=null || hasActions
    val footerFraction by animateFloatAsState(if(showTime) 1f else 0f,tween(220),label="messageFooter")
    val alignRight=LocalMessageTextRight.current
    androidx.compose.ui.layout.Layout(modifier=modifier.clipToBounds(),content={
        Column(verticalArrangement=Arrangement.spacedBy(spacing),content=body)
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
            if(extended) {
                DeliveryMark(delivery,mode,style,showTransport)
                if(timestamp!=null) Text("·",style=style)
            }
            if(timestamp!=null) Text(timestamp,style=style,maxLines=1,softWrap=false)
            if(!extended && delivery!=null) Box(Modifier.widthIn(min=16.dp),contentAlignment=Alignment.CenterEnd) { DeliveryMark(delivery,mode,style,showTransport) }
        }
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
            AnimatedTransportMarker(transport,reserveTransport)
            if(edited) {
                Icon(Icons.Outlined.Edit,stringResource(LocalizedStrings.ui_edited),Modifier.size(12.dp))
            }
        }
        if(saveGif!=null || reactions!=null) Row(verticalAlignment=Alignment.CenterVertically) {
            if(saveGif!=null) GifSaveButton(saveGif,compact=reactions!=null)
            reactions?.invoke()
        }
    }) { children,constraints ->
        val padding=8.dp.roundToPx()
        val inner=constraints.copy(minWidth=0,minHeight=0,maxWidth=(constraints.maxWidth-padding*2).coerceAtLeast(0))
        // A joined run can widen the painted bubble, but cannot change the measured text.
        val content=children[0].measure(inner)
        val clock=children[1].measure(inner)
        val edit=children[2].measure(inner).takeIf { it.width>0 }
        val gap=4.dp.roundToPx()
        val inline=!reactionsBelowMedia && !mine && edit==null && content.width>=maxOf(144.dp.roundToPx(),clock.width+64.dp.roundToPx())
        val editWidth=edit?.let { it.width+gap } ?: 0
        val stackedEdit=editWidth+clock.width>inner.maxWidth
        val footerWidth=if(stackedEdit) maxOf(editWidth-gap,clock.width) else editWidth+clock.width
        val bodyWidth=maxOf(content.width,footerWidth,(constraints.minWidth-2*padding).coerceAtLeast(0))
        val actionLimit=when {
            reactionsBelowMedia -> bodyWidth
            inline -> (inner.maxWidth-clock.width-gap).coerceAtLeast(0)
            else -> inner.maxWidth
        }
        val action=if(saveGif!=null || reactions!=null) children.last().measure(inner.copy(maxWidth=minOf(inner.maxWidth,actionLimit))) else null
        val reactionRowWidth=action?.let { it.width+if(inline) gap+clock.width else 0 } ?: 0
        val measuredTextWidth=(padding*2+maxOf(content.width,footerWidth)).coerceIn(constraints.minWidth,constraints.maxWidth)
        val measured=maxOf(measuredTextWidth,(padding*2+reactionRowWidth).coerceAtMost(constraints.maxWidth))
        naturalWidth?.invoke(measured)
        val targetWidth=maxOf(measured,runWidth.coerceAtMost(constraints.maxWidth))
        val width=bubbleWidth.updateTarget(targetWidth,scope,tween(200))
            .coerceIn(constraints.minWidth,constraints.maxWidth)
        val top=content.height+if(showTime) spacing.roundToPx() else 0
        val reactionGap=if(inline && reactions!=null) 9.dp.roundToPx() else 0
        val footerTop=top+reactionGap
        val clockTop=footerTop+if(stackedEdit) edit?.height ?: 0 else 0
        val rowHeight=if(showTime) maxOf(clock.height,if(stackedEdit) 0 else edit?.height ?: 0,if(inline) action?.height ?: 0 else 0) else 0
        val bottom=clockTop+rowHeight
        val actionGap=if(!inline && reactions!=null && (!mine || reactionsBelowMedia)) 12.dp.roundToPx() else gap
        val actionBottom=if(reactionsBelowMedia && reactions!=null) 4.dp.roundToPx() else 0
        val height=bottom+if(!inline && action!=null) actionGap+action.height+actionBottom else 0
        fun position(target:Int,animation:DeferredTargetAnimation<Int,androidx.compose.animation.core.AnimationVector1D>) =
            if(animateHeight) animation.updateTarget(target,scope,tween(220)) else target
        val frameHeight=position(height,bubbleHeight).coerceIn(constraints.minHeight,constraints.maxHeight)
        val clockY=position(clockTop+(rowHeight-clock.height).coerceAtLeast(0)/2,footerY)
        val pencilY=position(if(stackedEdit) footerTop else clockTop+(rowHeight-(edit?.height ?: clock.height)).coerceAtLeast(0)/2,editY)
        val actionY=position(if(inline) footerTop+(rowHeight-(action?.height ?: rowHeight))/2 else bottom+actionGap,actionsY)
        layout(width,frameHeight) {
            content.placeRelative(if(alignRight) width-padding-content.width else padding,0)
            if(footerFraction>0f) clock.placeRelativeWithLayer(width-padding-clock.width,clockY) { alpha=footerFraction }
            edit?.placeRelative(padding,pencilY)
            action?.placeRelative(padding,actionY)
        }
    }

}
