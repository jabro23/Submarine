package app.submarine.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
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
    bezelUptime:ConnectionUptime?=null,bezelRange:ConnectionBezelRange=ConnectionBezelRange.HOURS_3,animateCompact:Boolean=true,
    bezelResetAt:Long?=null,relief:Boolean=false) {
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
    val accent=MaterialTheme.colorScheme.primary
    val rimBrush=Brush.sweepGradient(
            0f to Color.White.copy(alpha=.27f),
            .20f to Color(0xFF36535E).copy(alpha=.55f),
            .43f to Color.White.copy(alpha=.40f),
            .64f to Color.White.copy(alpha=.43f),
            .77f to Color.White.copy(alpha=.15f),
            .86f to accent.copy(alpha=.24f),
            .93f to Color.White.copy(alpha=.33f),
            1f to Color.White.copy(alpha=.27f)
    )
    val showGlassRim=thinRim && bezelUptime==null
    val rim=when {
        showGlassRim -> Modifier.border(ConnectionRimWidth,rimBrush,CircleShape)
        !compact -> Modifier.border(1.dp,Color(0xFF36535E),CircleShape)
        else -> Modifier
    }
    val sceneModifier=modifier.clip(CircleShape).background(Color(0xFF102A36)).then(rim).semantics { contentDescription=description }
    val far = ImageBitmap.imageResource(R.drawable.submarine_kelp_far)
    val near = ImageBitmap.imageResource(R.drawable.submarine_kelp_near)
    val glint by animateFloatAsState(if(shine) 1f else 0f,tween(220),label="Submarine glass highlight")
    val bezelSeconds=bezelUptime?.let { elapsedConnectionSeconds(it,bezelResetAt) }
    val sceneLayer=if(showGlassRim && android.os.Build.VERSION.SDK_INT>=33) rememberGraphicsLayer() else null
    Box(sceneModifier) {
        val lens=if(sceneLayer==null) Modifier else Modifier.drawWithCache {
            val effect=if(android.os.Build.VERSION.SDK_INT>=33 && size.minDimension>0f) {
                submarineRimEffect(size,4.2.dp.toPx())
            } else null
            sceneLayer.renderEffect=effect
            onDrawWithContent {
                if(effect==null) drawContent()
                else {
                    sceneLayer.record { this@onDrawWithContent.drawContent() }
                    drawLayer(sceneLayer)
                }
            }
        }
        Canvas(Modifier.matchParentSize().then(lens)) {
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
        if(bezelUptime==null && portholeStyle!=null) VideoPorthole(portholeStyle,Modifier.matchParentSize())
        ConnectionTimerBezel(bezelSeconds,bezelRange,Modifier.matchParentSize(),flushEdge=compact)
        PortholeRelief(relief,bezelSeconds!=null,compact,Modifier.matchParentSize())
    }
}

@Composable private fun PortholeRelief(enabled:Boolean,hasBezel:Boolean,compact:Boolean,modifier:Modifier) {
    val opacity by animateFloatAsState(if(enabled) 1f else 0f,tween(220),label="Porthole relief")
    val bezel by animateFloatAsState(if(hasBezel) 1f else 0f,tween(300,easing=FastOutSlowInEasing),label="Porthole face radius")
    Box(modifier.drawWithCache {
        val diameter=size.minDimension
        val width=(diameter*.051f).coerceIn(2.5.dp.toPx(),7.dp.toPx())
        val edge=diameter*.5f
        val bezelInset=connectionBezelBand(diameter)+(if(compact) 0f else 1.dp.toPx())
        val shadow=Brush.linearGradient(
            0f to Color(0xFF02080F).copy(alpha=.05f),
            .43f to Color(0xFF02080F).copy(alpha=.22f),
            1f to Color(0xFF02080F).copy(alpha=.77f),
            start=Offset(size.width*.12f,0f),end=Offset(size.width*.72f,size.height))
        val light=Brush.linearGradient(
            0f to Color.White.copy(alpha=.46f),
            .44f to Color.White.copy(alpha=.17f),
            1f to Color.Transparent,
            start=Offset.Zero,end=Offset(size.width*.68f,size.height*.70f))
        onDrawBehind {
            if(opacity>0f) {
                val inset=width*.66f+(bezelInset-width*.66f)*bezel
                val face=edge-inset
                if(face>width) {
                    drawCircle(shadow,face+width*.20f,alpha=opacity*.60f,style=Stroke(width*1.30f))
                    drawCircle(shadow,face+width*.12f,alpha=opacity,style=Stroke(width*.54f))
                    drawCircle(light,face-width*.20f,alpha=opacity,style=Stroke(width*.44f))
                }
            }
        }
    })
}
