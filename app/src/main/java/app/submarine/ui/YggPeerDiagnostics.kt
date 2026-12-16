package app.submarine.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings
import app.submarine.data.Repository
import app.submarine.net.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

@Composable internal fun YggPeerDiagnostics(repo:Repository,settings:YggPeerSettings) {
    val scope=rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var input by rememberSaveable { mutableStateOf(settings.custom.orEmpty()) }
    var running by remember { mutableStateOf(false) }
    val results=remember { mutableStateMapOf<String,Long?>() }
    val bottom=remember { BringIntoViewRequester() }
    val colors=MaterialTheme.colorScheme
    val peers=settings.ordered()
    val custom=normalizeYggPeer(input)?.takeUnless { it in EmbeddedYggdrasil.bootstrap.lines() }
    LaunchedEffect(expanded) {
        if(expanded) {
            kotlinx.coroutines.delay(330)
            bottom.bringIntoView()
        }
    }
    Surface(Modifier.fillMaxWidth(),color=colors.surfaceContainerHigh,shape=RoundedCornerShape(24.dp)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            FilledTonalButton({ expanded=!expanded },Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.NetworkCheck,null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(Strings.ygg_diagnostics_title))
            }
            AnimatedVisibility(expanded) {
                Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    SettingsHint(stringResource(Strings.ygg_diagnostics_hint))
                    if(!EmbeddedYggdrasil.available) SettingsHint(stringResource(Strings.ygg_diagnostics_unavailable))
                    peers.forEach { peer ->
                        val elapsed=results[peer]
                        val color=when {
                            elapsed!=null -> Color(0xff35b87c)
                            peer in results -> Color(0xffe25260)
                            else -> colors.outline
                        }
                        Row(Modifier.fillMaxWidth().background(colors.surfaceContainerHighest,RoundedCornerShape(16.dp)).padding(12.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.size(9.dp).background(color,CircleShape))
                            Text(peer.substringBefore('?'),Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                            Text(when {
                                elapsed!=null -> stringResource(Strings.ygg_diagnostics_millis,elapsed)
                                peer in results -> stringResource(Strings.ygg_diagnostics_no_reply)
                                else -> "—"
                            },style=MaterialTheme.typography.labelMedium)
                        }
                    }
                    FilledTonalButton(onClick={
                        running=true
                        results.clear()
                        scope.launch {
                            try {
                                val measured=coroutineScope {
                                    peers.map { peer -> async(Dispatchers.IO) { peer to yggPeerHandshakeMillis(peer) } }.awaitAll()
                                }.toMap()
                                results.putAll(measured)
                                measured.filterKeys { it in EmbeddedYggdrasil.bootstrap.lines() }.entries
                                    .mapNotNull { (peer,ms) -> ms?.let { peer to it } }.minByOrNull { it.second }?.first?.let { fastest ->
                                        repo.updateYggPeers { it.copy(lastPublic=fastest) }
                                    }
                            } finally { running=false }
                        }
                    },enabled=!running && EmbeddedYggdrasil.available,modifier=Modifier.fillMaxWidth()) {
                        if(running) CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                        else Icon(Icons.Outlined.Refresh,null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(if(running) Strings.ygg_diagnostics_checking else Strings.ygg_diagnostics_check))
                    }
                    OutlinedTextField(input,{ input=it.take(384) },Modifier.fillMaxWidth(),singleLine=true,
                        label={ Text(stringResource(Strings.ygg_diagnostics_custom)) },
                        placeholder={ Text("tls://example.org:443") },
                        shape=RoundedCornerShape(16.dp),isError=input.isNotBlank() && custom==null)
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick={
                            input=custom.orEmpty()
                            scope.launch { repo.updateYggPeers { it.copy(custom=custom) } }
                        },enabled=custom!=null && custom!=settings.custom && !running) { Text(stringResource(Strings.ui_save)) }
                        if(settings.custom!=null) TextButton(onClick={
                            results.remove(settings.custom)
                            input=""
                            scope.launch { repo.updateYggPeers { it.copy(custom=null,customFirst=false) } }
                        },enabled=!running) { Text(stringResource(Strings.ygg_diagnostics_remove)) }
                    }
                    if(settings.custom!=null) Toggle(stringResource(Strings.ygg_diagnostics_custom_first),settings.customFirst) { first ->
                        scope.launch { repo.updateYggPeers { it.copy(customFirst=first) } }
                    }
                    Spacer(Modifier.height(1.dp).bringIntoViewRequester(bottom))
                }
            }
        }
    }
}
