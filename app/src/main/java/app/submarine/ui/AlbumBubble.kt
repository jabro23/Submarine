package app.submarine.ui

import androidx.compose.ui.res.stringResource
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
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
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
    mine:Boolean=group.first().base.origin==repo.identity.id,deliveryFor:((Message)->String?)?=null,reactionAction:((Message,String)->Unit)?=null,
    actorName:((String)->String)?=null,captionMessageId:String?=group.first().base.id,
    joinAbove:Boolean=false,joinBelow:Boolean=false,joinedBubble:JoinedBubble?=null,headerEdge:ConversationHeaderEdge?=null,
    sendingFor:((Message)->AttachmentSending?)?=null,bubbleTint:Int=-1,header:(@Composable ()->Unit)?=null,swipeReply:((Message)->Unit)?=null,replyMotion:ReplySwipeMotion?=null,replyRun:Any?=null,transportFor:((Message)->MessageTransportMarker?)?=null,showTransport:Boolean=true) {
    val scope=rememberCoroutineScope()
    val formatter=remember(androidx.compose.ui.platform.LocalConfiguration.current) { java.text.SimpleDateFormat("HH:mm",java.util.Locale.getDefault()) }
    val presses=remember { MutableInteractionSource() }
    val caption=group.firstOrNull { it.base.id==captionMessageId && !it.deleted }
    val captionEdited=caption?.textEdited==true
    val photoAlbum=group.all { it.base.attachment.isAlbumPhoto() }
    val sharedTime=photoAlbum || mode=="Расширенный"
    val bounds=remember(group.map { it.base.id }) { mutableMapOf<String,androidx.compose.ui.geometry.Rect>() }
    var captionBounds by remember(caption?.base?.id,caption?.text) { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    val separate=LocalSeparateReactions.current
    val hasReactions=group.any { !it.deleted && it.reactions.isNotEmpty() }
    val albumReactions:@Composable ()->Unit={
        group.forEachIndexed { index,message -> key(message.base.id) {
            val reactions=message.reactions
            var previous by remember { mutableStateOf(reactions) }
            SideEffect { if(reactions.isNotEmpty()) previous=reactions }
            androidx.compose.animation.AnimatedVisibility(!message.deleted && reactions.isNotEmpty(),
                enter=expandVertically(expandFrom=Alignment.Top)+fadeIn(),
                exit=shrinkVertically(shrinkTowards=Alignment.Top)+fadeOut()) {
                Row(Modifier.fillMaxWidth().padding(top=12.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(LocalizedStrings.ui_photo_1_s, index+1),style=MaterialTheme.typography.labelSmall,
                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                    ReactionList(reactions.ifEmpty { previous },{ actor -> actorName?.invoke(actor) ?: if(actor==repo.identity.id) "Вы"
                        else repo.state.value.peers.find { it.id==actor }?.displayName.orEmpty() },visible=visible) { emoji ->
                        if(reactionAction!=null) reactionAction(message,emoji) else scope.launch { repo.react(message,emoji) }
                    }
                }
            }
        } }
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
            if(selected.isEmpty()) menu(group[index]) else select(group[index])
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
                Text(if(photoAlbum) stringResource(LocalizedStrings.ui_album_1_s_photo, group.size) else stringResource(LocalizedStrings.ui_album_1_s, group.size),
                    style=MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for(column in 0..1) Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    group.filterIndexed { index,_ -> index%2==column }.forEach { message -> key(message.base.id) { Column(Modifier.fillMaxWidth().onGloballyPositioned { bounds[message.base.id]=it.boundsInRoot() }.clip(RoundedCornerShape(14.dp)).flashPin(highlight==message.base.id).then(if(message.base.id in selected) Modifier.border(2.dp,MaterialTheme.colorScheme.primary,RoundedCornerShape(14.dp)) else Modifier).combinedClickable(onClick = { if(selected.isNotEmpty()) select(message) else menu(message) },onLongClick = { select(message) })) {
                        if(message.deleted) Text(stringResource(LocalizedStrings.ui_deleted),style = MaterialTheme.typography.bodySmall)
                        else {
                            if(!forwarded && message.base.forwarded) ForwardedLabel()
                            message.base.attachment?.let { file ->
                                AttachmentWithSending(file,sendingFor?.invoke(message)) {
                                    AttachmentPreview(repo,message.base.origin,file,messageId=message.base.id,visible = visible,onLongPress = { select(message) },selecting = selected.isNotEmpty(),save = { save(message) }) { if(selected.isNotEmpty()) select(message) else open(message) }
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
                            if(!showTimes) {
                                if(photoEdited) AlbumEditedLabel()
                            } else if(sharedTime && !mine && !photoEdited) {
                                // The album's shared timestamp is drawn below all columns.
                            } else if(sharedTime || delivery=="локально") {
                                Column(Modifier.fillMaxWidth().padding(horizontal=3.dp,vertical=2.dp),
                                    horizontalAlignment=Alignment.End) {
                                    Row(Modifier.align(Alignment.End),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
                                        AnimatedTransportMarker(transportFor?.invoke(message),showTransport && mine && delivery!="локально")
                                        if(photoEdited) AlbumEditedLabel()
                                    }
                                    Row(horizontalArrangement=Arrangement.spacedBy(4.dp),verticalAlignment=Alignment.CenterVertically) {
                                        if(delivery!=null || mine && sharedTime) DeliveryMark(delivery,mode,wrapLabel=true)
                                    }
                                    if(!sharedTime && showTime) {
                                        Text(formatter.format(java.util.Date(message.base.timestamp)),
                                            style=MaterialTheme.typography.labelSmall,textAlign=TextAlign.End)
                                    }
                                }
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
                    }
                }
                if(caption!=null && caption.text.isNotBlank()) {
                    EmojiText(caption.text,Modifier.fillMaxWidth().onGloballyPositioned {
                        captionBounds=it.boundsInRoot()
                    }.combinedClickable(
                        onClick={ if(selected.isEmpty()) menu(caption) else select(caption) },
                        onLongClick={ select(caption) }
                    ),style=MaterialTheme.typography.bodyMedium)
                }
                Column(Modifier.fillMaxWidth()) {
                    if(sharedTime && showTimes || captionEdited) {
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                            if(captionEdited) AlbumEditedLabel()
                            if(sharedTime && showTimes) {
                                Spacer(Modifier.weight(1f))
                                Text(formatter.format(java.util.Date(group.first().base.timestamp)),
                                    style=MaterialTheme.typography.labelSmall,maxLines=1)
                            }
                        }
                    }
                    if(!separate) albumReactions()
                }
            }
        }
    }
    }
        if(separate) SeparateReactionBlock(albumReactions.takeIf { hasReactions }) { content ->
            Surface(Modifier.padding(top=4.dp).widthIn(max=290.dp),
                color=messageTint(messageColor,alpha=.94f),shape=RoundedCornerShape(20.dp)) {
                Column(Modifier.padding(horizontal=8.dp,vertical=4.dp)) { content() }
            }
        }
    }
}

@Composable private fun AlbumEditedLabel(modifier:Modifier=Modifier) {
    Row(modifier,verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(3.dp)) {
        Icon(Icons.Outlined.Edit,stringResource(LocalizedStrings.ui_edited),Modifier.size(12.dp))
    }
}
