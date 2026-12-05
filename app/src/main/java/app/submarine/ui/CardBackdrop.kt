package app.submarine.ui

import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.submarine.core.GlassStyle
import kotlin.math.roundToInt

internal class WallpaperBackdrop {
    var origin by mutableStateOf(Offset.Unspecified)
    var layers by mutableStateOf(emptyList<WallpaperLayer>())
    var dim by mutableStateOf<()->Color>({ Color.Transparent })
}

internal data class WallpaperLayer(val graphics:GraphicsLayer,val opacity:()->Float)

internal val LocalCardBackdrop = staticCompositionLocalOf<WallpaperBackdrop?> { null }
internal val LocalBlurRadius = staticCompositionLocalOf { 0f }
internal val LocalBlurMessageBubbles = staticCompositionLocalOf { false }
internal val LocalGlassOutline = staticCompositionLocalOf { true }

@Composable internal fun Modifier.messageBackdrop(shape:Shape,joinAbove:Boolean=false,joinBelow:Boolean=false):Modifier =
    if(LocalBlurMessageBubbles.current) cardBackdrop(shape,null,true,joinAbove,joinBelow) else this

@Composable internal fun messageTint(base:Color,alpha:Float=.82f):Color =
    if(LocalBlurMessageBubbles.current) frostedTint(base,alpha) else base

@Composable internal fun Modifier.cardBackdrop(corners:Dp=22.dp):Modifier =
    cardBackdrop(RoundedCornerShape(corners))

@Composable internal fun Modifier.cardBackdrop(shape:Shape):Modifier {
    return cardBackdrop(shape,null,true)
}

internal enum class GlassPanelEdge { TOP, BOTTOM }

@Composable internal fun Modifier.glassConversationPanel(edge:GlassPanelEdge):Modifier =
    cardBackdrop(androidx.compose.ui.graphics.RectangleShape,edge,true)

@Composable internal fun Modifier.glassSystemBar():Modifier =
    cardBackdrop(androidx.compose.ui.graphics.RectangleShape,null,false)

@Composable private fun Modifier.cardBackdrop(shape:Shape,edge:GlassPanelEdge?,showShine:Boolean,
    joinAbove:Boolean=false,joinBelow:Boolean=false):Modifier {
    val backdrop=LocalCardBackdrop.current ?: return this
    val style=LocalGlassStyle.current
    val radius=LocalBlurRadius.current
    val drawShine=showShine && LocalGlassOutline.current
    val glassLayer=if(style==GlassStyle.CLASSIC) null else rememberGraphicsLayer()
    var origin by remember(backdrop) { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned { origin=it.localToScreen(Offset.Zero) }.drawWithCache {
        val outline=Path().apply { addOutline(shape.createOutline(size,layoutDirection,this@drawWithCache)) }
        val strokeWidth=1.3.dp.toPx()
        val seams=if((joinAbove || joinBelow) && size.width>strokeWidth) Path().apply {
            val inset=strokeWidth/2
            if(joinAbove) addRect(Rect(inset,0f,size.width-inset,strokeWidth))
            if(joinBelow) addRect(Rect(inset,size.height-strokeWidth,size.width-inset,size.height))
        } else null
        val pass=glassLayer?.let {
            panelBackdropPass(size,density,radius.dp.toPx(),style).also { pass -> it.renderEffect=pass.effect }
        }
        val shine=pass?.takeIf { drawShine }?.let {
            val shineOpacity=when(style) {
                GlassStyle.CLASSIC -> 0f
                GlassStyle.SOFT -> .22f
                GlassStyle.MEDIUM -> .34f
                GlassStyle.STRONG -> .46f
            }
            Brush.linearGradient(listOf(Color.White.copy(alpha=shineOpacity),Color.Transparent,
                Color.White.copy(alpha=shineOpacity*.38f)),end=Offset(size.width,if(joinAbove || joinBelow) 0f else size.height))
        }
        onDrawWithContent {
            val wallpaperOrigin=backdrop.origin
            val panelOrigin=origin
            val layers=backdrop.layers
            val canDraw=wallpaperOrigin.isSpecified && panelOrigin.isSpecified && layers.isNotEmpty() &&
                size.width>0f && size.height>0f
            if(canDraw) {
                val offset=wallpaperOrigin-panelOrigin
                val dim=backdrop.dim()
                if(glassLayer!=null && pass!=null) {
                    val pad=pass.bleed.toFloat()
                    glassLayer.record(this,layoutDirection,pass.viewport) {
                        drawWallpaperSample(layers,offset+Offset(pad,pad),dim)
                    }
                    clipPath(outline) { translate(-pad,-pad) { drawLayer(glassLayer) } }
                } else clipPath(outline) {
                    drawWallpaperSample(layers,offset,dim)
                }
            }
            drawContent()
            if(canDraw && shine!=null) {
                if(edge==null) {
                    val stroke=Stroke(strokeWidth)
                    clipPath(outline) {
                        if(seams==null) drawPath(outline,shine,style=stroke)
                        else clipPath(seams,ClipOp.Difference) { drawPath(outline,shine,style=stroke) }
                    }
                }
                else {
                    val thickness=1.dp.toPx()
                    val y=if(edge==GlassPanelEdge.TOP) thickness/2 else size.height-thickness/2
                    drawLine(shine,Offset(0f,y),Offset(size.width,y),strokeWidth=thickness)
                }
            }
        }
    }.drawScrolledBackdrop(LocalScrolledBackdrop.current,shape)
}

private fun DrawScope.drawWallpaperSample(layers:List<WallpaperLayer>,offset:Offset,dim:Color) {
    var coverage=0f
    translate(offset.x,offset.y) {
        for(layer in layers) {
            val opacity=layer.opacity()
            layer.graphics.alpha=opacity
            drawLayer(layer.graphics)
            coverage+=(1f-coverage)*opacity
        }
    }
    if(dim.alpha>0f && coverage>0f) drawRect(dim.copy(alpha=dim.alpha*coverage))
}

@Composable internal fun frostedTint(base:Color,alpha:Float=.64f):Color {
    if(LocalBlurRadius.current<=0f) return base
    val maxAlpha=when(LocalGlassStyle.current) {
        GlassStyle.CLASSIC -> 1f
        GlassStyle.SOFT -> .76f
        GlassStyle.MEDIUM -> .65f
        GlassStyle.STRONG -> .56f
    }
    return base.copy(alpha=minOf(base.alpha,alpha,maxAlpha))
}

@Composable internal fun FrostedDropdownMenu(expanded:Boolean,onDismissRequest:()->Unit,
    shape:RoundedCornerShape=RoundedCornerShape(20.dp),content:@Composable ColumnScope.()->Unit) {
    val blur=LocalCardBackdrop.current!=null
    val color=MaterialTheme.colorScheme.surfaceContainerHigh
    DropdownMenu(expanded,onDismissRequest,shape=shape,containerColor=if(blur) Color.Transparent else color) {
        if(blur) Surface(Modifier.cardBackdrop(shape),shape=shape,color=frostedTint(color)) { Column(content=content) }
        else content()
    }
}


@Composable internal fun FrostedAlertDialog(
    onDismissRequest:()->Unit,
    confirmButton:@Composable ()->Unit,
    modifier:Modifier=Modifier,
    dismissButton:(@Composable ()->Unit)?=null,
    icon:(@Composable ()->Unit)?=null,
    title:(@Composable ()->Unit)?=null,
    text:(@Composable ()->Unit)?=null,
    shape:Shape=AlertDialogDefaults.shape,
    containerColor:Color=AlertDialogDefaults.containerColor,
    properties:DialogProperties=DialogProperties()
) {
    AlertDialog(
        onDismissRequest=onDismissRequest,
        confirmButton=confirmButton,
        modifier=modifier,
        dismissButton=dismissButton,
        icon=icon,
        title=title,
        text=if(text!=null) {
            {
                DialogWindowFrost((LocalView.current.parent as? DialogWindowProvider)?.window)
                text()
            }
        } else null,
        shape=shape,
        containerColor=frostedTint(containerColor,.87f),
        properties=properties
    )
}

@Composable internal fun DialogWindowFrost(window:Window?,progress:()->Float={1f}) {
    val radius=with(LocalDensity.current) { LocalBlurRadius.current.dp.roundToPx() }
    if(window==null || Build.VERSION.SDK_INT<31 || radius<=0) return
    val animation by rememberUpdatedState(progress)
    val original=remember(window) { window.attributes.blurBehindRadius }
    val originalDim=remember(window) { window.attributes.dimAmount }
    val flag=WindowManager.LayoutParams.FLAG_BLUR_BEHIND
    DisposableEffect(window) {
        val previouslySet=window.attributes.flags and flag!=0
        val fraction=animation().coerceIn(0f,1f)
        window.attributes=window.attributes.apply {
            blurBehindRadius=(radius*fraction).roundToInt()
            dimAmount=originalDim*fraction
            flags=flags or flag
        }
        onDispose {
            window.attributes=window.attributes.apply {
                blurBehindRadius=original
                dimAmount=originalDim
                if(!previouslySet) flags=flags and flag.inv()
            }
        }
    }
    LaunchedEffect(window,radius) {
        snapshotFlow { animation().coerceIn(0f,1f) }.collect { fraction ->
            val blur=(radius*fraction).roundToInt()
            val dim=originalDim*fraction
            window.attributes.apply {
                if(blurBehindRadius!=blur || dimAmount!=dim) {
                    blurBehindRadius=blur
                    dimAmount=dim
                    window.attributes=this
                }
            }
        }
    }
}
