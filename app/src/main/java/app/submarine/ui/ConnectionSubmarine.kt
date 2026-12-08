package app.submarine.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.res.imageResource
import app.submarine.R
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.net.ServiceAccess
import app.submarine.net.ConnectionUptime
import app.submarine.core.ConnectionBezelRange
import app.submarine.core.VideoPortholeStyle

/** Animate depth and light inside the fixed-size scene. */
@Composable internal fun ConnectionSubmarine(access: ServiceAccess, modifier: Modifier = Modifier, compact:Boolean=false,rounded:Boolean=true,
    portholeStyle:VideoPortholeStyle?=null,thinRim:Boolean=false,shine:Boolean=false,
    bezelUptime:ConnectionUptime?=null,bezelRange:ConnectionBezelRange=ConnectionBezelRange.MINUTES_60,animateCompact:Boolean=true) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val depth = remember { Animatable(0f) }
    val light = remember { Animatable(0f) }
    val phase = remember { Animatable(0f) }
    val underwater = access == ServiceAccess.DISK_ONLY || access == ServiceAccess.UNREACHABLE
    LaunchedEffect(underwater,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            depth.animateTo(if(underwater) 1f else 0f,tween(1800,easing = FastOutSlowInEasing))
        }
    }
    LaunchedEffect(access,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            light.animateTo(if(access == ServiceAccess.DISK_ONLY) 1f else 0f,tween(1200))
        }
    }
    LaunchedEffect(lifecycle,compact,animateCompact) {
        if(compact && !animateCompact) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val duration=if(compact) 24_000 else 4_800
            phase.snapTo(0f)
            phase.animateTo(1f,infiniteRepeatable(tween(duration,easing = LinearEasing)))
        }
    }
    val description = when(access) {
        ServiceAccess.GOOGLE -> "Субмарина на поверхности, свет выключен"
        ServiceAccess.DISK_ONLY -> "Субмарина под водой, фара и иллюминаторы светятся"
        ServiceAccess.UNREACHABLE -> "Субмарина под водой, связь не подтверждена"
        ServiceAccess.CHECKING -> "Субмарина ожидает проверки связи"
    }
    val rim=when {
        thinRim -> Modifier.border(1.5.dp,MaterialTheme.colorScheme.primary.copy(alpha=.74f),CircleShape)
        !compact -> Modifier.border(1.dp,Color(0xFF36535E),CircleShape)
        else -> Modifier
    }
    val sceneModifier=modifier.clip(CircleShape).background(Color(0xFF102A36)).then(rim).semantics { contentDescription=description }
    val far = ImageBitmap.imageResource(R.drawable.submarine_kelp_far)
    val near = ImageBitmap.imageResource(R.drawable.submarine_kelp_near)
    val glint by animateFloatAsState(if(shine) 1f else 0f,tween(220),label="Submarine glass highlight")
    Box(sceneModifier) {
        Canvas(Modifier.matchParentSize()) {
            drawDetailedSubmarine(phase.value,depth.value,light.value,far,near,compact,rounded)
        }
        Canvas(Modifier.matchParentSize()) {
            if(glint>0f) {
                drawRect(Brush.radialGradient(
                    listOf(Color.White.copy(alpha=.42f),Color.White.copy(alpha=.17f),Color.Transparent),
                    center=Offset(size.width*.29f,size.height*.22f),radius=size.minDimension*.43f),alpha=glint)
                val arc=Brush.horizontalGradient(listOf(Color.Transparent,Color.White.copy(alpha=.78f),Color.Transparent),
                    startX=size.width*.15f,endX=size.width*.62f)
                drawArc(arc,startAngle=204f,sweepAngle=82f,useCenter=false,
                    topLeft=Offset(size.width*.14f,size.height*.14f),size=Size(size.width*.72f,size.height*.72f),
                    alpha=glint,style=Stroke(size.minDimension*.037f,cap=StrokeCap.Round))
            }
        }
        if(bezelUptime!=null) ConnectionTimerBezel(bezelUptime,bezelRange,Modifier.matchParentSize())
        else if(portholeStyle!=null) VideoPorthole(portholeStyle,Modifier.matchParentSize())
    }
}
