package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.submarine.R
import app.submarine.core.Attachment
import app.submarine.core.isVideoCircle
import app.submarine.net.ATTACHMENT_BYTES_SENT

internal data class AttachmentSending(val fraction:Float?,val cancel:(()->Unit)?)

@Composable internal fun AttachmentWithSending(file:Attachment,sending:AttachmentSending?,content:@Composable ()->Unit) {
    if(file.mime=="audio/x-submarine-voice" || file.isVideoCircle) {
        content()
        return
    }
    var last by remember { mutableStateOf(sending) }
    val visibility=remember { MutableTransitionState(false) }
    SideEffect {
        if(sending!=null) last=sending
        visibility.targetState=sending!=null
    }
    val preview=rememberScrolledBackdrop(enabled=LocalBlurRadius.current>0f &&
        (sending!=null || visibility.currentState || !visibility.isIdle))
    Box {
        Box(Modifier.captureScrolledBackdrop(preview)) { content() }
        AnimatedVisibility(visibleState=visibility,modifier=Modifier.align(Alignment.TopEnd).padding(3.dp),
            enter=fadeIn(tween(160)),exit=fadeOut(tween(220))) {
            val active=sending ?: last ?: return@AnimatedVisibility
            val accent=MaterialTheme.colorScheme.primary
            val color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh,.58f)
            val awaiting=active.fraction==ATTACHMENT_BYTES_SENT
            CompositionLocalProvider(LocalCardBackdrop provides null) {
            Surface(shape=CircleShape,color=color,modifier=Modifier.cardBackdrop(CircleShape,scroll=preview,minimumBlur=10.dp)) {
                Box(Modifier.size(44.dp),contentAlignment=Alignment.Center) {
                    val awaitingLabel=stringResource(R.string.awaiting_attachment_confirmation)
                    Crossfade(active.fraction==null || awaiting,animationSpec=tween(160),label="Attachment send progress") { spinning ->
                        if(spinning) CircularProgressIndicator(Modifier.size(35.dp).then(
                            if(awaiting) Modifier.semantics { contentDescription=awaitingLabel } else Modifier),
                            color=accent,strokeWidth=2.dp)
                        else {
                            val progress by animateFloatAsState((active.fraction ?: 0f).coerceAtMost(.99f),label="Attachment upload")
                            CircularProgressIndicator(progress={progress},modifier=Modifier.size(35.dp),
                                color=accent,strokeWidth=2.dp)
                        }
                    }
                    active.cancel?.let { cancel ->
                        IconButton(onClick=cancel,enabled=sending!=null,modifier=Modifier.fillMaxSize()) {
                            Icon(Icons.Outlined.Close,stringResource(R.string.cancel_attachment_send),Modifier.size(18.dp))
                        }
                    }
                }
            }
            }
        }
    }
}
