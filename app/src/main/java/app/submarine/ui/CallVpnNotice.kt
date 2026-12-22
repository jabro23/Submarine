package app.submarine.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.VpnKey
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.submarine.R.string as Strings
import kotlinx.coroutines.*

// The lifetime of this set matches the running app. Chat/group screens can
// leave composition and return without replaying an already displayed warning.
internal class VpnNoticeHistory {
    private val shown=mutableSetOf<String>()
    @Synchronized fun wasShown(id:String)=id in shown
    @Synchronized fun markShown(id:String)=shown.add(id)
}
private val conversationVpnNotices=VpnNoticeHistory()

private fun Context.vpnPrefs()=getSharedPreferences("connection-notices",Context.MODE_PRIVATE)

@Composable internal fun VpnNoticeSetting() {
    val prefs=LocalContext.current.vpnPrefs()
    var enabled by remember { mutableStateOf(prefs.getBoolean("warn-vpn",true)) }
    Toggle("Предупреждать об активном VPN",enabled) {
        enabled=it
        prefs.edit().putBoolean("warn-vpn",it).apply()
    }
}

@Composable
internal fun CallVpnNoticePane(callId:String,enabled:Boolean,modifier:Modifier=Modifier,
    content:@Composable (Modifier)->Unit) {
    VpnNoticePane(callId,enabled,modifier,call=true) { content(Modifier) }
}

@Composable internal fun VpnNoticePane(id:String,enabled:Boolean,modifier:Modifier=Modifier,call:Boolean=false,
    content:@Composable BoxScope.()->Unit) {
    val backdrop=rememberScrolledBackdrop(enabled=true)
    var capturing by remember(id) { mutableStateOf(false) }
    Box(modifier) {
        Box(Modifier.fillMaxSize().captureScrolledBackdrop(backdrop.takeIf { capturing }),content=content)
        VpnNotice(id,enabled,backdrop,call=call,onCapture={capturing=it})
    }
}

@Composable internal fun VpnNotice(id:String,enabled:Boolean,backdrop:ScrolledBackdrop?,call:Boolean=false,
    onCapture:(Boolean)->Unit={},vpnActive:(ConnectivityManager)->Boolean={ it.hasVisibleVpn() }) {
    val context=LocalContext.current
    var deadline by rememberSaveable(id) { mutableLongStateOf(0L) }
    var remaining by remember(id) { mutableIntStateOf(0) }
    LaunchedEffect(id,enabled) {
        remaining=0
        if(!enabled || deadline<0 || !context.vpnPrefs().getBoolean("warn-vpn",true)) return@LaunchedEffect
        if(!call && conversationVpnNotices.wasShown(id)) return@LaunchedEffect
        val manager=context.getSystemService(ConnectivityManager::class.java) ?: return@LaunchedEffect
        while(deadline>=0 && withContext(Dispatchers.IO) { vpnActive(manager) }) {
            val now=SystemClock.elapsedRealtime()
            if(deadline==0L) {
                if(!call && !conversationVpnNotices.markShown(id)) return@LaunchedEffect
                deadline=now+5_000L
            }
            val left=deadline-now
            if(left<=0) break
            remaining=((left+999)/1000).toInt()
            delay(left.coerceAtMost(1000L))
        }
        remaining=0
        if(deadline>0) deadline=-1L
    }
    val visible=enabled && remaining>0 && deadline>0
    val currentCapture by rememberUpdatedState(onCapture)
    LaunchedEffect(visible) {
        if(visible) currentCapture(true)
        else { delay(240); currentCapture(false) }
    }
    AnimatedVisibility(visible,
        Modifier.zIndex(20f).fillMaxWidth().padding(horizontal=12.dp,vertical=6.dp),
        enter=fadeIn(tween(190))+slideInVertically(tween(240)) { -it/2 },
        exit=fadeOut(tween(200))+slideOutVertically(tween(220)) { -it/3 }) {
        Box(contentAlignment=Alignment.TopCenter) {
            val shape=RoundedCornerShape(22.dp)
            val colors=MaterialTheme.colorScheme
            CompositionLocalProvider(LocalCardBackdrop provides null) {
                Surface(Modifier.widthIn(max=440.dp).fillMaxWidth().cardBackdrop(shape,scroll=backdrop),
                    shape=shape,color=if(backdrop!=null) frostedTint(colors.surfaceContainerHigh,.88f).copy(alpha=.88f) else colors.surfaceContainerHigh,
                    contentColor=colors.onSurface,shadowElevation=4.dp) {
                    Row(Modifier.padding(horizontal=12.dp,vertical=8.dp),verticalAlignment=Alignment.CenterVertically,
                        horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Outlined.VpnKey,null,Modifier.size(22.dp),tint=colors.primary)
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(Strings.call_vpn_title),style=MaterialTheme.typography.titleSmall)
                            Text(if(call) stringResource(Strings.call_vpn_message) else "Доставка сообщений может работать нестабильно.",
                                style=MaterialTheme.typography.bodySmall)
                        }
                        Text("${remaining.coerceAtLeast(1)} с",style=MaterialTheme.typography.labelMedium,color=colors.primary)
                        FilledTonalIconButton(onClick={deadline=-1L},modifier=Modifier.size(42.dp),
                            colors=IconButtonDefaults.filledTonalIconButtonColors(
                                containerColor=popupControlFill(colors.surfaceContainerHigh,colors.onSurface),contentColor=colors.onSurface)) {
                            Icon(Icons.Outlined.Close,stringResource(Strings.ui_close),Modifier.size(19.dp))
                        }
                    }
                }
            }
        }
    }
}

@Suppress("DEPRECATION")
private fun ConnectivityManager.hasVisibleVpn(): Boolean = try {
    // Include VPNs visible alongside the app's default network.
    allNetworks.any { getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true }
} catch (_: SecurityException) {
    false
}
