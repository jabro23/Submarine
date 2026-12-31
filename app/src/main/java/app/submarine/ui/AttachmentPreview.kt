package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Attachment
import app.submarine.core.isVideoCircle
import app.submarine.core.isGif
import app.submarine.data.Repository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

private val videoPosterWorker=Dispatchers.IO.limitedParallelism(1)

/** Use the already-authorized local attachment; a quote never requests another copy. */
@Composable internal fun ReplyAttachmentThumbnail(repo:Repository,author:String,file:Attachment?,visible:Boolean=true,size:Dp=42.dp) {
    if(file==null || !file.mime.startsWith("image/")) return
    key(repo,author,file.id,file.sha256) {
        val still=file.isGif
        val bitmap by produceState<android.graphics.Bitmap?>(null,visible) {
            if(!visible || value!=null) return@produceState
            value=(repo.attachmentCache.peek(author,file,false,still) as? BitmapDrawable)?.bitmap
            if(value==null) try {
                value=(repo.attachmentCache.load(author,file,false,still) { repo.localAttachmentBytes(author,file) } as? BitmapDrawable)?.bitmap
            } catch(e:CancellationException) { throw e } catch(_:Exception) { }
        }
        Box(Modifier.size(size).clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha=.07f))) {
            AnimatedVisibility(bitmap!=null,modifier=Modifier.matchParentSize(),enter=fadeIn(tween(190)),exit=fadeOut(tween(120))) {
                bitmap?.let { Image(it.asImageBitmap(),if(still) "Превью GIF" else "Превью фотографии",Modifier.fillMaxSize(),contentScale=ContentScale.Crop) }
            }
        }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun AttachmentPreview(repo: Repository, author: String, file: Attachment, visible: Boolean = true, large: Boolean = false, messageId:String?=null, modifier: Modifier = Modifier, onLongPress: (() -> Unit)? = null, selecting: Boolean = false, save: (() -> Unit)? = null, drag: ((Float)->Unit)? = null, swipe: ((Int)->Unit)? = null, circleBubbleVisits:MutableSet<String>?=null, circleAutoplay:Boolean=false,circleScrolling:Boolean=false, albumAspect:Float?=null,videoMine:Boolean=author==repo.identity.id, open: () -> Unit) {
    if(!large && file.mime.startsWith("audio/")) {
        Column(modifier) {
            AudioAttachment(repo,author,file,prepareWaveform=visible && LocalHistoryMediaReady.current)

        }
        return
    }

    if(!large && file.isVideoCircle) {
        VideoCircleThumbnail(repo,author,file,modifier,visible,onLongPress,open,messageId,circleBubbleVisits,circleAutoplay,circleScrolling)
        return
    }
    if(!large && file.mime.startsWith("video/")) {
        val work=LocalHistoryMediaWork.current
        val posterKey="video-aspect-${file.sha256}"
        val cached=remember(repo,posterKey) { repo.attachmentCache.peekCirclePoster(posterKey) }
        val poster by produceState(cached,repo,author,file,visible,work) {
            if(value==null && visible) {
                work?.awaitIdle()
                value=withContext(videoPosterWorker) {
                    repo.attachmentCache.loadCirclePoster(posterKey) {
                        try {
                            app.submarine.data.AudioBytes(repo.attachmentBytes(author,file)).use { source ->
                                app.submarine.data.withRetriever { retriever ->
                                    retriever.setDataSource(source)
                                    val dimensions=app.submarine.data.videoDisplaySize(retriever) ?: return@loadCirclePoster null
                                    repo.attachmentCache.recordDimensions(author,file,dimensions.width,dimensions.height)
                                    val scale=384f/maxOf(dimensions.width,dimensions.height)
                                    app.submarine.data.scaledFrame(retriever,0L,android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                                        (dimensions.width*scale).toInt().coerceAtLeast(1),
                                        (dimensions.height*scale).toInt().coerceAtLeast(1))
                                }
                            }
                        } catch(e:CancellationException) { throw e }
                        catch(_:Exception) { null }
                    }
                }
            }
        }
        val ratio=remember(repo,author,file.id,file.sha256,poster) {
            val dimensions=repo.attachmentCache.peekPreviewDimensions(author,file)
            dimensions?.let { it.width.toFloat()/it.height } ?: poster?.let { it.width.toFloat()/it.height }
        }
        val waiting=visible && ratio==null && work?.opening==true
        if(waiting && work!=null) {
            DisposableEffect(work,file.id) {
                val token=Any()
                work.pendingVideoSizes[token]=Unit
                onDispose { work.pendingVideoSizes.remove(token) }
            }
        }
        val initial=(ratio ?: 16f/9).coerceIn(.4f,2.4f)
        // Prefetch may compose the row before the list reports it as visible.
        val aspect=if(ratio==null && (!visible || work?.opening==true)) initial
            else work?.historyAspect("video:$posterKey",initial) ?: initial
        Box(modifier.trackVideoAnchor(listOfNotNull(messageId),videoMine)
            .widthIn(max=minOf(248.dp,340.dp*aspect)).fillMaxWidth().aspectRatio(aspect).clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .combinedClickable(onClick=open,onLongClick=onLongPress),contentAlignment=Alignment.Center) {
            androidx.compose.animation.AnimatedVisibility(poster!=null,modifier=Modifier.matchParentSize(),enter=fadeIn()) {
                poster?.let { Image(it.asImageBitmap(),null,Modifier.fillMaxSize(),contentScale=ContentScale.Fit) }
            }
            FilledTonalIconButton(onClick=open) {
                Icon(Icons.Outlined.PlayArrow,stringResource(LocalizedStrings.ui_open_video))
            }
        }
        return
    }

    val isImage = file.mime.startsWith("image/") || file.isGif
    val playbackKey=if(file.isGif && messageId!=null) "$author/$messageId/${file.id}/${file.sha256}" else null
    val settings=repo.state.collectAsState()
    val loop by remember(settings,large,playbackKey) { derivedStateOf { !large && playbackKey!=null && settings.value.loopHistoryMedia } }
    var still by remember(playbackKey,loop) { mutableStateOf(!loop && playbackKey!=null && repo.attachmentCache.hasPlayedGif(playbackKey)) }
    var replayRequested by remember(playbackKey) { mutableStateOf(false) }
    var retry by remember(file.id) { mutableIntStateOf(0) }
    var error by remember(file.id) { mutableStateOf(false) }
    val initial = remember(repo,author,file,large,still) { if(isImage) repo.attachmentCache.peek(author,file,large,still) else null }
    val fallback = remember(repo,author,file.id,file.sha256,large,still) {
        when {
            large && isImage -> repo.attachmentCache.peek(author,file,false,still)
            file.isGif && !still -> repo.attachmentCache.peek(author,file,false,true)
            else -> null
        }
    }
    val canPrepare=LocalHistoryMediaReady.current // Includes the next row composed by LazyColumn prefetch.
    val visibleNow by rememberUpdatedState(visible || large)
    val mediaWork=LocalHistoryMediaWork.current.takeUnless { large }
    val idle=if(replayRequested) mediaWork?.idle?.collectAsState()?.value ?: true else false
    val drawable=key(file.id,file.sha256,author,large,still) {
    produceState<Drawable?>(initial ?: fallback,retry,canPrepare) {
        if(isImage && (canPrepare || initial!=null)) try {
            if(!large && value!=null && initial==null && !replayRequested && !error &&
                (!file.isGif || still || android.os.Build.VERSION.SDK_INT < 28 || value is AnimatedImageDrawable)) return@produceState
            error = false
            if(initial==null) mediaWork?.awaitIdle()
            if(file.isGif && !large && !still && value==null)
                value=repo.attachmentCache.cachedGifPoster(author,file)
            val loaded = initial ?: repo.attachmentCache.load(author,file,large,still,awaitIdle={
                if(!visibleNow) snapshotFlow { visibleNow }.first { it }
                mediaWork?.awaitIdle()
            },
                onDecoded={ image ->
                    withContext(Dispatchers.Main.immediate) {
                        value=image
                    }
                }) {
                repo.attachmentBytes(author,file)
            }
            value=loaded
            if(!still && (android.os.Build.VERSION.SDK_INT < 28 || loaded !is AnimatedImageDrawable)) replayRequested=false
        } catch(e: CancellationException) { throw e } catch(_: Exception) { error = true }
    }.value }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val animated = if(android.os.Build.VERSION.SDK_INT >= 28) drawable as? AnimatedImageDrawable else null
    val animationAllowed=!SharedAudio.videoPlaying && (large || (LocalHistoryMediaReady.current && !LocalPauseAttachmentAnimations.current))
    val videoPlayingNow by rememberUpdatedState(SharedAudio.videoPlaying)
    val playbackScope=rememberCoroutineScope()
    var stoppedForVideo by remember(animated,playbackKey) { mutableStateOf(false) }
    fun tapPreview() {
        when {
            large -> {
                open()
                if(file.isGif && animationAllowed) {
                    if(animated!=null && !animated.isRunning) animated.start()
                    else if(animated==null && still) { replayRequested=true; still=false }
                }
            }
            selecting -> open()
            animated!=null -> if(animationAllowed && mediaWork?.idle?.value!=false) { animated.stop(); animated.start() }
            file.isGif -> if(animationAllowed && (still || error || drawable==null)) { replayRequested=true; still=false; if(error) retry++ }
            else -> open()
        }
    }
    // No animation callbacks: Android may dispatch an end callback after unregistering it.
    DisposableEffect(animated,lifecycle,visible,playbackKey,animationAllowed,loop) {
        val originalRepeat=if(android.os.Build.VERSION.SDK_INT >= 28) animated?.repeatCount else null
        if(android.os.Build.VERSION.SDK_INT >= 28 && loop) animated?.repeatCount=AnimatedImageDrawable.REPEAT_INFINITE
        var started = false
        var startJob:Job?=null
        fun startIfNeeded() {
            if(animated==null || !visible || !animationAllowed || started || startJob?.isActive==true) return
            startJob=playbackScope.launch {
                mediaWork?.awaitIdle()
                if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    if(loop || stoppedForVideo || playbackKey==null || repo.attachmentCache.claimGifPlayback(playbackKey) || replayRequested) {
                        animated.start()
                        stoppedForVideo=false
                        replayRequested=false
                    }
                    started=true
                }
            }
        }
        startIfNeeded()
        val scrollJob=if(animated!=null && mediaWork!=null) playbackScope.launch {
            var resumeAfterScroll=false
            mediaWork.idle.collect { settled ->
                if(!settled && animated.isRunning) {
                    resumeAfterScroll=true
                    animated.stop()
                } else if(settled && resumeAfterScroll && visible && animationAllowed && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    resumeAfterScroll=false
                    animated.start()
                }
            }
        } else null
        val observer = LifecycleEventObserver { _, event ->
            if(event == Lifecycle.Event.ON_PAUSE) { startJob?.cancel(); animated?.stop(); if(loop) started=false }
            else if(event == Lifecycle.Event.ON_RESUME) startIfNeeded()
        }
        lifecycle.addObserver(observer)
        onDispose {
            scrollJob?.cancel()
            startJob?.cancel()
            if(videoPlayingNow && animated?.isRunning==true) stoppedForVideo=true
            animated?.stop()
            if(android.os.Build.VERSION.SDK_INT >= 28 && originalRepeat!=null) animated?.repeatCount=originalRepeat
            lifecycle.removeObserver(observer)
        }
    }
    val fitAnimation=file.isGif || (mediaWork==null && animated!=null)
    val previewDimensions=remember(repo,author,file.id,file.sha256,drawable) {
        if(isImage && !large) repo.attachmentCache.peekPreviewDimensions(author,file) else null
    }
    val fixedHistoryAspect=remember(repo,author,file.id,file.sha256,mediaWork) {
        if(!large && isImage) {
            val width=previewDimensions?.width ?: drawable?.intrinsicWidth?.coerceAtLeast(1) ?: 1
            val height=previewDimensions?.height ?: drawable?.intrinsicHeight?.coerceAtLeast(1) ?: 1
            val initial=(width.toFloat()/height).coerceIn(.3f,3f)
            mediaWork?.historyAspect(file.sha256,initial) ?: initial
        } else null
    }
    val frame=when {
        albumAspect!=null && isImage && !large -> Modifier.fillMaxWidth().aspectRatio(albumAspect)
        large -> Modifier
        isImage -> {
            val aspect=checkNotNull(fixedHistoryAspect)
            val maxWidth=if(aspect>=1f) 274.dp else 240.dp
            Modifier.sizeIn(maxWidth=maxWidth,maxHeight=340.dp).aspectRatio(aspect)
        }
        else -> Modifier
    }
    Column(modifier,horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(if(fitAnimation) 2.dp else 5.dp)) {
        val frameModifier=if(large) Modifier.fillMaxWidth().weight(1f) else frame
        if(isImage) {
            val loadingTap=if(file.isGif && drawable==null) Modifier.semantics { contentDescription="Воспроизвести GIF" }
                .combinedClickable(onClickLabel="Воспроизвести GIF",onLongClick=onLongPress,onClick=::tapPreview) else Modifier
            Box(frameModifier.clip(RoundedCornerShape(12.dp)).clipToBounds().then(loadingTap)
                .viewerPagingFallback(swipe.takeIf { large && drawable==null }),contentAlignment=Alignment.Center) {
                if(drawable==null && error && (large || previewDimensions!=null || fixedHistoryAspect!=null)) TextButton(onClick={
                    if(large) retry++ else tapPreview()
                }) {
                    Text(if(file.isGif) "Повторить загрузку GIF" else "Не удалось открыть превью")
                }
                val bitmap=(drawable as? BitmapDrawable)?.bitmap?.takeUnless { large || file.isGif }
                if(bitmap!=null) {
                    val image=remember(bitmap) { bitmap.asImageBitmap() }
                    val imageAlpha=remember(playbackKey,file.id,author) {
                        androidx.compose.animation.core.Animatable(0f)
                    }
                    LaunchedEffect(imageAlpha,visible) {
                        if(visible) imageAlpha.animateTo(1f,androidx.compose.animation.core.tween(210))
                    }
                    Image(image,if(file.isGif) "GIF: нажмите для повторного запуска" else file.name,Modifier.fillMaxSize()
                        .graphicsLayer { alpha=imageAlpha.value }
                        .combinedClickable(onLongClick=onLongPress,onClick=::tapPreview),
                        contentScale=if(albumAspect!=null) ContentScale.Crop else ContentScale.Fit)
                } else if(drawable!=null) AndroidView(factory = { context ->
                    if(large) ZoomImageView(context) else ImageView(context)
                }, onReset = if(large) null else { view ->
                    view.animate().cancel()
                    view.alpha=1f
                    view.setImageDrawable(null)
                    view.setOnClickListener(null)
                    view.setOnLongClickListener(null)
                    view.contentDescription=null
                }, update = { view ->
                    view.contentDescription=if(!large && (file.isGif || animated!=null)) "GIF: нажмите для повторного запуска" else file.name
                    if(view is ZoomImageView) { view.pageSwipe = swipe; view.pageDrag=drag }
                    else view.scaleType=if(albumAspect!=null) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
                    if(view.drawable !== drawable) {
                        if(!large && view.drawable==null) view.alpha=0f
                        if(view is ZoomImageView) view.replaceImage(drawable!!) else view.setImageDrawable(drawable)
                    }
                    if(!large && visible && view.alpha==0f) view.animate().alpha(1f).setDuration(210).start()
                    view.setOnLongClickListener { onLongPress?.invoke(); onLongPress != null }
                    view.setOnClickListener { tapPreview() }
                },
                    modifier = Modifier.fillMaxSize())
                if(file.isGif) {
                    androidx.compose.animation.AnimatedVisibility(visible=idle && visible && animationAllowed && !error && replayRequested,enter=fadeIn(),exit=fadeOut()) {
                        Surface(shape=androidx.compose.foundation.shape.CircleShape,
                            color=MaterialTheme.colorScheme.surface.copy(alpha=.88f)) {
                            CircularProgressIndicator(Modifier.padding(9.dp).size(20.dp).semantics {
                                contentDescription="Подготовка GIF"
                            },strokeWidth=2.dp)
                        }
                    }
                }
            }
        }
        if(!large && !isImage) {
            val context=androidx.compose.ui.platform.LocalContext.current
            val scope=rememberCoroutineScope()
            Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.widthIn(max=244.dp).padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(file.name,style=MaterialTheme.typography.titleSmall,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    val format=file.name.substringAfterLast('.',"").take(12).uppercase().ifEmpty { "Документ" }
                    Text(format+" · "+android.text.format.Formatter.formatShortFileSize(context,file.size.toLong()),style=MaterialTheme.typography.labelMedium)
                    if(save!=null) FilledTonalButton(onClick=if(selecting) open else save) {
                        Icon(Icons.Outlined.Download,null,Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(LocalizedStrings.ui_save))
                    }
                    OutlinedButton(onClick={
                        if(selecting) open() else scope.launch {
                            try { app.submarine.openAttachmentExternally(context,repo,author,file) }
                            catch(e:CancellationException) { throw e }
                            catch(_:Exception) { android.widget.Toast.makeText(context,"Не удалось открыть документ",android.widget.Toast.LENGTH_SHORT).show() }
                        }
                    }) { Icon(Icons.Outlined.OpenInNew,null,Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(stringResource(LocalizedStrings.ui_open_in)) }
                }
            }
        }
        if(!large && isImage && error && previewDimensions==null) TextButton(onClick=::tapPreview) {
            Text(if(file.isGif) "Повторить загрузку GIF" else "Не удалось открыть превью")
        }
    }
}


@Composable internal fun GifSaveButton(save:()->Unit,compact:Boolean=false) {
    Surface(
            
            shape=androidx.compose.foundation.shape.CircleShape,
            color=MaterialTheme.colorScheme.surfaceContainer,
            contentColor=MaterialTheme.colorScheme.primary,
            border=BorderStroke(1.dp,MaterialTheme.colorScheme.primary.copy(alpha=.5f))
        ) {
            Row(Modifier.clickable(role=androidx.compose.ui.semantics.Role.Button,onClick=save).heightIn(min=30.dp).padding(horizontal=10.dp),
                verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Icon(Icons.Outlined.Download,if(compact) "Сохранить GIF" else null,Modifier.size(16.dp))
            if(!compact) { Spacer(Modifier.width(5.dp)); Text(stringResource(LocalizedStrings.ui_save),maxLines=1,style=MaterialTheme.typography.labelMedium) }
            }
        }
}
