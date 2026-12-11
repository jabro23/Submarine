package app.submarine.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.R
import app.submarine.core.UnreadReaction
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

@Composable internal fun offscreenReactions(
    repo:Repository,chat:String,list:LazyListState,reactions:List<UnreadReaction>,active:Boolean,
    topOverlap:Dp,bottomOverlap:Dp,idsForRow:(Any)->List<String>
):List<UnreadReaction> {
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val focused=LocalWindowInfo.current.isWindowFocused
    val currentReactions by rememberUpdatedState(reactions)
    val rowMessages by rememberUpdatedState(idsForRow)
    val density=LocalDensity.current
    val topInset=with(density) { topOverlap.roundToPx() }
    val bottomInset=with(density) { bottomOverlap.roundToPx() }
    val minimumVisible=with(density) { 26.dp.roundToPx() }
    val visible by remember(list,topInset,bottomInset,minimumVisible) {
        derivedStateOf<Set<UnreadReaction>> {
            if(currentReactions.isEmpty()) emptySet()
            else {
                val layout=list.layoutInfo
                val top=layout.viewportStartOffset+topInset
                val bottom=layout.viewportEndOffset-bottomInset
                val messages=layout.visibleItemsInfo.asSequence().filter { item ->
                    item.size>0 && minOf(bottom,item.offset+item.size)-maxOf(top,item.offset)>=minOf(item.size,minimumVisible)
                }.flatMap { rowMessages(it.key).asSequence() }.toHashSet()
                currentReactions.filterTo(hashSetOf()) { it.message in messages }
            }
        }
    }
    LaunchedEffect(repo,chat,list,active,focused,lifecycle,topInset,bottomInset,reactions.isNotEmpty()) {
        if(!active || !focused || reactions.isEmpty()) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { if(list.isScrollInProgress) emptySet() else visible }.collectLatest { shown ->
                if(shown.isEmpty()) return@collectLatest
                delay(400)
                try { repo.seeReactions(chat,shown) }
                catch(e:CancellationException) { throw e }
                catch(e:Exception) { android.util.Log.w("Submarine","Cannot mark reactions as seen",e) }
            }
        }
    }
    return reactions.filterNot { it in visible }
}

@Composable internal fun UnreadReactionsButton(count:Int,visible:Boolean,enabled:Boolean,modifier:Modifier=Modifier,jump:()->Unit) {
    var displayed by remember { mutableIntStateOf(count) }
    SideEffect { if(count>0) displayed=count }
    val currentCount=count.takeIf { it>0 } ?: displayed
    val label=stringResource(R.string.unread_reactions_button,currentCount)
    AnimatedVisibility(visible && count>0,modifier=modifier,
        enter=expandVertically(tween(220),expandFrom=Alignment.Bottom,clip=false)+fadeIn(tween(200))+scaleIn(tween(220),initialScale=.9f),
        exit=shrinkVertically(tween(200),shrinkTowards=Alignment.Bottom,clip=false)+fadeOut(tween(160))) {
        Surface(onClick=jump,enabled=enabled,shape=CircleShape,
            modifier=Modifier.height(44.dp).conversationControlBackdrop()
                .semantics { contentDescription=label },
            color=frostedTint(MaterialTheme.colorScheme.floatingSurface)) {
            Row(Modifier.padding(horizontal=12.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Filled.Favorite,null,Modifier.size(19.dp),tint=MaterialTheme.colorScheme.error)
                AnimatedContent(currentCount,transitionSpec={
                    fadeIn(tween(170)) togetherWith fadeOut(tween(120))
                },label="Unread reactions count") { number ->
                    Text(if(number>99) "99+" else number.toString(),Modifier.clearAndSetSemantics {},
                        style=MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
}
