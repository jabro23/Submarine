package app.submarine.ui

import android.media.MediaMetadataRetriever
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.material3.CircularProgressIndicator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Attachment
import app.submarine.data.AudioBytes
import app.submarine.data.CIRCLE_PREVIEW_FPS
import app.submarine.data.CIRCLE_PREVIEW_FRAME_SIZE
import app.submarine.data.CirclePreviewFrame
import app.submarine.data.Repository
import app.submarine.data.cachedMediaWorker
import app.submarine.data.mediaPreviewWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

internal val LocalPauseAttachmentAnimations=compositionLocalOf { false }
internal data class CircleScrollRequest(val item:String,val gesture:Long)
internal class CircleScrollSelection {
    var request by mutableStateOf<CircleScrollRequest?>(null)
    private var gesture=0L
    private var viewport:LayoutCoordinates?=null
    private val thumbnails=mutableMapOf<String,LayoutCoordinates>()

    fun layoutViewport(coordinates:LayoutCoordinates) { viewport=coordinates }
    fun layoutThumbnail(item:String,coordinates:LayoutCoordinates) { thumbnails[item]=coordinates }
    fun forget(item:String) { thumbnails.remove(item) }
    fun select(item:String) { request=CircleScrollRequest(item,++gesture) }

    fun atHeight(position:Offset):String? {
        val list=viewport?.takeIf { it.isAttached } ?: return null
        val pointer=list.localToScreen(position)
        if(!pointer.isSpecified) return null
        return thumbnails.entries.firstOrNull { (_,thumbnail) ->
            if(!thumbnail.isAttached) return@firstOrNull false
            val top=thumbnail.localToScreen(Offset.Zero)
            val bottom=thumbnail.localToScreen(Offset(0f,thumbnail.size.height.toFloat()))
            top.isSpecified && bottom.isSpecified && pointer.y>=top.y && pointer.y<bottom.y
        }?.key
    }
}
internal val LocalCircleScrollSelection=compositionLocalOf<CircleScrollSelection?> { null }

internal fun Modifier.trackCircleScrollSelection(selection:CircleScrollSelection):Modifier =
    onGloballyPositioned(selection::layoutViewport).pointerInput(selection) {
        awaitEachGesture {
            val down=awaitFirstDown(requireUnconsumed=false,pass=PointerEventPass.Initial)
            val item=selection.atHeight(down.position) ?: return@awaitEachGesture
            while(true) {
                val change=awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id==down.id } ?: break
                if(!change.pressed) break
                val movement=change.position-down.position
                if(abs(movement.y)>viewConfiguration.touchSlop && abs(movement.y)>abs(movement.x)) {
                    selection.select(item)
                    break
                }
            }
        }
    }

@Composable internal fun Modifier.reportCircleScrollTarget(selection:CircleScrollSelection?,item:String?):Modifier {
    if(selection==null || item==null) return this
    DisposableEffect(selection,item) { onDispose { selection.forget(item) } }
    return onGloballyPositioned { selection.layoutThumbnail(item,it) }
}

/** Prefer a new tail circle at the end of the chat and an unobstructed central circle in history. */
@Composable internal fun rememberCircleAutoplay(list:LazyListState,circleIds:Set<String>,tailCircle:String?,paused:Boolean,
    selection:CircleScrollSelection?=null
):String? {
    val ids by rememberUpdatedState(circleIds)
    val tail by rememberUpdatedState(tailCircle)
    var playing by remember(list) { mutableStateOf<String?>(null) }
    LaunchedEffect(list,paused,selection) {
        if(paused) {
            playing=null
            selection?.request=null
            return@LaunchedEffect
        }
        snapshotFlow {
            val requested=selection?.request
            if(ids.isEmpty()) null to requested else {
                val info=list.layoutInfo
                val start=info.viewportStartOffset
                val end=info.viewportEndOffset
                val height=(end-start).coerceAtLeast(1)
                val center=start+height/2
                val circles=info.visibleItemsInfo.filter { item -> (item.key as? String)?.let(ids::contains)==true }
                fun exposure(offset:Int,size:Int) = (minOf(end,offset+size)-maxOf(start,offset))
                    .coerceAtLeast(0).toFloat()/minOf(size,height).coerceAtLeast(1)
                fun distance(offset:Int,size:Int)=abs(offset+size/2-center)
                val current=circles.firstOrNull { it.key==playing && exposure(it.offset,it.size)>=.35f }
                val closest=circles.asSequence().filter { exposure(it.offset,it.size)>=.55f }
                    .minByOrNull { distance(it.offset,it.size) }
                val touched=circles.firstOrNull { it.key==requested?.item && exposure(it.offset,it.size)>0f }
                val preferred=circles.firstOrNull { it.key==tail && exposure(it.offset,it.size)>0f }
                val candidate=when {
                    touched!=null -> touched
                    preferred!=null -> preferred
                    current!=null && (closest==null || closest==current ||
                        distance(current.offset,current.size)-distance(closest.offset,closest.size)<height*.14f) -> current
                    list.isScrollInProgress && playing==null -> null
                    else -> closest
                }
                (candidate?.key as? String) to requested.takeIf { touched==null }
            }
        }.collectLatest { (candidate,expired) ->
            if(expired!=null && selection?.request==expired) selection.request=null
            if(candidate==null) playing=null
            else if(candidate!=playing) {
                if(candidate!=selection?.request?.item) delay(if(candidate==tail) 45 else if(list.isScrollInProgress) 120 else 75)
                playing=candidate
            }
        }
    }
    return playing
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun VideoCircleThumbnail(
    repo: Repository, author: String, file: Attachment, modifier: Modifier, visible: Boolean,
    onLongPress: (() -> Unit)?, open: () -> Unit, messageId:String?, bubbleVisits:MutableSet<String>?,
    autoplay:Boolean=true,scrolling:Boolean=false
) {
    val settings=repo.state.collectAsState()
    val porthole by remember(settings) { derivedStateOf { settings.value.videoPorthole } }
    val bubblesEnabled by remember(settings) { derivedStateOf { settings.value.circleBubbles!=app.submarine.core.CircleBubbles.OFF } }
    val loop by remember(settings) { derivedStateOf { settings.value.loopHistoryMedia } }
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val animate=visible && !SharedAudio.videoPlaying && !SharedAudio.recording && LocalHistoryMediaReady.current && !LocalPauseAttachmentAnimations.current &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val playing=animate && autoplay
    val mediaWork=LocalHistoryMediaWork.current
    val selection=LocalCircleScrollSelection.current
    val request=selection?.request?.takeIf { it.item==messageId }
    var completed by remember(repo,author,file) { mutableStateOf(false) }
    var cycle by remember(repo,author,file) { mutableIntStateOf(0) }
    var frameIndex by remember(repo,author,file) { mutableIntStateOf(0) }
    var lastFrame by remember(repo,author,file) { mutableStateOf<CirclePreviewFrame?>(null) }
    LaunchedEffect(visible) {
        if(!visible) {
            completed=false
            frameIndex=0
            lastFrame=null
        }
    }
    LaunchedEffect(request) {
        if(request!=null && completed) {
            frameIndex=0
            completed=false
        }
    }
    LaunchedEffect(loop) {
        if(loop && completed) { frameIndex=0; completed=false }
    }
    LaunchedEffect(repo,author,file,playing,mediaWork,completed,cycle,loop) {
        if(!playing || completed) return@LaunchedEffect
        coroutineScope {
            val firstFrame=frameIndex
            val pages=Channel<List<CirclePreviewFrame>>(capacity=2)
            val producer=launch(cachedMediaWorker) {
                try {
                    repo.attachmentCache.streamCirclePreview(file.sha256,firstFrame,{
                        mediaWork?.awaitIdle()
                    },
                        { repo.attachmentBytes(author,file) }) { page ->
                        pages.send(page)
                    }
                } catch(e:CancellationException) {
                    throw e
                } catch(_:Exception) {
                    // Devices without a thumbnail decoder can still open the original video.
                } finally {
                    pages.close()
                }
            }
            try {
                val frameNanos=1_000_000_000L/CIRCLE_PREVIEW_FPS
                var nextAt=0L
                for(page in pages) {
                    var index=0
                    while(index<page.size) {
                        if(mediaWork?.idle?.value==false) {
                            mediaWork.awaitIdle()
                            nextAt=0L
                        }
                        withFrameNanos { tick ->
                            if(mediaWork?.idle?.value==false) return@withFrameNanos
                            if(nextAt==0L || tick-nextAt>frameNanos*2) nextAt=tick
                            if(tick>=nextAt) {
                                lastFrame=page[index++]
                                frameIndex++
                                nextAt+=frameNanos
                            }
                        }
                    }
                }
                if(loop && frameIndex>firstFrame) {
                    frameIndex=0
                    cycle++
                } else completed=true
            } finally {
                pages.cancel()
                producer.cancel()
            }
        }
    }
    val atlasPoster=remember(repo,file.sha256) { repo.attachmentCache.peekCircleFrames(file.sha256)?.firstOrNull() }
    val cachedPoster=remember(repo,file.sha256) { repo.attachmentCache.peekCirclePoster(file.sha256) }
    val canDecodePoster=LocalHistoryMediaReady.current
    val frame by produceState(cachedPoster,author,file,canDecodePoster) {
        if (!canDecodePoster || value != null || lastFrame!=null || atlasPoster!=null) return@produceState
        try {
            mediaWork?.awaitIdle()
            value = withContext(cachedMediaWorker) {
                repo.attachmentCache.loadCirclePoster(file.sha256) {
                    if(mediaWork==null && scrolling) return@loadCirclePoster null
                    mediaWork?.awaitIdle()
                    withContext(mediaPreviewWorker) {
                        val bytes=repo.attachmentBytes(author,file)
                        app.submarine.data.withRetriever { retriever ->
                            retriever.setDataSource(AudioBytes(bytes))
                            app.submarine.data.scaledFrame(retriever,0L,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,CIRCLE_PREVIEW_FRAME_SIZE,CIRCLE_PREVIEW_FRAME_SIZE)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The attachment can still be opened when a device cannot extract a thumbnail.
        }
    }
    val reveal=remember(file.sha256) { Animatable(if(cachedPoster!=null || atlasPoster!=null) 1f else 0f) }
    LaunchedEffect(visible,file.sha256) { if(visible && reveal.value<1f) reveal.animateTo(1f,tween(230)) }
    val focusScale=remember(file.sha256) { Animatable(1f) }
    val hasPlaybackFrames by remember(repo,author,file) { derivedStateOf { lastFrame!=null } }
    val focused=playing && !completed && hasPlaybackFrames
    LaunchedEffect(focused,file.sha256) {
        if(focused) {
            focusScale.animateTo(.98f,tween(85))
            focusScale.animateTo(1.035f,tween(180))
        } else {
            focusScale.animateTo(1f,tween(150))
        }
    }
    val hasImage by remember(repo,author,file) { derivedStateOf { lastFrame!=null || frame!=null || atlasPoster!=null } }
    Box(modifier.size(176.dp).graphicsLayer {
        alpha=reveal.value
        scaleX=(.91f+.09f*reveal.value)*focusScale.value
        scaleY=scaleX
    }.videoCircleBubbles(playing && !completed && bubbleVisits!=null && bubblesEnabled,id=messageId,visits=bubbleVisits)
        .clip(CircleShape)
        .reportCircleScrollTarget(selection,messageId)
        .semantics { contentDescription="Видеокружок" }
        .combinedClickable(onClickLabel = "Воспроизвести видеокружок", onLongClick = onLongPress, onClick = open),
        contentAlignment = Alignment.Center) {
        val stillAlpha by animateFloatAsState(if(hasImage) 1f else 0f,tween(220),label="Video thumbnail")
        // Consuming the frame during drawing leaves the porthole and message layout out of playback invalidations.
        Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
            Canvas(Modifier.fillMaxSize().graphicsLayer { alpha=stillAlpha }) {
                val prepared=lastFrame ?: atlasPoster
                val image=prepared?.image ?: frame?.asImageBitmap() ?: return@Canvas
                val side=prepared?.size ?: minOf(image.width,image.height)
                drawImage(image,
                    srcOffset=IntOffset(prepared?.x ?: (image.width-side)/2,prepared?.y ?: (image.height-side)/2),
                    srcSize=IntSize(side,side),dstSize=IntSize(size.width.roundToInt(),size.height.roundToInt()))
            }
        }
        val mine=author==repo.identity.id
        VideoPorthole(porthole,Modifier.fillMaxSize(),LocalBubbleTint.current ?: if(mine) settings.value.outgoingBubbleTint else settings.value.incomingBubbleTint)
        androidx.compose.animation.AnimatedVisibility(!hasImage && playing,enter=androidx.compose.animation.fadeIn(),exit=androidx.compose.animation.fadeOut()) {
            CircularProgressIndicator(Modifier.size(29.dp),strokeWidth=2.dp)
        }
    }
}

