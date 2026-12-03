package app.submarine.ui

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Attachment
import app.submarine.data.AudioBytes
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val circleFrames = object : android.util.LruCache<String, Bitmap>(4 * 1024 * 1024) {
    override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
}
private val thumbnailDecoder=Dispatchers.IO.limitedParallelism(2)

/** Leave moving rows as still frames. Resume only the circle closest to the center. */
@Composable internal fun rememberCircleAutoplay(list:LazyListState,circleIds:Set<String>):String? {
    val ids by rememberUpdatedState(circleIds)
    var playing by remember(list) { mutableStateOf<String?>(null) }
    LaunchedEffect(list) {
        snapshotFlow {
            if(list.isScrollInProgress || ids.isEmpty()) null else {
                val info=list.layoutInfo
                val center=(info.viewportStartOffset+info.viewportEndOffset)/2
                info.visibleItemsInfo.asSequence().filter { item -> (item.key as? String)?.let(ids::contains)==true }
                    .minByOrNull { abs(it.offset+it.size/2-center) }?.key as? String
            }
        }.collectLatest { candidate ->
            playing=null
            if(candidate!=null) {
                delay(160)
                playing=candidate
            }
        }
    }
    return playing
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun VideoCircleThumbnail(
    repo: Repository, author: String, file: Attachment, modifier: Modifier, visible: Boolean,
    onLongPress: (() -> Unit)?, open: () -> Unit, messageId:String?, bubbleVisits:MutableSet<String>?, autoplay:Boolean=true
) {
    val settings=repo.state.collectAsState().value
    val porthole=settings.videoPorthole
    val frame by produceState(circleFrames.get(file.sha256), author, file.id, file.sha256, visible) {
        if (!visible || value != null) return@produceState
        try {
            val bytes = repo.attachmentBytes(author, file)
            value = withContext(thumbnailDecoder) {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(AudioBytes(bytes))
                    retriever.getScaledFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 320)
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
    val openPlayer=LocalPlayerObstacles.current?.videoOpen == true
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val animate=visible && !openPlayer && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)
    Box(modifier.size(176.dp).graphicsLayer {
        alpha=reveal.value; scaleX=.91f+.09f*reveal.value; scaleY=scaleX
    }.videoCircleBubbles(animate && bubbleVisits!=null && settings.circleBubbles!=app.submarine.core.CircleBubbles.OFF,id=messageId,visits=bubbleVisits)
        .clip(CircleShape).semantics { contentDescription="Видеокружок" }.background(MaterialTheme.colorScheme.surfaceContainerHighest)
        .combinedClickable(onClickLabel = "Воспроизвести видеокружок", onLongClick = onLongPress, onClick = open),
        contentAlignment = Alignment.Center) {
        val stillAlpha by animateFloatAsState(if(frame!=null) 1f else 0f,tween(220),label="Video thumbnail")
        frame?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize().graphicsLayer { alpha=stillAlpha }, contentScale = ContentScale.Crop) }
        if(animate && autoplay) {
            SilentCircleLoop(repo,author,file)
        }
        VideoPorthole(porthole,Modifier.fillMaxSize())
        androidx.compose.animation.AnimatedVisibility(frame==null && visible,enter=androidx.compose.animation.fadeIn(),exit=androidx.compose.animation.fadeOut()) {
            CircularProgressIndicator(Modifier.size(29.dp),strokeWidth=2.dp)
        }
    }
}

@Composable private fun SilentCircleLoop(repo:Repository,author:String,file:Attachment) = key(author,file.id,file.sha256) {
    val player=remember { MediaPlayer() }
    var started by remember { mutableStateOf(false) }
    var frameShown by remember { mutableStateOf(false) }
    var output by remember { mutableStateOf<Surface?>(null) }
    DisposableEffect(player) {
        player.isLooping=true
        player.setVolume(0f,0f)
        player.setOnPreparedListener { it.start(); started=true }
        player.setOnErrorListener { _,_,_ -> started=false; frameShown=false; true }
        onDispose { player.release(); output?.release(); output=null }
    }
    LaunchedEffect(player) {
        try {
            player.setDataSource(AudioBytes(repo.attachmentBytes(author,file)))
            player.prepareAsync()
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { started=false }
    }
    val imageAlpha by animateFloatAsState(if(frameShown) 1f else 0f,tween(220),label="Video frames")
    AndroidView(factory={ context ->
        TextureView(context).apply {
            surfaceTextureListener=object:TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(texture:SurfaceTexture,w:Int,h:Int) {
                    output=Surface(texture)
                    runCatching { player.setSurface(output) }
                }
                override fun onSurfaceTextureSizeChanged(texture:SurfaceTexture,w:Int,h:Int) = Unit
                override fun onSurfaceTextureUpdated(texture:SurfaceTexture) { if(started && !frameShown) frameShown=true }
                override fun onSurfaceTextureDestroyed(texture:SurfaceTexture):Boolean {
                    output?.release()
                    output=null
                    return true
                }
            }
        }
    },modifier=Modifier.fillMaxSize().graphicsLayer { alpha=imageAlpha })
}
