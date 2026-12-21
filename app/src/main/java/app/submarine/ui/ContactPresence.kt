package app.submarine.ui

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.constrainHeight
import app.submarine.R
import app.submarine.net.LinkState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlinx.coroutines.delay

@Composable internal fun contactPresenceLabel(pulse:Long?):String {
    if(pulse==null || pulse<=0L) return ""
    val locale=LocalConfiguration.current.locales[0]
    val now by produceState(System.currentTimeMillis(),pulse) {
        while(true) {
            value=System.currentTimeMillis()
            delay(60_000L-value%60_000L)
        }
    }
    if(now-pulse in 0L..180_000L) return stringResource(R.string.contact_presence_online)
    if(pulse>now) return ""
    val rounded=pulse-pulse%300_000L
    val zone=ZoneId.systemDefault()
    val day=Instant.ofEpochMilli(pulse).atZone(zone).toLocalDate()
    val today=Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val time=android.text.format.DateFormat.getTimeFormat(LocalContext.current).format(Date(rounded))
    return when(day) {
        today -> stringResource(R.string.contact_presence_today,time)
        today.minusDays(1) -> stringResource(R.string.contact_presence_yesterday,time)
        else -> {
            val date=DateTimeFormatter.ofPattern(if(day.year==today.year) "d MMMM" else "d MMMM yyyy",
                locale).format(day)
            stringResource(R.string.contact_presence_date,date,time)
        }
    }
}

@Composable internal fun ConnectionInformation(link:LinkState,expanded:Boolean,onToggle:()->Unit,refresh:()->Unit) {
    var displayed by remember { mutableStateOf(link) }
    if(expanded) SideEffect { displayed=link }
    val currentRefresh by rememberUpdatedState(refresh)
    LaunchedEffect(expanded) {
        if(expanded) delay(260) // Start statistics collection after the opening transition.
        while(expanded) {
            currentRefresh()
            delay(3_000)
        }
    }
    val reveal=animateFloatAsState(if(expanded) 1f else 0f,tween(230),label="connection details")
    Column(Modifier.fillMaxWidth()) {
        FilledTonalButton(onClick=onToggle,modifier=Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.contact_connection_details))
        }
        // Measure the text before the first tap. Only placement and clipping
        // follow the transition, without rebuilding the profile each frame.
        Column(Modifier.fillMaxWidth().clipToBounds().layout { measurable,constraints ->
            val child=measurable.measure(constraints.copy(minHeight=0))
            val fraction=reveal.value
            layout(child.width,constraints.constrainHeight((child.height*fraction).roundToInt())) {
                if(fraction>0f) child.placeWithLayer(0,0) { alpha=fraction }
            }
        }.padding(top=14.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
            val current=if(expanded) link else displayed
            val details=current.internetDetails
            Text(stringResource(when {
                current.viaYggdrasil -> R.string.through_yggdrasil
                details?.relayed==true -> R.string.contact_connection_turn
                else -> R.string.direct_transfer
            }),
                style=MaterialTheme.typography.titleSmall)
            Text(current.detail,style=MaterialTheme.typography.bodyMedium)
            details?.protocol?.let { Text(stringResource(R.string.contact_connection_protocol,it.uppercase()),
                style=MaterialTheme.typography.bodySmall) }
            details?.rttMs?.let { Text(stringResource(R.string.contact_connection_rtt,it),style=MaterialTheme.typography.bodySmall) }
            if(current.connectedSince>0) {
                val elapsed by produceState((SystemClock.elapsedRealtime()-current.connectedSince).coerceAtLeast(0L)/1000L,current.connectedSince,expanded) {
                    while(expanded) {
                        value=(SystemClock.elapsedRealtime()-current.connectedSince).coerceAtLeast(0L)/1000L
                        delay(1_000L)
                    }
                }
                val duration=remember(elapsed) { app.submarine.core.callDuration(elapsed) }
                Text(stringResource(R.string.contact_connection_duration,duration),style=MaterialTheme.typography.bodySmall)
            }
        }
    }
}
