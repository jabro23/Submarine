package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.*
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Canvas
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
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.submarine.net.*
import org.webrtc.*
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

private val VideoControlInset = 12.dp
private const val VideoPingEdgeTolerance = .5f

private fun Rect.clampVideoPing(point:Offset)=Offset(point.x.coerceIn(left,right),point.y.coerceIn(top,bottom))

internal fun avoidVideoPingOverlap(position:Offset,bounds:Rect,obstacle:Rect?):Offset {
    val point=bounds.clampVideoPing(position)
    if(obstacle==null || !obstacle.blocksPingX(point.x) || !obstacle.blocksPingY(point.y)) return point
    return listOf(
        Offset(obstacle.left,point.y),Offset(obstacle.right,point.y),
        Offset(point.x,obstacle.top),Offset(point.x,obstacle.bottom)
    ).filter { it.x in bounds.left..bounds.right && it.y in bounds.top..bounds.bottom }
        .minByOrNull { abs(it.x-point.x)+abs(it.y-point.y) } ?: point
}

internal fun dragVideoPing(position:Offset,delta:Offset,bounds:Rect,obstacle:Rect?):Offset {
    val start=avoidVideoPingOverlap(position,bounds,obstacle)
    val target=bounds.clampVideoPing(start+delta)
    if(obstacle==null) return target
    val x=if(obstacle.blocksPingY(start.y)) when {
        start.x<=obstacle.left+VideoPingEdgeTolerance -> minOf(target.x,obstacle.left)
        start.x>=obstacle.right-VideoPingEdgeTolerance -> maxOf(target.x,obstacle.right)
        else -> target.x
    } else target.x
    val y=if(obstacle.blocksPingX(x)) when {
        start.y<=obstacle.top+VideoPingEdgeTolerance -> minOf(target.y,obstacle.top)
        start.y>=obstacle.bottom-VideoPingEdgeTolerance -> maxOf(target.y,obstacle.bottom)
        else -> target.y
    } else target.y
    return bounds.clampVideoPing(Offset(x,y))
}

private fun Rect.blocksPingX(x:Float)=x>left+VideoPingEdgeTolerance && x<right-VideoPingEdgeTolerance
private fun Rect.blocksPingY(y:Float)=y>top+VideoPingEdgeTolerance && y<bottom-VideoPingEdgeTolerance

internal class CallTexture(context:Context,egl:EglBase.Context,private val frames:CallFrames):TextureView(context),TextureView.SurfaceTextureListener {
    val renderer=EglRenderer("SubmarineVideo")
    private var closed=false
    init {
        renderer.init(egl,EglBase.CONFIG_PLAIN,GlRectDrawer())
        surfaceTextureListener=this
    }
    override fun onSurfaceTextureAvailable(surface:SurfaceTexture,width:Int,height:Int) {
        if(closed) return
        renderer.createEglSurface(surface); onSurfaceTextureSizeChanged(surface,width,height); frames.addSink(renderer)
    }
    override fun onSurfaceTextureSizeChanged(surface:SurfaceTexture,width:Int,height:Int) {
        if(height>0) renderer.setLayoutAspectRatio(width.toFloat()/height)
    }
    override fun onSurfaceTextureUpdated(surface:SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(surface:SurfaceTexture):Boolean {
        if(!closed) {
            frames.removeSink(renderer)
            renderer.releaseEglSurface { surface.release() }
            return false
        }
        return true
    }
    fun close() {
        if(closed) return
        frames.removeSink(renderer)
        closed=true; renderer.release()
    }
}

@Composable private fun Feed(media:CallVideo,frames:CallFrames,mirror:Boolean,modifier:Modifier,onTexture:((CallTexture?)->Unit)?=null) {
    AndroidView(modifier=modifier,factory={CallTexture(it,media.egl.eglBaseContext,frames).also { texture -> onTexture?.invoke(texture) }},
        onRelease={ it.close(); onTexture?.invoke(null) },
        update={ it.renderer.setMirror(mirror) })
}

@Composable internal fun VideoCallScreen(call:CallState,participantName:String?,controller:CallController,enable:()->Unit,invite:()->Unit,pingModifier:Modifier,avatar:@Composable ()->Unit) {
    val media=controller.video ?: return
    var controls by remember(call.id) { mutableStateOf(true) }
    val controlsLabel=stringResource(LocalizedStrings.call_video_controls)
    var remoteTexture by remember(media) { mutableStateOf<CallTexture?>(null) }
    Box(Modifier.fillMaxSize().background(Color(0xff101a21))) {
        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
            AnimatedVisibility(call.remoteVideo,enter=fadeIn(),exit=fadeOut()) { Feed(media,media.remote,false,Modifier.fillMaxSize()) { remoteTexture=it } }
        }
        Box(Modifier.matchParentSize().semantics { contentDescription=controlsLabel }.clickable { controls=!controls })
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val localDensity=LocalDensity.current
        val density=localDensity.density
        val w=constraints.maxWidth.toFloat()
        val h=constraints.maxHeight.toFloat()
        var footerHeight by remember(call.id) { mutableIntStateOf(0) }
        val avatarInset by animateDpAsState(
            if(controls && w>h && !call.remoteVideo)
                maxOf(128.dp,with(localDensity) { footerHeight.toDp() } + 36.dp)
            else 0.dp,
            label="callAvatarInset"
        )
        if(!call.remoteVideo) {
            Box(Modifier.fillMaxSize().padding(bottom=avatarInset),contentAlignment=Alignment.Center) {
                Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    avatar()
                    if(call.localVideo) VideoParticipantName(participantName)
                }
            }
        }
        var size by remember(call.id) {mutableFloatStateOf(112f)}
        var dx by remember(call.id) {mutableFloatStateOf(0f)}
        var dy by remember(call.id) {mutableFloatStateOf(0f)}
        var pingX by rememberSaveable(call.id) { mutableFloatStateOf(1f) }
        var pingY by rememberSaveable(call.id) { mutableFloatStateOf(0f) }
        var pingSize by remember(call.id) { mutableStateOf(IntSize.Zero) }
        var badgeSize by remember(call.id) { mutableStateOf(IntSize.Zero) }
        var pingDragging by remember(call.id) { mutableStateOf(false) }
        var cameraContactStart by remember(call.id) { mutableStateOf<Offset?>(null) }
        val roomX=(w-pingSize.width).coerceAtLeast(0f)
        val roomY=(h-pingSize.height).coerceAtLeast(0f)
        val inset=with(localDensity) { VideoControlInset.toPx() }
        val gap=with(localDensity) { 6.dp.toPx() }
        val insetX=minOf(inset,roomX/2)
        val insetY=minOf(inset,roomY/2)
        val travelX=roomX-2*insetX
        val travelY=roomY-2*insetY
        val pingBounds=Rect(insetX,insetY,insetX+travelX,insetY+travelY)

        fun requestedCameraBounds():Rect {
            val width=minOf(size*density,w)
            val height=minOf(size*1.32f*density,h)
            val limitX=w-width
            val x=(limitX-inset+dx).coerceIn(0f,limitX)
            val y=(64*density+dy).coerceIn(0f,h-height)
            return Rect(x,y,x+width,y+height)
        }

        fun pingObstacle(camera:Rect=requestedCameraBounds()):Rect? {
            if(!controls || !call.localVideo || badgeSize==IntSize.Zero) return null
            val badgeOffset=(pingSize.width-badgeSize.width).coerceAtLeast(0)
            // These are forbidden origins for the ping column, whose badge is right-aligned.
            return Rect(camera.left-badgeOffset-badgeSize.width-gap,camera.top-badgeSize.height-gap,
                camera.right-badgeOffset+gap,camera.bottom+gap)
        }

        fun preferredPing()=Offset(insetX+travelX*pingX,insetY+travelY*pingY)
        fun displacedPing()=avoidVideoPingOverlap(preferredPing(),pingBounds,pingObstacle())
        fun rememberPingPosition(position:Offset) {
            if(travelX>0) pingX=(position.x-insetX)/travelX
            if(travelY>0) pingY=(position.y-insetY)/travelY
        }
        val animatedPing by animateOffsetAsState(
            targetValue=if(pingDragging) preferredPing() else displacedPing(),
            animationSpec=if(pingDragging) snap() else spring(
                dampingRatio=Spring.DampingRatioNoBouncy,stiffness=Spring.StiffnessMediumLow),
            label="videoPingDisplacement"
        )
        fun visiblePing()=pingBounds.clampVideoPing(if(pingDragging) preferredPing() else animatedPing)

        fun constrainCamera(requested:Rect,desired:Offset):Offset {
            val cameraBounds=Rect(0f,0f,w-requested.width,h-requested.height)
            val position=cameraBounds.clampVideoPing(desired)
            if(!controls || badgeSize==IntSize.Zero) return position
            val badge=visiblePing()+Offset((pingSize.width-badgeSize.width).coerceAtLeast(0).toFloat(),0f)
            val cameraObstacle=Rect(
                badge.x-requested.width-gap,badge.y-requested.height-gap,
                badge.x+badgeSize.width+gap,badge.y+badgeSize.height+gap
            )
            if(!cameraObstacle.blocksPingX(position.x) || !cameraObstacle.blocksPingY(position.y)) return position
            // Hold the preview at the contact edge while the badge animates out of its way.
            val start=cameraContactStart
            return if(start==null) avoidVideoPingOverlap(position,cameraBounds,cameraObstacle)
                else dragVideoPing(start,position-start,cameraBounds,cameraObstacle)
        }
        val requestedCamera=requestedCameraBounds()
        val animatedCamera by animateOffsetAsState(
            targetValue=if(call.localVideo) constrainCamera(requestedCamera,requestedCamera.topLeft) else requestedCamera.topLeft,
            animationSpec=spring(dampingRatio=Spring.DampingRatioNoBouncy,stiffness=Spring.StiffnessMedium),
            label="videoCameraDisplacement"
        )
        fun visibleCameraBounds():Rect {
            val requested=requestedCameraBounds()
            return Rect(constrainCamera(requested,animatedCamera),requested.size)
        }
        if(call.localVideo) {
            val previewLabel=stringResource(LocalizedStrings.call_video_self_preview)
            Box(Modifier.zIndex(2f).align(AbsoluteAlignment.TopLeft)
                .absoluteOffset { visibleCameraBounds().let { IntOffset(it.left.roundToInt(),it.top.roundToInt()) } }
                .size(size.dp,(size*1.32f).dp).clip(RoundedCornerShape(18.dp)).background(Color.Black)
                .semantics { contentDescription=previewLabel }
                .pointerInput(w,h,pingBounds,badgeSize,pingSize) { detectTransformGestures { _,pan,zoom,_ ->
                    val pingBefore=displacedPing()
                    val cameraBefore=visibleCameraBounds().topLeft
                    size=(size*zoom).coerceIn(80f,minOf(200f,w/density,h/density/1.32f).coerceAtLeast(80f))
                    val limitX=(w-size*density).coerceAtLeast(0f); val limitY=(h-size*1.32f*density).coerceAtLeast(0f)
                    dx=(dx+pan.x).coerceIn(-limitX+inset,inset)
                    dy=(dy+pan.y).coerceIn(-64*density,limitY-64*density)
                    val obstacle=pingObstacle()
                    val displayedPing=visiblePing()
                    if(obstacle?.blocksPingX(displayedPing.x)==true && obstacle.blocksPingY(displayedPing.y)) {
                        if(cameraContactStart==null) cameraContactStart=cameraBefore
                    } else cameraContactStart=null
                    rememberPingPosition(avoidVideoPingOverlap(pingBefore,pingBounds,obstacle))
                } }) { Feed(media,media.preview,call.frontCamera,Modifier.fillMaxSize()) }
        }
        AnimatedVisibility(
            visible=controls,enter=fadeIn(),exit=fadeOut(),
            modifier=Modifier.align(AbsoluteAlignment.TopLeft).zIndex(1f)
                .absoluteOffset {
                    visiblePing().let { IntOffset(it.x.roundToInt(),it.y.roundToInt()) }
                }
                .graphicsLayer { alpha=if(pingSize==IntSize.Zero) 0f else 1f }
        ) {
            Column(
                Modifier.onSizeChanged { pingSize=it }
                    .pointerInput(pingBounds,badgeSize,pingSize,call.localVideo) {
                        detectDragGestures(
                            onDragStart={
                                rememberPingPosition(visiblePing())
                                pingDragging=true
                            },
                            onDragEnd={ pingDragging=false },
                            onDragCancel={ pingDragging=false }
                        ) { change,drag ->
                            change.consume()
                            rememberPingPosition(dragVideoPing(visiblePing(),drag,pingBounds,pingObstacle(visibleCameraBounds())))
                        }
                    },
                horizontalAlignment=AbsoluteAlignment.Right,
                verticalArrangement=Arrangement.spacedBy(6.dp)
            ) {
                VideoPingBadge(call.id,call.rttMs,pingModifier.onSizeChanged { badgeSize=it },call.viaRelay,call.viaYggdrasil)
                call.iceRoute?.let { CallRouteDetails(it) }
            }
        }
        AnimatedVisibility(controls,Modifier.align(Alignment.BottomCenter).padding(bottom=24.dp).zIndex(3f),
            enter=fadeIn()+slideInVertically { it/2 },exit=fadeOut()) {
            Column(Modifier.onSizeChanged { footerHeight=it.height },
                horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                val cameraHint=call.remoteVideo && !call.localVideo && call.videoAvailable
                AnimatedVisibility(cameraHint,enter=fadeIn(tween(330,120))+slideInVertically(tween(330,120)) { it/6 },
                    exit=fadeOut(tween(160))) {
                    OutlinedButton(onClick=enable,enabled=controls && cameraHint,shape=CircleShape,
                        border=BorderStroke(1.dp,Color.White.copy(alpha=.38f)),
                        colors=ButtonDefaults.outlinedButtonColors(containerColor=Color.Black.copy(alpha=.48f),contentColor=Color.White)) {
                        Icon(Icons.Outlined.Videocam,null,Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(LocalizedStrings.ui_turn_on_the_camera))
                    }
                }
                if(call.remoteVideo) VideoParticipantName(participantName,remoteTexture)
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
}

private data class VideoNameFrame(val bitmap:ImageBitmap,val bounds:Rect)

@Composable private fun VideoParticipantName(participantName:String?,texture:CallTexture?=null) {
    val name=participantName?.takeIf { it.isNotBlank() } ?: return
    var bounds by remember { mutableStateOf(Rect.Zero) }
    var sample by remember(texture) { mutableStateOf<VideoNameFrame?>(null) }
    LaunchedEffect(texture) {
        if(texture==null) return@LaunchedEffect
        val origin=IntArray(2)
        while(true) {
            val width=texture.width
            val height=texture.height
            if(texture.isAvailable && width>0 && height>0) {
                val scale=96f/maxOf(width,height)
                val frame=texture.getBitmap((width*scale).roundToInt().coerceAtLeast(1),
                    (height*scale).roundToInt().coerceAtLeast(1))
                if(frame!=null) {
                    texture.getLocationInWindow(origin)
                    sample=VideoNameFrame(frame.asImageBitmap(),
                        Rect(origin[0].toFloat(),origin[1].toFloat(),origin[0]+width.toFloat(),origin[1]+height.toFloat()))
                }
            }
            delay(180)
        }
    }
    val colors=MaterialTheme.colorScheme
    val hasFrame=sample!=null
    val tint=colors.surfaceContainerHigh
    Box(Modifier.padding(horizontal=16.dp).widthIn(max=320.dp).clip(CircleShape)
        .onGloballyPositioned {
            bounds=Rect(it.positionInWindow(),Size(it.size.width.toFloat(),it.size.height.toFloat()))
        }) {
        Canvas(Modifier.matchParentSize().blur(8.dp,BlurredEdgeTreatment.Unbounded)) {
            val image=sample ?: return@Canvas
            val area=image.bounds
            val bitmap=image.bitmap
            val left=((bounds.left-area.left)*bitmap.width/area.width).toInt().coerceIn(0,bitmap.width-1)
            val top=((bounds.top-area.top)*bitmap.height/area.height).toInt().coerceIn(0,bitmap.height-1)
            val right=ceil((bounds.right-area.left)*bitmap.width/area.width).toInt().coerceIn(left+1,bitmap.width)
            val bottom=ceil((bounds.bottom-area.top)*bitmap.height/area.height).toInt().coerceIn(top+1,bitmap.height)
            drawImage(bitmap,srcOffset=IntOffset(left,top),srcSize=IntSize(right-left,bottom-top),
                dstSize=IntSize(size.width.roundToInt(),size.height.roundToInt()),filterQuality=FilterQuality.Medium)
        }
        Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(
            tint.copy(alpha=if(hasFrame) .74f else .82f),
            tint.copy(alpha=if(hasFrame) .56f else .57f)
        ))))
        Text(name,Modifier.padding(horizontal=14.dp,vertical=6.dp),maxLines=1,
            overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleSmall,color=colors.onSurface)
    }
}

@Composable internal fun CallRouteIcon(relay:Boolean?,size:androidx.compose.ui.unit.Dp,tint:Color=LocalContentColor.current,yggdrasil:Boolean=false) {
    if(yggdrasil) { YggdrasilRouteIcon(size); return }
    if(relay==null) return
    if(!relay) Icon(Icons.Outlined.Public,"Напрямую",Modifier.size(size),tint=tint)
    else Icon(androidx.compose.ui.res.painterResource(app.submarine.R.drawable.ic_call_vk),"VK TURN",Modifier.size(size),tint=Color.Unspecified)
}

@Composable private fun VideoPingBadge(callId:String,milliseconds:Long?,modifier:Modifier,viaRelay:Boolean?,viaYggdrasil:Boolean) {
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
            CallRouteIcon(viaRelay,12.dp,Color.White,viaYggdrasil)
            Crossfade(milliseconds,animationSpec=tween(150),label="videoLatency") { value ->
                Text(value?.let {"$it мс"} ?: "—",Modifier.width(width),textAlign=androidx.compose.ui.text.style.TextAlign.Center,
                    maxLines=1,softWrap=false,style=style,color=Color.White.copy(alpha=.82f))
            }
        }
    }
}
