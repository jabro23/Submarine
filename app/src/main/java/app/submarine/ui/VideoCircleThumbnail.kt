package app.submarine.ui

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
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
import app.submarine.data.Repository
import app.submarine.data.decodeCirclePreview
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val circleFrames = object : android.util.LruCache<String, Bitmap>(4 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
}
private val thumbnailDecoder=Dispatchers.IO.limitedParallelism(1)
private val thumbnailPosterDecoder=Dispatchers.IO.limitedParallelism(1)
internal val LocalPauseAttachmentAnimations=compositionLocalOf { false }

/** Prefer a new tail circle at the end of the chat and an unobstructed central circle in history. */
@Composable internal fun rememberCircleAutoplay(list:LazyListState,circleIds:Set<String>,tailCircle:String?,paused:Boolean):String? {
    val ids by rememberUpdatedState(circleIds)
    val tail by rememberUpdatedState(tailCircle)
    var playing by remember(list) { mutableStateOf<String?>(null) }
    LaunchedEffect(list,paused) {
        if(paused) {
            playing=null
            return@LaunchedEffect
        }
        snapshotFlow {
            if(list.isScrollInProgress || ids.isEmpty()) null else {
                val info=list.layoutInfo
                val center=(info.viewportStartOffset+info.viewportEndOffset)/2
                val circles=info.visibleItemsInfo.filter { item -> (item.key as? String)?.let(ids::contains)==true }
                val newest=circles.firstOrNull { it.key==tail }
                newest?.key as? String ?: circles.asSequence().filter { item ->
                    val visible=minOf(info.viewportEndOffset,item.offset+item.size)-maxOf(info.viewportStartOffset,item.offset)
                    visible*2>=minOf(item.size,info.viewportEndOffset-info.viewportStartOffset)
                }.minByOrNull { abs(it.offset+it.size/2-center) }?.key as? String
            }
        }.collectLatest { candidate ->
            playing=null
            if(candidate!=null) {
                delay(if(candidate==tail) 45 else 140)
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
    val openPlayer=LocalPlayerObstacles.current?.videoOpen == true
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val animate=visible && !scrolling && !openPlayer && !LocalPauseAttachmentAnimations.current &&
        lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    val playing=animate && autoplay
    var completed by remember(repo,author,file) { mutableStateOf(false) }
    var frameIndex by remember(repo,author,file) { mutableIntStateOf(0) }
    var sequence by remember(repo,author,file) { mutableStateOf(emptyList<Bitmap>()) }
    var previewReady by remember(repo,author,file) { mutableStateOf(false) }
    var lastFrame by remember(repo,author,file) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(visible) {
        if(!visible) {
            completed=false
            frameIndex=0
            lastFrame=null
        }
    }
    LaunchedEffect(repo,author,file,playing,completed) {
        if(!playing || completed) {
            sequence=emptyList()
            return@LaunchedEffect
        }
        previewReady=false
        try {
            val show:suspend (List<Bitmap>)->Unit={ frames -> withContext(Dispatchers.Main.immediate) {
                sequence=frames
                previewReady=frames.isNotEmpty()
            } }
            sequence=withContext(thumbnailDecoder) {
                val progress:suspend (List<Bitmap>)->Unit={ frames ->
                        withContext(Dispatchers.Main.immediate) { if(frames.size>sequence.size) sequence=frames }
                }
                repo.attachmentCache.loadCircleFrames(file.sha256,onProgress=progress,onReady=show) {
                    decodeCirclePreview(repo.attachmentBytes(author,file),progress)
                }
            }
            previewReady=sequence.isNotEmpty()
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { /* Devices without a thumbnail decoder can still open the original video. */ }
    }
    val cachedPoster=remember(repo,file.sha256) {
        circleFrames.get(file.sha256) ?: repo.attachmentCache.peekCircleFrames(file.sha256)?.firstOrNull()
    }
    val frame by produceState(cachedPoster,author,file,animate,playing) {
        if (!animate || playing || value != null || lastFrame!=null) return@produceState
        try {
            delay(180)
            value = withContext(thumbnailPosterDecoder) {
                val bytes=repo.attachmentBytes(author,file)
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(AudioBytes(bytes))
                    retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,CIRCLE_PREVIEW_FRAME_SIZE,CIRCLE_PREVIEW_FRAME_SIZE)
                }
            }?.also { circleFrames.put(file.sha256, it) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The attachment can still be opened when a device cannot extract a thumbnail.
        }
    }
    val reveal=remember(file.sha256) { Animatable(0f) }
    LaunchedEffect(visible,file.sha256) { if(visible) reveal.animateTo(1f,tween(230)) }
    LaunchedEffect(playing,completed,sequence.isNotEmpty()) {
        if(playing && !completed && sequence.isNotEmpty()) {
            var displayedAt=withFrameNanos { it }
            val frameNanos=1_000_000_000L/CIRCLE_PREVIEW_FPS
            while(isActive && !completed) withFrameNanos { tick ->
                val available=sequence
                val steps=(tick-displayedAt)/frameNanos
                if(steps>0 && available.isNotEmpty()) {
                    if(frameIndex+steps>=available.size && previewReady) {
                        lastFrame=available.last()
                        completed=true
                    } else {
                        val next=(frameIndex+steps).coerceAtMost(available.lastIndex.toLong()).toInt()
                        displayedAt=if(next==frameIndex) tick else displayedAt+(next-frameIndex)*frameNanos
                        frameIndex=next
                        lastFrame=available[next]
                    }
                }
            }
        }
    }
    val image=sequence.getOrNull(frameIndex) ?: lastFrame ?: frame
    Box(modifier.size(176.dp).graphicsLayer {
        alpha=reveal.value; scaleX=.91f+.09f*reveal.value; scaleY=scaleX
    }.videoCircleBubbles(playing && !completed && bubbleVisits!=null && bubblesEnabled,id=messageId,visits=bubbleVisits)
        .clip(CircleShape).semantics { contentDescription="Видеокружок" }.background(MaterialTheme.colorScheme.surfaceContainerHighest)
        .combinedClickable(onClickLabel = "Воспроизвести видеокружок", onLongClick = onLongPress, onClick = open),
        contentAlignment = Alignment.Center) {
        val stillAlpha by animateFloatAsState(if(image!=null) 1f else 0f,tween(220),label="Video thumbnail")
        image?.let { Image(remember(it) { it.asImageBitmap() },null,Modifier.fillMaxSize().graphicsLayer { alpha=stillAlpha },contentScale=ContentScale.Crop) }
        VideoPorthole(porthole,Modifier.fillMaxSize())
        androidx.compose.animation.AnimatedVisibility(image==null && playing,enter=androidx.compose.animation.fadeIn(),exit=androidx.compose.animation.fadeOut()) {
            CircularProgressIndicator(Modifier.size(29.dp),strokeWidth=2.dp)
        }
    }
}

