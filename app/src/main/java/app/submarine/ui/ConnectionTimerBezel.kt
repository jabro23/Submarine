package app.submarine.ui

import android.os.SystemClock
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.R
import app.submarine.core.ConnectionBezelRange
import app.submarine.net.ConnectionUptime
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Composable private fun elapsedConnectionSeconds(uptime:ConnectionUptime):Long? {
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    return produceState(uptime.elapsed(SystemClock.elapsedRealtime())?.div(1000L),uptime,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                val now=SystemClock.elapsedRealtime()
                val elapsed=uptime.elapsed(now)
                value=elapsed?.div(1000L)
                if(elapsed!=null) delay(1000L-elapsed%1000L)
            } while(elapsed!=null)
        }
    }.value
}

private fun connectionClock(seconds:Long):String {
    fun padded(value:Long)=value.toString().padStart(2,'0')
    return "${padded(seconds/3600)}:${padded(seconds/60%60)}:${padded(seconds%60)}"
}

@Composable internal fun ConnectionDuration(uptime:ConnectionUptime) {
    val seconds=elapsedConnectionSeconds(uptime)
    Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
        Text(seconds?.let(::connectionClock) ?: "—",style=MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings="tnum"))
        Text(stringResource(if(seconds==null) R.string.connection_duration_offline else R.string.connection_duration_label),
            style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun ConnectionTimerBezel(uptime:ConnectionUptime,range:ConnectionBezelRange,modifier:Modifier=Modifier) {
    val seconds=elapsedConnectionSeconds(uptime)
    val accent=MaterialTheme.colorScheme.primary
    val track=MaterialTheme.colorScheme.surfaceContainerHighest
    val tickDirections=remember {
        List(60) { index ->
            val angle=(index*6-90)*PI/180
            Offset(cos(angle).toFloat(),sin(angle).toFloat())
        }
    }
    val rangeSeconds=range.minutes*60f
    val fraction=((seconds ?: 0L)/rangeSeconds).coerceIn(0f,1f)
    val reveal by animateFloatAsState(if(seconds==null) 0f else 1f,
        tween(300,easing=FastOutSlowInEasing),label="Connection bezel")
    val lastFraction=remember { mutableFloatStateOf(0f) }
    SideEffect { if(seconds!=null) lastFraction.floatValue=fraction }
    val description=stringResource(R.string.connection_duration_description,seconds?.let(::connectionClock) ?: "—")
    val accessible=if(seconds!=null) Modifier.semantics { contentDescription=description } else Modifier
    Canvas(modifier.then(accessible).graphicsLayer {
        alpha=reveal
        scaleX=.86f+.14f*reveal
        scaleY=scaleX
    }) {
        val band=size.minDimension*.082f
        val radius=(size.minDimension-band)/2
        val progress=if(seconds==null) lastFraction.floatValue else fraction
        drawCircle(track.copy(alpha=.94f),radius,style=Stroke(band))
        if(progress>0f) drawArc(accent.copy(alpha=.50f),startAngle=-90f,sweepAngle=360f*progress,useCenter=false,
            topLeft=center-Offset(radius,radius),size=androidx.compose.ui.geometry.Size(radius*2,radius*2),
            style=Stroke(band,cap=StrokeCap.Butt))
        for((index,direction) in tickDirections.withIndex()) {
            val major=index%5==0
            val marking=if(index/60f<=progress && progress>0f) accent else accent.copy(alpha=if(major) .60f else .30f)
            drawLine(marking,center+direction*(radius-band*(if(major) .39f else .16f)),
                center+direction*(radius+band*.33f),strokeWidth=band*(if(major) .24f else .12f),cap=StrokeCap.Round)
        }
    }
}
