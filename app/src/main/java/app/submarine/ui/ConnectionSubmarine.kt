package app.submarine.ui

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.imageResource
import app.submarine.R
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.net.ServiceAccess
import kotlin.math.sin

/** Fixed pixel grid: animate position and light without resizing the header. */
@Composable fun ConnectionSubmarine(access: ServiceAccess, modifier: Modifier = Modifier, detailed: Boolean = true, compact: Boolean = false) {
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
    LaunchedEffect(lifecycle,compact,detailed) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val duration=if(compact && detailed) 24_000 else 4_800
            phase.animateTo(1f,infiniteRepeatable(tween(duration,easing = LinearEasing)))
        }
    }
    val description = when(access) {
        ServiceAccess.GOOGLE -> "Субмарина на поверхности, свет выключен"
        ServiceAccess.DISK_ONLY -> "Субмарина под водой, фара и иллюминаторы светятся"
        ServiceAccess.UNREACHABLE -> "Субмарина под водой, связь не подтверждена"
        ServiceAccess.CHECKING -> "Субмарина ожидает проверки связи"
    }
    val sceneModifier = modifier.clip(CircleShape).background(Color(0xFF102A36)).border(1.dp,Color(0xFF36535E),CircleShape).semantics { contentDescription = description }
    if (detailed) {
        val far = ImageBitmap.imageResource(R.drawable.submarine_kelp_far)
        val near = ImageBitmap.imageResource(R.drawable.submarine_kelp_near)
        Canvas(sceneModifier) { drawDetailedSubmarine(phase.value, depth.value, light.value, far, near, compact) }
        return
    }
    Canvas(sceneModifier) {
        drawSimpleSubmarine(phase.value,depth.value,light.value)
    }
}

internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSimpleSubmarine(travel:Float,depth:Float,light:Float) {
        val sky = lerp(Color(0xFF81CBF2),Color(0xFF102A36),depth)
        drawRect(sky)
        val s = minOf(size.width/96f,size.height/64f)
        val ox = (size.width-96*s)/2; val oy = (size.height-64*s)/2
        fun pixel(x: Float,y: Float,w: Float,h: Float,color: Color) = drawRect(color,Offset(ox+x*s,oy+y*s),Size(w*s,h*s))
        val water = lerp(Color(0xFF27677C),Color(0xFF143642),depth)
        val waterLine = oy+22*s
        drawRect(water,topLeft = Offset(0f,waterLine.coerceAtLeast(0f)),size = Size(size.width,(size.height-waterLine).coerceAtLeast(0f)))
        for(i in 0..7) {
            val x = ((i*14f-travel*14f+112f)%112f)-8f
            val y = 22f + if(i%2 == 0) 0f else 1f
            pixel(x,y,8f,1f,Color(0xFF79B8BB).copy(alpha = 0.6f))
        }
        val bob = sin(travel * 6.283185f)*1.2f
        val y = -7f + depth*29f + bob
        // Stepped beam, intentionally square-edged like the sprite.
        for(i in 0..5) pixel(62f+i*5f,y+25f-i*1.5f,5f,4f+i*3f,
            Color(0xFFFFDB83).copy(alpha = light*(0.23f-i*0.03f)))
        for(i in 0..3) {
            val t = (travel + i/4f)%1f
            pixel(8f-t*7f,y+27f-t*13f,2f,2f,Color(0xFF9CDEE0).copy(alpha = depth*(1f-t)*0.6f))
        }
        drawPixelSubmarine(s,ox+8*s,oy+y*s,light)
        pixel(61f,y+26f,2f,3f,Color(0xFFFFEDAF).copy(alpha = light))
}
