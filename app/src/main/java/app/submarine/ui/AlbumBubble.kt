package app.submarine.ui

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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import app.submarine.core.Message
import app.submarine.data.Repository
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Forward
import androidx.compose.ui.graphics.lerp

@Composable internal fun forwardedBackground() = with(MaterialTheme.colorScheme) {
    lerp(surfaceVariant, primary, 0.18f)
}

@Composable internal fun ForwardedLabel() {
    val colors = MaterialTheme.colorScheme
    Surface(shape=RoundedCornerShape(50), color=colors.primary, contentColor=colors.onPrimary) {
        Row(Modifier.padding(horizontal=8.dp, vertical=2.dp), verticalAlignment=Alignment.CenterVertically,
            horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            Icon(Icons.AutoMirrored.Outlined.Forward,null,Modifier.size(14.dp))
            Text("Переслано",style=MaterialTheme.typography.labelSmall)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable fun AlbumBubble(repo: Repository, group: List<Message>, visible: Boolean, menu: (Message)->Unit, open: (Message)->Unit,select: (Message)->Unit,save: (Message)->Unit,selected: Set<String> = emptySet(),uploaded: Set<String> = emptySet(),mode:String="Расширенный",shape:RoundedCornerShape=RoundedCornerShape(18.dp),modifier:Modifier=Modifier,runWidth:Int=0,naturalWidth:((Int)->Unit)?=null,showTimes:Boolean=true,lastTimeOnly:Boolean=false,highlight:String?=null) {
    val scope=rememberCoroutineScope()
    val mine = group.first().base.origin == repo.identity.id
    val presses=remember { MutableInteractionSource() }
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
        val forwarded=group.all { it.base.forwarded && !it.deleted }
        Surface(shape = shape,color = if(forwarded) forwardedBackground() else if(mine) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,modifier = modifier.widthIn(max = 290.dp)) {
            val widthModifier=if(naturalWidth==null) Modifier else Modifier.widthIn(min=with(LocalDensity.current) {runWidth.toDp()}).wrapContentWidth(if(mine) Alignment.End else Alignment.Start).onSizeChanged {naturalWidth(it.width)}
            Column(widthModifier.padding(horizontal=10.dp,vertical=7.dp),verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if(forwarded) ForwardedLabel()
                Text("Альбом · ${group.size}",style = MaterialTheme.typography.labelMedium)
                for(pair in group.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    pair.forEach { message -> Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).flashPin(highlight==message.base.id).then(if(message.base.id in selected) Modifier.border(2.dp,MaterialTheme.colorScheme.primary,RoundedCornerShape(14.dp)) else Modifier).combinedClickable(onClick = { if(selected.isNotEmpty()) select(message) else menu(message) },onLongClick = { select(message) })) {
                        if(message.deleted) Text("Удалено",style = MaterialTheme.typography.bodySmall)
                        else {
                            if(!forwarded && message.base.forwarded) ForwardedLabel()
                            message.base.attachment?.let { AttachmentPreview(repo,message.base.origin,it,messageId=message.base.id,visible = visible,onLongPress = { select(message) },selecting = selected.isNotEmpty(),save = if(mine || it.mime=="image/gif") null else { { save(message) } }) { if(selected.isNotEmpty()) select(message) else open(message) } }
                            if(message.text.isNotEmpty()) EmojiText(message.text,style = MaterialTheme.typography.bodySmall)

                            Row(Modifier.fillMaxWidth().padding(start=4.dp,end=6.dp,top=3.dp,bottom=5.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(2.dp)) {

                                Box(Modifier.weight(1f)) { ReactionList(message.reactions,{ actor -> if(actor==repo.identity.id) "Вы" else repo.state.value.peers.find { it.id==actor }?.displayName.orEmpty() },photo={ id -> if(id==repo.identity.id) repo.state.value.avatar else repo.state.value.peers.find {it.id==id}?.avatar.orEmpty() }) { emoji -> scope.launch {repo.react(message,emoji)} } }
                                if(mine) DeliveryMark(app.submarine.core.deliveryLabel(message,repo.identity.id,uploaded),mode)
                                if(showTimes && (!lastTimeOnly || message==group.last()) && (!mine || lastTimeOnly)) Text(java.text.SimpleDateFormat("HH:mm",java.util.Locale.getDefault()).format(java.util.Date(message.base.timestamp)),style=MaterialTheme.typography.labelSmall,maxLines=1)
                            }
                        }
                    } }
                    if(pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}
