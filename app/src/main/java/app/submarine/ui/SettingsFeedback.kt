package app.submarine.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

internal val LocalSettingsFeedback = staticCompositionLocalOf<(String,Boolean)->Unit> { { _,_ -> } }
private class Notice(val text:String,val success:Boolean)

@Composable internal fun SettingsFeedbackHost(lowerNotice:Boolean=false,content:@Composable ()->Unit) {
    var notice by remember { mutableStateOf<Notice?>(null) }
    var visible by remember { mutableStateOf(false) }
    val show = remember { { text:String,success:Boolean -> notice=Notice(text,success); visible=true } }
    val accessibility=LocalAccessibilityManager.current
    LaunchedEffect(notice) {
        val current=notice ?: return@LaunchedEffect
        val timeout=if(current.success) 4000L else 6500L
        delay(accessibility?.calculateRecommendedTimeoutMillis(timeout,containsIcons=true,containsText=true,containsControls=true) ?: timeout)
        visible=false
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        CompositionLocalProvider(LocalSettingsFeedback provides show) { content() }
        AnimatedVisibility(visible,Modifier.align(Alignment.TopCenter).offset(y=if(lowerNotice) maxHeight*.17f else 0.dp).padding(horizontal=16.dp,vertical=8.dp),
            enter=fadeIn(tween(180))+slideInVertically(tween(220)) { -it/4 },
            exit=fadeOut(tween(180))+slideOutVertically(tween(180)) { -it/4 }) {
            notice?.let { item ->
                Surface(onClick={visible=false},modifier=Modifier.cardBackdrop(18.dp),shape=RoundedCornerShape(18.dp),shadowElevation=6.dp,
                    color=frostedTint(if(item.success) Color(0xff174b37) else MaterialTheme.colorScheme.errorContainer),
                    contentColor=if(item.success) Color.White else MaterialTheme.colorScheme.onErrorContainer) {
                    Row(Modifier.semantics {liveRegion=LiveRegionMode.Polite}.padding(horizontal=16.dp,vertical=12.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Icon(if(item.success) Icons.Outlined.CheckCircle else Icons.Outlined.ErrorOutline,null,
                            tint=if(item.success) Color(0xff80e5a8) else MaterialTheme.colorScheme.error)
                        Text(item.text,style=MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}
