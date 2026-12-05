package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import android.view.WindowManager

@Composable
internal fun VkPageDialog(compact:Boolean, close:()->Unit, actionLabel:String?, action:()->Unit,
    content:@Composable ColumnScope.()->Unit) {
    var closing by remember { mutableStateOf(false) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { visible=true }
    val opacity by animateFloatAsState(if(visible && !closing) 1f else 0f,tween(180),label="vkPageVisibility",
        finishedListener={ if(closing && it==0f) close() })
    Dialog(onDismissRequest={closing=true},properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=true)) {
        val dialogWindow=(LocalView.current.parent as? DialogWindowProvider)?.window
        SideEffect { dialogWindow?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING) }
        BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding(),contentAlignment=Alignment.Center) {
            val width by animateDpAsState(if(compact) minOf(420.dp,(maxWidth-24.dp).coerceAtLeast(1.dp)) else maxWidth,tween(240),label="vkPageWidth")
            val height by animateDpAsState(if(compact) minOf(440.dp,maxHeight) else maxHeight,tween(240),label="vkPageHeight")
            val radius by animateDpAsState(if(compact) 24.dp else 0.dp,tween(240),label="vkPageCorners")
            Surface(Modifier.size(width,height).graphicsLayer { alpha=opacity;scaleX=.98f+.02f*opacity;scaleY=scaleX },shape=RoundedCornerShape(radius)) {
                Column {
                    Row(Modifier.fillMaxWidth().padding(8.dp).height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick={closing=true},modifier=Modifier.weight(1f).fillMaxHeight(),contentPadding=PaddingValues(6.dp)) {
                            Text(stringResource(LocalizedStrings.ui_close),textAlign=TextAlign.Center)
                        }
                        if (actionLabel != null) FilledTonalButton(onClick=action,modifier=Modifier.weight(1f).fillMaxHeight(),contentPadding=PaddingValues(6.dp)) {
                            Text(actionLabel,textAlign=TextAlign.Center)
                        }
                    }
                    Surface(modifier=Modifier.fillMaxSize().padding(horizontal=if(compact) 8.dp else 0.dp,vertical=if(compact) 6.dp else 0.dp),
                        shape=RoundedCornerShape(if(compact) 18.dp else 0.dp)) {
                        Column(content=content)
                    }
                }
            }
        }
    }
}
