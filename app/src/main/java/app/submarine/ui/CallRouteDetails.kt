package app.submarine.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R
import app.submarine.net.CallIceRoute
import app.submarine.net.IceEndpoint

@Composable internal fun CallRouteDetails(route:CallIceRoute) {
    val endpoints=listOf(route.local,route.remote)
    val transport=when {
        endpoints.any { it.type=="relay" } -> "TURN"
        endpoints.any { it.type=="srflx" } -> stringResource(R.string.call_direct_stun)
        else -> stringResource(R.string.direct_transfer)
    }
    Surface(shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.widthIn(max=300.dp).padding(horizontal=12.dp,vertical=8.dp),
            verticalArrangement=Arrangement.spacedBy(2.dp)) {
            Text(listOfNotNull(transport,route.local.protocol?.uppercase()).joinToString(" · "),style=MaterialTheme.typography.labelLarge)
            Text(stringResource(R.string.call_local_endpoint,endpointLabel(route.local)),style=MaterialTheme.typography.labelSmall)
            Text(stringResource(R.string.call_remote_endpoint,endpointLabel(route.remote)),style=MaterialTheme.typography.labelSmall)
        }
    }
}

private fun endpointLabel(endpoint:IceEndpoint):String {
    val address=endpoint.address?.takeIf(String::isNotBlank) ?: return "—"
    val port=endpoint.port ?: return address
    return if(':' in address) "[$address]:$port" else "$address:$port"
}
