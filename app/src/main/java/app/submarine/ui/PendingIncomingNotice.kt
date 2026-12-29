package app.submarine.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R
import app.submarine.SubmarineApp
import app.submarine.core.PendingIncoming
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest

internal const val PENDING_INCOMING_ROW="incoming-placeholder"

@Composable internal fun IncomingAttachmentProgress(active:Boolean,running:Boolean,attachment:Boolean,modifier:Modifier=Modifier,backdrop:ScrolledBackdrop?=null) {
    var shownAt by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(active,running) {
        if(!active) shownAt=null
        else if(running && shownAt==null) {
            delay(700)
            shownAt=android.os.SystemClock.elapsedRealtime()
        } else if(!running) {
            shownAt?.let { delay((600-(android.os.SystemClock.elapsedRealtime()-it)).coerceAtLeast(0)) }
            shownAt=null
        }
    }
    androidx.compose.animation.AnimatedVisibility(active && shownAt!=null,modifier=modifier,
        enter=fadeIn(tween(180))+expandVertically(tween(180)),
        exit=fadeOut(tween(180))+shrinkVertically(tween(180))) {
        val shape=RoundedCornerShape(20.dp)
        val tint=frostedTint(MaterialTheme.colorScheme.floatingSurface)
        Box(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=4.dp),contentAlignment=Alignment.Center) {
            Surface(shape=shape,modifier=Modifier.popupBackdrop(shape,backdrop),
                color=tint.copy(alpha=tint.alpha.coerceAtLeast(.82f))) {
                Row(Modifier.padding(horizontal=12.dp,vertical=6.dp),
                    horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                    if(running) CircularProgressIndicator(Modifier.size(14.dp),strokeWidth=2.dp)
                    else Spacer(Modifier.size(14.dp))
                    Text(stringResource(if(attachment) R.string.receiving_attachment else R.string.pending_message_loading),style=MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable internal fun rememberIncomingHints(chat:String):List<PendingIncoming> {
    val app=LocalContext.current.applicationContext as? SubmarineApp ?: return emptyList()
    val pending by app.pendingIncoming.items.collectAsState()
    return remember(pending,chat) { pending.filter { it.chat==chat && it.visible } }
}

@Composable internal fun rememberDelayedAttachments(chat:String,active:Boolean,
    isPresent:(String)->Boolean,visibleIds:()->Set<String>):List<PendingIncoming> {
    val app=LocalContext.current.applicationContext as? SubmarineApp ?: return emptyList()
    val all by app.pendingIncoming.completedAttachments.collectAsState()
    val items=remember(all,chat) { all.filter { it.chat==chat } }
    val present by rememberUpdatedState(isPresent)
    val visible by rememberUpdatedState(visibleIds)
    LaunchedEffect(chat,items,active) {
        if(active && items.isNotEmpty()) snapshotFlow {
            val now=visible()
            items.filter { it.id in now || !present(it.id) }.mapTo(hashSetOf()) { it.id }
        }.collectLatest { app.pendingIncoming.seenAttachments(chat,it) }
    }
    if(items.isEmpty()) return emptyList()
    val visibleNow=visibleIds()
    return items.filter { isPresent(it.id) && it.id !in visibleNow }
}

internal fun LazyListScope.pendingIncomingRows(rows:List<PendingIncoming>,appended:Pair<Set<String>,Long>,modifier:Modifier=Modifier) {
    items(rows,key={it.id},contentType={PENDING_INCOMING_ROW}) { hint ->
        Box(modifier.expandNewRow(hint.id,appended)) {
            PendingIncomingBubble(hint)
        }
    }
}

// A later attachment in the same album must never restart the row transition.
@Composable internal fun rememberRowHandoff(rowKey:String,firstId:String,hints:List<PendingIncoming>,initial:Set<String>) =
    remember(rowKey) { hints.firstOrNull { it.id==firstId && it.id !in initial } }

@Composable internal fun IncomingBubbleHandoff(hint:PendingIncoming?,content:@Composable ()->Unit) {
    if(hint==null) {
        content()
        return
    }
    val shown=remember(hint.id) { androidx.compose.animation.core.MutableTransitionState(false) }
    SideEffect { shown.targetState=true }
    val transition=androidx.compose.animation.core.rememberTransition(shown,label="Received message")
    transition.AnimatedContent(
        transitionSpec={
            (fadeIn(tween(180,delayMillis=65)) togetherWith fadeOut(tween(150)))
                .using(SizeTransform(clip=true,sizeAnimationSpec={_,_->tween(280)}))
        },contentAlignment=Alignment.TopStart
    ) { received ->
        if(received) content() else PendingIncomingBubble(hint.copy(failed=false))
    }
}

@Composable private fun PendingIncomingBubble(hint:PendingIncoming,modifier:Modifier=Modifier) {
    val app=LocalContext.current.applicationContext as? SubmarineApp
    val scope=rememberCoroutineScope()
    val shape=RoundedCornerShape(18.dp)
    Box(modifier.fillMaxWidth().padding(top=8.dp),contentAlignment=Alignment.CenterStart) {
        Surface(Modifier.messageBackdrop(shape),shape=shape,color=messageTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
            Row(Modifier.padding(10.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                if(!hint.failed) CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                Column {
                    Text(stringResource(R.string.incoming_sync_label),style=MaterialTheme.typography.labelSmall,
                        color=MaterialTheme.colorScheme.primary)
                    Text(stringResource(when {
                        hint.failed -> R.string.pending_message_failed
                        hint.attachment -> R.string.receiving_attachment
                        else -> R.string.pending_message_loading
                    }),
                        style=MaterialTheme.typography.bodySmall)
                }
                if(hint.failed && app!=null) FilledTonalButton(onClick={
                    if(app.pendingIncoming.retry(hint.chat,hint.id)) scope.launch {
                        try { app.disk.syncOnce() }
                        catch(e:CancellationException) { throw e }
                        catch(_:Exception) { /* The load timer exposes failure and retry. */ }
                    }
                }) { Text(stringResource(R.string.pending_message_retry)) }
            }
        }
    }
}
