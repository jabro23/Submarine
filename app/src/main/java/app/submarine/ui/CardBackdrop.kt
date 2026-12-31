package app.submarine.ui

import android.os.Build
import android.view.Window
import android.view.WindowManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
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
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.GraphicsContext
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalGraphicsContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.PopupProperties
import app.submarine.core.GlassHighlight
import app.submarine.core.GlassStyle
import kotlin.math.ceil
import kotlin.math.floor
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
internal val LocalGlassHighlight = staticCompositionLocalOf { GlassHighlight.ORIGINAL }

@Composable private fun glassReflections():Boolean =
    LocalGlassOutline.current && LocalGlassHighlight.current==GlassHighlight.VOLUME

internal data class JoinedBubble(val group:String,val row:String)

internal class JoinedMessageGlass(val layer:GraphicsLayer) {
    val rows=mutableStateMapOf<String,Rect>()
    var rowShifts by mutableStateOf(emptyMap<String,Offset>())
    var sampleSize=Size.Zero
    var sourceOffset=Offset.Unspecified
    var recordedLayers=emptyList<WallpaperLayer>()
    var recordedOpacity=emptyList<Float>()
    var recordedDim=Color.Unspecified
    var recordedStyle:GlassStyle?=null
    var recordedReflections=false
    var recordedBlur=0f
    var recordedDensity=0f
    var pass:PanelBackdropPass?=null
}

internal class JoinedMessageBackdrop(private val graphics:GraphicsContext) {
    val groups=mutableStateMapOf<String,JoinedMessageGlass>()

    fun attach(id:String):JoinedMessageGlass = groups.getOrPut(id) { JoinedMessageGlass(graphics.createGraphicsLayer()) }

    fun detach(id:String,row:String) {
        val group=groups[id] ?: return
        group.rows.remove(row)
        if(group.rows.isEmpty()) {
            groups.remove(id)
            graphics.releaseGraphicsLayer(group.layer)
        }
    }
}

internal val LocalJoinedMessageBackdrop=staticCompositionLocalOf<JoinedMessageBackdrop?> { null }
private const val joinedBackdropScale=.5f

// Keep the half-resolution raster aligned to the wallpaper when the group moves by one screen pixel.
internal fun joinedWallpaperSampleOrigin(bounds:Rect,wallpaperOrigin:Offset):Offset {
    val relative=(bounds.topLeft-wallpaperOrigin)*joinedBackdropScale
    return wallpaperOrigin+Offset(floor(relative.x),floor(relative.y))/joinedBackdropScale
}

@Composable internal fun rememberJoinedMessageBackdrop(enabled:Boolean):JoinedMessageBackdrop? {
    if(!enabled || LocalCardBackdrop.current==null || LocalBlurRadius.current<=0f || !LocalBlurMessageBubbles.current) return null
    val graphics=LocalGraphicsContext.current
    return remember(graphics) { JoinedMessageBackdrop(graphics) }
}

@Composable internal fun Modifier.recordJoinedMessageBackdrop(joined:JoinedMessageBackdrop?):Modifier {
    val wallpaper=LocalCardBackdrop.current
    if(joined==null || wallpaper==null) return this
    val radius=LocalBlurRadius.current.dp
    val style=LocalGlassStyle.current
    val reflections=glassReflections()
    return drawWithCache {
        val blur=radius.toPx()*joinedBackdropScale
        onDrawWithContent {
            val source=wallpaper.origin
            val layers=wallpaper.layers
            if(joined.groups.isNotEmpty() && source.isSpecified && layers.isNotEmpty()) {
                val dim=wallpaper.dim()
                val opacity=layers.map { it.opacity() }
                for(group in joined.groups.values) {
                    var bounds=Rect.Zero
                    for(row in group.rows.values) {
                        if(!row.isEmpty) bounds=if(bounds.isEmpty) row else Rect(minOf(bounds.left,row.left),
                            minOf(bounds.top,row.top),maxOf(bounds.right,row.right),maxOf(bounds.bottom,row.bottom))
                    }
                    if(bounds.width<=0f || bounds.height<=0f) continue
                    val sampleOrigin=joinedWallpaperSampleOrigin(bounds,source)
                    val sampleSize=Size(ceil(bounds.width*joinedBackdropScale)+1f,ceil(bounds.height*joinedBackdropScale)+1f)
                    val offset=source-sampleOrigin
                    val passChanged=sampleSize!=group.sampleSize || style!=group.recordedStyle ||
                        blur!=group.recordedBlur || density!=group.recordedDensity || reflections!=group.recordedReflections
                    if(passChanged || offset!=group.sourceOffset || layers!=group.recordedLayers ||
                        opacity!=group.recordedOpacity || dim!=group.recordedDim) {
                        val pass=if(passChanged || group.pass==null) {
                            panelBackdropPass(sampleSize,density*joinedBackdropScale,blur,style,
                                cornerRadius=minOf(18.dp.toPx()*joinedBackdropScale,sampleSize.minDimension/2),
                                reflections=reflections).also {
                                group.layer.renderEffect=it.effect
                                group.pass=it
                                group.recordedDensity=density
                            }
                        } else requireNotNull(group.pass)
                        val bleed=pass.bleed.toFloat()
                        group.layer.record(this,layoutDirection,pass.viewport) {
                            translate(bleed,bleed) {
                                scale(joinedBackdropScale,joinedBackdropScale,Offset.Zero) {
                                    drawWallpaperSample(layers,offset,dim,size/joinedBackdropScale)
                                }
                            }
                        }
                        group.sourceOffset=offset
                        group.recordedLayers=layers
                        group.recordedOpacity=opacity
                        group.recordedDim=dim
                        group.recordedStyle=style
                        group.recordedReflections=reflections
                        group.recordedBlur=blur
                        group.sampleSize=sampleSize
                    }
                    val padding=requireNotNull(group.pass).bleed/joinedBackdropScale
                    val origin=sampleOrigin-Offset(padding,padding)
                    // Compute all clip offsets from the same layout snapshot as the shared raster.
                    group.rowShifts=group.rows.mapValues { (_,row) -> origin-row.topLeft }
                }
            }
            drawContent()
        }
    }
}

@Composable internal fun Modifier.messageBackdrop(shape:Shape,joinAbove:Boolean=false,joinBelow:Boolean=false,
    joinedBubble:JoinedBubble?=null):Modifier {
    if(!LocalBlurMessageBubbles.current) return this
    // Extra needs the exact outline of each row to refract along its individual corners.
    val backdrop=LocalJoinedMessageBackdrop.current.takeUnless { LocalGlassStyle.current==GlassStyle.EXTRA }
    var group by remember(backdrop,joinedBubble) { mutableStateOf<JoinedMessageGlass?>(null) }
    if(backdrop!=null && joinedBubble!=null) DisposableEffect(backdrop,joinedBubble) {
        val glass=backdrop.attach(joinedBubble.group)
        glass.rows[joinedBubble.row]=Rect.Zero
        group=glass
        onDispose { backdrop.detach(joinedBubble.group,joinedBubble.row) }
    }
    return cardBackdrop(shape,null,true,joinAbove,joinBelow,joined=group,joinedRow=joinedBubble?.row)
}

internal fun messageBubbleColor(base:Color,rgb:Int):Color {
    if(rgb !in 0..0xffffff) return base
    return androidx.compose.ui.graphics.lerp(base,Color(rgb or 0xff000000.toInt()),.26f)
}

@Composable internal fun messageTint(base:Color,alpha:Float=.82f):Color =
    if(LocalBlurMessageBubbles.current) frostedTint(base,alpha) else base

@Composable internal fun Modifier.cardBackdrop(corners:Dp=22.dp):Modifier =
    cardBackdrop(RoundedCornerShape(corners))

@Composable internal fun Modifier.cardBackdrop(shape:Shape,scroll:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    minimumBlur:Dp=0.dp,showShine:Boolean=true,panelTint:Color=Color.Transparent,overlay:ScrolledBackdrop?=null):Modifier {
    return cardBackdrop(shape,null,showShine,scroll=scroll,minimumBlur=minimumBlur,panelTint=panelTint,overlay=overlay)
}

@Composable internal fun Modifier.draftChipBackdrop(shape:Shape,backdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current):Modifier =
    clip(shape).cardBackdrop(shape,null,true,scroll=backdrop,roundUnevenCorners=true)

internal val LocalPopupGlassSource=staticCompositionLocalOf { app.submarine.core.PopupGlassSource.SCREEN }
internal fun popupControlFill(panel:Color,ink:Color):Color =
    lerp(panel.copy(alpha=1f),ink.copy(alpha=1f),.27f)

@Composable internal fun popupButtonColors(panel:Color=MaterialTheme.colorScheme.surfaceContainerHigh) =
    ButtonDefaults.filledTonalButtonColors(
        containerColor=popupControlFill(panel,MaterialTheme.colorScheme.onSurface),
        contentColor=MaterialTheme.colorScheme.onSurface
    )

@Composable internal fun PopupControlTheme(panel:Color,content:@Composable ()->Unit) {
    val colors=MaterialTheme.colorScheme
    MaterialTheme(
        colorScheme=colors.copy(
            secondaryContainer=popupControlFill(panel,colors.onSurface),
            onSecondaryContainer=colors.onSurface
        ),
        content=content
    )
}

@Composable internal fun MacroFilterChip(
    selected:Boolean,onClick:()->Unit,label:@Composable ()->Unit,leadingIcon:(@Composable ()->Unit)?=null,
    enabled:Boolean=true
) {
    val colors=MaterialTheme.colorScheme
    FilterChip(
        selected=selected,onClick=onClick,label=label,leadingIcon=leadingIcon,enabled=enabled,
        colors=FilterChipDefaults.filterChipColors(
            containerColor=colors.secondaryContainer,labelColor=colors.onSecondaryContainer,
            selectedContainerColor=colors.primary,selectedLabelColor=colors.onPrimary,
            selectedLeadingIconColor=colors.onPrimary
        )
    )
}

private val LocalMacroDialogOpacity=staticCompositionLocalOf { 0f }
internal val LocalWidgetMacroTransition=staticCompositionLocalOf { false }

@Composable internal fun MacroPopupBackdrop(screen:ScrolledBackdrop?=LocalScrolledBackdrop.current,content:@Composable ()->Unit) {
    CompositionLocalProvider(LocalMacroDialogOpacity provides .86f) {
        PopupControlTheme(MaterialTheme.colorScheme.surfaceContainerHigh) {
            if(LocalPopupGlassSource.current==app.submarine.core.PopupGlassSource.SCREEN) {
                CompositionLocalProvider(LocalCardBackdrop provides null,LocalScrolledBackdrop provides screen,content=content)
            } else content()
        }
    }
}

@Composable internal fun Modifier.popupBackdrop(shape:Shape,scroll:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    minimumBlur:Dp=0.dp):Modifier = clip(shape).cardBackdrop(shape,
    scroll=scroll.takeIf { LocalPopupGlassSource.current==app.submarine.core.PopupGlassSource.SCREEN },minimumBlur=minimumBlur)

internal enum class GlassPanelEdge { TOP, BOTTOM }

@Composable internal fun Modifier.glassConversationPanel(edge:GlassPanelEdge,scroll:ScrolledBackdrop?,boundaryShade:Boolean=false):Modifier {
    val panel=cardBackdrop(androidx.compose.ui.graphics.RectangleShape,edge,true,scroll=scroll)
    if(!boundaryShade) return panel
    return panel.drawWithCache {
        val top=edge==GlassPanelEdge.TOP
        val height=minOf((if(top) 10.dp else 7.dp).toPx(),size.height)
        val y=if(top) 0f else size.height-height
        val shade=Color.Black.copy(alpha=if(top) .22f else .14f)
        val gradient=Brush.verticalGradient(if(top) listOf(shade,Color.Transparent) else listOf(Color.Transparent,shade),
            startY=y,endY=y+height)
        onDrawWithContent {
            drawContent()
            if(height>0f) drawRect(gradient,topLeft=Offset(0f,y),size=Size(size.width,height))
        }
    }
}

@Composable private fun Modifier.cardBackdrop(shape:Shape,edge:GlassPanelEdge?,showShine:Boolean,
    joinAbove:Boolean=false,joinBelow:Boolean=false,scroll:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    minimumBlur:Dp=0.dp,roundUnevenCorners:Boolean=false,joined:JoinedMessageGlass?=null,joinedRow:String?=null,
    panelTint:Color=Color.Transparent,overlay:ScrolledBackdrop?=null):Modifier {
    val backdrop=LocalCardBackdrop.current
    if(backdrop==null && scroll==null && overlay==null) return if(panelTint.alpha>0f) background(panelTint,shape) else this
    val style=LocalGlassStyle.current
    val radius=LocalBlurRadius.current
    val volumeHighlight=showShine && glassReflections()
    val outlineEnabled=showShine && LocalGlassOutline.current
    val shadeHeader=outlineEnabled && edge==GlassPanelEdge.BOTTOM && !volumeHighlight
    val drawShine=outlineEnabled && !shadeHeader && !volumeHighlight
    val rimStrength=if(edge==GlassPanelEdge.TOP) .55f else 1f
    val glassLayer=if(joined!=null || (style==GlassStyle.CLASSIC && scroll==null && minimumBlur==0.dp)) null else rememberGraphicsLayer()
    var origin by remember { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned {
        val placed=it.localToScreen(Offset.Zero)
        if(joined!=null && joinedRow!=null) {
            if(placed.isSpecified) joined.rows[joinedRow]=Rect(placed,Size(it.size.width.toFloat(),it.size.height.toFloat()))
        } else {
            origin=placed
        }
    }.drawWithCache {
        val shapeOutline=shape.createOutline(size,layoutDirection,this)
        val outline=Path().apply { addOutline(shapeOutline) }
        val roundRect=(shapeOutline as? Outline.Rounded)?.roundRect
        val cornerRadius=roundRect?.takeIf { corners ->
            roundUnevenCorners || corners.topLeftCornerRadius==corners.topRightCornerRadius &&
                corners.topLeftCornerRadius==corners.bottomLeftCornerRadius && corners.topLeftCornerRadius==corners.bottomRightCornerRadius
        }?.topLeftCornerRadius?.x
        val strokeWidth=1.3.dp.toPx()
        val stroke=Stroke(strokeWidth)
        val seams=if((joinAbove || joinBelow) && size.width>strokeWidth) Path().apply {
            val inset=strokeWidth/2
            if(joinAbove) addRect(Rect(inset,0f,size.width-inset,strokeWidth))
            if(joinBelow) addRect(Rect(inset,size.height-strokeWidth,size.width-inset,size.height))
        } else null
        val pass=glassLayer?.let {
            panelBackdropPass(size,density,radius.dp.toPx(),style,minimumBlur.toPx(),cornerRadius,reflections=volumeHighlight,
                corners=roundRect,joinAbove=joinAbove,joinBelow=joinBelow,panelTint=panelTint)
                .also { pass -> it.renderEffect=pass.effect }
        }
        val shine=if(drawShine && (pass!=null || joined!=null) && style!=GlassStyle.CLASSIC &&
            size.width>0f && size.height>0f) {
            val shineOpacity=rimStrength*when(style) {
                GlassStyle.CLASSIC -> 0f
                GlassStyle.SOFT -> .22f
                GlassStyle.MEDIUM -> .34f
                GlassStyle.STRONG -> .46f
                GlassStyle.EXTRA -> .42f
            }
            Brush.linearGradient(
                listOf(Color.White.copy(alpha=shineOpacity),Color.Transparent,Color.White.copy(alpha=shineOpacity*.38f)),
                end=Offset(size.width,if(joinAbove || joinBelow) 0f else size.height))
        } else null
        val shadeDepth=minOf(5.dp.toPx(),size.height)
        val headerShade=if(shadeHeader && pass!=null && style!=GlassStyle.CLASSIC && shadeDepth>0f) {
            Brush.verticalGradient(listOf(Color.Transparent,Color.Black.copy(alpha=.10f)),
                startY=size.height-shadeDepth,endY=size.height)
        } else null
        onDrawWithContent {
            val wallpaperOrigin=backdrop?.origin ?: Offset.Unspecified
            val sharedShift=if(joined!=null && joinedRow!=null) joined.rowShifts[joinedRow] else null
            val panelOrigin=if(sharedShift==null && joined!=null && joinedRow!=null) {
                joined.rows[joinedRow]?.takeUnless { it.isEmpty }?.topLeft ?: Offset.Unspecified
            } else origin
            val layers=backdrop?.layers.orEmpty()
            val hasWallpaper=wallpaperOrigin.isSpecified && layers.isNotEmpty()
            val scrollOrigin=scroll?.origin ?: Offset.Unspecified
            val overlayOrigin=overlay?.origin ?: Offset.Unspecified
            val canDraw=(sharedShift!=null || (hasWallpaper || scrollOrigin.isSpecified || overlayOrigin.isSpecified) && panelOrigin.isSpecified) &&
                size.width>0f && size.height>0f
            if(canDraw) {
                val dim=backdrop?.dim?.invoke() ?: Color.Transparent
                fun DrawScope.drawScene(pad:Float) {
                    if(hasWallpaper) drawWallpaperSample(layers,wallpaperOrigin-panelOrigin+Offset(pad,pad),dim)
                    if(scroll!=null && scrollOrigin.isSpecified) {
                        translate(scrollOrigin.x-panelOrigin.x+pad,scrollOrigin.y-panelOrigin.y+pad) { drawLayer(scroll.layer) }
                    }
                    if(overlay!=null && overlayOrigin.isSpecified) {
                        translate(overlayOrigin.x-panelOrigin.x+pad,overlayOrigin.y-panelOrigin.y+pad) { drawLayer(overlay.layer) }
                    }
                }
                if(joined!=null && sharedShift!=null) {
                    clipPath(outline) {
                        translate(sharedShift.x,sharedShift.y) {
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
            if(panelTint.alpha>0f && (!canDraw || pass?.shadesTint!=true)) {
                clipPath(outline) { drawRect(panelTint) }
            }
            drawContent()
            if(canDraw && headerShade!=null) {
                drawRect(headerShade,topLeft=Offset(0f,size.height-shadeDepth),size=Size(size.width,shadeDepth))
            }
            if(canDraw && shine!=null) {
                if(edge==null) {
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

@Composable internal fun paletteGlassColor(base:Color):Color =
    androidx.compose.ui.graphics.lerp(base,MaterialTheme.colorScheme.primary,.09f).copy(alpha=base.alpha)

@Composable internal fun Modifier.floatingExtraGlassShadow(shape:Shape):Modifier {
    val hasBackdrop=LocalCardBackdrop.current!=null || LocalScrolledBackdrop.current!=null
    if(!hasBackdrop || LocalGlassStyle.current!=GlassStyle.EXTRA) return this
    return shadow(3.dp,shape,clip=false,ambientColor=Color.Black.copy(alpha=.30f),
        spotColor=Color.Black.copy(alpha=.42f))
}

@Composable internal fun frostedTint(base:Color,alpha:Float=.64f):Color {
    if(LocalBlurRadius.current<=0f) return base
    val maxAlpha=when(LocalGlassStyle.current) {
        GlassStyle.CLASSIC -> 1f
        GlassStyle.SOFT -> .76f
        GlassStyle.MEDIUM -> .65f
        GlassStyle.STRONG -> .56f
        GlassStyle.EXTRA -> .43f
    }
    return paletteGlassColor(base).copy(alpha=minOf(base.alpha,alpha,maxAlpha))
}

@Composable internal fun useLightControlTransparency():Boolean =
    supportsLiquidGlass && LocalGlassStyle.current!=GlassStyle.CLASSIC && LocalBlurRadius.current>0f

@Composable internal fun macroResultColor(featured:Boolean):Color {
    val colors=MaterialTheme.colorScheme
    val fill=lerp(colors.surfaceContainerHigh,colors.onSurface,.15f)
    return (if(featured) lerp(fill,colors.primary,.18f) else fill).copy(alpha=if(useLightControlTransparency()) .92f else 1f)
}

@Composable internal fun FrostedDropdownMenu(expanded:Boolean,onDismissRequest:()->Unit,
    shape:RoundedCornerShape=RoundedCornerShape(20.dp),fadeScrollEdges:Boolean=false,
    scrolledBackdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    preferContent:Boolean=false,border:BorderStroke?=null,keepAnchorFocus:Boolean=false,
    minimumContainerOpacity:Float=0f,contentPadding:PaddingValues=PaddingValues(0.dp),
    itemSpacing:Dp=0.dp,allowStandardBlur:Boolean=false,
    content:@Composable ColumnScope.()->Unit) {
    val contentBackdrop=scrolledBackdrop.takeIf { preferContent || LocalPopupGlassSource.current==app.submarine.core.PopupGlassSource.SCREEN }
    val blur=(supportsLiquidGlass || allowStandardBlur && LocalBlurRadius.current>0f) &&
        (LocalCardBackdrop.current!=null || contentBackdrop!=null)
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
    val menuShadow=if(softShadow && !fadeScrollEdges) {
        val shadowColor=Color.Black.copy(alpha=.30f)
        Modifier.padding(vertical=5.dp).shadow(4.dp,shape,clip=false,ambientColor=shadowColor,spotColor=shadowColor)
    } else Modifier
    DropdownMenu(expanded,onDismissRequest,modifier=menuShadow.then(if(border!=null && !fadeScrollEdges)
        Modifier.border(border,shape) else Modifier),
        properties=PopupProperties(focusable=!keepAnchorFocus),
        shape=shape,containerColor=if(blur || fadeScrollEdges) Color.Transparent else color,
        shadowElevation=if(softShadow) 0.dp else MenuDefaults.ShadowElevation) {
        if(scrollHeight!=null) {
            val scroll=rememberScrollState()
            Surface(Modifier.then(if(blur) Modifier.cardBackdrop(shape,scroll=contentBackdrop,minimumBlur=7.dp,
                showShine=border==null) else Modifier),
                shape=shape,color=if(blur) color.copy(alpha=maxOf(.78f,minimumContainerOpacity)) else color,
                shadowElevation=4.dp,border=border) {
                Column(Modifier.heightIn(max=scrollHeight).verticalEdgeFade(scroll).verticalScroll(scroll)
                    .padding(contentPadding),verticalArrangement=Arrangement.spacedBy(itemSpacing),content=content)
            }
        }
        else if(blur) {
            val menuBlur=if(contentBackdrop!=null) 6.dp else 0.dp
            val menuColor=if(contentBackdrop!=null) color.copy(alpha=.74f) else frostedTint(color)
            Surface(Modifier.clip(shape).cardBackdrop(shape,scroll=contentBackdrop,minimumBlur=menuBlur,showShine=border==null),
                shape=shape,color=menuColor.copy(alpha=maxOf(menuColor.alpha,minimumContainerOpacity))) {
                Column(content=content)
            }
        }
        else content()
    }
}


internal val LocalDialogBackdropDim=staticCompositionLocalOf { true }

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
    properties:DialogProperties=DialogProperties(),
    minimumContainerOpacity:Float=0f,
    useWindowFrost:Boolean=true
) {
    val tinted=frostedTint(containerColor,.87f)
    val dimBackdrop=LocalDialogBackdropDim.current
    val widgetTransition=LocalWidgetMacroTransition.current
    val opacityFloor=maxOf(minimumContainerOpacity,LocalMacroDialogOpacity.current)
    val wallpaperOnly=LocalPopupGlassSource.current==app.submarine.core.PopupGlassSource.WALLPAPER
    val surfaceModifier=if(wallpaperOnly && useWindowFrost) modifier.clip(shape).popupBackdrop(shape) else modifier
    AlertDialog(
        onDismissRequest=onDismissRequest,
        confirmButton={
            val window=(LocalView.current.parent as? DialogWindowProvider)?.window
            if(!dimBackdrop) {
                SideEffect {
                    window?.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    window?.setWindowAnimations(0)
                }
            } else if(widgetTransition || !useWindowFrost || wallpaperOnly || LocalBlurRadius.current<=0f) {
                SideEffect { window?.setWindowAnimations(app.submarine.R.style.SubmarineDialogFade) }
            }
            PopupControlTheme(tinted,confirmButton)
        },
        modifier=surfaceModifier,
        dismissButton=dismissButton?.let { action -> { PopupControlTheme(tinted,action) } },
        icon=icon,
        title=title,
        text=if(text!=null) {
            {
                if(dimBackdrop && (useWindowFrost || widgetTransition)) {
                    val window=(LocalView.current.parent as? DialogWindowProvider)?.window
                    if(widgetTransition) {
                        var visible by remember(window) { mutableStateOf(false) }
                        LaunchedEffect(window) { withFrameNanos {}; visible=true }
                        val transition=animateFloatAsState(if(visible) 1f else 0f,tween(220),label="Widget macro backdrop")
                        DialogWindowFrost(window,animateDimWithoutBlur=true,useWindowBlur=useWindowFrost,maximumDim=.22f) { transition.value }
                    } else DialogWindowFrost(window)
                }
                text()
            }
        } else null,
        shape=shape,
        containerColor=tinted.copy(alpha=maxOf(tinted.alpha,opacityFloor)),
        properties=properties
    )
}

@Composable internal fun DialogWindowFrost(window:Window?,animateDimWithoutBlur:Boolean=false,useWindowBlur:Boolean=true,
    maximumDim:Float=1f,progress:()->Float={1f}) {
    val radius=with(LocalDensity.current) { LocalBlurRadius.current.dp.roundToPx() }
    val blurEnabled=useWindowBlur && Build.VERSION.SDK_INT>=31 && radius>0 &&
        LocalPopupGlassSource.current==app.submarine.core.PopupGlassSource.SCREEN
    if(window==null || !blurEnabled && !animateDimWithoutBlur) return
    val animation by rememberUpdatedState(progress)
    val original=remember(window,blurEnabled) { if(blurEnabled) window.attributes.blurBehindRadius else 0 }
    val originalDim=remember(window) { window.attributes.dimAmount }
    val targetDim=minOf(originalDim,maximumDim)
    val flag=WindowManager.LayoutParams.FLAG_BLUR_BEHIND
    DisposableEffect(window,blurEnabled) {
        val previouslySet=window.attributes.flags and flag!=0
        val fraction=animation().coerceIn(0f,1f)
        window.attributes=window.attributes.apply {
            if(blurEnabled) {
                blurBehindRadius=(radius*fraction).roundToInt()
                flags=flags or flag
            }
            dimAmount=targetDim*fraction
        }
        onDispose {
            window.attributes=window.attributes.apply {
                if(blurEnabled) {
                    blurBehindRadius=original
                    if(!previouslySet) flags=flags and flag.inv()
                }
                if(!animateDimWithoutBlur || animation()>0f) dimAmount=originalDim
            }
        }
    }
    LaunchedEffect(window,radius) {
        snapshotFlow { animation().coerceIn(0f,1f) }.collect { fraction ->
            val blur=(radius*fraction).roundToInt()
            val dim=targetDim*fraction
            window.attributes.apply {
                if(blurEnabled && blurBehindRadius!=blur || dimAmount!=dim) {
                    if(blurEnabled) blurBehindRadius=blur
                    dimAmount=dim
                    window.attributes=this
                }
            }
        }
    }
}
