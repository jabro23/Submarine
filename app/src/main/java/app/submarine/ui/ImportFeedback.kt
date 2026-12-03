package app.submarine.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.*
import androidx.compose.ui.unit.*
import app.submarine.data.AttachmentTooLarge

@Composable internal fun ImportFeedback(preparing:Boolean,oversized:AttachmentTooLarge?,onDismiss:()->Unit,share:(AttachmentTooLarge)->Unit) {
    val visible=remember { MutableTransitionState(false) }
    visible.targetState=oversized!=null
    var last by remember { mutableStateOf<AttachmentTooLarge?>(null) }
    SideEffect { if(oversized!=null) last=oversized }
    if(visible.currentState || visible.targetState || !visible.isIdle) Dialog(onDismissRequest={if(!preparing) onDismiss()}) {
        AnimatedVisibility(visible,enter=fadeIn()+scaleIn(initialScale=.95f),exit=fadeOut()+scaleOut(targetScale=.96f)) {
            Surface(modifier=Modifier.cardBackdrop(24.dp),shape=RoundedCornerShape(24.dp),color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
                Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    val file=oversized ?: last
                    if(file!=null) {
                        Text("Файл больше 15 МБ",style=MaterialTheme.typography.titleLarge)
                        Text(file.filename,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        Text("Можно загрузить файл на Яндекс Диск без шифрования и отправить в чат ссылку. Файл сможет открыть любой, у кого есть ссылка.",style=MaterialTheme.typography.bodyMedium)
                        Button(onClick={oversized?.let(share)},modifier=Modifier.fillMaxWidth()) { Text("Отправить через Диск") }
                        FilledTonalButton(onClick=onDismiss,modifier=Modifier.fillMaxWidth()) { Text("Отмена") }
                    }
                }
            }
        }
    }
}
