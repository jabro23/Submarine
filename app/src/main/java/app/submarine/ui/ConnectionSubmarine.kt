package app.submarine.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.imageResource
import app.submarine.R
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.net.ServiceAccess

/** Animate depth and light inside the fixed-size scene. */
@Composable fun ConnectionSubmarine(access: ServiceAccess, modifier: Modifier = Modifier, compact:Boolean=false,rounded:Boolean=true,
    portholeRim:Boolean=true,shine:Boolean=false) {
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
    LaunchedEffect(lifecycle,compact) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val duration=if(compact) 24_000 else 4_800
            phase.animateTo(1f,infiniteRepeatable(tween(duration,easing = LinearEasing)))
        }
    }
    val description = when(access) {
        ServiceAccess.GOOGLE -> "Субмарина на поверхности, свет выключен"
        ServiceAccess.DISK_ONLY -> "Субмарина под водой, фара и иллюминаторы светятся"
        ServiceAccess.UNREACHABLE -> "Субмарина под водой, связь не подтверждена"
        ServiceAccess.CHECKING -> "Субмарина ожидает проверки связи"
    }
    val rim=if(!portholeRim) Modifier else if(compact) Modifier.border(2.dp,
        androidx.compose.ui.graphics.Brush.linearGradient(listOf(MaterialTheme.colorScheme.primary.copy(alpha=.65f),Color(0xFF36535E),Color(0xFF102A36))),CircleShape)
        else Modifier.border(1.dp,Color(0xFF36535E),CircleShape)
    val sceneModifier=modifier.clip(CircleShape).background(Color(0xFF102A36)).then(rim).semantics { contentDescription=description }
    val far = ImageBitmap.imageResource(R.drawable.submarine_kelp_far)
    val near = ImageBitmap.imageResource(R.drawable.submarine_kelp_near)
    Canvas(sceneModifier) {
        drawDetailedSubmarine(phase.value,depth.value,light.value,far,near,compact,rounded)
        if(shine) drawRect(androidx.compose.ui.graphics.Brush.radialGradient(
            listOf(Color.White.copy(alpha=.22f),Color.Transparent),
            center=androidx.compose.ui.geometry.Offset(size.width*.28f,size.height*.12f),radius=size.width*.62f))
    }
}
