package app.submarine.ui

import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext

internal data class ChatScrollPosition(val list: LazyListState, val openedAtEnd: Boolean)

@Composable internal fun rememberChatScrollPosition(id: String, keys: List<String>): ChatScrollPosition = key(id) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("chat-scroll", Context.MODE_PRIVATE) }
    val anchor = remember { prefs.getString("$id.key", null) }
    val index = remember {
        val found = keys.indexOf(anchor)
        if (found >= 0) found else prefs.getInt("$id.index", 0).coerceIn(0, keys.lastIndex.coerceAtLeast(0))
    }
    val list = rememberLazyListState(index, remember { prefs.getInt("$id.offset", 0) })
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
