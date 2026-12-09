package app.submarine.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import kotlin.math.sqrt

@Composable internal fun BezelOverflowOverlay(activeAnchor:Rect?,uptime:ConnectionUptime,resetAt:Long?,
    range:ConnectionBezelRange,modifier:Modifier=Modifier) {
    Spacer(modifier.bezelOverflow(activeAnchor,uptime,resetAt,range))
}

@Composable internal fun Modifier.bezelOverflow(activeAnchor:Rect?,uptime:ConnectionUptime,resetAt:Long?,
    range:ConnectionBezelRange):Modifier {
    val seconds=if(activeAnchor!=null) elapsedConnectionSeconds(uptime,resetAt) else null
    val full=activeAnchor!=null && seconds!=null && seconds>=range.minutes*60L
    val opacity by animateFloatAsState(if(full) 1f else 0f,tween(480),label="Porthole overflow")
    var lastAnchor by remember { mutableStateOf<Rect?>(null) }
    SideEffect { if(activeAnchor!=null) lastAnchor=activeAnchor }
    val anchor=activeAnchor ?: lastAnchor ?: return this
    if(!full && opacity<=0f) return this
    val phase=if(ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label="Porthole bubble stream").animateFloat(0f,1f,
            infiniteRepeatable(tween(4200,easing=LinearEasing)),label="Bubble rise")
    } else null
    var origin by remember { mutableStateOf(Offset.Zero) }
    return onGloballyPositioned { origin=it.positionInRoot() }.drawWithContent {
        drawContent()
        drawBezelOverflow(anchor.translate(-origin),phase?.value ?: .35f,opacity)
    }
}

internal fun DrawScope.drawBezelOverflow(anchor:Rect,phase:Float,opacity:Float) {
    if(opacity<=0f || anchor.bottom<8.dp.toPx() || anchor.top>=size.height ||
        anchor.right<=0f || anchor.left>=size.width) return
    clipRect {
        repeat(54) { index ->
            val rise=(phase*(if(index%5==0) 2f else 1f)+index*.381966f)%1f
            // Every bubble keeps its own horizontal position on the upper rim.
            val lane=(((index*.618034f)%1f)*2f-1f)*.96f
            val x=anchor.center.x+anchor.width*.5f*lane
            val base=anchor.center.y-anchor.height*.5f*sqrt(1f-lane*lane)
            val at=Offset(x,base-base.coerceAtLeast(0f)*(.66f+(index%8)*.047f)*rise)
            val fade=opacity*FastOutSlowInEasing.transform(minOf(1f,8f*rise,4.5f*(1f-rise)))
            val radius=(1.35f+index%7*.43f).dp.toPx()*(.72f+.47f*rise)
            val stroke=maxOf(.58.dp.toPx(),radius*.24f)
            drawCircle(Color(0xff072531),radius+stroke*.3f,at,alpha=fade*.6f,style=Stroke(stroke*1.65f))
            drawCircle(Color(0xff53cde9),radius,at,alpha=fade*.25f)
            drawCircle(Color(0xffc7f7ff),radius,at,alpha=fade*.92f,style=Stroke(stroke))
            drawCircle(Color.White,radius*.25f,at-Offset(radius*.37f,radius*.38f),alpha=fade*.92f)
        }
    }
}
