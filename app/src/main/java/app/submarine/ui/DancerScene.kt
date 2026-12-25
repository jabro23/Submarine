package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import kotlin.math.abs

/** Only visible geometry is shared. The character never reads message content or sends a gesture. */
internal class DancerScene {
    val bubbles=mutableMapOf<String,Rect>()
    var dusty by mutableStateOf<String?>(null)
    var seatId by mutableStateOf<String?>(null)
    var seatBounds by mutableStateOf<Rect?>(null)
        private set

    fun sit(id:String) {
        seatId=id
        seatBounds=bubbles[id]
    }

    fun stand() {
        seatId=null
        seatBounds=null
    }

    fun update(id:String,bounds:Rect) {
        bubbles[id]=bounds
        if(seatId==id) {
            if(bounds.width<=0f || bounds.height<=0f) stand()
            else seatBounds=bounds
        }
    }

    fun forget(id:String) {
        bubbles.remove(id)
        if(dusty==id) dusty=null
        if(seatId==id) stand()
    }
    val wipe=Animatable(0f)
    val dust=Animatable(0f)
}

internal val LocalDancerScene=staticCompositionLocalOf<DancerScene?> { null }

internal fun Modifier.dancerTarget(id:String):Modifier=composed {
    val scene=LocalDancerScene.current ?: return@composed this
    DisposableEffect(scene,id) {
        onDispose {
            scene.forget(id)
        }
    }
    onGloballyPositioned { coordinates ->
        val bounds=coordinates.boundsInRoot()
        if(scene.dusty==id && scene.bubbles[id]?.let { abs(it.top-bounds.top)>2f || abs(it.left-bounds.left)>2f }==true) {
            scene.dusty=null
        }
        scene.update(id,bounds)
    }.drawWithContent {
        drawContent()
        if(scene.dusty==id) {
            val progress=scene.wipe.value
            val opacity=scene.dust.value
            val edge=progress*size.width
            val dust=Color(0xffc7ba9f)
            val brush=Brush.horizontalGradient(0f to Color.Transparent,.16f to dust.copy(alpha=.12f),
                .62f to dust.copy(alpha=.24f),1f to dust.copy(alpha=.09f),startX=edge,endX=size.width.coerceAtLeast(edge+1f))
            clipRect(left=edge) {
                drawRect(brush,alpha=opacity)
                for(i in 0 until 18) {
                    val y=size.height*(.1f+.8f*(i*7%19)/19f)
                    val x=size.width*(i*11%23)/23f
                    val length=size.width*(.1f+.2f*(i%4)/4f)
                    drawLine(dust,Offset(x,y),Offset(x+length,y+size.height*.018f),
                        strokeWidth=size.minDimension*.012f,alpha=opacity*.13f)
                }
                for(i in 0 until 90) {
                    val x=size.width*(i*37%91)/91f
                    val y=size.height*(i*17%89)/89f
                    drawCircle(dust,size.minDimension*.003f,Offset(x,y),opacity*.24f)
                }
            }
        }
    }
}
