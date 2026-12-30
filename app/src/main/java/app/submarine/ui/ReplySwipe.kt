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
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs

internal class ReplySwipeMotion(val historyManaged:Boolean=false) {
    var owner by mutableStateOf<Any?>(null)
    var row:Any?=null
    var displacement by mutableFloatStateOf(0f)
    var animation:Job?=null
    var viewport:LayoutCoordinates?=null
    val targets=mutableMapOf<Any,ReplySwipeRow>()
    val reactionStrips=mutableMapOf<Any,LayoutCoordinates>()
}

private fun LayoutCoordinates.containsPoint(viewport:LayoutCoordinates,point:Offset):Boolean {
    if(!isAttached) return false
    val local=localPositionOf(viewport,point)
    return local.x>=0f && local.y>=0f && local.x<size.width && local.y<size.height
}

internal fun Modifier.reactionSwipeArea(motion:ReplySwipeMotion?):Modifier {
    if(motion==null) return this
    return composed {
        val key=remember { Any() }
        DisposableEffect(motion,key) {
            onDispose { motion.reactionStrips.remove(key) }
        }
        Modifier.onGloballyPositioned { motion.reactionStrips[key]=it }
    }
}

internal class ReplySwipeRow(
    val coordinates:LayoutCoordinates,
    val run:Any,
    val direction:Float,
    val resolve:(Offset)->(()->Unit)?
)

private class ReplySwipeHit(val row:Any,val run:Any,val direction:Float,val reply:()->Unit)

internal fun Modifier.replySwipe(mine:Boolean,reply:(()->Unit)?,motion:ReplySwipeMotion?=null,run:Any?=null):Modifier =
    replySwipeTarget(mine,reply!=null,motion,run) { reply }

internal fun Modifier.replySwipeTarget(mine:Boolean,enabled:Boolean,motion:ReplySwipeMotion?=null,run:Any?=null,target:(Offset)->(()->Unit)?):Modifier {
    if(!enabled) return this
    return composed {
        val resolve by rememberUpdatedState(target)
        val shared=motion ?: remember { ReplySwipeMotion() }
        val row=remember { Any() }
        val key=run ?: row
        val direction=if(mine) -1f else 1f
        DisposableEffect(shared,key,direction) {
            onDispose {
                shared.targets.remove(row)
                if(shared.row===row) {
                    shared.animation?.cancel()
                    shared.owner=null
                    shared.row=null
                }
            }
        }
        val gesture=if(shared.historyManaged) {
            Modifier.onGloballyPositioned { coordinates ->
                shared.targets[row]=ReplySwipeRow(coordinates,key,direction) { point -> resolve(point) }
            }
        } else {
            Modifier.replySwipeGesture(shared,key) { point ->
                resolve(point)?.let { ReplySwipeHit(row,key,direction,it) }
            }
        }
        gesture.graphicsLayer { translationX=if(shared.owner==key) shared.displacement*direction else 0f }
    }
}

/** Resolve the bubble under the initial touch and recognize the gesture before child tap handlers. */
internal fun Modifier.replySwipeHistory(motion:ReplySwipeMotion):Modifier = composed {
    Modifier.onGloballyPositioned { motion.viewport=it }
        .replySwipeGesture(motion,motion) { point ->
            val viewport=motion.viewport?.takeIf { it.isAttached } ?: return@replySwipeGesture null
            // The history sees Initial before the horizontal scroller. Reserve the entire
            // gesture at touch-down, including at either end of the reaction strip.
            if(motion.reactionStrips.values.any { it.containsPoint(viewport,point) }) return@replySwipeGesture null
            motion.targets.entries.firstNotNullOfOrNull { (row,target) ->
                val coordinates=target.coordinates
                if(!coordinates.isAttached) return@firstNotNullOfOrNull null
                val local=coordinates.localPositionOf(viewport,point)
                if(local.x<0f || local.y<0f || local.x>=coordinates.size.width || local.y>=coordinates.size.height)
                    return@firstNotNullOfOrNull null
                target.resolve(local)?.let { ReplySwipeHit(row,target.run,target.direction,it) }
            }
        }
}

private fun Modifier.replySwipeGesture(
    shared:ReplySwipeMotion,
    gestureKey:Any,
    target:(Offset)->ReplySwipeHit?
):Modifier = composed {
    val dpi=LocalContext.current.resources.displayMetrics.xdpi
    val threshold=dpi / 25.4f * 5f
    val resolve by rememberUpdatedState(target)
    val scope=rememberCoroutineScope()
    pointerInput(threshold,shared,gestureKey) {
        awaitEachGesture {
            val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
            val hit=resolve(down.position) ?: return@awaitEachGesture
            var dragging=false
            var accepted=false
            while(true) {
                val event=awaitPointerEvent(PointerEventPass.Initial)
                val change=event.changes.firstOrNull { it.id==down.id } ?: break
                if(event.changes.any { it.id!=down.id && it.pressed } || change.isConsumed) break
                if(!change.pressed) {
                    if(dragging && shared.row===hit.row) {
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
                        if(delta.x*hit.direction<=0f) break
                        shared.animation?.cancel()
                        shared.row=hit.row
                        shared.owner=hit.run
                        dragging=true
                    }
                }
                if(dragging) {
                    if(shared.row!==hit.row) break
                    shared.displacement=(delta.x*hit.direction).coerceIn(0f,threshold)
                    change.consume()
                }
            }
            if(!dragging || shared.row!==hit.row) return@awaitEachGesture
            shared.animation=scope.launch {
                animate(shared.displacement,0f,animationSpec=tween(170)) { value,_ -> shared.displacement=value }
                shared.owner=null
                shared.row=null
            }
            if(accepted) hit.reply()
        }
    }
}
