package app.submarine.ui

import android.os.SystemClock
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.animation.Crossfade
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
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

@Composable internal fun elapsedConnectionSeconds(uptime:ConnectionUptime,resetAt:Long?=null):Long? {
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val seconds=remember(uptime,resetAt,lifecycle) {
        mutableStateOf(uptime.bezelElapsed(SystemClock.elapsedRealtime(),resetAt)?.div(1000L))
    }
    LaunchedEffect(uptime,resetAt,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                val now=SystemClock.elapsedRealtime()
                val elapsed=uptime.bezelElapsed(now,resetAt)
                seconds.value=elapsed?.div(1000L)
                if(elapsed!=null) delay(1000L-elapsed%1000L)
            } while(elapsed!=null)
        }
    }
    return seconds.value
}

private fun connectionClock(seconds:Long):String {
    fun padded(value:Long)=value.toString().padStart(2,'0')
    return "${padded(seconds/3600)}:${padded(seconds/60%60)}:${padded(seconds%60)}"
}

@Composable internal fun ConnectionDuration(uptime:ConnectionUptime) {
    val seconds=elapsedConnectionSeconds(uptime)
    Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
        val lastClock=remember { mutableStateOf("—") }
        SideEffect { if(seconds!=null) lastClock.value=connectionClock(seconds) }
        Crossfade(seconds!=null,label="Network clock") { online ->
            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                Text(if(online) lastClock.value else "—",maxLines=1,style=MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings="tnum"))
                Text(stringResource(if(online) R.string.connection_duration_label else R.string.connection_duration_offline),maxLines=1,
                    style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

internal val ConnectionRimWidth=2.5.dp
internal fun connectionBezelBand(diameter:Float)=diameter*.082f

@Composable internal fun ConnectionTimerBezel(seconds:Long?,range:ConnectionBezelRange,modifier:Modifier=Modifier,flushEdge:Boolean=false) {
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
    val reveal=remember { Animatable(0f) }
    LaunchedEffect(seconds!=null) {
        reveal.animateTo(if(seconds==null) 0f else 1f,tween(300,easing=FastOutSlowInEasing))
    }
    val lastFraction=remember { mutableFloatStateOf(0f) }
    SideEffect { if(seconds!=null) lastFraction.floatValue=fraction }
    val description=stringResource(R.string.connection_duration_description,seconds?.let(::connectionClock) ?: "—")
    val accessible=if(seconds!=null) Modifier.semantics { contentDescription=description } else Modifier
    val visibleBand=remember { Path() }
    Canvas(modifier.then(accessible).graphicsLayer {
        alpha=reveal.value
        val radial=if(seconds==null) 1f+.24f*(1f-reveal.value) else 1f
        scaleX=radial
        scaleY=radial
    }) {
        val amount=reveal.value
        if(amount<=0f) return@Canvas
        val edge=size.minDimension/2f
        val outerRadius=if(flushEdge) edge else edge-1.dp.toPx()
        if(outerRadius<=0f) return@Canvas
        val band=connectionBezelBand(size.minDimension)
        val radius=outerRadius-band/2f
        val progress=if(seconds==null) lastFraction.floatValue else fraction
        visibleBand.reset()
        visibleBand.fillType=PathFillType.EvenOdd
        visibleBand.addOval(Rect(center,outerRadius))
        visibleBand.addOval(Rect(center,outerRadius-band*(if(seconds==null) 1f else amount)))
        clipPath(visibleBand) {
            drawCircle(if(flushEdge) track else track.copy(alpha=.94f),radius,style=Stroke(band))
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
}
