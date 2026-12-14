package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.submarine.net.*
import org.webrtc.*
import kotlin.math.roundToInt

private class CallTexture(context:Context,egl:EglBase.Context,private val frames:CallFrames):TextureView(context),TextureView.SurfaceTextureListener {
    val renderer=EglRenderer("SubmarineVideo")
    private var closed=false
    init {
        renderer.init(egl,EglBase.CONFIG_PLAIN,GlRectDrawer())
        surfaceTextureListener=this
    }
    override fun onSurfaceTextureAvailable(surface:SurfaceTexture,width:Int,height:Int) {
        renderer.createEglSurface(surface); onSurfaceTextureSizeChanged(surface,width,height); frames.sink=renderer
    }
    override fun onSurfaceTextureSizeChanged(surface:SurfaceTexture,width:Int,height:Int) {
        if(height>0) renderer.setLayoutAspectRatio(width.toFloat()/height)
    }
    override fun onSurfaceTextureUpdated(surface:SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(surface:SurfaceTexture):Boolean {
        if(!closed) {
            if(frames.sink===renderer) frames.sink=null
            renderer.releaseEglSurface { surface.release() }
            return false
        }
        return true
    }
    fun close() {
        if(frames.sink===renderer) frames.sink=null
        closed=true; renderer.release()
    }
}

@Composable private fun Feed(media:CallVideo,frames:CallFrames,mirror:Boolean,modifier:Modifier) {
    AndroidView(modifier=modifier,factory={CallTexture(it,media.egl.eglBaseContext,frames)},onRelease={it.close()},
        update={ it.renderer.setMirror(mirror) })
}

@Composable internal fun VideoCallScreen(call:CallState,controller:CallController,enable:()->Unit,invite:()->Unit,pingModifier:Modifier,avatar:@Composable ()->Unit) {
    val media=controller.video ?: return
    var controls by remember(call.id) { mutableStateOf(true) }
    Box(Modifier.fillMaxSize().background(Color(0xff101a21))) {
        Box(Modifier.fillMaxSize().clickable { controls=!controls },contentAlignment=Alignment.Center) {
            if(!call.remoteVideo) avatar()
            AnimatedVisibility(call.remoteVideo,enter=fadeIn(),exit=fadeOut()) { Feed(media,media.remote,false,Modifier.fillMaxSize()) }
        }
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val density=LocalDensity.current.density
        val w=constraints.maxWidth.toFloat()
        val h=constraints.maxHeight.toFloat()
        var size by remember(call.id) {mutableFloatStateOf(112f)}
        var dx by remember(call.id) {mutableFloatStateOf(0f)}
        var dy by remember(call.id) {mutableFloatStateOf(0f)}
        if(call.localVideo) {
            val maxX=(w-size*density).coerceAtLeast(0f)
            val maxY=(h-size*1.32f*density).coerceAtLeast(0f)
            Box(Modifier.offset { IntOffset((maxX-12*density+dx).coerceIn(0f,maxX).roundToInt(),(64*density+dy).coerceIn(0f,maxY).roundToInt()) }
                .size(size.dp,(size*1.32f).dp).clip(RoundedCornerShape(18.dp)).background(Color.Black)
                .pointerInput(w,h) { detectTransformGestures { _,pan,zoom,_ ->
                    size=(size*zoom).coerceIn(80f,minOf(200f,w/density,h/density/1.32f).coerceAtLeast(80f))
                    val limitX=(w-size*density).coerceAtLeast(0f); val limitY=(h-size*1.32f*density).coerceAtLeast(0f)
                    dx=(dx+pan.x).coerceIn(-limitX+12*density,12*density)
                    dy=(dy+pan.y).coerceIn(-64*density,limitY-64*density)
                } }) { Feed(media,media.preview,call.frontCamera,Modifier.fillMaxSize()) }
        }
        var pingX by rememberSaveable(call.id) { mutableFloatStateOf(1f) }
        var pingY by rememberSaveable(call.id) { mutableFloatStateOf(0f) }
        var pingSize by remember(call.id) { mutableStateOf(IntSize.Zero) }
        val roomX=(w-pingSize.width).coerceAtLeast(0f)
        val roomY=(h-pingSize.height).coerceAtLeast(0f)
        val insetX=minOf(12*density,roomX/2)
        val insetY=minOf(12*density,roomY/2)
        val travelX=roomX-2*insetX
        val travelY=roomY-2*insetY
        AnimatedVisibility(
            visible=controls,enter=fadeIn(),exit=fadeOut(),
            modifier=Modifier.align(AbsoluteAlignment.TopLeft).zIndex(1f)
                .absoluteOffset { IntOffset((insetX+travelX*pingX).roundToInt(),(insetY+travelY*pingY).roundToInt()) }
                .graphicsLayer { alpha=if(pingSize==IntSize.Zero) 0f else 1f }
        ) {
            Column(
                Modifier.onSizeChanged { pingSize=it }
                    .pointerInput(travelX,travelY) {
                        detectDragGestures { change,drag ->
                            change.consume()
                            if(travelX>0) pingX=(pingX+drag.x/travelX).coerceIn(0f,1f)
                            if(travelY>0) pingY=(pingY+drag.y/travelY).coerceIn(0f,1f)
                        }
                    },
                horizontalAlignment=AbsoluteAlignment.Right,
                verticalArrangement=Arrangement.spacedBy(6.dp)
            ) {
                VideoPingBadge(call.id,call.rttMs,pingModifier,call.viaRelay)
                call.iceRoute?.let { CallRouteDetails(it) }
            }
        }
        val cameraHint=remember(call.id) { MutableTransitionState(false) }
        cameraHint.targetState=controls && call.remoteVideo && !call.localVideo && call.videoAvailable
        AnimatedVisibility(
            visibleState=cameraHint,
            modifier=Modifier.align(Alignment.BottomCenter).padding(bottom=96.dp),
            enter=fadeIn(tween(330,120))+slideInVertically(tween(330,120)) { it/6 },
            exit=fadeOut(tween(160))
        ) {
            OutlinedButton(
                onClick=enable,enabled=cameraHint.targetState,shape=CircleShape,
                border=BorderStroke(1.dp,Color.White.copy(alpha=.38f)),
                colors=ButtonDefaults.outlinedButtonColors(containerColor=Color.Black.copy(alpha=.48f),contentColor=Color.White)
            ) {
                Icon(Icons.Outlined.Videocam,null,Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(LocalizedStrings.ui_turn_on_the_camera))
            }
        }
        AnimatedVisibility(controls,Modifier.align(Alignment.BottomCenter).padding(bottom=24.dp),enter=fadeIn()+slideInVertically { it/2 },exit=fadeOut()) {
            BoxWithConstraints(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
            val count=if(call.canInvite && !call.inviting && call.member==null) 5 else 4
            val button=Modifier.size(((maxWidth-8.dp*count)/count).coerceIn(40.dp,60.dp))
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                if(call.canInvite && !call.inviting && call.member==null) FilledTonalIconButton(modifier=button,onClick=invite) { Icon(Icons.Outlined.PersonAdd,stringResource(LocalizedStrings.ui_invite_a_participant)) }
                FilledTonalIconButton(modifier=button,onClick=controller::toggleMute) { Icon(if(call.muted) Icons.Outlined.MicOff else Icons.Outlined.Mic,stringResource(LocalizedStrings.ui_microphone)) }
                if(!call.localVideo) FilledTonalIconButton(modifier=button,onClick=controller::toggleSpeaker) { Icon(if(call.speaker) Icons.Outlined.VolumeUp else Icons.Outlined.Hearing,stringResource(LocalizedStrings.ui_high_pitched)) }
                FilledTonalIconButton(modifier=button,onClick={ if(call.localVideo) controller.stopCamera() else enable() }) {
                    Icon(if(call.localVideo) Icons.Outlined.VideocamOff else Icons.Outlined.Videocam,if(call.localVideo) stringResource(LocalizedStrings.ui_turn_off_the_camera) else stringResource(LocalizedStrings.ui_turn_on_the_camera))
                }
                if(call.localVideo) FilledTonalIconButton(modifier=button,onClick=controller::switchCamera) { Icon(Icons.Outlined.Cameraswitch,stringResource(LocalizedStrings.ui_change_the_camera)) }
                FilledIconButton(modifier=button,onClick=controller::end,colors=IconButtonDefaults.filledIconButtonColors(containerColor=Color(0xffc84050))) { Icon(Icons.Outlined.CallEnd,stringResource(LocalizedStrings.ui_complete),tint=Color.White) }
            }
            }
        }
        }
    }
}

@Composable internal fun CallRouteIcon(relay:Boolean?,size:androidx.compose.ui.unit.Dp,tint:Color=LocalContentColor.current) {
    if(relay==null) return
    if(!relay) Icon(Icons.Outlined.Public,"Напрямую",Modifier.size(size),tint=tint)
    else Icon(androidx.compose.ui.res.painterResource(app.submarine.R.drawable.ic_call_vk),"VK TURN",Modifier.size(size),tint=Color.Unspecified)
}

@Composable internal fun VideoPingBadge(callId:String,milliseconds:Long?,modifier:Modifier=Modifier,viaRelay:Boolean?=null) {
    val style=MaterialTheme.typography.labelSmall.copy(fontFeatureSettings="tnum")
    val measurer=androidx.compose.ui.text.rememberTextMeasurer()
    var reservedDigits by remember(callId) {mutableIntStateOf(4)}
    val digits=maxOf(reservedDigits,milliseconds?.toString()?.length ?: 0)
    SideEffect {reservedDigits=digits}
    val pixels=remember(measurer,style,digits) {
        ('0'..'9').maxOf {digit->measurer.measure(digit.toString().repeat(digits)+" мс",style,maxLines=1).size.width}
    }
    val width=with(LocalDensity.current) {pixels.toDp()}
    Surface(modifier=modifier,shape=CircleShape,color=Color.Black.copy(alpha=.44f)) {
        Row(Modifier.padding(horizontal=8.dp,vertical=3.dp),verticalAlignment=Alignment.CenterVertically) {
            CallRouteIcon(viaRelay,12.dp,Color.White)
            Crossfade(milliseconds,animationSpec=tween(150),label="videoLatency") { value ->
                Text(value?.let {"$it мс"} ?: "—",Modifier.width(width),textAlign=androidx.compose.ui.text.style.TextAlign.Center,
                    maxLines=1,softWrap=false,style=style,color=Color.White.copy(alpha=.82f))
            }
        }
    }
}
