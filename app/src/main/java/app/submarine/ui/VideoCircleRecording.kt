package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.SurfaceTexture
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.awaitEachGesture
import android.view.TextureView
import android.view.Surface
import android.media.MediaPlayer
import java.io.File
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FlashOff
import androidx.compose.material.icons.outlined.FlashOn
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.SwitchCamera
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.unit.IntOffset
import app.submarine.core.GlassStyle
import app.submarine.core.CircleBubbles
import app.submarine.core.VideoPortholeStyle
import kotlin.math.roundToInt

private class HeldCircleLayer {
    var content by mutableStateOf<(@Composable ()->Unit)?>(null)
    var backdrop by mutableStateOf<CircleRecordingBackdrop?>(null)
}

private class CircleRecordingBackdrop(val radius:Float,val style:GlassStyle,val progress:()->Float)

private val LocalHeldCircleLayer=staticCompositionLocalOf<HeldCircleLayer?> { null }
internal class PlaybackCircleLayer {
    var content by mutableStateOf<(@Composable ()->Unit)?>(null)
}
internal val LocalPlaybackCircleLayer=staticCompositionLocalOf<PlaybackCircleLayer?> { null }

@Composable internal fun HeldCircleHost(content:@Composable ()->Unit) {
    val layer=remember { HeldCircleLayer() }
    val playback=remember { PlaybackCircleLayer() }
    CompositionLocalProvider(LocalHeldCircleLayer provides layer,LocalPlaybackCircleLayer provides playback) {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.matchParentSize().circleRecordingEffect(layer.backdrop)) {
                content()
                playback.content?.invoke()
            }
            layer.content?.invoke()
        }
    }
}

@Composable private fun Modifier.circleRecordingEffect(backdrop:CircleRecordingBackdrop?):Modifier {
    if(backdrop==null) return this
    val scene=rememberGraphicsLayer()
    val lens=rememberGraphicsLayer()
    return drawWithCache {
        val blur=backdrop.radius.dp.toPx()
        val pass=panelBackdropPass(size,density,blur,backdrop.style,minimumBlurPixels=blur)
        lens.renderEffect=pass.effect
        val bleed=pass.bleed.toFloat()
        onDrawWithContent {
            val progress=backdrop.progress()
            if(progress<=0f || size.width<=0f || size.height<=0f) {
                drawContent()
            } else {
                scene.record { this@onDrawWithContent.drawContent() }
                drawLayer(scene)
                lens.record(this,layoutDirection,pass.viewport) {
                    translate(bleed,bleed) { drawLayer(scene) }
                }
                lens.alpha=progress
                clipRect { translate(-bleed,-bleed) { drawLayer(lens) } }
            }
        }
    }
}

@Composable internal fun VideoCircleRecording(
    porthole:VideoPortholeStyle, controls:VideoCircleControls, cameras:List<VideoCircleCamera>,
    hold:Boolean, remaining:Int, recording:Boolean, shown:Boolean, flying:Boolean, review:File?, onTexture:(SurfaceTexture)->Unit, onTextureLost:()->Unit,
    toggleCamera:()->Unit, toggleLight:()->Unit, cancel:()->Unit, finish:()->Unit, holdControl:Offset?,
    bubbles:CircleBubbles=CircleBubbles.OFF,amplitude:kotlinx.coroutines.flow.StateFlow<Float>?=null,
    telephoto:Boolean=false,rimTint:Int=-1,onZoom:(Float)->Unit={},onTelephoto:(Boolean)->Unit={}
) {
    val activity=androidx.activity.compose.LocalActivity.current
    val layer=LocalHeldCircleLayer.current
    val radius=LocalBlurRadius.current
    val style=LocalGlassStyle.current
    val reveal=remember { Animatable(0f) }
    val sceneBackdrop=remember(layer,radius,style) {
        if(layer!=null && radius>0f) {
            CircleRecordingBackdrop((radius*1.6f).coerceIn(16f,32f),style) { reveal.value }
        } else null
    }
    DisposableEffect(layer,sceneBackdrop) {
        if(sceneBackdrop!=null) layer?.backdrop=sceneBackdrop
        onDispose { if(layer!=null && layer.backdrop===sceneBackdrop) layer.backdrop=null }
    }
    val content:@Composable ()->Unit = {
        LaunchedEffect(shown) {
            if(shown && reveal.value==0f) withFrameNanos { }
            reveal.animateTo(if(shown) 1f else 0f,tween(230))
        }
        val rimRotation=remember { Animatable(0f) }
        val rotateRim=recording && shown && !flying
        LaunchedEffect(rotateRim) {
            if(rotateRim) while(true) {
                val remainingMs=((360f-rimRotation.value)/360f*40_000).roundToInt().coerceAtLeast(1)
                rimRotation.animateTo(360f,tween(remainingMs,easing=LinearEasing))
                rimRotation.snapTo(0f)
            }
        }
        val window=(LocalView.current.parent as? DialogWindowProvider)?.window ?: activity?.window
        val original=remember(window) { window?.attributes?.screenBrightness ?: -1f }
        val frontLight=shown && review==null && controls.front && controls.light
        var firstFrame by remember { mutableStateOf(false) }
        val pictureAlpha by animateFloatAsState(if(firstFrame) 1f else 0f,tween(220),label="Camera image")
        val backdrop by animateColorAsState(if(frontLight) Color.White else Color.Black.copy(alpha=if(sceneBackdrop==null) .75f else .56f),
            tween(230),label="Video recording backdrop")
        val brightness by animateFloatAsState(if(frontLight) 1f else 0f,tween(230),label="Screen light")
        DisposableEffect(window) {
            if(!hold) window?.setDimAmount(0f)
            onDispose { window?.let { it.attributes=it.attributes.apply { screenBrightness=original } } }
        }
        SideEffect {
            window?.let {
                val value=if(brightness==0f) original else maxOf(original,.45f)+
                    (1f-maxOf(original,.45f))*brightness
                if(it.attributes.screenBrightness!=value) it.attributes=it.attributes.apply { screenBrightness=value }
            }
        }
        Box(Modifier.fillMaxSize().background(backdrop.copy(alpha=backdrop.alpha*reveal.value))) {
        BoxWithConstraints(Modifier.matchParentSize().systemBarsPadding().padding(16.dp)) {
            val side=minOf(maxWidth-8.dp,maxHeight-112.dp,420.dp).coerceAtLeast(72.dp)
            FilledTonalIconButton(onClick=cancel,modifier=Modifier.align(Alignment.TopEnd).graphicsLayer { alpha=reveal.value }) {
                Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_cancel_video_recording))
            }
            if(recording) Surface(Modifier.align(Alignment.TopCenter).graphicsLayer { alpha=reveal.value },shape=CircleShape,
                color=MaterialTheme.colorScheme.errorContainer) {
                Text("%d:%02d".format(remaining/60,remaining%60),Modifier.padding(horizontal=16.dp,vertical=8.dp),
                    color=MaterialTheme.colorScheme.onErrorContainer,style=MaterialTheme.typography.titleMedium)
            }
            val travel=with(androidx.compose.ui.platform.LocalDensity.current) { maxHeight.toPx()*.30f }
            val sideways=with(androidx.compose.ui.platform.LocalDensity.current) { maxWidth.toPx()*.25f }
            var bubbleBounds by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
            val recordingLevel=if(recording && bubbles==CircleBubbles.AUDIO) amplitude?.collectAsState() else null
            Box(Modifier.matchParentSize().videoCircleBubbles(
                shown && !flying && bubbles!=CircleBubbles.OFF,continuous=true,
                audioReactive=bubbles==CircleBubbles.AUDIO,toTop=true,circleBounds={bubbleBounds}
            ) { if(!recording) 0f else if(bubbles==CircleBubbles.SUBTLE) .55f else recordingLevel?.value ?: 0f })
            Box(Modifier.align(Alignment.Center).size(side).graphicsLayer {
                alpha=reveal.value
                scaleX=if(flying) .38f+.62f*reveal.value else .84f+.16f*reveal.value
                scaleY=scaleX
                translationY=if(flying) travel*(1f-reveal.value) else 0f
                translationX=if(flying) sideways*(1f-reveal.value) else 0f
            }.onGloballyPositioned { bubbleBounds=it.boundsInWindow() }.clip(CircleShape).background(Color.Black)
                .pointerInput(recording,controls.front,controls.telephoto) {
                    if(recording) awaitEachGesture {
                        do {
                            val event=awaitPointerEvent()
                            if(event.changes.count { it.pressed && it.previousPressed }>=2) {
                                val factor=event.calculateZoom()
                                if(factor.isFinite() && factor>0f && factor!=1f) onZoom(factor)
                                event.changes.forEach { it.consume() }
                            }
                        } while(event.changes.any { it.pressed })
                    }
                },
                contentAlignment=Alignment.Center) {
                val textureReady by rememberUpdatedState(onTexture)
                val textureLost by rememberUpdatedState(onTextureLost)
                if(review!=null) CircleRecordingPreview(review) else AndroidView(factory={ context -> TextureView(context).apply {
                    surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                        override fun onSurfaceTextureAvailable(texture:SurfaceTexture,w:Int,h:Int) { textureReady(texture) }
                        override fun onSurfaceTextureSizeChanged(texture:SurfaceTexture,w:Int,h:Int) = Unit
                        override fun onSurfaceTextureUpdated(texture:SurfaceTexture) { if(!firstFrame) firstFrame=true }
                        override fun onSurfaceTextureDestroyed(texture:SurfaceTexture):Boolean { textureLost(); return true }
                    }
                } },modifier=Modifier.fillMaxSize().graphicsLayer { alpha=pictureAlpha })
                if(!recording && review==null) CircularProgressIndicator(Modifier.size(28.dp))
                VideoPorthole(porthole,Modifier.fillMaxSize().graphicsLayer { rotationZ=rimRotation.value },rimTint)
            }
            if(review==null) Row(Modifier.align(Alignment.BottomStart).graphicsLayer { alpha=reveal.value },horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilledTonalIconButton(onClick=toggleCamera,enabled=cameras.size>1 && recording) {
                    Icon(Icons.Outlined.SwitchCamera,stringResource(LocalizedStrings.ui_change_the_camera))
                }
                if(telephoto && !controls.front) cameras.firstOrNull { !it.front }?.teleZoom?.let { zoom ->
                    val selected=controls.telephoto
                    FilledIconToggleButton(checked=selected,enabled=recording,onCheckedChange={ onTelephoto(it) }) {
                        Text(if(selected) "1×" else "${kotlin.math.round(zoom).toInt()}×",modifier=Modifier.semantics { contentDescription=if(selected) "Основная камера" else "Телеобъектив" })
                    }
                }
                FilledIconToggleButton(checked=controls.light,onCheckedChange={toggleLight()},
                    enabled=recording && !controls.telephoto && (controls.front || cameras.any { !it.front && it.flash })) {
                    Icon(if(controls.light) Icons.Outlined.FlashOn else Icons.Outlined.FlashOff,
                        if(controls.front) stringResource(LocalizedStrings.ui_screenlighting) else stringResource(LocalizedStrings.ui_outbreak))
                }
            }
            if(!hold) FilledIconButton(onClick=finish,enabled=shown && (recording || review!=null),modifier=Modifier.align(Alignment.BottomEnd).size(54.dp).graphicsLayer { alpha=reveal.value },
                colors=IconButtonDefaults.filledIconButtonColors(containerColor=MaterialTheme.colorScheme.error,
                    contentColor=MaterialTheme.colorScheme.onError)) {
                Icon(if(review!=null) Icons.Outlined.Send else Icons.Outlined.Stop,
                    if(review!=null) stringResource(LocalizedStrings.ui_send_a_video_circle) else stringResource(LocalizedStrings.ui_complete_the_videotape),
                    modifier=if(review!=null) Modifier.absoluteOffset(x=.75.dp) else Modifier)
            }
        }
            if(hold && holdControl!=null) {
                Surface(modifier=Modifier.absoluteOffset {
                    val radius=21.dp.toPx()
                    IntOffset((holdControl.x-radius).roundToInt(),(holdControl.y-radius).roundToInt())
                }.size(42.dp).graphicsLayer { alpha=reveal.value }
                    .semantics { contentDescription="Отпустите для отправки видеокружка" },
                    shape=CircleShape,color=MaterialTheme.colorScheme.error,contentColor=MaterialTheme.colorScheme.onError) {
                    Box(contentAlignment=Alignment.Center) { Icon(Icons.Outlined.Videocam,null,Modifier.size(21.dp)) }
                }
            }
        }
    }
    if(hold) {
        val target=checkNotNull(layer)
        val currentContent by rememberUpdatedState(content)
        DisposableEffect(target) {
            val render:@Composable ()->Unit = { currentContent() }
            target.content=render
            onDispose { if(target.content === render) target.content=null }
        }
    } else Dialog(onDismissRequest=cancel,properties=DialogProperties(
        usePlatformDefaultWidth=false,dismissOnClickOutside=false,decorFitsSystemWindows=false
    )) { content() }

}


@Composable private fun CircleRecordingPreview(file:File) {
    val player=remember(file) { MediaPlayer() }
    var ready by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    DisposableEffect(player) {
        try {
            player.setDataSource(file.path)
            player.setOnPreparedListener { ready=true; it.seekTo(1) }
            player.setOnCompletionListener { playing=false; it.seekTo(1) }
            player.prepareAsync()
        } catch(e:Exception) { android.util.Log.w("SubmarineCapture","Cannot preview video",e) }
        onDispose { player.release() }
    }
    Box(Modifier.fillMaxSize().clickable(enabled=ready) {
        if(playing) player.pause() else player.start()
        playing=!playing
    },contentAlignment=Alignment.Center) {
        AndroidView(factory={context-> TextureView(context).apply {
            surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                var surface:Surface?=null
                override fun onSurfaceTextureAvailable(texture:SurfaceTexture,w:Int,h:Int) { surface=Surface(texture); player.setSurface(surface) }
                override fun onSurfaceTextureSizeChanged(texture:SurfaceTexture,w:Int,h:Int)=Unit
                override fun onSurfaceTextureUpdated(texture:SurfaceTexture)=Unit
                override fun onSurfaceTextureDestroyed(texture:SurfaceTexture):Boolean { surface?.release(); return true }
            }
        }},modifier=Modifier.fillMaxSize())
        if(!playing) FilledTonalIconButton(onClick={ if(ready) { player.start(); playing=true } },enabled=ready) {
            Icon(Icons.Outlined.PlayArrow,stringResource(LocalizedStrings.ui_watch_the_tape))
        }
    }
}
