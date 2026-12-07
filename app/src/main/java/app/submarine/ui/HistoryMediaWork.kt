package app.submarine.ui

import android.app.ActivityManager
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import app.submarine.core.ScrollMediaMode
import app.submarine.data.MediaPreviewWork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal val LocalHistoryMediaWork=staticCompositionLocalOf<MediaPreviewWork?> { null }

@Composable internal fun rememberHistoryMediaWork(list:LazyListState,mode:ScrollMediaMode):MediaPreviewWork {
    val context=LocalContext.current
    val limited=remember(context) {
        val manager=context.getSystemService(ActivityManager::class.java)
        manager!=null && (manager.isLowRamDevice || manager.memoryClass<=192)
    }
    val pause=mode==ScrollMediaMode.PAUSE || mode==ScrollMediaMode.AUTO && limited
    val work=remember(list,pause) { MediaPreviewWork(initiallyIdle=!pause) }
    LaunchedEffect(list,work,pause) {
        if(!pause) return@LaunchedEffect
        snapshotFlow { list.isScrollInProgress }.collectLatest { scrolling ->
            if(!scrolling) delay(250)
            work.setIdle(!scrolling)
        }
    }
    return work
}
