package app.submarine.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.platform.LocalView
import android.view.Gravity

internal const val DESTRUCTIVE_CONFIRMATION_SECONDS=5

@Composable internal fun MediaDialog(close:()->Unit,topAligned:Boolean=false,content:@Composable (()->Unit)->Unit) {
    MediaDialogWithAction(close,topAligned) { _,dismiss -> content { dismiss(null) } }
}

@Composable internal fun MediaDialogWithAction(close:()->Unit,topAligned:Boolean=false,allowDismiss:Boolean=true,
    animateBackground:Boolean=true,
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
        DisposableEffect(window,topAligned) {
            if(topAligned) window?.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            if(animateBackground) window?.setWindowAnimations(0)
            onDispose {}
        }
        DialogWindowFrost(window,animateDimWithoutBlur=animateBackground) { progress.value }
        Box((if(topAligned) Modifier.statusBarsPadding() else Modifier).graphicsLayer {
            alpha=progress.value
            scaleX=if(topAligned) 1f else .96f+.04f*alpha
            scaleY=scaleX
            if(topAligned) transformOrigin=TransformOrigin(.5f,0f)
        }) { content(!leaving,::dismiss) }
    }
}
