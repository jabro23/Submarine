package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.submarine.SubmarineApp
import app.submarine.net.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@Composable internal fun RtcServerSettings() {
    val context=LocalContext.current
    val store=remember { RtcServers(context) }
    val vk by (context.applicationContext as SubmarineApp).vkTurn.state.collectAsState()
    val signedIn by VkWebSession.signedIn.collectAsState()
    val ready=vk.ready && vk.enabled && vk.prepared && signedIn
    var relay by remember { mutableStateOf(store.preferVk) }
    LaunchedEffect(vk.ready,ready) {
        if(vk.ready && (!vk.enabled || !vk.prepared) && relay) { relay=false; store.preferVk=false }
    }
    var custom by remember { mutableStateOf(store.custom) }
    var first by remember { mutableStateOf(store.customFirst) }
    var input by remember { mutableStateOf(custom.orEmpty()) }
    val expanded=remember { MutableTransitionState(false) }
    val diagnosticAction=remember { BringIntoViewRequester() }
    LaunchedEffect(expanded.targetState) {
        if(expanded.targetState) {
            snapshotFlow { expanded.isIdle && expanded.currentState }.first { it }
            diagnosticAction.bringIntoView()
        }
    }
    var running by remember { mutableStateOf(false) }
    var lastPublic by remember { mutableStateOf(store.lastPublic) }
    val results=remember { mutableStateMapOf<String,Long?>() }
    val scope=rememberCoroutineScope()
    val colors=MaterialTheme.colorScheme
    Surface(Modifier.fillMaxWidth(),color=colors.surfaceContainerHigh,shape=RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("Входящие звонки",style=MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilterChip(!relay || !ready,{ relay=false; store.preferVk=false },{ Text("Напрямую") })
                FilterChip(relay && ready,{ relay=true; store.preferVk=true },{ Text("VK TURN") },enabled=ready)
            }
            if(!ready) Text("Для приоритета VK TURN включите его и выполните вход в VK.",style=MaterialTheme.typography.bodySmall)
            FilledTonalButton({ expanded.targetState=!expanded.targetState },Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.NetworkCheck,null)
                Spacer(Modifier.width(8.dp))
                Text("Диагностика WebRTC")
            }
            AnimatedVisibility(visibleState=expanded) {
                Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Text("Серверы STUN",style=MaterialTheme.typography.titleSmall)
                    Text("Проверяется отклик STUN по UDP. Время соединения с собеседником может отличаться.",style=MaterialTheme.typography.bodySmall)
                    val urls=remember(custom,first,lastPublic,running) { store.ordered() }
                    if(lastPublic!=null) Text("Предпочтительный STUN · ${lastPublic?.removePrefix("stun:")}",style=MaterialTheme.typography.labelMedium,color=colors.primary)
                    urls.forEach { url ->
                        val ms=results[url]
                        Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHighest,RoundedCornerShape(16.dp)).padding(12.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.size(9.dp).background(when {
                                url !in results -> colors.outline
                                ms!=null -> Color(0xff35b87c)
                                else -> Color(0xffe25260)
                            },CircleShape))
                            Text(url.removePrefix("stun:"),Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                            Text(ms?.let { "$it мс" } ?: if(url in results) "Нет ответа" else "—",style=MaterialTheme.typography.labelMedium)
                        }
                    }
                    FilledTonalButton(onClick={
                        running=true
                        results.clear()
                        scope.launch {
                            try {
                                coroutineScope {
                                    urls.forEach { url -> launch { results[url]=withContext(Dispatchers.IO) { stunLatency(url) } } }
                                }
                                // One parallel check is a single sample. Prefer its quickest successful reply.
                                store.record(results)
                                lastPublic=store.lastPublic
                            } finally { running=false }
                        }
                    },enabled=!running,modifier=Modifier.fillMaxWidth().bringIntoViewRequester(diagnosticAction)) {
                        if(running) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                        else Icon(Icons.Outlined.Refresh,null)
                        Spacer(Modifier.width(8.dp))
                        Text(if(running) "Проверяем…" else "Проверить отклик")
                    }
                    val valid=normalizeStun(input)?.takeUnless { it in publicStun }
                    OutlinedTextField(input,{ input=it.take(270) },Modifier.fillMaxWidth(),singleLine=true,
                        label={ Text("Свой STUN-сервер") },placeholder={ Text("stun.example.org:3478") },
                        shape=RoundedCornerShape(16.dp),isError=input.isNotBlank() && valid==null)
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton({ store.custom=valid; custom=valid; input=valid.orEmpty() },enabled=valid!=null && valid!=custom && !running) { Text("Сохранить") }
                        if(custom!=null) TextButton({ store.custom=null; custom=null; input=""; store.customFirst=false; first=false },enabled=!running) { Text("Удалить") }
                    }
                    if(custom!=null) {
                        Toggle("Свой сервер первым",first) { store.customFirst=it; first=it }
                        Text(if(first) "Сначала свой, затем общедоступные" else "Сначала общедоступные, затем свой",style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}
