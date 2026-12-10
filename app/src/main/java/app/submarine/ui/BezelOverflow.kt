package app.submarine.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import app.submarine.core.ConnectionBezelRange
import app.submarine.net.ConnectionUptime
import kotlinx.coroutines.delay
import kotlin.math.sqrt

@Composable internal fun BezelOverflowOverlay(activeAnchor:Rect?,uptime:ConnectionUptime,resetAt:Long?,
    range:ConnectionBezelRange,modifier:Modifier=Modifier,visible:Boolean=true,riseSpeed:Float=1f) {
    Spacer(modifier.bezelOverflow(activeAnchor,uptime,resetAt,range,visible,riseSpeed))
}

internal class BezelBubbleStream {
    data class Bubble(val index:Int,val anchor:Rect,val born:Long,val riseSpeed:Float) {
        fun age(now:Long)=(now-born).coerceAtLeast(0L)*riseSpeed/(1_700f+index%13*105f)
    }

    var particles by mutableStateOf<List<Bubble>>(emptyList())
        private set
    var time by mutableLongStateOf(0L)
        private set
    private var nextSpawn=0L
    private var index=0

    fun advance(now:Long,anchor:Rect?,riseSpeed:Float=1f) {
        time=now
        val alive=if(particles.any { it.age(now)>=1f }) particles.filter { it.age(now)<1f } else particles
        when {
            anchor==null -> { nextSpawn=0L; particles=alive }
            now>=nextSpawn -> {
                val count=2+index%5
                particles=(alive+List(count) { offset ->
                    Bubble(index++,anchor,now+(offset*24L+offset*offset*4L),riseSpeed)
                }).takeLast(62)
                nextSpawn=now+((145f+index%11*15f)/riseSpeed).toLong()
            }
            alive.size!=particles.size -> particles=alive
        }
    }

    fun clear() { particles=emptyList(); nextSpawn=0L }
}

@Composable internal fun Modifier.bezelOverflow(activeAnchor:Rect?,uptime:ConnectionUptime,resetAt:Long?,
    range:ConnectionBezelRange,visible:Boolean=true,riseSpeed:Float=1f):Modifier {
    val seconds=if(visible) elapsedConnectionSeconds(uptime,resetAt) else null
    val full=seconds!=null && seconds>=range.minutes*60L
    val opacity by animateFloatAsState(if(full) 1f else 0f,tween(480),label="Porthole overflow")
    val stream=remember { BezelBubbleStream() }
    val animated=ValueAnimator.areAnimatorsEnabled()
    val originNow by rememberUpdatedState(activeAnchor)
    LaunchedEffect(full,activeAnchor!=null,animated,riseSpeed) {
        if(!full) { delay(480); stream.clear(); return@LaunchedEffect }
        if(!animated) return@LaunchedEffect
        while(originNow!=null || stream.particles.isNotEmpty()) {
            withFrameNanos { stream.advance(it/1_000_000L,originNow,riseSpeed) }
        }
    }
    var origin by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin=it.positionInRoot() }.drawWithContent {
        drawContent()
        if(!visible || opacity<=0f) return@drawWithContent
        if(animated) clipRect {
            val now=stream.time
            for(bubble in stream.particles) drawBezelBubble(bubble.anchor.translate(-origin),bubble.index,bubble.age(now),opacity)
        } else activeAnchor?.let { drawBezelOverflow(it.translate(-origin),.35f,opacity) }
    }
}

internal fun DrawScope.drawBezelOverflow(anchor:Rect,phase:Float,opacity:Float) {
    if(opacity<=0f || anchor.bottom<8.dp.toPx() || anchor.top>=size.height ||
        anchor.right<=0f || anchor.left>=size.width) return
    clipRect {
        repeat(54) { index ->
            val rise=(phase*(if(index%5==0) 2f else 1f)+index*.381966f)%1f
            drawBezelBubble(anchor,index,rise,opacity)
        }
    }
}

private fun DrawScope.drawBezelBubble(anchor:Rect,index:Int,rise:Float,opacity:Float) {
    val lane=(((index*.618034f)%1f)*2f-1f)*.96f
    val x=anchor.center.x+anchor.width*.5f*lane
    val base=anchor.center.y-anchor.height*.5f*sqrt(1f-lane*lane)
    val at=Offset(x,base-base.coerceAtLeast(0f)*(.66f+(index%8)*.047f)*rise)
    val fade=opacity*FastOutSlowInEasing.transform(minOf(1f,8f*rise,4.5f*(1f-rise)).coerceAtLeast(0f))
    val radius=(.95f+(index*7%19)*.18f).dp.toPx()*(.76f+.40f*rise)
    val stroke=maxOf(.58.dp.toPx(),radius*.24f)
    drawCircle(Color(0xff072531),radius+stroke*.3f,at,alpha=fade*.6f,style=Stroke(stroke*1.65f))
    drawCircle(Color(0xff53cde9),radius,at,alpha=fade*.25f)
    drawCircle(Color(0xffc7f7ff),radius,at,alpha=fade*.92f,style=Stroke(stroke))
    drawCircle(Color.White,radius*.25f,at-Offset(radius*.37f,radius*.38f),alpha=fade*.92f)
}
