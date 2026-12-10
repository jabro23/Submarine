package app.submarine.firebaseadmin

import android.os.Build
import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.unit.dp

@Composable internal fun Modifier.adminScrollEdges(scroll:ScrollState):Modifier {
    val source=if(Build.VERSION.SDK_INT>=31) rememberGraphicsLayer() else null
    val blurred=if(source!=null) rememberGraphicsLayer() else null
    return graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithCache {
        val edge=minOf(24.dp.toPx(),size.height/2f)
        val blurHeight=edge*.55f
        val topMask=Brush.verticalGradient(0f to Color.Transparent,.55f to Color.Black.copy(alpha=.28f),
            1f to Color.Black,endY=edge)
        val bottomMask=Brush.verticalGradient(0f to Color.Black,.45f to Color.Black.copy(alpha=.28f),
            1f to Color.Transparent,startY=size.height-edge,endY=size.height)
        val radius=4.dp.toPx()
        blurred?.renderEffect=BlurEffect(radius,radius,TileMode.Clamp)
        onDrawWithContent {
            val top=scroll.canScrollBackward
            val bottom=scroll.canScrollForward
            if(edge<=0f || (!top && !bottom)) {
                drawContent()
                return@onDrawWithContent
            }
            if(source==null || blurred==null) drawContent()
            else {
                source.record { this@onDrawWithContent.drawContent() }
                blurred.record { drawLayer(source) }
                clipRect(top=if(top) blurHeight else 0f,bottom=if(bottom) size.height-blurHeight else size.height) {
                    drawLayer(source)
                }
                if(top) clipRect(bottom=blurHeight) { drawLayer(blurred) }
                if(bottom) clipRect(top=size.height-blurHeight) { drawLayer(blurred) }
            }
            val strip=Size(size.width,edge)
            if(top) drawRect(topMask,size=strip,blendMode=BlendMode.DstIn)
            if(bottom) drawRect(bottomMask,topLeft=Offset(0f,size.height-edge),size=strip,blendMode=BlendMode.DstIn)
        }
    }
}
