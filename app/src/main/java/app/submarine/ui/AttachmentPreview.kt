package app.submarine.ui

import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Attachment
import app.submarine.core.isGif
import app.submarine.data.Repository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

/** Android repeatCount counts repeats AFTER the first playback: 2 means three plays. */
const val GIF_REPEAT_COUNT = 2

@Composable fun AttachmentPreview(repo: Repository, author: String, file: Attachment, visible: Boolean = true, large: Boolean = false, messageId:String?=null, modifier: Modifier = Modifier, onLongPress: (() -> Unit)? = null, selecting: Boolean = false, save: (() -> Unit)? = null, drag: ((Float)->Unit)? = null, swipe: ((Int)->Unit)? = null, open: () -> Unit) {
    if(!large && file.mime.startsWith("audio/")) {
        Column(modifier) {
            AudioAttachment(repo,author,file)

        }
        return
    }

    val isImage = file.mime.startsWith("image/") || file.isGif
    val playbackKey=if(file.isGif && messageId!=null) "$author/$messageId/${file.id}/${file.sha256}" else null
    var still by remember(playbackKey) { mutableStateOf(playbackKey!=null && repo.attachmentCache.hasPlayedGif(playbackKey)) }
    var replayRequested by remember(playbackKey) { mutableStateOf(false) }
    var error by remember(file.id) { mutableStateOf(false) }
    val initial = remember(repo,author,file.id,file.sha256,large,still) { repo.attachmentCache.peek(author,file,large,still) }
    val fallback = remember(author,file.id,large,still) { if(large) repo.attachmentCache.peek(author,file,false,still) else null }
    val drawable by produceState<Drawable?>(initial ?: fallback, file.id, file.sha256, author, large,still) {
        if(isImage) try {
            error = false
            value = (initial ?: repo.attachmentCache.load(author,file,large,still) { repo.attachmentBytes(author,file) })
                .also { (it as? AnimatedImageDrawable)?.repeatCount = GIF_REPEAT_COUNT }
        } catch(e: CancellationException) { throw e } catch(_: Exception) { error = true }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val animated = drawable as? AnimatedImageDrawable
    // No animation callbacks: Android may dispatch an end callback after unregistering it.
    DisposableEffect(animated,lifecycle,visible,playbackKey) {
        var started = false
        fun startIfNeeded() {
            if(animated==null || !visible || started || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
            if(playbackKey==null || replayRequested || repo.attachmentCache.claimGifPlayback(playbackKey)) {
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
    Column(modifier,verticalArrangement = Arrangement.spacedBy(if(file.mime=="image/gif") 2.dp else 5.dp)) {
        if(drawable != null) {
            Box((if(large) Modifier.fillMaxWidth().weight(1f) else Modifier.width(240.dp).height(155.dp)).clip(RoundedCornerShape(12.dp)).clipToBounds()) {
                AndroidView(factory = { context ->
                    (if(large) ZoomImageView(context) else ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }).apply {
                        contentDescription = if(animated != null) "GIF: три повтора, нажмите для повторного запуска" else file.name
                    }
                }, update = { view ->
                    if(view is ZoomImageView) { view.pageSwipe = swipe; view.pageDrag=drag }
                    if(view.drawable !== drawable) { if(!large) { view.alpha=0f; view.animate().alpha(1f).setDuration(180).start() }; view.setImageDrawable(drawable); if(view is ZoomImageView) view.post { view.resetZoom() } }
                    view.setOnLongClickListener { onLongPress?.invoke(); onLongPress != null }
                    view.setOnClickListener {
                        if(selecting) open()
                        else if(animated!=null) { animated.stop(); animated.start() }
                        else if(still) { replayRequested=true; still=false }
                        else open()
                    }
                },
                    modifier = Modifier.fillMaxSize())
            }
        } else if(isImage && !error) { Box(if(large) Modifier.fillMaxWidth().weight(1f) else Modifier.width(240.dp).height(155.dp),contentAlignment = androidx.compose.ui.Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) } }
        if(!large && !isImage) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(if(animated != null) Icons.Outlined.Gif else if(file.mime.startsWith("video/")) Icons.Outlined.PlayCircle else Icons.Outlined.AttachFile, null,Modifier.size(18.dp))
            Text(file.name,style = MaterialTheme.typography.labelMedium,modifier = Modifier.weight(1f))
        }

        if(!large && !isImage) TextButton(onClick = open,contentPadding = PaddingValues(0.dp)) { Text("Открыть / сохранить · ${file.size / 1024} КБ",style = MaterialTheme.typography.labelSmall) }
        if(isImage && error) TextButton(onClick = open) { Text("Не удалось открыть превью") }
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
            if(!compact) { Spacer(Modifier.width(5.dp)); Text("Сохранить",maxLines=1,style=MaterialTheme.typography.labelMedium) }
            }
        }
}
