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
    range:ConnectionBezelRange,modifier:Modifier=Modifier,visible:Boolean=true,riseSpeed:Float=1f,extraShoals:Boolean=false) {
    Spacer(modifier.bezelOverflow(activeAnchor,uptime,resetAt,range,visible,riseSpeed,extraShoals))
}

internal class BezelBubbleStream(private val extraShoals:Boolean=false) {
    data class Bubble(val index:Int,val anchor:Rect,val born:Long,val riseSpeed:Float,val shoalLane:Float?=null) {
        fun age(now:Long)=(now-born).coerceAtLeast(0L)*riseSpeed/(1_700f+index%13*105f)
    }

    var particles by mutableStateOf<List<Bubble>>(emptyList())
        private set
    var time by mutableLongStateOf(0L)
        private set
    private var nextSpawn=0L
    private var nextShoal=0L
    private var index=0
    private var shoal=0

    fun advance(now:Long,anchor:Rect?,riseSpeed:Float=1f) {
        time=now
        val alive=if(anchor==null || particles.any { it.age(now)>=1f }) {
            particles.filter { it.age(now)<1f && (anchor!=null || it.born<=now) }
        } else particles
        if(anchor==null) {
            nextSpawn=0L
            nextShoal=0L
            particles=alive
            return
        }
        if(now<nextSpawn && (!extraShoals || now<nextShoal)) {
            if(alive.size!=particles.size) particles=alive
            return
        }
        val new=buildList {
            if(now>=nextSpawn) {
                repeat(2+index%5) { offset -> add(Bubble(index++,anchor,now+(offset*24L+offset*offset*4L),riseSpeed)) }
                nextSpawn=now+((145f+index%11*15f)/riseSpeed).toLong()
            }
            if(extraShoals && now>=nextShoal) {
                val wave=shoal++
                val lane=(wave*.381966f%1f)*1.66f-.83f
                repeat(5+wave%5) { offset ->
                    val variant=wave*17+offset
                    val spread=((variant*.618034f)%1f-.5f)*.24f
                    add(Bubble(variant,anchor,now+35L+offset*15L+offset*offset*2L,riseSpeed*1.12f,
                        (lane+spread).coerceIn(-.96f,.96f)))
                }
                nextShoal=now+((280f+wave%7*28f)/riseSpeed).toLong()
            }
        }
        particles=(alive+new).takeLast(if(extraShoals)110 else 62)
    }

    fun clear() { particles=emptyList(); nextSpawn=0L; nextShoal=0L }
}

@Composable internal fun Modifier.bezelOverflow(activeAnchor:Rect?,uptime:ConnectionUptime,resetAt:Long?,
    range:ConnectionBezelRange,visible:Boolean=true,riseSpeed:Float=1f,extraShoals:Boolean=false):Modifier {
    val seconds=if(visible) elapsedConnectionSeconds(uptime,resetAt) else null
    val full=seconds!=null && seconds>=range.minutes*60L
    val opacity by animateFloatAsState(if(full) 1f else 0f,tween(480),label="Porthole overflow")
    val stream=remember(extraShoals) { BezelBubbleStream(extraShoals) }
    val animated=ValueAnimator.areAnimatorsEnabled()
    val originNow by rememberUpdatedState(activeAnchor)
    LaunchedEffect(full,activeAnchor!=null,animated,riseSpeed,stream) {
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
            for(bubble in stream.particles) if(bubble.born<=now) {
                drawBezelBubble(bubble.anchor.translate(-origin),bubble.index,bubble.age(now),opacity,bubble.shoalLane)
            }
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

private fun DrawScope.drawBezelBubble(anchor:Rect,index:Int,rise:Float,opacity:Float,shoalLane:Float?=null) {
    val lane=shoalLane ?: (((index*.618034f)%1f)*2f-1f)*.96f
    val x=anchor.center.x+anchor.width*.5f*lane
    val base=anchor.center.y-anchor.height*.5f*sqrt(1f-lane*lane)
    val at=Offset(x,base-base.coerceAtLeast(0f)*(.66f+(index%8)*.047f)*rise)
    val fade=opacity*FastOutSlowInEasing.transform(minOf(1f,8f*rise,4.5f*(1f-rise)).coerceAtLeast(0f))
    val baseRadius=if(shoalLane==null) .95f+(index*7%19)*.18f else .58f+(index*7%11)*.11f
    val radius=baseRadius.dp.toPx()*(.76f+.40f*rise)
    val stroke=maxOf((if(shoalLane==null) .58.dp else .38.dp).toPx(),radius*.24f)
    drawCircle(Color(0xff072531),radius+stroke*.3f,at,alpha=fade*.6f,style=Stroke(stroke*1.65f))
    drawCircle(Color(0xff53cde9),radius,at,alpha=fade*.25f)
    drawCircle(Color(0xffc7f7ff),radius,at,alpha=fade*.92f,style=Stroke(stroke))
    drawCircle(Color.White,radius*.25f,at-Offset(radius*.37f,radius*.38f),alpha=fade*.92f)
}
