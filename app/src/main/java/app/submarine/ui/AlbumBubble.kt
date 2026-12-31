package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.core.reactionSet
import app.submarine.R.string as LocalizedStrings
import androidx.compose.foundation.border
import androidx.compose.foundation.indication
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.runtime.*
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.submarine.core.Message
import app.submarine.core.photoPlan
import app.submarine.core.albumPlan
import androidx.compose.foundation.background
import app.submarine.core.slowestDelivery
import app.submarine.core.isAlbumPhoto
import app.submarine.data.Repository
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.style.TextAlign

@Composable internal fun forwardedBackground() = with(MaterialTheme.colorScheme) {
    lerp(surfaceVariant, primary, 0.18f)
}

@Composable internal fun ForwardedLabel() {
    val colors = MaterialTheme.colorScheme
    Surface(shape=RoundedCornerShape(50), color=colors.primary, contentColor=colors.onPrimary) {
        Row(Modifier.padding(horizontal=8.dp, vertical=2.dp), verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            Icon(Icons.AutoMirrored.Outlined.Forward,null,Modifier.size(14.dp))
            Text(stringResource(LocalizedStrings.ui_transmitted),style=MaterialTheme.typography.labelSmall)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun AlbumBubble(repo: Repository, group: List<Message>, visible: Boolean, menu: (Message)->Unit, open: (Message)->Unit,select: (Message)->Unit,save: (Message)->Unit,selected: Set<String> = emptySet(),uploaded: Set<String> = emptySet(),mode:String="Галочки",shape:RoundedCornerShape=RoundedCornerShape(18.dp),modifier:Modifier=Modifier,runWidth:Int=0,naturalWidth:((Int)->Unit)?=null,showTimes:Boolean=true,lastTimeOnly:Boolean=false,highlight:String?=null,commonDelivery:String?=null,
    mine:Boolean=group.first().base.origin==repo.identity.id,deliveryFor:((Message)->String?)?=null,
    actorName:((String)->String)?=null,captionMessageId:String?=group.firstOrNull { (it.base.photoPlan()?.position ?: 0)==0 }?.base?.id,
    joinAbove:Boolean=false,joinBelow:Boolean=false,joinedBubble:JoinedBubble?=null,headerEdge:ConversationHeaderEdge?=null,
    sendingFor:((Message)->AttachmentSending?)?=null,bubbleTint:Int=-1,header:(@Composable ()->Unit)?=null,swipeReply:((Message)->Unit)?=null,replyMotion:ReplySwipeMotion?=null,replyRun:Any?=null,transportFor:((Message)->MessageTransportMarker?)?=null,showTransport:Boolean=true,albumRoutes:List<MessageTransportMarker>?=null) {
    val scope=rememberCoroutineScope()
    val formatter=remember(androidx.compose.ui.platform.LocalConfiguration.current) { java.text.SimpleDateFormat("HH:mm",java.util.Locale.getDefault()) }
    val presses=remember { MutableInteractionSource() }
    val caption=group.firstOrNull { it.base.id==captionMessageId && !it.deleted }
    val captionEdited=caption?.textEdited==true
    val plan=remember(group) { group.albumPlan() }
    val photoAlbum=group.all { it.base.attachment.isAlbumPhoto() }
    val sharedTime=photoAlbum || mode=="Расширенный" || group.first().base.chatId==repo.identity.id
    val albumDelivery=if(!mine) null else commonDelivery ?: slowestDelivery(group.asSequence(),repo.identity.id,uploaded)
    val routes=if(mine && showTransport && albumDelivery!="локально")
        albumRoutes ?: group.mapNotNull { transportFor?.invoke(it) }.distinct() else emptyList()
    val bounds=remember(group.map { it.base.id }) { mutableMapOf<String,androidx.compose.ui.geometry.Rect>() }
    var captionBounds by remember(caption?.base?.id,caption?.text) { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val separate=LocalSeparateReactions.current
    val zoom=LocalMessageZoom.current
    fun hold(message:Message) {
        if(zoom!=null && selected.isEmpty()) { zoom.focused=message.base.id; menu(message) }
        else select(message)
    }

    val photos=group.filterNot { it.deleted }
    val common=commonAlbumReactions(photos.map { it.reactions })
    val hasReactions=common.isNotEmpty()
    val failure=stringResource(LocalizedStrings.photo_reaction_error)
    val feedback=LocalSettingsFeedback.current
    var choose by remember { mutableStateOf(false) }
    fun reactAll(emoji:String) {
        scope.launch {
            try { repo.reactToPhotos(photos,emoji) }
            catch(e:kotlinx.coroutines.CancellationException) { throw e }
            catch(_:Exception) { feedback(failure,false) }
        }
    }
    if(choose && photos.isNotEmpty()) MessageMenuDialog(stringResource(LocalizedStrings.album_all),"",{choose=false},null) {
        ReactionPicker(common[repo.identity.id]) { reactAll(it) }
    }
    fun displayName(actor:String)=actorName?.invoke(actor) ?: if(actor==repo.identity.id) "Вы"
        else repo.state.value.peers.find { it.id==actor }?.displayName.orEmpty()
    val albumReactions:@Composable ()->Unit={
        ReactionList(common,::displayName,visible=visible,replyMotion=replyMotion) { reactAll(it) }
    }
    val forwarded=group.all { it.base.forwarded && !it.deleted }
    val base=when {
            forwarded -> forwardedBackground()
            mine -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.surfaceContainer
        }
    val messageColor=messageBubbleColor(base,bubbleTint)
    Column(Modifier.fillMaxWidth(),horizontalAlignment=if(mine) Alignment.End else Alignment.Start) {
    Row(Modifier.fillMaxWidth().clip(shape).indication(presses,LocalIndication.current).pointerInput(group,selected) {
        detectTapGestures(onPress={ position ->
            val press=PressInteraction.Press(position)
            presses.tryEmit(press)
            var released=false
            try { released=tryAwaitRelease() }
            finally { presses.tryEmit(if(released) PressInteraction.Release(press) else PressInteraction.Cancel(press)) }
        }) { point ->
            val row=(point.y/size.height*((group.size+1)/2)).toInt().coerceIn(0,group.lastIndex/2)
            val index=(row*2+if(mine) 0 else 1).coerceAtMost(group.lastIndex)
            if(selected.isNotEmpty()) select(group[index])
            else if(photoAlbum && photos.isNotEmpty()) choose=true
            else menu(group[index])
        }
    },horizontalArrangement = if(mine) Arrangement.End else Arrangement.Start) {
        CompositionLocalProvider(LocalMessageSurface provides messageColor, LocalBubbleTint provides (bubbleTint)) {
        Surface(shape = shape,color = messageTint(messageColor),modifier = modifier.widthIn(max = 290.dp).fillMaxWidth().onGloballyPositioned { origin=it.positionInRoot() }
            .replySwipeTarget(mine,swipeReply!=null,replyMotion,replyRun) { point ->
                val touched=point+origin
                val target=group.firstOrNull { !it.deleted && bounds[it.base.id]?.contains(touched)==true }
                    ?: caption.takeIf { captionBounds?.contains(touched)==true }
                    ?: caption ?: group.firstOrNull { !it.deleted }
                target?.let { message -> { swipeReply?.invoke(message); Unit } }
            }.messageHeaderShade(headerEdge,shape).messageBackdrop(shape,joinAbove,joinBelow,joinedBubble)) {
            val widthModifier=if(naturalWidth==null) Modifier else Modifier.widthIn(min=with(LocalDensity.current) {runWidth.toDp()}).wrapContentWidth(if(mine) Alignment.End else Alignment.Start).onSizeChanged {naturalWidth(it.width)}
            Column(widthModifier.padding(horizontal=10.dp,vertical=7.dp),verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if(forwarded) ForwardedLabel()
                header?.invoke()
                Text(if(photoAlbum) stringResource(LocalizedStrings.ui_album_1_s_photo, plan?.size ?: group.size) else stringResource(LocalizedStrings.ui_album_1_s, group.size),
                    style=MaterialTheme.typography.labelMedium)
                val grid=remember { AlbumPhotoGrid() }
                val ids=group.map { it.base.id }
                val ratios=remember(repo,group) {
                    if(!photoAlbum || group.any { it.deleted || it.edited ||
                            it.base.id!=captionMessageId && it.text.isNotBlank() || !forwarded && it.base.forwarded }) null
                    else group.map { message ->
                        val file=checkNotNull(message.base.attachment)
                        repo.attachmentCache.peekPreviewDimensions(message.base.origin,file)?.let {
                            it.width.toFloat()/it.height
                        } ?: 1f
                    }
                }
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                val width=constraints.maxWidth
                val gap=with(LocalDensity.current) { 6.dp.roundToPx() }
                val slots=remember(ids,ratios,width,gap,plan) {
                    if(plan!=null) plannedPhotoSlots(plan,group.map { it.base.photoPlan()!!.position },width,gap).takeIf { it.isNotEmpty() }
                    else ratios?.let { grid.arrange(ids,it,width,gap) }?.takeIf { it.size==ids.size }
                }
                AlbumColumns(Modifier.animateContentSize(tween(240),alignment=Alignment.TopStart),slots) {
                    group.forEach { message -> key(message.base.id) { Column(Modifier.fillMaxWidth().onGloballyPositioned { bounds[message.base.id]=it.boundsInRoot() }.clip(RoundedCornerShape(14.dp)).flashPin(highlight==message.base.id).then(if(message.base.id in selected) Modifier.border(2.dp,MaterialTheme.colorScheme.primary,RoundedCornerShape(14.dp)) else Modifier).combinedClickable(onClick = { if(selected.isNotEmpty()) select(message) else menu(message) },onLongClick = { hold(message) }).menuCard(message.base.id)) {
                        if(message.deleted) Text(stringResource(LocalizedStrings.ui_deleted),style = MaterialTheme.typography.bodySmall)
                        else {
                            if(!forwarded && message.base.forwarded) ForwardedLabel()
                            message.base.attachment?.let { file ->
                                Box {
                                    AttachmentWithSending(file,sendingFor?.invoke(message)) {
                                        val slot=slots?.get(ids.indexOf(message.base.id))
                                        AttachmentPreview(repo,message.base.origin,file,videoMine=mine,messageId=message.base.id,visible=visible,
                                            albumAspect=slot?.let { it.width.toFloat()/it.height },
                                            onLongPress={hold(message)},selecting=selected.isNotEmpty(),save={save(message)}) {
                                            if(selected.isNotEmpty()) select(message) else open(message)
                                        }
                                    }
                                    val individual=message.reactions.mapValues { (actor,choices) ->
                                        (choices.reactionSet()-common[actor].reactionSet()).joinToString(" ")
                                    }.filterValues { it.isNotEmpty() }
                                    Box(Modifier.matchParentSize(),contentAlignment=Alignment.BottomEnd) {
                                        androidx.compose.animation.AnimatedVisibility(individual.isNotEmpty() && selected.isEmpty(),
                                            modifier=Modifier.padding(5.dp),
                                            enter=fadeIn()+androidx.compose.animation.scaleIn(initialScale=.8f),
                                            exit=fadeOut()+androidx.compose.animation.scaleOut(targetScale=.8f)) {
                                            var previous by remember { mutableStateOf(individual) }
                                            SideEffect { if(individual.isNotEmpty()) previous=individual }
                                            ReactionList(individual.ifEmpty { previous },::displayName,visible=visible,photoOverlay=true,replyMotion=replyMotion) { emoji ->
                                                scope.launch {
                                                    try { repo.reactToPhotos(listOf(message),emoji) }
                                                    catch(e:kotlinx.coroutines.CancellationException) { throw e }
                                                    catch(_:Exception) { feedback(failure,false) }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            val captionOwner=message.base.id==captionMessageId
                            if(!captionOwner && message.text.isNotEmpty()) {
                                EmojiText(message.text,style=MaterialTheme.typography.bodySmall)
                            }
                            val photoEdited=if(captionOwner) message.attachmentEdited else message.edited

                            val delivery=if(!mine) null else if(deliveryFor!=null) deliveryFor(message)
                                else app.submarine.core.deliveryLabel(message,repo.identity.id,uploaded)
                            val showTime=showTimes && (!lastTimeOnly || message==group.last())
                            if(!showTimes || sharedTime) {
                                if(photoEdited) AlbumEditedLabel()
                            } else {
                                MessageBubbleContent(Modifier.fillMaxWidth(),2.dp,
                                    formatter.format(java.util.Date(message.base.timestamp)),deliveryFor?.invoke(message) ?: commonDelivery ?: delivery,mode,
                                    mine=mine,edited=photoEdited,reactionsBelowMedia=message.base.attachment!=null,
                                    transport=transportFor?.invoke(message),showTransport=showTransport,
                                    showFooterTime=showTime
                                ) {}
                            }
                        }
                    } } }
                    slots?.drop(group.size)?.forEach { slot ->
                        Box(Modifier.fillMaxWidth().aspectRatio(slot.width.toFloat()/slot.height)
                            .clip(RoundedCornerShape(14.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest),contentAlignment=Alignment.Center) {
                            CircularProgressIndicator(Modifier.size(14.dp),strokeWidth=2.dp,color=LocalContentColor.current)
                        }
                    }
                }
                }
                if(caption!=null && caption.text.isNotBlank()) {
                    EmojiText(caption.text,Modifier.fillMaxWidth().onGloballyPositioned {
                        captionBounds=it.boundsInRoot()
                    }.combinedClickable(
                        onClick={ if(selected.isNotEmpty()) select(caption) else if(photoAlbum) choose=true else menu(caption) },
                        onLongClick={ hold(caption) }
                    ),style=MaterialTheme.typography.bodyMedium)
                }
                AlbumFooter(inline=!separate,reactions=albumReactions.takeIf { hasReactions }) {
                    if(captionEdited) AlbumEditedLabel()
                    if(sharedTime && showTimes) {
                        routes.forEach { marker -> AnimatedTransportMarker(marker) }
                        if(routes.isNotEmpty() || captionEdited) Spacer(Modifier.width(4.dp))
                        Text(formatter.format(java.util.Date(group.first().base.timestamp)),
                            style=MaterialTheme.typography.labelSmall,maxLines=1)
                        if(mine) {
                            Spacer(Modifier.width(4.dp))
                            DeliveryMark(albumDelivery,mode,wrapLabel=true)
                        }
                    }
                }
            }
        }
    }
    }
        if(separate) SeparateReactionBlock(albumReactions.takeIf { hasReactions }) { content ->
            Box(Modifier.padding(top=4.dp).widthIn(max=290.dp)) { content() }
        }
    }
}

@Composable private fun AlbumFooter(
    inline:Boolean,
    reactions:(@Composable ()->Unit)?,
    metadata:@Composable RowScope.()->Unit
) {
    val minHeight=if(inline) reactionRowHeight() else 0.dp
    androidx.compose.ui.layout.Layout(
        modifier=Modifier.fillMaxWidth().animateContentSize(tween(190),alignment=Alignment.TopStart),
        content={
            Row(Modifier.heightIn(min=minHeight),verticalAlignment=Alignment.CenterVertically,content=metadata)
            if(inline && reactions!=null) Box { reactions() }
        }
    ) { children,constraints ->
        val available=constraints.copy(minWidth=0,minHeight=0)
        val info=children.first().measure(available)
        val actions=children.getOrNull(1)?.measure(available)
        val gap=4.dp.roundToPx()
        val width=constraints.maxWidth
        val actionHeight=actions?.height ?: 0
        val secondLine=actions!=null && info.width>0 && actions.width+gap+info.width>width
        val rowHeight=if(secondLine) info.height else maxOf(info.height,actionHeight)
        val height=rowHeight+if(secondLine) gap+actionHeight else 0
        layout(width,height) {
            info.placeRelative(width-info.width,(rowHeight-info.height)/2)
            actions?.placeRelative(0,if(secondLine) rowHeight+gap else (rowHeight-actions.height)/2)
        }
    }
}

@Composable private fun AlbumEditedLabel(modifier:Modifier=Modifier) {
    Row(modifier,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
        Icon(Icons.Outlined.Edit,stringResource(LocalizedStrings.ui_edited),Modifier.size(12.dp))
    }
}


internal fun albumColumnOffsets(heights:List<Int>,gap:Int):List<Pair<Int,Int>> {
    val bottom=IntArray(2)
    return heights.map { height ->
        val column=if(bottom[0]<=bottom[1]) 0 else 1
        val top=bottom[column]
        bottom[column]+=height+gap
        column to top
    }
}

@Composable private fun AlbumColumns(modifier:Modifier,slots:List<PhotoSlot>?,content:@Composable ()->Unit) {
    androidx.compose.ui.layout.Layout(content=content,modifier=modifier.fillMaxWidth()) { children,constraints ->
        if(slots!=null) {
            val cells=children.mapIndexed { index,cell ->
                cell.measure(androidx.compose.ui.unit.Constraints.fixedWidth(slots[index].width))
            }
            val height=slots.indices.maxOf { slots[it].y+cells[it].height }
            return@Layout layout(constraints.maxWidth,height) {
                cells.forEachIndexed { index,cell ->
                    cell.placeRelative(slots[index].x,slots[index].y)
                }
            }
        }
        val gap=8.dp.roundToPx()
        val width=(constraints.maxWidth-gap).coerceAtLeast(0)/2
        val cells=children.map { it.measure(androidx.compose.ui.unit.Constraints.fixedWidth(width)) }
        val offsets=albumColumnOffsets(cells.map { it.height },6.dp.roundToPx())
        val height=cells.indices.maxOfOrNull { offsets[it].second+cells[it].height } ?: 0
        layout(constraints.maxWidth,height) {
            cells.forEachIndexed { index,cell ->
                val (column,top)=offsets[index]
                cell.placeRelative(column*(width+gap),top)
            }
        }
    }
}

internal fun commonAlbumReactions(rows:List<Map<String,String>>):Map<String,String> {
    if(rows.size<2) return emptyMap()
    return rows.first().mapValues { (actor,choices) ->
        choices.reactionSet().filter { emoji -> rows.all { emoji in it[actor].reactionSet() } }.joinToString(" ")
    }.filterValues { it.isNotEmpty() }
}
