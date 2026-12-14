package app.submarine.ui

import android.widget.NumberPicker
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.VolumeOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.submarine.R
import app.submarine.core.ConversationAlert
import kotlinx.coroutines.delay

@Composable internal fun ConversationAlertIcon(policy:ConversationAlert?, modifier:Modifier=Modifier,badge:Boolean=false) {
    if(policy==null) return
    val timed by produceState(policy.mutedUntil>System.currentTimeMillis(),policy.mutedUntil) {
        val remaining=policy.mutedUntil-System.currentTimeMillis()
        value=remaining>0
        if(remaining>0) delay(remaining)
        value=false
    }
    val muted=policy.disabled || timed
    if(muted || policy.silent) {
        val icon=if(muted) Icons.Outlined.NotificationsOff else Icons.Outlined.VolumeOff
        val label=stringResource(if(muted) R.string.conversation_mute else R.string.conversation_silent)
        if(badge) {
            Surface(modifier.size(14.dp),shape=androidx.compose.foundation.shape.CircleShape,
                color=MaterialTheme.colorScheme.surfaceContainerHighest,
                border=androidx.compose.foundation.BorderStroke(1.dp,MaterialTheme.colorScheme.surface)) {
                Box(contentAlignment=Alignment.Center) { Icon(icon,label,Modifier.size(9.dp)) }
            }
        } else Icon(icon,label,modifier.size(17.dp),tint=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable internal fun ConversationAlertDialog(
    policy:ConversationAlert,close:()->Unit,change:((ConversationAlert)->ConversationAlert)->Unit
) {
    var timer by remember { mutableStateOf(false) }
    var minutes by remember { mutableIntStateOf(15) }
    val remaining by produceState(0L,policy.mutedUntil) {
        while(true) {
            value=(policy.mutedUntil-System.currentTimeMillis()).coerceAtLeast(0)
            if(value==0L) break
            delay(minOf(1_000L,value))
        }
    }
    FrostedAlertDialog(
        onDismissRequest=close,
        title={ Text(stringResource(R.string.conversation_notifications)) },
        text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Toggle(stringResource(R.string.conversation_silent),policy.silent) { enabled -> change { it.copy(silent=enabled) } }
                Toggle(stringResource(R.string.conversation_mute),policy.disabled) { enabled -> change { it.copy(disabled=enabled) } }
                if(!policy.disabled) {
                    if(remaining>0) {
                        FilledTonalButton(onClick={ change { it.copy(mutedUntil=0) } },colors=popupButtonColors()) {
                            Text(stringResource(R.string.conversation_resume_notifications,(remaining+59_999)/60_000))
                        }
                    } else FilledTonalButton(onClick={ timer=!timer },colors=popupButtonColors()) { Text(stringResource(R.string.conversation_mute_for)) }
                }
                androidx.compose.animation.AnimatedVisibility(timer && !policy.disabled) {
                    Column(horizontalAlignment=Alignment.CenterHorizontally,modifier=Modifier.fillMaxWidth()) {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            AndroidView(factory={ context ->
                                NumberPicker(context).apply {
                                    minValue=1; maxValue=60; value=minutes; wrapSelectorWheel=true
                                    descendantFocusability=NumberPicker.FOCUS_BLOCK_DESCENDANTS
                                    setOnValueChangedListener { _,_,value -> minutes=value }
                                }
                            },modifier=Modifier.height(132.dp).width(76.dp))
                            Text(stringResource(R.string.conversation_mute_minutes))
                        }
                        Button(onClick={
                            change { it.copy(mutedUntil=System.currentTimeMillis()+minutes*60_000L) }
                            timer=false
                        }) { Text(stringResource(R.string.conversation_mute_for)) }
                    }
                }
            }
        },
        confirmButton={ Button(onClick=close,shape=RoundedCornerShape(18.dp)) { Text(stringResource(android.R.string.ok)) } }
    )
}
