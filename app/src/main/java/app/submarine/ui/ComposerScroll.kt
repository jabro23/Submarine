package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.constrainHeight

/** Apply the growing transcript's offset before LazyColumn measures the same frame. */
internal class RadioScrollAnchor {
    private var height by mutableStateOf<(() -> Int)?>(null)
    private var previous=0

    fun start(current:()->Int) {
        previous=current()
        height=current
    }

    fun stop() { height=null }

    fun beforeMeasure(list:LazyListState) {
        val next=height?.invoke() ?: return
        val delta=next-previous
        previous=next
        if(delta>0) Snapshot.withoutReadObservation {
            if(!list.isScrollInProgress && list.layoutInfo.totalItemsCount>0)
                list.requestScrollToItem(list.firstVisibleItemIndex,list.firstVisibleItemScrollOffset+delta)
        }
    }
}

internal fun Modifier.anchorRadio(list:LazyListState,anchor:RadioScrollAnchor):Modifier = layout { measurable,constraints ->
    anchor.beforeMeasure(list)
    val child=measurable.measure(constraints)
    layout(child.width,child.height) { child.placeRelative(0,0) }
}

internal class SendViewport {
    var height by mutableIntStateOf(0)
        private set
    var interrupted=false
        private set

    fun start(list:LazyListState,atTail:Boolean) {
        interrupted=false
        height=if(atTail && !list.isScrollInProgress) list.layoutInfo.viewportSize.height else 0
    }

    fun finish():Boolean {
        height=0
        val resume=!interrupted
        interrupted=false
        return resume
    }

    fun interrupt() {
        if(height>0) interrupted=true
        height=0
    }
}

@Composable internal fun rememberSendViewport(list:LazyListState,busy:Boolean):SendViewport {
    val hold=remember(list) { SendViewport() }
    LaunchedEffect(list) {
        list.interactionSource.interactions.collect { event ->
            if(event is androidx.compose.foundation.interaction.DragInteraction.Start) hold.interrupt()
        }
    }
    LaunchedEffect(hold.height,busy) {
        if(hold.height>0 && !busy) {
            // Allow the history projection to catch up after the repository commit.
            kotlinx.coroutines.delay(750)
            hold.finish()
        }
    }
    return hold
}

/** Apply the viewport delta in the same measure pass as the composer resize. */
internal fun Modifier.followComposer(list: LazyListState,tailIndex:Int=-1,hold:SendViewport?=null): Modifier = layout { measurable, constraints ->
    val heldHeight=hold?.height ?: 0
    val height=if(heldHeight>0) minOf(heldHeight,constraints.maxHeight) else constraints.maxHeight
    Snapshot.withoutReadObservation {
        val previous = list.layoutInfo
        val delta = previous.viewportSize.height - height
        if (delta != 0 && previous.viewportSize.height > 0 && !list.isScrollInProgress) {
            val last = previous.visibleItemsInfo.lastOrNull()
            val visibleEnd = previous.viewportEndOffset - previous.afterContentPadding
            if (last != null && last.index == previous.totalItemsCount - 1 &&
                last.offset + last.size - visibleEnd <= 72.dp.roundToPx()) {
                if(delta>0 || tailIndex<previous.totalItemsCount) {
                    list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset + delta)
                }
            }
        }
    }
    val child = measurable.measure(constraints.copy(minHeight=minOf(constraints.minHeight,height),maxHeight=height))
    layout(child.width, constraints.constrainHeight(child.height)) { child.placeRelative(0, 0) }
}

/** Wait until the committed message and footer belong to the measured list before jumping. */
internal suspend fun LazyListState.scrollToSentTail(index:Int) {
    snapshotFlow { layoutInfo.totalItemsCount==index+1 && !isScrollInProgress }.first { it }
    scrollToItem(index)
}

/** Keep the tail anchored through media and reaction layout changes without starting a scroll gesture. */
internal suspend fun LazyListState.followGrowingTail(index:Int,following:()->Boolean) {
    snapshotFlow {
        layoutInfo.takeIf { following() && !isScrollInProgress && canScrollForward }
    }.collect { layout ->
        if(layout!=null && following() && !isScrollInProgress && canScrollForward) {
            val last=layout.visibleItemsInfo.lastOrNull()
            if(last?.index==index) {
                val overflow=last.offset+last.size+layout.afterContentPadding-layout.viewportEndOffset
                if(overflow>0) requestScrollToItem(firstVisibleItemIndex,firstVisibleItemScrollOffset+overflow)
            } else if(index<layout.totalItemsCount) requestScrollToItem(index)
        }
    }
}

private val latestMessagesButtonSize=48.dp

// Reserve space for pending targets even when an overlay or selection blocks interaction.
@Composable internal fun historyJumpInset(history:Boolean,reactions:Int,attachments:Int):Dp {
    val count=if(history) (if(reactions>0) 1 else 0)+(if(attachments>0) 1 else 0) else 0
    return animateDpAsState(50.dp*count,tween(220),label="History jump button space").value
}

@Composable internal fun ConversationJumpButtons(
    showLatest:Boolean,pending:Int,compact:Boolean,reactionCount:Int,showReactions:Boolean,reactionsEnabled:Boolean,
    modifier:Modifier=Modifier,jumpToReaction:()->Unit,attachmentCount:Int=0,
    jumpToAttachment:()->Unit={},jumpToLatest:()->Unit
) {
    val reactionInset by animateDpAsState(
        if(showLatest) latestMessagesButtonSize+6.dp else 0.dp,tween(220),label="Unread reactions position")
    Box(modifier,contentAlignment=Alignment.BottomEnd) {
        val attachmentInset by animateDpAsState(
            reactionInset+if(showReactions && reactionCount>0) 50.dp else 0.dp,tween(220),label="Attachment jump position")
        AnimatedVisibility(showReactions && attachmentCount>0,Modifier.padding(bottom=attachmentInset),
            enter=fadeIn(tween(190))+slideInVertically(tween(220)) { it/4 },
            exit=fadeOut(tween(190))+slideOutVertically(tween(220)) { it/4 }) {
            Surface(onClick=jumpToAttachment,enabled=reactionsEnabled,shape=CircleShape,
                modifier=Modifier.height(44.dp).conversationControlBackdrop(),
                color=frostedTint(MaterialTheme.colorScheme.floatingSurface)) {
                Row(Modifier.padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Outlined.AttachFile,androidx.compose.ui.res.stringResource(app.submarine.R.string.storage_delayed_attachments),Modifier.size(20.dp))
                    Text(attachmentCount.toString(),style=MaterialTheme.typography.labelLarge)
                }
            }
        }
        UnreadReactionsButton(reactionCount,showReactions,reactionsEnabled,Modifier.padding(bottom=reactionInset),jumpToReaction)
        LatestMessagesButton(showLatest,pending,compact,enabled=reactionsEnabled,jump=jumpToLatest)
    }
}

@Composable internal fun LatestMessagesButton(visible:Boolean,pending:Int,compact:Boolean,modifier:Modifier=Modifier,enabled:Boolean=true,jump:()->Unit) {
    val obstacles=LocalPlayerObstacles.current
    val expanded by androidx.compose.animation.core.animateFloatAsState(
        if(compact || pending==0) 0f else 1f,tween(220),label="Latest messages button width")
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
    val endInset=lerp((latestMessagesButtonSize-24.dp)/2,right,expanded)
    val startInset=lerp(0.dp,left,expanded)
    val label=if(pending>0) "К новым сообщениям · $pending" else "К последним сообщениям"
    AnimatedVisibility(visible,modifier,
        enter=fadeIn(tween(190))+slideInVertically(tween(220)) { it/4 },
        exit=fadeOut(tween(190))+slideOutVertically(tween(220)) { it/4 }) {
        DisposableEffect(obstacles) { onDispose { obstacles?.scrollBounds=null } }
        Surface(shape=CircleShape,
            modifier=Modifier.height(latestMessagesButtonSize).width(lerp(latestMessagesButtonSize,regularWidth,expanded)).conversationControlBackdrop()
                .clickable(enabled=enabled,role=Role.Button,onClick=jump)
                .onGloballyPositioned { obstacles?.scrollBounds=it.boundsInWindow() },
            color=frostedTint(MaterialTheme.colorScheme.floatingSurface),contentColor=MaterialTheme.colorScheme.onSurface) {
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
