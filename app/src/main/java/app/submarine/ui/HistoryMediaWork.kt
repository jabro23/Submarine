package app.submarine.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import app.submarine.data.MediaPreviewWork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal val LocalHistoryMediaWork=staticCompositionLocalOf<MediaPreviewWork?> { null }

@Composable internal fun rememberHistoryMediaWork(list:LazyListState):MediaPreviewWork {
    val work=remember(list) { MediaPreviewWork(initiallyIdle=false) }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress }.collectLatest { scrolling ->
            if(!scrolling) delay(250)
            work.setIdle(!scrolling)
        }
    }
    return work
}
