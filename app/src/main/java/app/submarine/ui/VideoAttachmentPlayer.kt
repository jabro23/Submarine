package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.foundation.border
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.Canvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Message
import app.submarine.core.PopupGlassSource
import app.submarine.core.isVideoCircle
import app.submarine.data.AudioBytes
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

private val videoToolBackground=Color(0xFF19282D)

@Composable private fun VideoControlPanel(
    backdrop:ScrolledBackdrop?,modifier:Modifier=Modifier,content:@Composable ()->Unit
) {
    val shape=RoundedCornerShape(24.dp)
    val glass=backdrop!=null || LocalCardBackdrop.current!=null
    Surface(modifier.cardBackdrop(shape,backdrop,minimumBlur=if(backdrop!=null) 8.dp else 0.dp),
        shape=shape,color=if(glass) videoToolBackground.copy(alpha=.52f) else videoToolBackground,
        contentColor=Color.White,border=BorderStroke(1.dp,Color.White.copy(alpha=.34f)),content=content)
}

@Composable private fun VideoTools(forward:(()->Unit)?,save:()->Unit,external:()->Unit,rotate:()->Unit,resize:()->Unit,close:()->Unit,
    backdrop:ScrolledBackdrop?) {
    var expanded by remember { mutableStateOf(false) }
    val mint=Color(0xFFA3EEE4)
    Column(Modifier.padding(start=8.dp,end=8.dp,top=8.dp,bottom=62.dp),horizontalAlignment=Alignment.End) {
        VideoControlPanel(backdrop) {
            Row(verticalAlignment=Alignment.CenterVertically) {
                IconButton(onClick={expanded=!expanded}) {
                    Icon(if(expanded) Icons.Rounded.ExpandLess else Icons.Rounded.MoreHoriz,
                        if(expanded) stringResource(LocalizedStrings.ui_roll_up_the_tools) else stringResource(LocalizedStrings.ui_video_tools),tint=mint)
                }
                IconButton(onClick=resize) { Icon(Icons.Rounded.CloseFullscreen,stringResource(LocalizedStrings.ui_change_player_size),tint=Color.White) }
                IconButton(onClick=close) { Icon(Icons.Rounded.Close,stringResource(LocalizedStrings.ui_close_the_video),tint=Color.White) }
            }
        }
        AnimatedVisibility(expanded,enter=expandVertically(expandFrom=Alignment.Top)+fadeIn(),exit=shrinkVertically(shrinkTowards=Alignment.Top)+fadeOut()) {
            VideoControlPanel(backdrop,Modifier.padding(top=6.dp)) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(4.dp)) {
                    if(forward!=null) VideoToolAction("Переслать видео",Icons.Rounded.Send,backdrop!=null,forward)
                    VideoToolAction("Сохранить видео",Icons.Rounded.FileDownload,backdrop!=null,save)
                    VideoToolAction("Повернуть видео",Icons.Rounded.Rotate90DegreesCw,backdrop!=null,rotate)
                    VideoToolAction("В другом плеере",Icons.Rounded.OpenInNew,backdrop!=null,external)
                }
            }
        }
    }
}

@Composable private fun VideoToolAction(title:String,icon:ImageVector,glass:Boolean,action:()->Unit) {
    Row(Modifier.clip(RoundedCornerShape(14.dp)).clickable(onClick=action).heightIn(min=48.dp).padding(horizontal=10.dp),
        horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
        val fill=if(glass) Modifier.background(Color.White.copy(alpha=.13f),RoundedCornerShape(11.dp))
            else Modifier.background(Brush.linearGradient(listOf(Color(0xFF34585C),Color(0xFF284047))),RoundedCornerShape(11.dp))
        Box(Modifier.size(32.dp).then(fill),contentAlignment=Alignment.Center) {
            Icon(icon,title,Modifier.size(18.dp),tint=Color(0xFFAEF2E7))
        }
        Text(title,style=MaterialTheme.typography.labelLarge,color=Color.White,modifier=Modifier.padding(end=8.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun VideoSeekBar(position:Int,duration:Int,modifier:Modifier=Modifier,onSeek:(Int)->Unit) {
    val end=duration.coerceAtLeast(1)
    Slider(value=position.coerceIn(0,end).toFloat(),valueRange=0f..end.toFloat(),
        onValueChange={onSeek(it.toInt())},modifier=modifier.height(48.dp),
        thumb={ Spacer(Modifier.size(10.dp)) },
        track={ state ->
            Canvas(Modifier.fillMaxWidth().height(12.dp)) {
                val y=center.y
                val rtl=layoutDirection==LayoutDirection.Rtl
                val startX=if(rtl) size.width else 0f
                val endX=size.width-startX
                val x=startX+(endX-startX)*(state.value/end).coerceIn(0f,1f)
                val thickness=3.dp.toPx()
                drawLine(Color.White.copy(alpha=.28f),Offset(startX,y),Offset(endX,y),thickness,StrokeCap.Round)
                drawLine(Color(0xFF91E5DB),Offset(startX,y),Offset(x,y),thickness,StrokeCap.Round)
                drawCircle(Color.White,5.dp.toPx(),Offset(x,y))
            }
        })
}

@Composable private fun VideoFrameBackdrop(
    backdrop:ScrolledBackdrop,texture:TextureView?,playing:Boolean,pausedPosition:Int?,frameShown:Boolean,
    width:Dp,height:Dp,angle:()->Float,modifier:Modifier
) {
    var bitmap by remember(texture) { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    LaunchedEffect(texture,playing,pausedPosition,frameShown) {
        if(texture==null || !frameShown) return@LaunchedEffect
        if(!playing) delay(50)
        val longest=maxOf(texture.width,texture.height).coerceAtLeast(1)
        val factor=minOf(1f,224f/longest)
        val w=(texture.width*factor).toInt().coerceAtLeast(1)
        val h=(texture.height*factor).toInt().coerceAtLeast(1)
        val frames=List(if(playing) 2 else 1) { Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888) }
        var index=0
        do {
            if(texture.isAvailable) runCatching { texture.getBitmap(frames[index]) }.getOrNull()?.let {
                bitmap=it.asImageBitmap()
                index=(index+1)%frames.size
            }
            if(playing) delay(90)
        } while(playing)
    }
    Box(modifier.onGloballyPositioned { backdrop.origin=it.localToScreen(Offset.Zero) }.drawWithContent {
        val frame=bitmap
        val w=width.roundToPx().coerceAtLeast(1)
        val h=height.roundToPx().coerceAtLeast(1)
        val rotation=angle()
        backdrop.layer.record {
            drawRect(Color.Black)
            if(frame!=null) rotate(rotation) {
                drawImage(frame,dstSize=IntSize(w,h),
                    dstOffset=IntOffset(((size.width-w)/2).toInt(),((size.height-h)/2).toInt()))
            }
        }
    })
}

@Composable internal fun VideoAttachmentPlayer(repo:Repository,message:Message,close:()->Unit,save:()->Unit,external:()->Unit,forward:(()->Unit)?=null,sourceVisible:Boolean=true,active:Boolean=true) {
    val file=message.base.attachment ?: return
    val circle=file.isVideoCircle
    val settings by repo.state.collectAsState()
    val porthole=settings.videoPorthole.takeIf { circle }
    val bubbles=settings.circleBubbles
    var audioEnvelope by remember(file.sha256) { mutableStateOf<app.submarine.data.VideoAudioEnvelope?>(null) }
    var bubbleStrength by remember(file.sha256) { mutableFloatStateOf(0f) }
    val activeNow by rememberUpdatedState(active)
    val player=remember { MediaPlayer() }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var ready by remember { mutableStateOf(false) }
    var circleBounds by remember(player) { mutableStateOf<Rect?>(null) }
    var frameShown by remember(player) { mutableStateOf(false) }
    var textureView by remember(player) { mutableStateOf<TextureView?>(null) }
    val firstFrameCover by animateFloatAsState(if(frameShown) 0f else 1f,tween(125),label="First video frame")
    var playing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var mini by remember { mutableStateOf(!circle) }
    var closingPlayer by remember { mutableStateOf(false) }
    val closeOnCompletion by rememberUpdatedState(!circle && mini && active && settings.closeFloatingVideoOnEnd)
    val circleTransition=remember { Animatable(0f) }
    var opening by remember { mutableStateOf(true) }
    val requestClose by rememberUpdatedState(close)
    var rotated by remember { mutableStateOf(false) }
    var controls by remember { mutableStateOf(true) }
    var aspect by remember(file.sha256) {
        val dimensions=repo.attachmentCache.peekPreviewDimensions(message.base.origin,file)
        mutableFloatStateOf(dimensions?.let { it.width.toFloat()/it.height } ?: 16f/9)
    }
    var position by remember { mutableIntStateOf(0) }
    var duration by remember { mutableIntStateOf(0) }
    var seekPending by remember(player) { mutableStateOf(false) }
    var queuedSeek by remember(player) { mutableStateOf<Int?>(null) }
    var resumeAfterSeek by remember(player) { mutableStateOf(false) }
    fun requestSeek(target: Int) {
        position = target.coerceIn(0, duration)
        if (seekPending) {
            queuedSeek = position
        } else {
            seekPending = true
            player.seekTo(position.toLong(), MediaPlayer.SEEK_CLOSEST)
        }
    }
    fun endPlayback() {
        playing=false
        SharedAudio.videoPlayback(player,false)
    }
    fun pausePlayback() {
        resumeAfterSeek = false
        if(!ready || !playing) return
        if (!seekPending) position=player.currentPosition
        player.pause()
        endPlayback()
    }
    fun beginPlayback() {
        if(SharedAudio.recording) return
        SharedAudio.videoPlayback(player,true,::pausePlayback)
        try {
            player.start()
            playing=true
        } catch(_:IllegalStateException) {
            SharedAudio.videoPlayback(player,false)
            failed=true
        }
    }
    DisposableEffect(player,lifecycle) {
        player.setOnPreparedListener {
            if(it.videoWidth>0 && it.videoHeight>0) aspect=it.videoWidth.toFloat()/it.videoHeight
            ready=true
            duration=it.duration.coerceAtLeast(0)
            if(activeNow && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                beginPlayback()
            }
        }
        player.setOnVideoSizeChangedListener { _,w,h -> if(w>0 && h>0) aspect=w.toFloat()/h }
        player.setOnSeekCompleteListener { completed ->
            seekPending = false
            val next = queuedSeek
            queuedSeek = null
            if (next != null) {
                requestSeek(next)
            } else {
                position = completed.currentPosition
                if (resumeAfterSeek && activeNow && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    beginPlayback()
                }
                resumeAfterSeek = false
            }
        }
        player.setOnCompletionListener {
            endPlayback()
            position=duration
            if(closeOnCompletion) closingPlayer=true else controls=true
        }
        player.setOnErrorListener { _,_,_ -> failed=true; ready=false; endPlayback(); true }
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_PAUSE) pausePlayback()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); SharedAudio.videoPlayback(player,false); player.release() }
    }
    LaunchedEffect(player) {
        try {
            player.setDataSource(AudioBytes(repo.attachmentBytes(message.base.origin,file)))
            player.prepareAsync()
        } catch(e:CancellationException) { throw e } catch(_:Exception) { failed=true }
    }
    LaunchedEffect(file.sha256,bubbles,active) {
        if (bubbles == app.submarine.core.CircleBubbles.AUDIO && active && audioEnvelope == null) {
            try { audioEnvelope=app.submarine.data.VoiceWaveform.videoLevels(repo.attachmentBytes(message.base.origin,file)) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Videos without an audio track stay quiet. */ }
        }
    }
    LaunchedEffect(active) { if(!active) pausePlayback() }
    val reactiveBubbles=bubbles==app.submarine.core.CircleBubbles.AUDIO
    LaunchedEffect(playing) {
        while(playing) {
            if (!seekPending) position=player.currentPosition
            delay(200L)
        }
    }
    LaunchedEffect(playing,active,closingPlayer,reactiveBubbles,audioEnvelope) {
        bubbleStrength=0f
        val envelope=audioEnvelope ?: return@LaunchedEffect
        if(!playing || !active || closingPlayer || !reactiveBubbles) return@LaunchedEffect
        while(true) {
            bubbleStrength=circleBubbleStrength(envelope.levelAt(player.currentPosition))
            delay(16L)
        }
    }
    LaunchedEffect(circle,closingPlayer,active) {
        if(circle) {
            val leaving=closingPlayer || !active
            if(leaving) player.setVolume(0f,0f)
            else if(opening) {
                // Commit the collapsed, black frame before interpolating to the floating player.
                withFrameNanos { }
                withFrameNanos { }
                opening=false
            }
            circleTransition.animateTo(if(leaving) 0f else 1f,tween(if(leaving) 205 else 290))
            if(closingPlayer) requestClose()
        }
    }
    fun togglePlayback() {
        if(!ready || SharedAudio.recording) return
        if(playing) {
            pausePlayback()
        } else {
            if (position >= duration && duration > 0) requestSeek(0)
            if (seekPending) resumeAfterSeek = !resumeAfterSeek else beginPlayback()
        }
    }
    fun seek(value:Int) {
        if (ready && duration > 0) requestSeek(value)
    }
    LaunchedEffect(playing,mini,closingPlayer) {
        if(closingPlayer) return@LaunchedEffect
        controls=true
        if(playing) {
            delay(1_100)
            controls=false
        }
    }
    val miniReveal=remember(message.base.id) { Animatable(.58f) }
    fun resize() { mini=!mini; controls=true }
    val obstacles=LocalPlayerObstacles.current
    DisposableEffect(obstacles) { obstacles?.videoOpen=true; onDispose { obstacles?.videoOpen=false } }
    val density=androidx.compose.ui.platform.LocalDensity.current
    val composerBanners=listOfNotNull(obstacles?.draft,obstacles?.reply,obstacles?.edit?.takeUnless { obstacles.editAtTop })
    val lowerBanner=composerBanners.minByOrNull { it.top } ?: obstacles?.scrollBounds
    var overlayBottom by remember { mutableFloatStateOf(0f) }
    val topLimit=maxOf(obstacles?.viewport?.top ?: 0f,listOfNotNull(obstacles?.edit?.takeIf { obstacles.editAtTop },obstacles?.queueBounds,
        obstacles?.selectionBounds).maxOfOrNull { it.bottom } ?: 0f)
    val bottomInset=with(density) { lowerBanner?.let { ((overlayBottom-it.top).coerceAtLeast(0f)).toDp()+8.dp } ?: 0.dp }
    var overlayRight by remember { mutableFloatStateOf(0f) }
    var overlayLeft by remember { mutableFloatStateOf(0f) }
    val restingBottom=maxOf(8.dp,bottomInset)
    val source=obstacles?.videoAnchors?.get(message.base.id)
    val groupAuthor=remember(settings.groups,message.base.chatId,message.base.id) {
        settings.groups.find { it.id==message.base.chatId }?.lines?.find { it.id==message.base.id }?.author
    }
    val onLeft=!(source?.mine ?: ((groupAuthor ?: message.base.origin)==repo.identity.id))
    val attached=source?.bounds?.takeIf { sourceVisible && it.width>0f && it.height>0f &&
        obstacles?.viewport?.overlaps(it)!=false }
    val measured=overlayBottom>0f && overlayRight>overlayLeft && (ready || failed)
    LaunchedEffect(circle,closingPlayer,measured) {
        if(!circle && (measured || closingPlayer)) {
            miniReveal.animateTo(if(closingPlayer) .58f else 1f,tween(220))
            if(closingPlayer) requestClose()
        }
    }
    val playerVisible by remember(miniReveal) { derivedStateOf { miniReveal.value>=.98f } }
    val covering=mini && !closingPlayer && attached!=null && playerVisible
    DisposableEffect(obstacles,message.base.id,covering) {
        val id=message.base.id
        if(covering) obstacles?.coveredVideo=id
        onDispose { if(covering && obstacles?.coveredVideo==id) obstacles.coveredVideo=null }
    }
    val availableHeight=if(overlayBottom>0f) with(density) {
        ((overlayBottom-topLimit).toDp()-restingBottom-6.dp).coerceAtLeast(0.dp)
    } else 340.dp
    val preferredWidth=with(density) { attached?.width?.toDp()?.coerceAtLeast(140.dp) ?: 244.dp }
    val compactWidthLimit=with(density) { (overlayRight-overlayLeft).toDp()-16.dp }
    var zoom by remember(message.base.id) { mutableFloatStateOf(1f) }
    val widthLimit=if(compactWidthLimit>0.dp) compactWidthLimit else preferredWidth
    val heightLimit=if(attached!=null) 340.dp else 290.dp
    val baseWidth=minOf(preferredWidth,heightLimit*aspect)
    val zoomWidthLimit=minOf(widthLimit,availableHeight*aspect)
    val targetWidth=minOf(baseWidth*zoom,zoomWidthLimit)
    val targetHeight=targetWidth/aspect
    val compactWidth by key(measured) { animateDpAsState(targetWidth,tween(120),label="video width") }
    val targetSide=with(density) {
        val padding=if(onLeft) attached?.let { it.left-overlayLeft } else attached?.let { overlayRight-it.right }
        val room=((overlayRight-overlayLeft).toDp()-targetWidth-8.dp).coerceAtLeast(8.dp)
        (padding?.toDp() ?: 8.dp).coerceIn(8.dp,room)
    }
    val compactSide by key(measured) { animateDpAsState(targetSide,tween(220),label="video horizontal position") }
    val compactHeight=compactWidth/aspect
    val targetBottom=with(density) {
        val gap=8.dp.toPx()
        val height=targetHeight.toPx()
        val lowestBottom=overlayBottom-restingBottom.toPx()
        val highestBottom=minOf(lowestBottom,topLimit+height+6.dp.toPx())
        val anchor=attached
        val chosenBottom=if(anchor!=null) {
            (anchor.center.y+height/2f).coerceIn(highestBottom,lowestBottom)
        } else {
            val left=if(onLeft) overlayLeft+gap else overlayRight-gap-targetWidth.toPx()
            val resting=Rect(left,lowestBottom-height,left+targetWidth.toPx(),lowestBottom)
            val last=obstacles?.lastMessage
            if(last!=null && resting.overlaps(last)) (last.top-gap).coerceIn(highestBottom,lowestBottom) else lowestBottom
        }
        (overlayBottom-chosenBottom).toDp()
    }
    val animatedBottom by key(measured) { animateDpAsState(targetBottom,tween(220),label="videoPosition") }
    val compactBottom=animatedBottom
    val opacity by animateFloatAsState(if((mini || circle) && !sourceVisible) .48f else 1f,tween(260),label="videoOpacity")
    val body:@Composable (() -> Unit,() -> Unit)->Unit = { resizePlayer,closePlayer ->
        BoxWithConstraints((if(mini) Modifier.absolutePadding(left=if(onLeft) compactSide else 0.dp,
            right=if(onLeft) 0.dp else compactSide,bottom=compactBottom).width(compactWidth).height(compactHeight) else Modifier.fillMaxSize())
            .graphicsLayer {
                if(mini) {
                    val progress=((miniReveal.value-.58f)/.42f).coerceIn(0f,1f)
                    scaleX=miniReveal.value
                    scaleY=miniReveal.value
                    alpha=if(measured) (progress*3f).coerceAtMost(1f) else 0f
                    if(attached!=null) {
                        val centerX=if(onLeft) overlayLeft+compactSide.toPx()+size.width/2f
                            else overlayRight-compactSide.toPx()-size.width/2f
                        val centerY=overlayBottom-compactBottom.toPx()-size.height/2f
                        translationX=(attached.center.x-centerX)*(1f-progress)
                        translationY=(attached.center.y-centerY)*(1f-progress)
                    }
                }
            }
            .then(if(mini) Modifier.shadow(8.dp,RoundedCornerShape(18.dp)).border(1.dp,MaterialTheme.colorScheme.primary.copy(alpha=.42f*opacity),RoundedCornerShape(18.dp)) else Modifier)
            .clip(RoundedCornerShape(if(mini) 18.dp else 0.dp))
            .pointerInput(mini,message.base.id,baseWidth,zoomWidthLimit) {
                if(mini && baseWidth>0.dp && zoomWidthLimit>0.dp) awaitEachGesture {
                    var pinching=false
                    do {
                        val event=awaitPointerEvent(PointerEventPass.Initial)
                        if(event.changes.count { it.pressed }>=2) pinching=true
                        if(pinching) {
                            val factor=event.calculateZoom()
                            if(factor.isFinite() && factor>0f && factor!=1f) {
                                val limit=zoomWidthLimit/baseWidth
                                zoom=(minOf(zoom,limit)*factor).coerceIn(minOf(.65f,limit),limit)
                            }
                            event.changes.forEach { it.consume() }
                        }
                    } while(event.changes.any { it.pressed })
                }
            }
            .then(if(circle) Modifier else Modifier.clickable(enabled=ready,onClick=::togglePlayback)),
            contentAlignment=Alignment.Center) {
            val turn=rotated && !mini
            val width=if(turn) maxHeight else maxWidth
            val height=if(turn) maxWidth else maxHeight
            val circleSide=minOf(width,height) * if(mini) .94f else .86f
            val videoWidth=if(circle) maxOf(circleSide,circleSide*aspect) else minOf(width,height*aspect)

            val angle by animateFloatAsState(if(turn) 90f else 0f,label="videoRotation")
            val controlBlur=settings.activeInterfaceBlur()
            val contentGlass=settings.popupGlassSource==PopupGlassSource.SCREEN && controlBlur>0f
            val controlsTransition=updateTransition(controls,label="Video control visibility")
            val needsVideoBackdrop=controlsTransition.currentState || controlsTransition.targetState
            val videoBackdrop=rememberScrolledBackdrop(!circle && contentGlass && needsVideoBackdrop)
            if(videoBackdrop!=null) VideoFrameBackdrop(videoBackdrop,textureView,playing,position.takeUnless { playing },frameShown,
                videoWidth,videoWidth/aspect,{angle},Modifier.matchParentSize())
            Box(Modifier.requiredSize(width,height).graphicsLayer { rotationZ=angle; alpha=opacity }
                .background(if(circle) Color.Transparent else Color.Black),contentAlignment=Alignment.Center) {
            val circleAccent=portholeAccent(if(onLeft) settings.incomingBubbleTint else settings.outgoingBubbleTint)
            if(circle) Box(Modifier.size(circleSide).circleShadow(7.dp))
            Box(if(circle) Modifier.size(circleSide).onGloballyPositioned {
                val origin=it.localToScreen(Offset.Zero)
                val end=it.localToScreen(Offset(it.size.width.toFloat(),it.size.height.toFloat()))
                if(origin.isSpecified && end.isSpecified) circleBounds=Rect(origin,end)
            }
                .clip(CircleShape)
                .semantics { contentDescription=if(playing) "Пауза" else "Воспроизвести видеокружок" }
                .clickable(enabled=ready,onClick=::togglePlayback)
                else Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
            Box(Modifier.matchParentSize().then(if(circle) Modifier.background(Color.Black) else Modifier),
                contentAlignment=Alignment.Center) {
            AndroidView(factory={ context ->
                TextureView(context).apply {
                    surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                        private var surface:Surface?=null
                        override fun onSurfaceTextureAvailable(texture:SurfaceTexture,w:Int,h:Int) {
                            frameShown=false
                            surface=Surface(texture)
                            player.setSurface(surface)
                            if(!circle) textureView=this@apply
                        }
                        override fun onSurfaceTextureSizeChanged(texture:SurfaceTexture,w:Int,h:Int) {}
                        override fun onSurfaceTextureUpdated(texture:SurfaceTexture) { if(!frameShown) frameShown=true }
                        override fun onSurfaceTextureDestroyed(texture:SurfaceTexture):Boolean {
                            if(textureView===this@apply) textureView=null
                            surface?.release()
                            surface=null
                            return true
                        }
                    }
                }
            },modifier=Modifier.requiredSize(videoWidth,videoWidth/aspect))
            if(circle && firstFrameCover>0f) {
                Box(Modifier.matchParentSize().background(Color.Black.copy(alpha=firstFrameCover)))
            }
            }
            if(porthole!=null) {
                VideoPorthole(porthole,Modifier.fillMaxSize(),if(onLeft) settings.incomingBubbleTint else settings.outgoingBubbleTint)
                if(ready) CirclePlaybackProgress(position,duration,playing,porthole.rimFraction,circleAccent,Modifier.fillMaxSize(),::seek)
            }
            if(!ready && !failed) CircularProgressIndicator()
            if(failed) TextButton(onClick=external) { Text(stringResource(LocalizedStrings.ui_open_in_another_player)) }
            }
            if(circle && porthole!=null) {
                val buttonSize=if(minOf(width,height)<210.dp) 34.dp else 42.dp
                val distance=(circleSide/2+buttonSize/2+8.dp)*.7071f
                androidx.compose.animation.AnimatedVisibility(visible=!opening && !closingPlayer,
                    modifier=Modifier.align(Alignment.Center).offset(x=distance,y=-distance),
                    enter=fadeIn(tween(160))+scaleIn(initialScale=.8f),exit=fadeOut(tween(150))+scaleOut(targetScale=.8f)) {
                    FilledTonalIconButton(onClick=closePlayer,
                        modifier=Modifier.size(buttonSize).circleShadow(5.dp).border(1.dp,Color.White.copy(alpha=.24f),CircleShape),
                        colors=IconButtonDefaults.filledTonalIconButtonColors(containerColor=lerp(videoToolBackground,circleAccent,.46f),contentColor=Color.White)) {
                        Icon(Icons.Rounded.Close,stringResource(LocalizedStrings.ui_close_the_video_circle),Modifier.size(20.dp))
                    }
                }
            }
            }
            if(!circle) CompositionLocalProvider(LocalBlurRadius provides controlBlur,
                LocalCardBackdrop provides LocalCardBackdrop.current.takeIf { !contentGlass && controlBlur>0f }) {
                val controlInsets=if(mini) Modifier else Modifier.windowInsetsPadding(WindowInsets.safeDrawing)
                Box(Modifier.matchParentSize().then(controlInsets).graphicsLayer { alpha=opacity }) {
                    controlsTransition.AnimatedVisibility(visible={it},modifier=Modifier.align(Alignment.TopEnd),enter=fadeIn(),exit=fadeOut()) {
                        if(mini) VideoControlPanel(videoBackdrop,Modifier.padding(6.dp)) {
                            Row {
                                IconButton(onClick=resizePlayer) {
                                    Icon(Icons.Rounded.Fullscreen,stringResource(LocalizedStrings.ui_change_player_size))
                                }
                                IconButton(onClick=closePlayer) {
                                    Icon(Icons.Rounded.Close,stringResource(LocalizedStrings.ui_close_the_video))
                                }
                            }
                        } else VideoTools(forward,save,external,{ rotated=!rotated },resizePlayer,closePlayer,videoBackdrop)
                    }
                    controlsTransition.AnimatedVisibility(visible={it && ready},modifier=Modifier.align(Alignment.BottomCenter),
                        enter=fadeIn(),exit=fadeOut()) {
                        VideoControlPanel(videoBackdrop,Modifier.padding(horizontal=10.dp,vertical=6.dp).fillMaxWidth()) {
                            Row(Modifier.padding(start=2.dp,end=14.dp),verticalAlignment=Alignment.CenterVertically) {
                                IconButton(onClick=::togglePlayback) {
                                    Icon(if(playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                        if(playing) stringResource(LocalizedStrings.ui_pause) else stringResource(LocalizedStrings.ui_reproduce))
                                }
                                val smoothPosition by animateFloatAsState(position.toFloat(),
                                    if(playing && !seekPending) tween(200,easing=LinearEasing) else snap(),label="Video progress")
                                VideoSeekBar(smoothPosition.toInt(),duration,Modifier.weight(1f),::seek)
                            }
                        }
                    }
                }
            }
        }
    }
    if(circle) {
        androidx.activity.compose.BackHandler(enabled=active && !closingPlayer) { closingPlayer=true }
        val overlay=LocalPlaybackCircleLayer.current
        val particles:@Composable ()->Unit = {
            Box(Modifier.fillMaxSize().videoCircleBubbles(
                !opening && !closingPlayer && bubbles!=app.submarine.core.CircleBubbles.OFF,
                continuous=true,audioReactive=reactiveBubbles,toTop=true,circleBounds={circleBounds}
            ) {
                if(bubbles==app.submarine.core.CircleBubbles.SUBTLE) .55f else if(playing) bubbleStrength else 0f
            })
        }
        val currentParticles by rememberUpdatedState(particles)
        DisposableEffect(overlay) {
            val content:@Composable ()->Unit={currentParticles()}
            if(overlay!=null) overlay.content=content
            onDispose { if(overlay!=null && overlay.content===content) overlay.content=null }
        }
        BoxWithConstraints(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
            val side=minOf(maxWidth-20.dp,maxHeight-24.dp,480.dp).coerceAtLeast(56.dp)
            Box(Modifier.size(side).graphicsLayer {
                alpha=circleTransition.value
                scaleX=.56f+.44f*circleTransition.value
                scaleY=scaleX
                translationY=(1f-circleTransition.value)*size.height*.08f
            }) { body({closingPlayer=true},{ closingPlayer=true }) }
            if(overlay==null) particles()
        }
        return
    }
    if(mini) Box(Modifier.fillMaxSize().clip(androidx.compose.ui.graphics.RectangleShape).onGloballyPositioned {
        val bounds=it.boundsInWindow()
        overlayBottom=bounds.bottom; overlayLeft=bounds.left; overlayRight=bounds.right
    },contentAlignment=if(onLeft) AbsoluteAlignment.BottomLeft else AbsoluteAlignment.BottomRight) { body(::resize,{ closingPlayer=true }) }
    else MediaDialogWithAction({ if(closingPlayer) close() else resize() },blurBehind=false) { _,dismiss ->
        val view=androidx.compose.ui.platform.LocalView.current
        val window=(view.parent as? DialogWindowProvider)?.window
        DisposableEffect(window,view) {
            val controller=window?.let { WindowCompat.getInsetsController(it,view) }
            if(window!=null && controller!=null) {
                WindowCompat.setDecorFitsSystemWindows(window,false)
                window.statusBarColor=android.graphics.Color.TRANSPARENT
                window.navigationBarColor=android.graphics.Color.TRANSPARENT
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced=false
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced=false
                window.attributes=window.attributes.apply {
                    if(android.os.Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode=android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                controller.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            }
            onDispose { controller?.show(WindowInsetsCompat.Type.systemBars()) }
        }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            body({dismiss(null)},{ closingPlayer=true; dismiss(null) })
        }
    }
}

private fun Modifier.circleShadow(blur:Dp):Modifier = drawBehind {
    val radius=size.minDimension/2f
    val spread=blur.toPx()
    val origin=center+Offset(0f,spread*.38f)
    val outer=radius+spread
    drawCircle(Brush.radialGradient(
        0f to Color.Black.copy(alpha=.30f),
        (radius/outer) to Color.Black.copy(alpha=.24f),
        1f to Color.Transparent,center=origin,radius=outer
    ),radius=outer,center=origin)
}

@Composable private fun CirclePlaybackProgress(
    position:Int,duration:Int,playing:Boolean,rim:Float,accent:Color,modifier:Modifier,onSeek:(Int)->Unit
) {
    val fraction by animateFloatAsState((position.toFloat()/duration.coerceAtLeast(1)).coerceIn(0f,1f),
        if(playing) tween(180,easing=LinearEasing) else snap(),label="Circle playback progress")
    val width by animateDpAsState(if(playing) 2.dp else 4.dp,tween(220),label="Circle progress width")
    val inset by animateDpAsState(if(playing) 2.dp else 5.dp,tween(220),label="Circle progress inset")
    val alpha by animateFloatAsState(if(playing) .55f else 1f,tween(220),label="Circle progress opacity")
    val thumb by animateFloatAsState(if(playing) 0f else 1f,tween(160),label="Circle slider thumb")
    val progressColor=lerp(accent,Color.White,.22f)
    val thumbColor=lerp(accent,Color.White,.45f)
    val trackColor=lerp(Color.Black,accent,.18f)
    val seek by rememberUpdatedState(onSeek)
    val seekable=if(playing || duration==0) Modifier else Modifier.semantics {
        contentDescription="Перемотка видеокружка"
        progressBarRangeInfo=ProgressBarRangeInfo(position.toFloat(),0f..duration.toFloat())
        setProgress { value -> seek(value.toInt()); true }
    }.pointerInput(rim,duration) {
        var dragging=false
        val tolerance=18.dp.toPx()
        val center=Offset(size.width/2f,size.height/2f)
        val track=minOf(center.x,center.y)*(1f-rim)-7.dp.toPx()
        detectDragGestures(onDragStart={ dragging=kotlin.math.abs((it-center).getDistance()-track)<=tolerance },
            onDragEnd={dragging=false},onDragCancel={dragging=false}) { change,_ ->
            if(dragging) {
                val delta=change.position-center
                val angle=kotlin.math.atan2(delta.y,delta.x)+kotlin.math.PI/2
                val whole=2*kotlin.math.PI
                val value=((angle+whole)%whole)/whole
                seek((duration*value).toInt())
                change.consume()
            }
        }
    }
    Canvas(modifier.then(seekable)) {
        val stroke=width.toPx()
        val radius=(size.minDimension/2f*(1f-rim)-inset.toPx()-stroke/2f).coerceAtLeast(0f)
        val bounds=Size(radius*2f,radius*2f)
        val topLeft=center-Offset(radius,radius)
        val line=Stroke(stroke,cap=StrokeCap.Round)
        drawArc(trackColor.copy(alpha=.43f*alpha),-90f,360f,false,topLeft,bounds,style=line)
        if(fraction>0f) {
            drawArc(Color.Black.copy(alpha=.52f*alpha),-90f,fraction*360f,false,topLeft,bounds,
                style=Stroke(stroke+1.5.dp.toPx(),cap=StrokeCap.Round))
            drawArc(progressColor.copy(alpha=alpha),-90f,fraction*360f,false,topLeft,bounds,style=line)
        }
        if(thumb>0f) {
            val angle=(fraction*2-.5)*kotlin.math.PI
            val point=center+Offset((kotlin.math.cos(angle)*radius).toFloat(),(kotlin.math.sin(angle)*radius).toFloat())
            drawCircle(trackColor.copy(alpha=thumb),6.5.dp.toPx(),point)
            drawCircle(thumbColor.copy(alpha=thumb),5.dp.toPx(),point)
        }
    }
}
