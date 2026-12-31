package app.submarine.ui

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal data class ChatScrollPosition(val list: LazyListState, val openedAtEnd: Boolean)

@Composable internal fun rememberVisibleHistoryRows(list:LazyListState):State<IntRange> = remember(list) {
    derivedStateOf(structuralEqualityPolicy()) {
        val rows=list.layoutInfo.visibleItemsInfo
        val first=rows.firstOrNull()?.index ?: 0
        val last=rows.lastOrNull()?.index ?: -1
        first..last
    }
}

private const val HISTORY_WINDOW_SIZE=96

internal class HistoryWindow(initial:Int) {
    var first by mutableIntStateOf(initial)
        private set

    fun prepend() {
        // The lazy list keeps the visible row by its stable key while the gesture is active.
        first=(first-HISTORY_WINDOW_SIZE).coerceAtLeast(0)
    }

    suspend fun jump(list:LazyListState,index:Int,size:Int,shortAnimation:Boolean=false) {
        val start=first.coerceAtMost((size-1).coerceAtLeast(0))
        if(index<start) {
            first=(index-HISTORY_WINDOW_SIZE/2).coerceAtLeast(0)
            withTimeoutOrNull(500) { snapshotFlow { list.layoutInfo.totalItemsCount }.first { it>=size-first } }
            list.scrollToItem(index-first)
        } else if(shortAnimation) list.animateNearbyHistoryJump(index-start)
        else list.animateScrollToItem(index-start)
    }
}

/** Keep distant jumps from measuring and drawing a long run of intermediate rows. */
internal suspend fun LazyListState.animateNearbyHistoryJump(index:Int) {
    val visible=layoutInfo.visibleItemsInfo
    val first=visible.firstOrNull()?.index ?: firstVisibleItemIndex
    val last=visible.lastOrNull()?.index ?: first
    when {
        index>last+6 -> scrollToItem(index-2)
        index<first-6 -> scrollToItem((index+2).coerceAtMost(layoutInfo.totalItemsCount-1))
    }
    animateScrollToItem(index)
}

@Composable internal fun rememberHistoryWindow(id:String,keys:List<String>):HistoryWindow {
    val context=LocalContext.current
    return remember(id) {
        val anchor=context.getSharedPreferences("chat-scroll",Context.MODE_PRIVATE).getString("$id.key",null)
        val index=if(anchor==null) -1 else keys.indexOf(anchor)
        HistoryWindow(minOf((keys.size-HISTORY_WINDOW_SIZE).coerceAtLeast(0),
            if(index<0) keys.size else (index-HISTORY_WINDOW_SIZE/2).coerceAtLeast(0)))
    }
}

@Composable internal fun LoadOlderHistory(window:HistoryWindow,list:LazyListState) {
    LaunchedEffect(window,list) {
        snapshotFlow { window.first>0 && list.layoutInfo.totalItemsCount>0 &&
            list.firstVisibleItemIndex<=16 }.collect { atBeginning ->
            if(atBeginning) {
                val previous=window.first
                val index=list.firstVisibleItemIndex
                val offset=list.firstVisibleItemScrollOffset
                window.prepend()
                // An explicit scroll request can clear Compose's key anchor for the next layout.
                // Restore it by index when idle, without interrupting an active drag or fling.
                if(!list.isScrollInProgress) {
                    list.requestScrollToItem(index+(previous-window.first),offset)
                }
            }
        }
    }
}

@Composable internal fun rememberChatScrollPosition(id:String,keys:List<String>,endIndex:Int=keys.size):ChatScrollPosition = key(id) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("chat-scroll", Context.MODE_PRIVATE) }
    val anchor = remember { prefs.getString("$id.key", null) }
    val index = remember {
        val found = keys.indexOf(anchor)
        when {
            anchor==null -> endIndex
            found>=0 -> found
            else -> prefs.getInt("$id.index",0).coerceIn(0,keys.lastIndex.coerceAtLeast(0))
        }
    }
    val list = rememberLazyListState(index, remember { if(anchor==null) 0 else prefs.getInt("$id.offset",0) })
    DisposableEffect(list) {
        onDispose {
            val first = list.firstVisibleItemIndex
            val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }
            val stableKey = item?.key as? String
            if (item != null) {
                val edit = prefs.edit()
                if (list.canScrollForward && stableKey != null) {
                    edit.putString("$id.key", stableKey).putInt("$id.index", first)
                        .putInt("$id.offset", list.firstVisibleItemScrollOffset)
                } else edit.remove("$id.key").remove("$id.index").remove("$id.offset")
                edit.apply()
            }
        }
    }
    ChatScrollPosition(list, anchor == null)
}

@Composable internal fun Modifier.revealMeasuredHistory(list:LazyListState):Modifier {
    val media=LocalHistoryMediaWork.current
    val alpha=remember(list) { Animatable(0f) }
    LaunchedEffect(list) {
        snapshotFlow { list.layoutInfo.visibleItemsInfo.isNotEmpty() }.first { it }
        // The first pass may still be using the old composer height and a provisional tail.
        // Wait for two matching layouts, with a bound for animated or continuously updated rows.
        var previous=list.layoutInfo
        var stableFrames=0
        withTimeoutOrNull(380) {
            while(stableFrames<2 && !list.isScrollInProgress) {
                withFrameNanos { }
                val current=list.layoutInfo
                val unchanged=previous.viewportSize==current.viewportSize &&
                    previous.totalItemsCount==current.totalItemsCount &&
                    previous.visibleItemsInfo.size==current.visibleItemsInfo.size &&
                    previous.visibleItemsInfo.indices.all { i ->
                        val before=previous.visibleItemsInfo[i]
                        val after=current.visibleItemsInfo[i]
                        before.key==after.key && before.offset==after.offset && before.size==after.size
                    }
                stableFrames=if(unchanged && media?.pendingVideoSizes?.isNotEmpty()!=true) stableFrames+1 else 0
                previous=current
            }
        }
        media?.opening=false
        alpha.animateTo(1f,tween(100))
    }
    return graphicsLayer { this.alpha=alpha.value }
}
