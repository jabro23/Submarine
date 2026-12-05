package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/** Android repeatCount counts repeats AFTER the first playback: 2 means three plays. */
const val GIF_REPEAT_COUNT = 2

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun AttachmentPreview(repo: Repository, author: String, file: Attachment, visible: Boolean = true, large: Boolean = false, messageId:String?=null, modifier: Modifier = Modifier, onLongPress: (() -> Unit)? = null, selecting: Boolean = false, save: (() -> Unit)? = null, drag: ((Float)->Unit)? = null, swipe: ((Int)->Unit)? = null, circleBubbleVisits:MutableSet<String>?=null, circleAutoplay:Boolean=false,circleScrolling:Boolean=false, open: () -> Unit) {
    if(!large && file.mime.startsWith("audio/")) {
        Column(modifier) {
            AudioAttachment(repo,author,file)

        }
        return
    }

    if(!large && file.isVideoCircle) {
        VideoCircleThumbnail(repo,author,file,modifier,visible,onLongPress,open,messageId,circleBubbleVisits,circleAutoplay,circleScrolling)
        return
    }

    val isImage = file.mime.startsWith("image/") || file.isGif
    val playbackKey=if(file.isGif && messageId!=null) "$author/$messageId/${file.id}/${file.sha256}" else null
    var still by remember(playbackKey) { mutableStateOf(playbackKey!=null && repo.attachmentCache.hasPlayedGif(playbackKey)) }
    var replayRequested by remember(playbackKey) { mutableStateOf(false) }
    var retry by remember(file.id) { mutableIntStateOf(0) }
    var error by remember(file.id) { mutableStateOf(false) }
    val initial = remember(repo,author,file.id,file.sha256,large,still) { repo.attachmentCache.peek(author,file,large,still) }
    val fallback = remember(author,file.id,large,still) { if(large) repo.attachmentCache.peek(author,file,false,still) else null }
    val drawable by produceState<Drawable?>(initial ?: fallback, file.id, file.sha256, author, large,still,retry) {
        if(isImage) try {
            error = false
            value = (initial ?: repo.attachmentCache.load(author,file,large,still) { repo.attachmentBytes(author,file) })
                .also {
                    (it as? AnimatedImageDrawable)?.repeatCount = GIF_REPEAT_COUNT
                    if(!still && it !is AnimatedImageDrawable) replayRequested=false
                }
        } catch(e: CancellationException) { throw e } catch(_: Exception) { error = true }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val animated = drawable as? AnimatedImageDrawable
    val animationAllowed=large || !LocalPauseAttachmentAnimations.current
    fun tapPreview() {
        when {
            selecting -> open()
            animated!=null -> if(animationAllowed) { animated.stop(); animated.start() }
            file.isGif -> if(animationAllowed && (still || error || drawable==null)) { replayRequested=true; still=false; if(error) retry++ }
            else -> open()
        }
    }
    // No animation callbacks: Android may dispatch an end callback after unregistering it.
    DisposableEffect(animated,lifecycle,visible,playbackKey,animationAllowed) {
        var started = false
        fun startIfNeeded() {
            if(animated==null || !visible || !animationAllowed || started || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            if(playbackKey==null || repo.attachmentCache.claimGifPlayback(playbackKey) || replayRequested) {
                animated.repeatCount=GIF_REPEAT_COUNT
                animated.start()
                replayRequested=false
            }
            started=true
        }
        startIfNeeded()
        val observer = LifecycleEventObserver { _, event -> if(event == Lifecycle.Event.ON_PAUSE) animated?.stop() else if(event == Lifecycle.Event.ON_RESUME) startIfNeeded() }
        lifecycle.addObserver(observer)
        onDispose { animated?.stop(); lifecycle.removeObserver(observer) }
    }
    val fitAnimation=file.isGif || animated!=null
    val frame=when {
        large -> Modifier
        isImage -> {
            val width=drawable?.intrinsicWidth?.coerceAtLeast(1) ?: 1
            val height=drawable?.intrinsicHeight?.coerceAtLeast(1) ?: 1
            Modifier.sizeIn(maxWidth=240.dp,maxHeight=340.dp).aspectRatio(width.toFloat()/height)
        }
        else -> Modifier
    }
    Column(modifier,verticalArrangement = Arrangement.spacedBy(if(fitAnimation) 2.dp else 5.dp)) {
        val frameModifier=if(large) Modifier.fillMaxWidth().weight(1f) else frame
        if(isImage && (drawable!=null || !error)) {
            val loadingTap=if(file.isGif && drawable==null) Modifier.semantics { contentDescription="Воспроизвести GIF" }
                .combinedClickable(onClickLabel="Воспроизвести GIF",onLongClick=onLongPress,onClick=::tapPreview) else Modifier
            Box(frameModifier.clip(RoundedCornerShape(12.dp)).clipToBounds().then(loadingTap),contentAlignment=Alignment.Center) {
                if(drawable!=null) AndroidView(factory = { context ->
                    (if(large) ZoomImageView(context) else ImageView(context)).apply {
                        contentDescription = if(file.isGif || animated!=null) "GIF: три повтора, нажмите для повторного запуска" else file.name
                    }
                }, update = { view ->
                    if(view is ZoomImageView) { view.pageSwipe = swipe; view.pageDrag=drag }
                    else view.scaleType=ImageView.ScaleType.FIT_CENTER
                    if(view.drawable !== drawable) { if(!large) { view.alpha=0f; view.animate().alpha(1f).setDuration(180).start() }; if(view is ZoomImageView) view.replaceImage(drawable!!) else view.setImageDrawable(drawable) }
                    view.setOnLongClickListener { onLongPress?.invoke(); onLongPress != null }
                    view.setOnClickListener { tapPreview() }
                },
                    modifier = Modifier.fillMaxSize())
                if(file.isGif) {
                    androidx.compose.animation.AnimatedVisibility(visible=animationAllowed && !error && (drawable==null || replayRequested),enter=fadeIn(),exit=fadeOut()) {
                        Surface(shape=androidx.compose.foundation.shape.CircleShape,
                            color=MaterialTheme.colorScheme.surface.copy(alpha=.88f)) {
                            CircularProgressIndicator(Modifier.padding(9.dp).size(20.dp).semantics {
                                contentDescription="Подготовка GIF"
                            },strokeWidth=2.dp)
                        }
                    }
                } else if(drawable==null && !error) CircularProgressIndicator(Modifier.size(24.dp))
            }
        }
        if(!large && file.mime.startsWith("video/")) {
            Surface(onClick=open,shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Row(Modifier.widthIn(max=240.dp).padding(12.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    FilledTonalIconButton(onClick=open) { Icon(Icons.Outlined.PlayArrow,stringResource(LocalizedStrings.ui_open_video)) }
                    Column { Text(file.name,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(stringResource(LocalizedStrings.ui_video)+android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current,file.size.toLong()),style=MaterialTheme.typography.labelSmall) }
                }
            }
        }
        else if(!large && !isImage) {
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
        if(isImage && error) TextButton(onClick=::tapPreview) { Text(if(file.isGif) "Повторить загрузку GIF" else "Не удалось открыть превью") }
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
