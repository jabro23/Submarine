package app.submarine.ui

import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import app.submarine.core.GlassStyle
import kotlin.math.roundToInt
import kotlin.math.ceil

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

internal class JoinedMessageBackdrop(val layer:GraphicsLayer) {
    var origin by mutableStateOf(Offset.Unspecified)
    var ready by mutableStateOf(false)
    var members by mutableStateOf(0)
}

internal val LocalJoinedMessageBackdrop=staticCompositionLocalOf<JoinedMessageBackdrop?> { null }
private const val joinedBackdropScale=.5f

@Composable internal fun rememberJoinedMessageBackdrop(enabled:Boolean):JoinedMessageBackdrop? {
    if(!enabled || LocalCardBackdrop.current==null || LocalBlurRadius.current<=0f || !LocalBlurMessageBubbles.current) return null
    val layer=rememberGraphicsLayer()
    return remember(layer) { JoinedMessageBackdrop(layer) }
}

@Composable internal fun Modifier.recordJoinedMessageBackdrop(joined:JoinedMessageBackdrop?):Modifier {
    val wallpaper=LocalCardBackdrop.current
    if(joined==null || wallpaper==null) return this
    val radius=LocalBlurRadius.current.dp
    var origin by remember(joined) { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned { origin=it.localToScreen(Offset.Zero) }.drawWithCache {
        val blur=radius.toPx()*joinedBackdropScale
        val bleed=ceil(blur*2f).toInt()
        val viewport=IntSize(ceil(size.width*joinedBackdropScale).toInt()+2*bleed,
            ceil(size.height*joinedBackdropScale).toInt()+2*bleed)
        joined.layer.renderEffect=BlurEffect(blur,blur,TileMode.Decal)
        var sourceOffset=Offset.Unspecified
        var recordedLayers=emptyList<WallpaperLayer>()
        var recordedOpacity=emptyList<Float>()
        var recordedDim=Color.Unspecified
        onDrawWithContent {
            val source=wallpaper.origin
            val target=origin
            val layers=wallpaper.layers
            if(joined.members>0 && source.isSpecified && target.isSpecified && layers.isNotEmpty() && size.width>0f && size.height>0f) {
                val offset=source-target
                val dim=wallpaper.dim()
                val opacity=layers.map { it.opacity() }
                if(offset!=sourceOffset || layers!=recordedLayers || opacity!=recordedOpacity || dim!=recordedDim) {
                    joined.layer.record(this,layoutDirection,viewport) {
                        translate(bleed.toFloat(),bleed.toFloat()) {
                            scale(joinedBackdropScale,joinedBackdropScale,Offset.Zero) {
                                drawWallpaperSample(layers,offset,dim,size/joinedBackdropScale)
                            }
                        }
                    }
                    sourceOffset=offset
                    recordedLayers=layers
                    recordedOpacity=opacity
                    recordedDim=dim
                }
                val padding=bleed/joinedBackdropScale
                joined.origin=target-Offset(padding,padding)
                joined.ready=true
            } else joined.ready=false
            drawContent()
        }
    }
}

@Composable internal fun Modifier.messageBackdrop(shape:Shape,joinAbove:Boolean=false,joinBelow:Boolean=false):Modifier =
    if(LocalBlurMessageBubbles.current) cardBackdrop(shape,null,true,joinAbove,joinBelow,
        joined=LocalJoinedMessageBackdrop.current.takeIf { joinAbove || joinBelow }) else this

@Composable internal fun messageTint(base:Color,alpha:Float=.82f):Color =
    if(LocalBlurMessageBubbles.current) frostedTint(base,alpha) else base

@Composable internal fun Modifier.cardBackdrop(corners:Dp=22.dp):Modifier =
    cardBackdrop(RoundedCornerShape(corners))

@Composable internal fun Modifier.cardBackdrop(shape:Shape,scroll:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    minimumBlur:Dp=0.dp):Modifier {
    return cardBackdrop(shape,null,true,scroll=scroll,minimumBlur=minimumBlur)
}

@Composable internal fun Modifier.draftChipBackdrop(shape:Shape):Modifier =
    clip(shape).cardBackdrop(shape,null,true,smoothChipEdge=true)

internal enum class GlassPanelEdge { TOP, BOTTOM }

@Composable internal fun Modifier.glassConversationPanel(edge:GlassPanelEdge,scroll:ScrolledBackdrop?):Modifier =
    cardBackdrop(androidx.compose.ui.graphics.RectangleShape,edge,true,scroll=scroll)

@Composable internal fun Modifier.glassSystemBar():Modifier =
    cardBackdrop(androidx.compose.ui.graphics.RectangleShape,null,false)

@Composable private fun Modifier.cardBackdrop(shape:Shape,edge:GlassPanelEdge?,showShine:Boolean,
    joinAbove:Boolean=false,joinBelow:Boolean=false,scroll:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    minimumBlur:Dp=0.dp,smoothChipEdge:Boolean=false,joined:JoinedMessageBackdrop?=null):Modifier {
    val backdrop=LocalCardBackdrop.current
    if(backdrop==null && scroll==null) return this
    val style=LocalGlassStyle.current
    val radius=LocalBlurRadius.current
    val drawShine=showShine && LocalGlassOutline.current
    if(joined!=null) DisposableEffect(joined) {
        joined.members++
        onDispose { joined.members-- }
    }
    val glassLayer=if(joined!=null || (style==GlassStyle.CLASSIC && scroll==null && minimumBlur==0.dp)) null else rememberGraphicsLayer()
    var origin by remember(backdrop,scroll) { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned { origin=it.localToScreen(Offset.Zero) }.drawWithCache {
        val shapeOutline=shape.createOutline(size,layoutDirection,this)
        val outline=Path().apply { addOutline(shapeOutline) }
        val cornerRadius=if(smoothChipEdge) (shapeOutline as? Outline.Rounded)?.roundRect?.topLeftCornerRadius?.x else null
        val strokeWidth=1.3.dp.toPx()
        val seams=if((joinAbove || joinBelow) && size.width>strokeWidth) Path().apply {
            val inset=strokeWidth/2
            if(joinAbove) addRect(Rect(inset,0f,size.width-inset,strokeWidth))
            if(joinBelow) addRect(Rect(inset,size.height-strokeWidth,size.width-inset,size.height))
        } else null
        val pass=glassLayer?.let {
            panelBackdropPass(size,density,radius.dp.toPx(),style,minimumBlur.toPx(),cornerRadius)
                .also { pass -> it.renderEffect=pass.effect }
        }
        val shine=if(drawShine && (pass!=null || joined!=null) && style!=GlassStyle.CLASSIC) {
            val shineOpacity=when(style) {
                GlassStyle.CLASSIC -> 0f
                GlassStyle.SOFT -> .22f
                GlassStyle.MEDIUM -> .34f
                GlassStyle.STRONG -> .46f
            }
            Brush.linearGradient(listOf(Color.White.copy(alpha=shineOpacity),Color.Transparent,
                Color.White.copy(alpha=shineOpacity*.38f)),end=Offset(size.width,if(joinAbove || joinBelow) 0f else size.height))
        } else null
        onDrawWithContent {
            val wallpaperOrigin=backdrop?.origin ?: Offset.Unspecified
            val panelOrigin=origin
            val layers=backdrop?.layers.orEmpty()
            val hasWallpaper=wallpaperOrigin.isSpecified && layers.isNotEmpty()
            val scrollOrigin=scroll?.origin ?: Offset.Unspecified
            val canDraw=(hasWallpaper || scrollOrigin.isSpecified) && panelOrigin.isSpecified &&
                size.width>0f && size.height>0f
            if(canDraw) {
                val dim=backdrop?.dim?.invoke() ?: Color.Transparent
                fun DrawScope.drawScene(pad:Float) {
                    if(hasWallpaper) drawWallpaperSample(layers,wallpaperOrigin-panelOrigin+Offset(pad,pad),dim)
                    if(scroll!=null && scrollOrigin.isSpecified) {
                        translate(scrollOrigin.x-panelOrigin.x+pad,scrollOrigin.y-panelOrigin.y+pad) { drawLayer(scroll.layer) }
                    }
                }
                if(joined?.ready==true) {
                    val shift=joined.origin-panelOrigin
                    clipPath(outline) {
                        translate(shift.x,shift.y) {
                            scale(1f/joinedBackdropScale,1f/joinedBackdropScale,Offset.Zero) { drawLayer(joined.layer) }
                        }
                    }
                } else if(glassLayer!=null && pass!=null) {
                    val pad=pass.bleed.toFloat()
                    glassLayer.record(this,layoutDirection,pass.viewport) {
                        drawScene(pad)
                    }
                    clipPath(outline) { translate(-pad,-pad) { drawLayer(glassLayer) } }
                } else clipPath(outline) { drawScene(0f) }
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
    }
}

private fun DrawScope.drawWallpaperSample(layers:List<WallpaperLayer>,offset:Offset,dim:Color,sampleSize:Size=size) {
    var coverage=0f
    translate(offset.x,offset.y) {
        for(layer in layers) {
            val opacity=layer.opacity()
            layer.graphics.alpha=opacity
            drawLayer(layer.graphics)
            coverage+=(1f-coverage)*opacity
        }
    }
    if(dim.alpha>0f && coverage>0f) drawRect(dim.copy(alpha=dim.alpha*coverage),size=sampleSize)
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
    shape:RoundedCornerShape=RoundedCornerShape(20.dp),fadeScrollEdges:Boolean=false,
    scrolledBackdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    content:@Composable ColumnScope.()->Unit) {
    val blur=LocalCardBackdrop.current!=null || scrolledBackdrop!=null
    val color=MaterialTheme.colorScheme.surfaceContainerHigh
    val scrollHeight=if(fadeScrollEdges) {
        val density=LocalDensity.current
        val height=LocalWindowInfo.current.containerSize.height
        val top=WindowInsets.systemBars.getTop(density)
        val bottom=maxOf(WindowInsets.systemBars.getBottom(density),WindowInsets.ime.getBottom(density))
        val available=with(density) { (height-top-bottom).coerceAtLeast(0).toDp() }
        (available*.65f).coerceIn(48.dp,420.dp)
    } else null
    val softShadow=fadeScrollEdges || scrolledBackdrop!=null
    val menuShadow=if(softShadow) {
        val shadowColor=Color.Black.copy(alpha=.30f)
        Modifier.padding(vertical=5.dp).shadow(4.dp,shape,clip=false,ambientColor=shadowColor,spotColor=shadowColor)
    } else Modifier
    DropdownMenu(expanded,onDismissRequest,modifier=menuShadow,
        shape=shape,containerColor=if(blur) Color.Transparent else color,
        shadowElevation=if(softShadow) 0.dp else MenuDefaults.ShadowElevation) {
        if(scrollHeight!=null) {
            val scroll=rememberScrollState()
            Surface(Modifier.clip(shape).then(if(blur) Modifier.cardBackdrop(shape,scroll=scrolledBackdrop,minimumBlur=7.dp) else Modifier),
                shape=shape,color=if(blur) color.copy(alpha=.78f) else color) {
                Column(Modifier.heightIn(max=scrollHeight).verticalEdgeFade(scroll).verticalScroll(scroll),content=content)
            }
        }
        else if(blur) {
            val menuBlur=if(scrolledBackdrop!=null) 6.dp else 0.dp
            val menuColor=if(scrolledBackdrop!=null) color.copy(alpha=.74f) else frostedTint(color)
            Surface(Modifier.cardBackdrop(shape,scroll=scrolledBackdrop,minimumBlur=menuBlur),shape=shape,color=menuColor) {
                Column(content=content)
            }
        }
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
