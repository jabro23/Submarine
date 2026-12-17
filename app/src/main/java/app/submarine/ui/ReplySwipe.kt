package app.submarine.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal class ReplySwipeMotion {
    var owner by mutableStateOf<Any?>(null)
    var row:Any?=null
    var displacement by mutableFloatStateOf(0f)
    var animation:Job?=null
}

internal fun Modifier.replySwipe(mine:Boolean,reply:(()->Unit)?,motion:ReplySwipeMotion?=null,run:Any?=null):Modifier =
    replySwipeTarget(mine,reply!=null,motion,run) { reply }

internal fun Modifier.replySwipeTarget(mine:Boolean,enabled:Boolean,motion:ReplySwipeMotion?=null,run:Any?=null,target:(Offset)->(()->Unit)?):Modifier {
    if(!enabled) return this
    return composed {
        val dpi=LocalContext.current.resources.displayMetrics.xdpi
        val threshold=dpi / 25.4f * 5f
        val direction=if(mine) -1f else 1f
        val resolve by rememberUpdatedState(target)
        val scope=rememberCoroutineScope()
        val shared=motion ?: remember { ReplySwipeMotion() }
        val row=remember { Any() }
        val key=run ?: row
        DisposableEffect(shared,key) {
            onDispose {
                if(shared.row===row) {
                    shared.animation?.cancel()
                    shared.owner=null
                    shared.row=null
                }
            }
        }
        pointerInput(direction,threshold,shared,key) {
            awaitEachGesture {
                val down=awaitFirstDown(requireUnconsumed=false)
                val reply=resolve(down.position) ?: return@awaitEachGesture
                var start=0f
                val drag=awaitHorizontalTouchSlopOrCancellation(down.id) { change,over ->
                    if(over*direction>0f) {
                        change.consume()
                        start=over*direction+viewConfiguration.touchSlop
                    }
                } ?: return@awaitEachGesture
                shared.animation?.cancel()
                shared.row=row
                shared.owner=key
                shared.displacement=start.coerceAtMost(threshold)
                val released=horizontalDrag(drag.id) { change ->
                    shared.displacement=(shared.displacement+change.positionChange().x*direction).coerceIn(0f,threshold)
                    change.consume()
                }
                val accepted=released && shared.displacement>=threshold
                shared.animation=scope.launch {
                    animate(shared.displacement,0f,animationSpec=tween(170)) { value,_ -> shared.displacement=value }
                    shared.owner=null
                    shared.row=null
                }
                if(accepted) reply()
            }
        }.graphicsLayer { translationX=if(shared.owner==key) shared.displacement*direction else 0f }
    }
}
