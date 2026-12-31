package app.submarine.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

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
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import kotlinx.coroutines.launch
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.material.icons.outlined.CheckCircle
import app.submarine.core.*

/** Animate late insertions inside the current window too, but never a history prepend. */
internal fun addedHistoryKeys(before:List<String>,after:List<String>):Set<String> {
    if(after.size<=before.size || before.isEmpty()) return emptySet()
    val anchor=after.indexOf(before.first())
    if(anchor<0) return emptySet()
    val old=before.toHashSet()
    return after.subList(anchor+1,after.size).filterTo(hashSetOf()) { it !in old }
}

@Composable internal fun <T> rememberAppendedTail(chat:String,rows:List<T>,waiting:List<PendingIncoming>,key:(T)->String):Pair<Set<String>,Long> {
    val keys=remember(rows,waiting) { rows.map(key)+waiting.map { it.id } }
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
        launch { edgeFade.animateTo(0f,tween(340,easing=FastOutSlowInEasing)) }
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
    showTransport:Boolean=true,wrapLabel:Boolean=false) {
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
            Text(displayed,maxLines=if(wrapLabel) Int.MAX_VALUE else 1,softWrap=wrapLabel,style=style)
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

internal class MessageZoom {
    val layers=mutableMapOf<String,androidx.compose.ui.graphics.layer.GraphicsLayer>()
    var focused by mutableStateOf<String?>(null)
    var dialogProgress by mutableStateOf<State<Float>?>(null)
    var overlay by mutableStateOf<(@Composable ()->Unit)?>(null)
}

internal val LocalMessageZoom=staticCompositionLocalOf<MessageZoom?> { null }

@Composable internal fun MessageZoomOverlay() {
    val overlay=LocalMessageZoom.current?.overlay ?: return
    Box(Modifier.fillMaxSize().zIndex(30f)) { overlay() }
}

@Composable internal fun Modifier.menuScene():Modifier {
    val zoom=LocalMessageZoom.current ?: return this
    if(android.os.Build.VERSION.SDK_INT<31) return this
    val progress=zoom.dialogProgress ?: return this
    val scene=rememberGraphicsLayer()
    val blurred=rememberGraphicsLayer()
    return drawWithCache {
        val scale=.33f
        val width=(size.width*scale).roundToInt().coerceAtLeast(1)
        val height=(size.height*scale).roundToInt().coerceAtLeast(1)
        val radius=20.dp.toPx()*scale
        blurred.renderEffect=BlurEffect(radius,radius,TileMode.Clamp)
        var recorded=false
        onDrawWithContent {
            val fraction=progress.value.coerceIn(0f,1f)
            if(!recorded) {
                // Capture the original display list before scaling it into the blur layer.
                scene.record { this@onDrawWithContent.drawContent() }
                blurred.record(this,layoutDirection,IntSize(width,height)) {
                    withTransform({ scale(scale,scale,Offset.Zero) }) { drawLayer(scene) }
                }
                recorded=true
            }
            drawLayer(scene)
            if(fraction>0f) {
                blurred.alpha=fraction
                withTransform({ scale(1f/scale,1f/scale,Offset.Zero) }) { drawLayer(blurred) }
            }
        }
    }
}

@Composable internal fun Modifier.menuCard(id:String):Modifier {
    val zoom=LocalMessageZoom.current ?: return this
    val layer=rememberGraphicsLayer()
    DisposableEffect(zoom,id,layer) {
        zoom.layers[id]=layer
        onDispose { zoom.layers.remove(id,layer) }
    }
    return drawWithContent {
        layer.record { this@drawWithContent.drawContent() }
        drawLayer(layer)
    }
}

@Composable private fun FocusedMenuCard(layer:androidx.compose.ui.graphics.layer.GraphicsLayer,limit:Dp) {
    val density=LocalDensity.current
    val size=layer.size
    if(size.width<=0 || size.height<=0) return
    BoxWithConstraints(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
        val zoomFactor=minOf(1.10f,with(density) { maxWidth.toPx()/size.width },
            with(density) { minOf(limit,maxHeight*.35f).toPx()/size.height })
        val width=with(density) { (size.width*zoomFactor).toDp() }
        val height=with(density) { (size.height*zoomFactor).toDp() }
        Canvas(Modifier.size(width,height)) {
            val factor=zoomFactor
            withTransform({ scale(factor,factor,Offset.Zero) }) {
                drawLayer(layer)
            }
        }
    }
}

private val LocalMenuAction=staticCompositionLocalOf<((()->Unit)->Unit)?> { null }

@Composable internal fun MessageMenuDialog(title:String,preview:String,close:()->Unit,
    historyBackdrop:ScrolledBackdrop?,focusId:String?=null,
    reactions:(@Composable ()->Unit)?=null,primary:@Composable ()->Unit={},content:@Composable ColumnScope.()->Unit) {
    val zoom=LocalMessageZoom.current
    val focused=focusId!=null && zoom?.focused==focusId
    val layer=if(focused) zoom?.layers?.get(focusId) else null
    val progress=remember(focusId) { Animatable(0f) }
    DisposableEffect(focusId,zoom,focused) {
        if(focused) zoom?.dialogProgress=progress.asState()
        onDispose {
            if(focused && zoom?.focused==focusId) {
                zoom?.dialogProgress=null
                zoom?.focused=null
            }
        }
    }
    CompositionLocalProvider(LocalBlurRadius provides (if(focused) 18f else LocalBlurRadius.current),
        LocalPopupGlassSource provides (if(focused) PopupGlassSource.SCREEN else LocalPopupGlassSource.current)) {
    MediaDialogWithAction(close,blurBehind=false,fixedWindowSize=focused,progress=progress,
        inlineHost=zoom.takeIf { focused }) { _,dismiss ->
        BoxWithConstraints(if(focused) Modifier.widthIn(max=340.dp).windowInsetsPadding(WindowInsets.safeDrawing).padding(10.dp) else Modifier) {
        val compact=focused && maxHeight<440.dp
        val separateReactions=focused && reactions!=null && maxHeight>=160.dp
        val previewLimit=if(compact) (maxHeight-300.dp).coerceIn(0.dp,100.dp) else maxHeight
        Column(
            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if(separateReactions) {
            CompositionLocalProvider(LocalMenuAction provides { action -> dismiss(action) }) {
                Box(Modifier.widthIn(max=320.dp)) { reactions?.invoke() }
            }
        }
        if(layer!=null && previewLimit>=32.dp) FocusedMenuCard(layer,previewLimit)
        val shape=androidx.compose.foundation.shape.RoundedCornerShape(28.dp)
        val surface=MaterialTheme.colorScheme.surfaceContainer
        val contrast=if(surface.luminance()<.5f) Color.Black else Color.White
        val tint=if(LocalCardBackdrop.current!=null) lerp(surface,contrast,.18f).copy(alpha=.80f) else surface
        Surface(modifier=if(focused) Modifier else Modifier.popupBackdrop(shape,historyBackdrop,minimumBlur=10.dp),
            shape=shape,color=if(focused) surface.copy(alpha=.96f) else tint) {
            val scroll=rememberScrollState()
            Column(Modifier.widthIn(max=320.dp).verticalEdgeFade(scroll).verticalScroll(scroll).padding(12.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                if(!compact) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                    Text(title,Modifier.weight(1f).padding(start=4.dp),style=MaterialTheme.typography.titleMedium)
                    IconButton(onClick={dismiss(null)}) {Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close),Modifier.size(20.dp))}
                }
                if(!compact && preview.isNotBlank() && layer==null) Row(Modifier.fillMaxWidth().padding(vertical=4.dp),verticalAlignment=Alignment.CenterVertically) {
                    Spacer(Modifier.size(3.dp,24.dp).background(MaterialTheme.colorScheme.primary,CircleShape))
                    Text(preview,Modifier.padding(start=8.dp),maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
                CompositionLocalProvider(LocalMenuAction provides { action -> dismiss(action) }) {
                    if(!separateReactions) reactions?.invoke()
                    if(focused) primary()
                    content()
                    if(!focused) primary()
                }
            }
        }
        }
        }
    }
    }
}

@Composable internal fun PrimaryMessageCommands(edit:(()->Unit)?,reply:()->Unit,forward:()->Unit,select:()->Unit) {
    if(edit!=null) QuickCommand(stringResource(LocalizedStrings.ui_edit),Icons.Outlined.Edit,action=edit)
    QuickCommand(stringResource(LocalizedStrings.ui_answer_2),Icons.AutoMirrored.Outlined.Reply,action=reply)
    QuickCommand(stringResource(LocalizedStrings.ui_forward),Icons.AutoMirrored.Outlined.Forward,action=forward)
    QuickCommand(stringResource(LocalizedStrings.ui_select),Icons.Outlined.CheckCircle,action=select)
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

internal val LocalMessageSurface=compositionLocalOf<Color?> { null }
internal val LocalBubbleTint=compositionLocalOf<Int?> { null }

@Composable internal fun QuotedAuthor(name:String) {
    val accent=MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
        horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        Text(name,Modifier.weight(1f),style=MaterialTheme.typography.labelMedium,
            color=accent,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Canvas(Modifier.size(12.dp)) {
            val ink=accent.copy(alpha=.78f)
            val stroke=size.width*.21f
            for(index in 0..1) {
                val x=size.width*(.27f+index*.46f)
                drawLine(ink,Offset(x,size.height*.23f),Offset(x-stroke*.55f,size.height*.59f),
                    strokeWidth=stroke,cap=StrokeCap.Round)
            }
        }
    }
}

@Composable private fun messageMetadataColor():Color =
    LocalMessageSurface.current?.let { messageTint(it,alpha=.94f) } ?: MaterialTheme.colorScheme.surfaceContainerHigh

@Composable internal fun MessageReactionLayout(mine:Boolean,reactions:(@Composable ()->Unit)?,
    inline:Boolean=false,bubble:@Composable ((@Composable ()->Unit)?)->Unit) {
    if(inline || !LocalSeparateReactions.current) {
        bubble(reactions)
        return
    }
    Column(horizontalAlignment=if(mine) Alignment.End else Alignment.Start) {
        bubble(null)
        SeparateReactionBlock(reactions) { content ->
            Box(Modifier.padding(top=4.dp).widthIn(max=290.dp)) { content() }
        }
    }
}

@Composable internal fun SeparateReactionBlock(content:(@Composable ()->Unit)?,
    container:@Composable (@Composable ()->Unit)->Unit) {
    val visibility=remember { MutableTransitionState(content!=null) }
    var previous by remember { mutableStateOf(content) }
    SideEffect {
        if(content!=null) previous=content
        visibility.targetState=content!=null
    }
    LaunchedEffect(content==null) {
        if(content==null) {
            snapshotFlow { visibility.isIdle && !visibility.currentState }.first { it }
            previous=null
        }
    }
    AnimatedVisibility(visibleState=visibility,
        enter=expandVertically(tween(220),expandFrom=Alignment.Top)+fadeIn(tween(160)),
        exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(150))) {
        (content ?: previous)?.let { container(it) }
    }
}

internal val LocalSeparateReactions=staticCompositionLocalOf { false }
internal val LocalLargeReactions=staticCompositionLocalOf { false }

@Composable fun ReactionPicker(selected:String?=null,pick:(String)->Unit) {
    val baseStyle=MaterialTheme.typography.titleLarge
    val emojiStyle=if(LocalLargeReactions.current) baseStyle.copy(fontSize=baseStyle.fontSize*1.25f) else baseStyle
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

@Composable private fun reactionEmojiStyle():androidx.compose.ui.text.TextStyle {
    val style=MaterialTheme.typography.labelMedium
    val scale=if(LocalLargeReactions.current) 1.5f else 1.25f
    return style.copy(fontSize=style.fontSize*scale)
}

@Composable internal fun reactionRowHeight():androidx.compose.ui.unit.Dp {
    val style=reactionEmojiStyle()
    val measurer=androidx.compose.ui.text.rememberTextMeasurer()
    val height=measurer.measure("👍",style=style,maxLines=1).size.height
    return with(LocalDensity.current) { height.toDp()+6.dp }
}

@Composable private fun PhotoReactionHeart() {
    val diameter=if(LocalLargeReactions.current) 23.dp else 19.dp
    Box(Modifier.size(diameter).semantics { contentDescription="❤️" }.drawWithCache {
        val heart=android.graphics.Path().apply {
            moveTo(12f,22f)
            cubicTo(9f,19f,1f,14f,1f,8f)
            cubicTo(1f,1f,9f,0f,12f,5f)
            cubicTo(15f,0f,23f,1f,23f,8f)
            cubicTo(23f,14f,15f,19f,12f,22f)
            close()
            val factor=size.minDimension/24f
            transform(android.graphics.Matrix().apply { setScale(factor,factor) })
        }
        val outline=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style=android.graphics.Paint.Style.STROKE
            strokeJoin=android.graphics.Paint.Join.ROUND
            strokeWidth=2.dp.toPx()
            color=0xcc301521.toInt()
            setShadowLayer(1.5.dp.toPx(),0f,1.dp.toPx(),0x99000000.toInt())
        }
        val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color=0xfff04455.toInt()
        }
        onDrawBehind {
            drawContext.canvas.nativeCanvas.drawPath(heart,outline)
            drawContext.canvas.nativeCanvas.drawPath(heart,paint)
        }
    })
}

@OptIn(ExperimentalFoundationApi::class,ExperimentalLayoutApi::class)
@Composable internal fun ReactionList(actors:Map<String,String>,name:(String)->String,photo:(String)->String={""},visible:Boolean=true,photoOverlay:Boolean=false,replyMotion:ReplySwipeMotion?=null,onTap:(String)->Unit) {
    val labelStyle=MaterialTheme.typography.labelMedium
    val emojiStyle=reactionEmojiStyle()
    var inspect by remember { mutableStateOf<String?>(null) }
    val byEmoji=remember(actors) {
        val grouped=linkedMapOf<String,MutableList<String>>()
        actors.forEach { (actor,choices) -> choices.reactionSet().forEach { grouped.getOrPut(it){mutableListOf()}.add(actor) } }
        grouped
    }
    val retained=remember { mutableStateMapOf<String,List<String>>() }
    val openingHistory=LocalHistoryMediaWork.current?.opening==true
    SideEffect { byEmoji.forEach { (emoji,people) -> retained[emoji]=people } }
    val scroll=rememberScrollState()
    val overflows=scroll.maxValue in 1 until Int.MAX_VALUE
    var touched by remember(visible) { mutableStateOf(false) }
    LaunchedEffect(visible,overflows,touched) {
        if(visible && overflows && !touched) {
            delay(260)
            if(!scroll.canScrollForward && !scroll.canScrollBackward) return@LaunchedEffect
            val start=scroll.value
            scroll.animateScrollTo(scroll.maxValue,tween(320))
            delay(230)
            scroll.animateScrollTo(start,tween(300))
        }
    }
    val fadeEnd=animateFloatAsState(if(scroll.canScrollForward) 1f else 0f,tween(160),label="reactionFade")
    val fadeStart=animateFloatAsState(if(scroll.canScrollBackward) 1f else 0f,tween(160),label="reactionStartFade")
    if(byEmoji.isNotEmpty() || retained.isNotEmpty()) Row(Modifier.graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val edge=minOf(14.dp.toPx(),size.width/3)
        if(edge>0 && fadeEnd.value>0) drawRect(Brush.horizontalGradient(listOf(Color.Black,Color.Black.copy(alpha=1f-fadeEnd.value)),size.width-edge,size.width),blendMode=BlendMode.DstIn)
        if(edge>0 && fadeStart.value>0) drawRect(Brush.horizontalGradient(listOf(Color.Black.copy(alpha=1f-fadeStart.value),Color.Black),0f,edge),blendMode=BlendMode.DstIn)
    }.reactionSwipeArea(replyMotion).pointerInput(visible) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
            touched=true
        }
    }.horizontalScroll(scroll),horizontalArrangement=Arrangement.spacedBy(2.dp)) {
        for(emoji in retained.keys+byEmoji.keys) key(emoji) {
            val people=byEmoji[emoji] ?: retained[emoji].orEmpty()
            val shown=emoji in byEmoji
            val visibility=remember { MutableTransitionState(shown && openingHistory) }
            visibility.targetState=shown
            LaunchedEffect(shown) {
                if(!shown) {
                    snapshotFlow { visibility.isIdle && !visibility.currentState }.first { it }
                    retained.remove(emoji)
                }
            }
            AnimatedVisibility(visibleState=visibility,
                enter=expandHorizontally(tween(190),expandFrom=Alignment.Start)+fadeIn(tween(150)),
                exit=shrinkHorizontally(tween(190),shrinkTowards=Alignment.Start)+fadeOut(tween(130))) {
                val base=LocalMessageSurface.current
                val surface=base ?: MaterialTheme.colorScheme.surfaceVariant
                val photoHeart=photoOverlay && emoji=="❤️"
                val fill=if(photoHeart) Color.Transparent else
                    androidx.compose.ui.graphics.lerp(surface,MaterialTheme.colorScheme.onSurface,.13f)
                    .copy(alpha=.96f)
                Surface(shape=CircleShape,color=fill,modifier=Modifier.animateContentSize(tween(190))) {
                    Row(Modifier.combinedClickable(enabled=shown,onClick={onTap(emoji)},onLongClick={inspect=emoji})
                        .padding(horizontal=if(people.size>1) 6.dp else 7.dp,vertical=3.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(2.dp)) {
                        if(photoHeart) PhotoReactionHeart() else Text(emoji,maxLines=1,style=emojiStyle)
                        if(people.size>1) Text(people.size.toString(),
                            maxLines=1,style=MaterialTheme.typography.labelSmall.copy(
                                fontSize=labelStyle.fontSize*.68f,lineHeight=labelStyle.lineHeight*.70f))
                    }
                }
            }
        }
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
    Surface(shape=CircleShape,color=messageMetadataColor()) {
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

internal fun confirmedRunRoutes(
    latest:List<MessageTransportMarker>,history:()->List<MessageTransportMarker>
):List<MessageTransportMarker> {
    if(latest.isEmpty()) return emptyList()
    return history().distinct()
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
    transportHistory:List<MessageTransportMarker> = emptyList(),
    showTransport:Boolean=true,
    reactions:(@Composable ()->Unit)?=null,
    body:@Composable ColumnScope.()->Unit
) {
    val reserveTransport=showFooterTime && showTransport && mine && delivery!="локально"
    val routes=if(showFooterTime && showTransport) transportHistory.distinct() else emptyList()
    val footerMarker=transport.takeIf { showFooterTime && showTransport }
    val extended=showFooterTime && mode=="Расширенный" && mine
    if(floatingMetadata) {
        // Keep the padding inside the animated clip so the focused porthole can grow into it.
        Column(Modifier.animateContentSize(tween(225)).then(modifier).padding(horizontal=4.dp),
            verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Column(verticalArrangement=Arrangement.spacedBy(spacing+4.dp),content=body)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(4.dp),verticalArrangement=Arrangement.spacedBy(4.dp),
                modifier=Modifier.align(if(mine) Alignment.End else Alignment.Start)) {
                if(mine && reactions!=null) reactions()
                if(edited) CircleMetadata {
                    Icon(Icons.Outlined.Edit,stringResource(LocalizedStrings.ui_edited),Modifier.size(12.dp))
                }
                if(showFooterTime && (timestamp!=null || delivery!=null || extended)) {
                    // Reserve the row, keeping the time capsule itself independent of reactions.
                    Box(Modifier.heightIn(min=reactionRowHeight()),contentAlignment=Alignment.Center) {
                        CircleMetadata {
                            if(footerMarker!=null) AnimatedTransportMarker(footerMarker)
                            if(extended) {
                                DeliveryMark(delivery,mode,showTransport=showTransport)
                                if(timestamp!=null) Text("·",style=MaterialTheme.typography.labelSmall)
                            }
                            if(timestamp!=null) Text(timestamp,style=MaterialTheme.typography.labelSmall)
                            if(delivery!=null && mode!="Расширенный") DeliveryMark(delivery,mode,showTransport=showTransport)
                        }
                    }
                }
                if(!mine && reactions!=null) reactions()
            }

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
    val showTime=showFooterTime || edited || hasActions
    val footerFraction by animateFloatAsState(if(showTime) 1f else 0f,tween(220),label="messageFooter")
    val alignRight=LocalMessageTextRight.current
    androidx.compose.ui.layout.Layout(modifier=modifier.clipToBounds(),content={
        Column(verticalArrangement=Arrangement.spacedBy(spacing),content=body)
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
            if(extended) {
                DeliveryMark(delivery,mode,style,showTransport)
                if(timestamp!=null) Text("·",style=style)
            }
            if(showFooterTime && timestamp!=null) Text(timestamp,style=style,maxLines=1,softWrap=false)
            if(showFooterTime && !extended && delivery!=null) Box(Modifier.widthIn(min=16.dp),contentAlignment=Alignment.CenterEnd) { DeliveryMark(delivery,mode,style,showTransport) }
        }
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
            if(routes.size>1) {
                for(route in routes) key(route) { AnimatedTransportMarker(route) }
            } else AnimatedTransportMarker(routes.firstOrNull() ?: footerMarker,reserveTransport)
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
        val editWidth=edit?.let { it.width+gap } ?: 0
        val stackedEdit=editWidth+clock.width>inner.maxWidth
        val footerWidth=if(stackedEdit) maxOf(editWidth-gap,clock.width) else editWidth+clock.width
        val bodyWidth=maxOf(content.width,footerWidth,(constraints.minWidth-2*padding).coerceAtLeast(0))
        val availableWidth=maxOf(bodyWidth,(runWidth-2*padding).coerceAtMost(inner.maxWidth))
        val actions=children.last().takeIf { hasActions }
        val canExpand=reactions!=null && !reactionsBelowMedia && !floatingMetadata
        val desiredActions=if(canExpand) actions!!.maxIntrinsicWidth(inner.maxHeight).coerceIn(0,inner.maxWidth) else 0
        val measuredTextWidth=(padding*2+maxOf(content.width,footerWidth)).coerceIn(constraints.minWidth,constraints.maxWidth)
        val measured=measuredTextWidth
        naturalWidth?.invoke(measured)
        val targetWidth=(maxOf(availableWidth,desiredActions)+padding*2).coerceIn(constraints.minWidth,constraints.maxWidth)
        val width=bubbleWidth.updateTarget(targetWidth,scope,tween(200))
            .coerceIn(constraints.minWidth,constraints.maxWidth)
        val actionWidth=(width-padding*2).coerceIn(0,inner.maxWidth)
        val action=actions?.measure(inner.copy(maxWidth=actionWidth))
        val inline=action!=null && !stackedEdit && action.width+gap+footerWidth<=actionWidth
        val top=content.height+if(showTime) spacing.roundToPx() else 0
        val footerTop=top
        val clockTop=footerTop+if(stackedEdit) edit?.height ?: 0 else 0
        val rowHeight=if(showTime) maxOf(clock.height,if(stackedEdit) 0 else edit?.height ?: 0,if(inline) action?.height ?: 0 else 0) else 0
        val bottom=clockTop+rowHeight
        val actionGap=if(!inline && reactions!=null && reactionsBelowMedia) 8.dp.roundToPx() else gap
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
            edit?.placeRelative(width-padding-edit.width-if(stackedEdit) 0 else clock.width+gap,pencilY)
            action?.placeRelative(padding,actionY)
        }
    }

}
