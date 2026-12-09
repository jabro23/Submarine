package app.submarine.ui

import android.animation.ValueAnimator
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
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
import kotlin.math.PI
import kotlin.math.sin

@Composable internal fun BezelOverflowOverlay(activeAnchor:Rect?,uptime:ConnectionUptime,resetAt:Long?,
    range:ConnectionBezelRange,modifier:Modifier=Modifier) {
    val seconds=if(activeAnchor!=null) elapsedConnectionSeconds(uptime,resetAt) else null
    val full=activeAnchor!=null && seconds!=null && seconds>=range.minutes*60L
    val opacity by animateFloatAsState(if(full) 1f else 0f,tween(480),label="Porthole overflow")
    var lastAnchor by remember { mutableStateOf<Rect?>(null) }
    SideEffect { if(activeAnchor!=null) lastAnchor=activeAnchor }
    val anchor=activeAnchor ?: lastAnchor ?: return
    if(!full && opacity<=0f) return
    val phase=if(ValueAnimator.areAnimatorsEnabled()) {
        rememberInfiniteTransition(label="Porthole bubble stream").animateFloat(0f,1f,
            infiniteRepeatable(tween(4200,easing=LinearEasing)),label="Bubble rise")
    } else null
    var origin by remember { mutableStateOf(Offset.Zero) }
    Canvas(modifier.onGloballyPositioned { origin=it.positionInRoot() }) {
        drawBezelOverflow(anchor.translate(-origin),phase?.value ?: .35f,opacity)
    }
}

internal fun DrawScope.drawBezelOverflow(anchor:Rect,phase:Float,opacity:Float) {
    val source=Offset(anchor.center.x,anchor.top+anchor.height*.38f)
    if(opacity<=0f || source.y<8.dp.toPx() || source.y>=size.height || source.x !in 0f..size.width) return
    val inward=(center.x-source.x)*.46f
    val spread=minOf(size.width*.35f,anchor.width*1.6f)
    clipRect {
        repeat(54) { index ->
            val rise=(phase*(if(index%5==0) 2f else 1f)+index*.381966f)%1f
            val lane=(index%13-6)/6f*spread
            val drift=sin((rise*1.7f+index*.17f)*PI).toFloat()*anchor.width*.19f
            val at=source+Offset((inward+lane+drift)*rise,
                -source.y*(.66f+(index%8)*.047f)*rise)
            val fade=opacity*FastOutSlowInEasing.transform(minOf(1f,8f*rise,4.5f*(1f-rise)))
            val radius=(2f+index%7*.72f).dp.toPx()*(.65f+.57f*rise)
            val stroke=maxOf(.8.dp.toPx(),radius*.21f)
            drawCircle(Color(0xff072531),radius+stroke*.3f,at,alpha=fade*.6f,style=Stroke(stroke*1.65f))
            drawCircle(Color(0xff53cde9),radius,at,alpha=fade*.25f)
            drawCircle(Color(0xffc7f7ff),radius,at,alpha=fade*.92f,style=Stroke(stroke))
            drawCircle(Color.White,radius*.25f,at-Offset(radius*.37f,radius*.38f),alpha=fade*.92f)
        }
    }
}
