package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import app.submarine.data.AttachmentTooLarge

@Composable internal fun ImportFeedback(preparing:Boolean,oversized:AttachmentTooLarge?,historyBackdrop:ScrolledBackdrop?,
    onDismiss:()->Unit,share:(AttachmentTooLarge)->Unit) {
    val visible=remember { MutableTransitionState(false) }
    visible.targetState=oversized!=null
    var last by remember { mutableStateOf<AttachmentTooLarge?>(null) }
    SideEffect { if(oversized!=null) last=oversized }
    if(visible.currentState || visible.targetState || !visible.isIdle) Dialog(onDismissRequest={if(!preparing) onDismiss()}) {
        AnimatedVisibility(visible,enter=fadeIn()+scaleIn(initialScale=.95f),exit=fadeOut()+scaleOut(targetScale=.96f)) {
            val shape=RoundedCornerShape(24.dp)
            val surface=MaterialTheme.colorScheme.surfaceContainerHigh
            val tinted=if(LocalCardBackdrop.current!=null || historyBackdrop!=null)
                paletteGlassColor(surface).copy(alpha=.82f) else surface
            Surface(modifier=Modifier.cardBackdrop(shape,scroll=historyBackdrop,minimumBlur=10.dp),shape=shape,color=tinted) {
                Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    val file=oversized ?: last
                    if(file!=null) {
                        Text(stringResource(LocalizedStrings.ui_file_over_attachment_limit,app.submarine.core.MAX_ATTACHMENT_MIB),style=MaterialTheme.typography.titleLarge)
                        Text(file.filename,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text(stringResource(LocalizedStrings.ui_you_can_upload_a_file_to_yandex),style=MaterialTheme.typography.bodyMedium)
                        Button(onClick={oversized?.let(share)},modifier=Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_send_over_the_disk)) }
                        FilledTonalButton(onClick=onDismiss,modifier=Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_cancellation)) }
                    }
                }
            }
        }
    }
}
