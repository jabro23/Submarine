package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.core.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.*
import androidx.compose.ui.draw.drawWithContent
import app.submarine.core.WordmarkMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.net.*

@Composable fun rememberServiceAccess(): NetworkStatus {
    val context = LocalContext.current.applicationContext
    val monitor = remember(context) { ServiceReachability(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var access by remember { mutableStateOf(NetworkStatus()) }
    LaunchedEffect(monitor,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            monitor.states.collect { access = it }
        }
    }
    return access
}

@Composable fun ConnectionWordmark(access: ServiceAccess,mode:WordmarkMode=WordmarkMode.PLAIN,seconds:Int=8,showDot:Boolean=true) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val alpha = remember { Animatable(1f) }
    LaunchedEffect(access,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if(access == ServiceAccess.DISK_ONLY) alpha.animateTo(0.15f,
                infiniteRepeatable(tween(1100),RepeatMode.Reverse))
            else alpha.animateTo(1f,tween(300))
        }
    }
    val color by animateColorAsState(when(access) {
        ServiceAccess.CHECKING -> MaterialTheme.colorScheme.onSurfaceVariant
        ServiceAccess.GOOGLE -> Color(0xFF56C98B)
        ServiceAccess.DISK_ONLY -> Color(0xFFFFB347)
        ServiceAccess.UNREACHABLE -> Color(0xFFEF6B73)
    },tween(350),label = "connectionColor")
    val description = when(access) {
        ServiceAccess.CHECKING -> stringResource(LocalizedStrings.extra_check_google_and_yandex_disk_api)
        ServiceAccess.GOOGLE -> stringResource(LocalizedStrings.extra_google_is_available)
        ServiceAccess.DISK_ONLY -> stringResource(LocalizedStrings.extra_yandex_drive_api_responds_google_access)
        ServiceAccess.UNREACHABLE -> stringResource(LocalizedStrings.extra_google_and_yandex_disk_api_are)
    }
    Row(Modifier.semantics(mergeDescendants = true) { contentDescription = if(showDot) "Submarine. $description" else "Submarine" }) {
        val ink=if(mode==WordmarkMode.PLAIN) Modifier else {
            val phase=rememberInfiniteTransition(label="Wordmark").animateFloat(0f,360f,
                infiniteRepeatable(tween(seconds.coerceIn(2,20)*1000,easing=LinearEasing)),label="Hue")
            val dark=MaterialTheme.colorScheme.surface.luminance()<.4f
            Modifier.graphicsLayer { compositingStrategy=CompositingStrategy.Offscreen }.drawWithContent {
                drawContent()
                fun tint(offset:Float)=Color.hsl((phase.value+offset)%360f,.68f,if(dark) .73f else .34f)
                if(mode==WordmarkMode.SOLID) drawRect(tint(0f),blendMode=BlendMode.SrcIn)
                else drawRect(Brush.horizontalGradient(listOf(tint(0f),tint(55f),tint(110f))),blendMode=BlendMode.SrcIn)
            }
        }
        Text("submarine",ink,fontSize = 34.sp,fontWeight = FontWeight.SemiBold,letterSpacing = (-1).sp)
        if(showDot) Text(".",fontSize = 34.sp,fontWeight = FontWeight.SemiBold,letterSpacing = (-1).sp,color = color.copy(alpha = alpha.value))
    }
}
