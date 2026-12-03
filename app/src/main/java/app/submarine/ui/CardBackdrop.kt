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
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlin.math.roundToInt

internal class WallpaperBackdrop {
    var origin by mutableStateOf(Offset.Unspecified)
    var layers by mutableStateOf(emptyList<WallpaperLayer>())
}

internal data class WallpaperLayer(val graphics:GraphicsLayer,val opacity:()->Float)

internal val LocalCardBackdrop = staticCompositionLocalOf<WallpaperBackdrop?> { null }
internal val LocalBlurRadius = staticCompositionLocalOf { 0f }
internal val LocalBlurMessageBubbles = staticCompositionLocalOf { false }

@Composable internal fun Modifier.messageBackdrop(corners:Dp):Modifier =
    if(LocalBlurMessageBubbles.current) cardBackdrop(corners) else this

@Composable internal fun messageTint(base:Color):Color =
    if(LocalBlurMessageBubbles.current) frostedTint(base,.82f) else base

@Composable internal fun Modifier.cardBackdrop(corners:Dp=22.dp):Modifier =
    cardBackdrop(RoundedCornerShape(corners))

@Composable internal fun Modifier.cardBackdrop(shape:Shape):Modifier {
    val backdrop=LocalCardBackdrop.current ?: return this
    var origin by remember(backdrop) { mutableStateOf(Offset.Unspecified) }
    return onGloballyPositioned { origin=it.localToScreen(Offset.Zero) }.drawWithCache {
        val outline=Path().apply { addOutline(shape.createOutline(size,layoutDirection,this@drawWithCache)) }
        onDrawWithContent {
            val wallpaperOrigin=backdrop.origin
            val panelOrigin=origin
            val layers=backdrop.layers
            if(wallpaperOrigin.isSpecified && panelOrigin.isSpecified && layers.isNotEmpty()) {
                clipPath(outline) {
                    translate(wallpaperOrigin.x-panelOrigin.x,wallpaperOrigin.y-panelOrigin.y) {
                        for(layer in layers) {
                            layer.graphics.alpha=layer.opacity()
                            drawLayer(layer.graphics)
                        }
                    }
                }
            }
            drawContent()
        }
    }.drawScrolledBackdrop(LocalScrolledBackdrop.current,shape)
}

@Composable internal fun frostedTint(base:Color,alpha:Float=.64f):Color =
    if(LocalBlurRadius.current>0f) base.copy(alpha=minOf(base.alpha,alpha)) else base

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
