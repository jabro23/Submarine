package app.submarine.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.BackgroundConnection
import app.submarine.R
import app.submarine.net.LinkState
import kotlinx.coroutines.delay

private enum class TransportNotice(val text:Int) {
    Checking(R.string.direct_checking), Connecting(R.string.direct_connecting), YggConnecting(R.string.direct_ygg_connecting),
    Established(R.string.direct_established), WebRtc(R.string.direct_webrtc_established),
    Direct(R.string.direct_transfer), Relay(R.string.contact_connection_turn),
    Yggdrasil(R.string.direct_ygg_established), Disk(R.string.through_yandex_disk);

    val inProgress get()=this==Checking || this==Connecting || this==YggConnecting
    val showYggIcon get()=this==Yggdrasil || this==YggConnecting
}

@Composable internal fun ConversationTransportNotice(link:LinkState?,diskAvailable:Boolean,hidden:Boolean,checking:Boolean=false) {
    val restricted by BackgroundConnection.directRestricted.collectAsStateWithLifecycle(initialValue=true)
    TransportNoticeContent(link.takeUnless { restricted },diskAvailable,hidden,checking && !restricted)
}

@Composable private fun TransportNoticeContent(link:LinkState?,diskAvailable:Boolean,hidden:Boolean,checking:Boolean) {
    val route=when {
        link?.connecting==true && link.viaYggdrasil -> TransportNotice.YggConnecting
        link?.connecting==true -> TransportNotice.Connecting
        link?.connected==true && link.viaYggdrasil -> TransportNotice.Yggdrasil
        link?.connected==true && link.internetDetails?.relayed==true -> TransportNotice.Relay
        link?.connected==true && link.internetDetails!=null -> TransportNotice.WebRtc
        link?.connected==true -> TransportNotice.Direct
        checking -> TransportNotice.Checking
        diskAvailable -> TransportNotice.Disk
        else -> null
    }
    var lastRoute by remember { mutableStateOf<TransportNotice?>(null) }
    var label by remember { mutableStateOf<TransportNotice?>(null) }
    var visible by remember { mutableStateOf(false) }
    LaunchedEffect(route) {
        val previous=lastRoute
        lastRoute=route
        if(route==null) {
            visible=false
            return@LaunchedEffect
        }
        if(route==TransportNotice.Disk && previous==null) delay(350)
        label=if(route==TransportNotice.Direct && previous?.inProgress==true) TransportNotice.Established else route
        visible=true
        if(!route.inProgress) {
            delay(3_200)
            visible=false
        }
    }
    AnimatedVisibility(visible && !hidden,
        enter=expandVertically(tween(190),expandFrom=Alignment.Top)+fadeIn(tween(150)),
        exit=shrinkVertically(tween(190),shrinkTowards=Alignment.Top)+fadeOut(tween(150))) {
        val shape=RoundedCornerShape(24.dp)
        val tint=frostedTint(MaterialTheme.colorScheme.floatingSurface)
        Surface(Modifier.padding(bottom=5.dp).popupBackdrop(shape),shape=shape,
            color=tint.copy(alpha=tint.alpha.coerceAtLeast(.78f))) {
            Crossfade(label,label="Conversation route") { notice ->
                if(notice!=null) Row(Modifier.padding(horizontal=12.dp,vertical=5.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(notice.inProgress) CircularProgressIndicator(Modifier.size(12.dp),strokeWidth=1.5.dp)
                    if(notice.showYggIcon) YggdrasilRouteIcon(12.dp)
                    Text(stringResource(notice.text),style=MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}
