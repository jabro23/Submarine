package app.submarine.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.BackgroundConnection
import app.submarine.FloatingControlVisibility
import app.submarine.R
import app.submarine.SubmarineApp
import kotlinx.coroutines.launch

@Composable internal fun DiskHistoryRestoreSettings() {
    val app=LocalContext.current.applicationContext as SubmarineApp
    val state by app.repository.state.collectAsStateWithLifecycle()
    val progress by app.disk.historyRestoreProgress.collectAsStateWithLifecycle()
    val contacts=state.peers.filter { it.diskUrl.isNotEmpty() }
    if(state.diskPath.isEmpty() || contacts.isEmpty()) return

    var visible by rememberSaveable { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    val pending=state.diskHistoryPending.isNotEmpty()
    Surface(shape=RoundedCornerShape(22.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(9.dp)) {
            Text(stringResource(R.string.restore_disk_history),style=MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.restore_disk_history_summary),color=MaterialTheme.colorScheme.onSurfaceVariant)
            Toggle(stringResource(R.string.restore_disk_text_backup),state.backupTextHistory) { enabled ->
                scope.launch { app.repository.backupTextHistory(enabled) }
            }
            AnimatedVisibility(state.backupTextHistory) {
                Toggle(stringResource(R.string.restore_disk_attachment_backup),state.backupSentAttachments) { enabled ->
                    scope.launch { app.repository.backupSentAttachments(enabled) }
                }
            }
            progress?.takeIf { !it.running && it.imported>0 }?.let {
                Text(stringResource(R.string.restore_disk_done,it.imported),style=MaterialTheme.typography.labelLarge)
            }
            FilledTonalButton(onClick={ visible=true }) {
                Text(stringResource(when {
                    progress?.running==true -> R.string.restore_disk_view_progress
                    pending -> R.string.restore_disk_resume
                    else -> R.string.restore_disk_choose
                }))
            }
        }
    }
    if(visible) DiskHistoryRestoreDialog(initialProgress=pending || progress?.running==true) { visible=false }
}

@Composable internal fun FloatingDiskHistoryRestore(enabled:Boolean,modifier:Modifier=Modifier) {
    val app=LocalContext.current.applicationContext as SubmarineApp
    val state by app.repository.state.collectAsStateWithLifecycle()
    val progress by app.disk.historyRestoreProgress.collectAsStateWithLifecycle()
    val running=progress?.running==true
    var dialog by rememberSaveable { mutableStateOf(false) }
    FloatingControlVisibility(visible=enabled && (running || state.diskHistoryPending.isNotEmpty()),modifier=modifier) {
        FloatingActionButton(onClick={ dialog=true },modifier=Modifier.size(56.dp).floatingExtraGlassShadow(CircleShape)
            .cardBackdrop(CircleShape),
            shape=CircleShape,containerColor=frostedTint(MaterialTheme.colorScheme.secondaryContainer),
            contentColor=MaterialTheme.colorScheme.onSecondaryContainer) {
            val label=stringResource(if(running) R.string.restore_disk_view_progress else R.string.restore_disk_resume)
            if(running) {
                val count=progress?.totalPackets
                androidx.compose.foundation.layout.Box(contentAlignment=Alignment.Center) {
                    if(count!=null && count>0) {
                        val fraction by animateFloatAsState(
                            ((progress?.processedPackets ?: 0).toFloat()/count).coerceIn(0f,1f),
                            label="floatingHistoryProgress"
                        )
                        CircularProgressIndicator(progress={ fraction },modifier=Modifier.size(36.dp),strokeWidth=2.dp)
                    } else CircularProgressIndicator(modifier=Modifier.size(36.dp),strokeWidth=2.dp)
                    Icon(Icons.Outlined.CloudDownload,label,Modifier.size(19.dp))
                }
            } else Icon(Icons.Outlined.CloudDownload,label)
        }
    }
    if(dialog) DiskHistoryRestoreDialog(initialProgress=true) { dialog=false }
}

@Composable private fun DiskHistoryRestoreDialog(initialProgress:Boolean,close:()->Unit) {
    val context=LocalContext.current
    val app=context.applicationContext as SubmarineApp
    val state by app.repository.state.collectAsStateWithLifecycle()
    val progress by app.disk.historyRestoreProgress.collectAsStateWithLifecycle()
    val contacts=state.peers.filter { it.diskUrl.isNotEmpty() }
    val ids=contacts.map { it.id }
    val pending=state.diskHistoryPending.intersect(ids.toSet())
    var selected by rememberSaveable { mutableStateOf(ArrayList(pending.ifEmpty { ids.toSet() })) }
    var showProgress by rememberSaveable { mutableStateOf(initialProgress) }
    fun start(chosen:Set<String>) {
        BackgroundConnection.start(context)
        app.disk.restoreAvailableHistory(chosen)
        showProgress=true
    }
    MediaDialogWithAction(close=close) { active,dismiss ->
        Surface(Modifier.safeDrawingPadding().padding(horizontal=24.dp,vertical=12.dp).widthIn(max=450.dp),
            shape=RoundedCornerShape(28.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
            AnimatedContent(targetState=showProgress,label="diskHistoryRestore") { showingProgress ->
                Column(Modifier.fillMaxWidth().padding(22.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    if(showingProgress) {
                        val report=progress
                        val scroll=rememberScrollState()
                        Column(Modifier.weight(1f,fill=false).fillMaxWidth().verticalEdgeFade(scroll).verticalScroll(scroll),
                            verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(R.string.restore_disk_history),style=MaterialTheme.typography.headlineSmall)
                        when {
                            report==null -> Text(stringResource(R.string.restore_disk_interrupted))
                            report.running -> {
                                val total=report?.totalPackets
                                if(total==null || total==0) {
                                    LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                                    Text(stringResource(R.string.restore_disk_scanning))
                                } else {
                                    val fraction by animateFloatAsState(
                                        (report.processedPackets.toFloat()/total).coerceIn(0f,1f),
                                        label="diskHistoryProgress"
                                    )
                                    LinearProgressIndicator(progress={ fraction },modifier=Modifier.fillMaxWidth(),drawStopIndicator={})
                                    Text(stringResource(R.string.restore_disk_packet_progress,report.processedPackets,total))
                                }
                            }
                            report.needsSignIn -> Text(stringResource(R.string.restore_disk_sign_in))
                            report.partial -> Text(stringResource(R.string.restore_disk_incomplete))
                            report.totalPackets==0 -> Text(stringResource(R.string.restore_disk_nothing))
                            else -> Text(stringResource(R.string.restore_disk_done,report.imported))
                        }
                        if(report?.running==true && report.imported>0) {
                            Text(stringResource(R.string.restore_disk_done,report.imported),
                                style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        }
                        if(report?.running!=true && pending.isNotEmpty()) {
                            Button(onClick={ start(pending) },enabled=active,modifier=Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.restore_disk_resume))
                            }
                            FilledTonalButton(onClick={ showProgress=false },enabled=active,modifier=Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.restore_disk_choose))
                            }
                        }
                        FilledTonalButton(onClick={ dismiss(null) },enabled=active,modifier=Modifier.fillMaxWidth()) {
                            Text(stringResource(if(report?.running==true) R.string.restore_disk_minimize else R.string.ui_done))
                        }
                    } else {
                        val all=ids.all { it in selected }
                        val scroll=rememberLazyListState()
                        LazyColumn(Modifier.weight(1f,fill=false).fillMaxWidth().heightIn(max=390.dp).verticalEdgeFade(scroll),state=scroll,
                            verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            item { Text(stringResource(R.string.restore_disk_choose),style=MaterialTheme.typography.headlineSmall) }
                            item { Text(stringResource(R.string.restore_disk_data_limits),color=MaterialTheme.colorScheme.onSurfaceVariant) }
                            item {
                                FilledTonalButton(onClick={ selected=if(all) arrayListOf() else ArrayList(ids) },enabled=active && ids.isNotEmpty()) {
                                    Text(stringResource(if(all) R.string.restore_disk_unselect_all else R.string.restore_disk_select_all))
                                }
                            }
                            items(contacts,key={ it.id }) { peer ->
                                val checked=peer.id in selected
                                Surface(shape=RoundedCornerShape(15.dp),color=MaterialTheme.colorScheme.surfaceContainerHighest) {
                                    Row(Modifier.fillMaxWidth().toggleable(checked,enabled=active,role=Role.Checkbox) {
                                        selected=ArrayList(if(it) selected+peer.id else selected-peer.id)
                                    }.padding(horizontal=12.dp,vertical=10.dp),
                                        horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                                        Checkbox(checked,onCheckedChange=null)
                                        Text(peer.displayName,maxLines=2,overflow=TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        Button(onClick={ start(selected.toSet()) },enabled=active && ids.any { it in selected },modifier=Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.restore_disk_start))
                        }
                        FilledTonalButton(onClick={ dismiss(null) },enabled=active,modifier=Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.ui_cancellation))
                        }
                    }
                }
            }
        }
    }
}
