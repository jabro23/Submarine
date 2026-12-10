package app.submarine.ui

import android.os.SystemClock
import android.view.Gravity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import app.submarine.R
import kotlinx.coroutines.delay

internal const val DESTRUCTIVE_CONFIRMATION_SECONDS=5

@Composable internal fun MediaDialog(close:()->Unit,topAligned:Boolean=false,content:@Composable (()->Unit)->Unit) {
    MediaDialogWithAction(close,topAligned) { _,dismiss -> content { dismiss(null) } }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun ActionConfirmationDialog(
    title:String,confirmLabel:String,enabled:Boolean,close:()->Unit,confirm:()->Unit,destructive:Boolean=false,
    delaySeconds:Int=0,backdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    countdownLabel:Int=R.string.delete_confirmation_countdown,body:@Composable (Boolean)->Unit={}
) {
    val deadline=remember(delaySeconds) { SystemClock.elapsedRealtime()+delaySeconds*1000L }
    val remaining by produceState(delaySeconds,deadline) {
        while(value>0) {
            val millis=(deadline-SystemClock.elapsedRealtime()).coerceAtLeast(0)
            value=((millis+999)/1000).toInt()
            if(millis>0) delay(minOf(millis,250))
        }
    }
    MediaDialogWithAction(close,blurBehind=false) { interactive,dismiss ->
        val shape=RoundedCornerShape(26.dp)
        val colors=MaterialTheme.colorScheme
        Surface(Modifier.padding(24.dp).widthIn(max=420.dp).popupBackdrop(shape,backdrop,minimumBlur=10.dp),
            shape=shape,color=frostedTint(colors.surfaceContainerHigh,.9f)) {
            Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                Text(title,style=MaterialTheme.typography.titleLarge)
                body(interactive)
                FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End),
                    verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick={dismiss(null)}) { Text(stringResource(R.string.ui_cancellation)) }
                    Button(enabled=enabled && remaining==0,onClick={
                        if(interactive && SystemClock.elapsedRealtime()>=deadline) dismiss(confirm)
                    },colors=if(destructive) ButtonDefaults.buttonColors(containerColor=colors.error,
                        contentColor=colors.onError,disabledContainerColor=colors.errorContainer,
                        disabledContentColor=colors.onErrorContainer) else ButtonDefaults.buttonColors()) {
                        Text(if(remaining>0) stringResource(countdownLabel,remaining) else confirmLabel)
                    }
                }
            }
        }
    }
}

@Composable internal fun MediaDialogWithAction(close:()->Unit,topAligned:Boolean=false,allowDismiss:Boolean=true,
    animateBackground:Boolean=true,
    blurBehind:Boolean=true,
    dimBehind:Boolean=true,
    content:@Composable (Boolean,((()->Unit)?)->Unit)->Unit) {
    val progress=remember { Animatable(0f) }
    val finish by rememberUpdatedState(close)
    var leaving by remember { mutableStateOf(false) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun dismiss(action:(() -> Unit)?=null) {
        if(leaving) return
        pendingAction=action
        leaving=true
    }
    LaunchedEffect(leaving) {
        val duration=if(!leaving) 210 else if(animateBackground) 240 else 150
        progress.animateTo(if(leaving) 0f else 1f,tween(duration))
        if(leaving) {
            finish()
            pendingAction?.invoke()
        }
    }
    Dialog(onDismissRequest={if(allowDismiss) dismiss()},properties=DialogProperties(usePlatformDefaultWidth=false,
        decorFitsSystemWindows=false,dismissOnBackPress=allowDismiss,dismissOnClickOutside=allowDismiss)) {
        val window=(LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window,topAligned,dimBehind) {
            if(topAligned) window?.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            if(animateBackground) window?.setWindowAnimations(0)
            if(!dimBehind) window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            onDispose {}
        }
        DialogWindowFrost(window,animateDimWithoutBlur=animateBackground && dimBehind,useWindowBlur=blurBehind) { progress.value }
        Box((if(topAligned) Modifier.statusBarsPadding() else Modifier).graphicsLayer {
            alpha=progress.value
            scaleX=if(topAligned) 1f else .96f+.04f*alpha
            scaleY=scaleX
            if(topAligned) transformOrigin=TransformOrigin(.5f,0f)
        }) { content(!leaving,::dismiss) }
    }
}
