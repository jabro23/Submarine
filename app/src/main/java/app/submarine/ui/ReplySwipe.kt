package app.submarine.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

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
                // Observe the movement before nested message tap handlers and the vertical list.
                // Claim only a deliberate horizontal swipe in the reply direction.
                val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
                val reply=resolve(down.position) ?: return@awaitEachGesture
                var dragging=false
                var accepted=false
                while(true) {
                    val event=awaitPointerEvent(PointerEventPass.Initial)
                    val change=event.changes.firstOrNull { it.id==down.id } ?: break
                    if(event.changes.any { it.id!=down.id && it.pressed } || change.isConsumed) break
                    if(!change.pressed) {
                        if(dragging) {
                            change.consume()
                            accepted=shared.displacement>=threshold
                        }
                        break
                    }
                    val delta=change.position-down.position
                    if(!dragging) {
                        val slop=viewConfiguration.touchSlop
                        if(abs(delta.y)>slop && abs(delta.y)>=abs(delta.x)) break
                        if(abs(delta.x)>slop && abs(delta.x)>abs(delta.y)) {
                            if(delta.x*direction<=0f) break
                            shared.animation?.cancel()
                            shared.row=row
                            shared.owner=key
                            dragging=true
                        } else {
                            val final=awaitPointerEvent(PointerEventPass.Final)
                            if(final.changes.firstOrNull { it.id==down.id }?.isConsumed==true) break
                        }
                    }
                    if(dragging) {
                        shared.displacement=(delta.x*direction).coerceIn(0f,threshold)
                        change.consume()
                    }
                }
                if(!dragging) return@awaitEachGesture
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
