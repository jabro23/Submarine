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

@Composable internal fun MediaDialog(close:()->Unit,topAligned:Boolean=false,content:@Composable (()->Unit)->Unit) {
    MediaDialogWithAction(close,topAligned) { _,dismiss -> content { dismiss(null) } }
}

@Composable internal fun MediaDialogWithAction(close:()->Unit,topAligned:Boolean=false,content:@Composable (Boolean,((()->Unit)?)->Unit)->Unit) {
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
        progress.animateTo(if(leaving) 0f else 1f,tween(if(leaving) 150 else 210))
        if(leaving) {
            finish()
            pendingAction?.invoke()
        }
    }
    Dialog(onDismissRequest={dismiss()},properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)) {
        val window=(LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(window,topAligned) {
            if(topAligned) window?.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            onDispose {}
        }
        DialogWindowFrost(window) { progress.value }
        Box((if(topAligned) Modifier.statusBarsPadding() else Modifier).graphicsLayer {
            alpha=progress.value
            scaleX=if(topAligned) 1f else .96f+.04f*alpha
            scaleY=scaleX
            if(topAligned) transformOrigin=TransformOrigin(.5f,0f)
        }) { content(!leaving,::dismiss) }
    }
}
