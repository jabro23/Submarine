package app.submarine.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable internal fun WaitingWave(modifier:Modifier=Modifier) {
    val phase by rememberInfiniteTransition(label="Invitation wait").animateFloat(
        initialValue=0f,targetValue=360f,animationSpec=infiniteRepeatable(tween(1900,easing=LinearEasing)),
        label="Wave rotation"
    )
    val accent=MaterialTheme.colorScheme.primary
    Canvas(modifier.size(26.dp)) {
        val radius=size.minDimension*.39f
        val ripple=size.minDimension*.055f
        val track=Path()
        val arc=Path()
        for(i in 0..96) {
            val angle=(phase+i*360f/96)*PI/180
            val r=radius+ripple*sin(6*angle-2*phase*PI/180).toFloat()
            val x=center.x+r*cos(angle).toFloat()
            val y=center.y+r*sin(angle).toFloat()
            if(i==0) { track.moveTo(x,y); arc.moveTo(x,y) }
            else {
                track.lineTo(x,y)
                if(i<=68) arc.lineTo(x,y)
            }
        }
        drawPath(track,accent.copy(alpha=.22f),style=Stroke(2.dp.toPx()))
        drawPath(arc,accent,style=Stroke(2.dp.toPx(),cap=StrokeCap.Round))
    }
}
