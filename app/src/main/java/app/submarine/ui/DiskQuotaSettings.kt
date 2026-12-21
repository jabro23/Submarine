package app.submarine.ui

import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings
import app.submarine.data.Repository
import app.submarine.net.DiskAppUsage
import app.submarine.net.DiskQuotaLevel
import app.submarine.net.DiskTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

@Composable internal fun DiskQuotaSettings(disk:DiskTransport,repo:Repository,authorizationRevision:Int,requestAccess:(()->Unit)?) {
    val context=LocalContext.current
    val uriHandler=LocalUriHandler.current
    val scope=rememberCoroutineScope()
    val status by disk.quotaStatus.collectAsState()
    val state by repo.state.collectAsState()
    var usage by remember(disk,authorizationRevision) { mutableStateOf<DiskAppUsage?>(null) }
    var usageLoading by remember(disk,authorizationRevision) { mutableStateOf(true) }
    var usageError by remember(disk,authorizationRevision) { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var confirm by remember { mutableStateOf(false) }
    val low=status.level==DiskQuotaLevel.LOW
    val critical=status.level==DiskQuotaLevel.CRITICAL || status.level==DiskQuotaLevel.FULL
    val cleanupColors=ButtonDefaults.buttonColors(
        containerColor=MaterialTheme.colorScheme.error,contentColor=MaterialTheme.colorScheme.onError
    )
    LaunchedEffect(disk,authorizationRevision) { disk.refreshDiskQuota() }
    LaunchedEffect(disk,authorizationRevision,state.diskPath,refresh) {
        usageLoading=true
        usageError=false
        try {
            val result=withTimeoutOrNull(30_000) { disk.checkAppDiskUsage() }
            if(result!=null) usage=result else usageError=true
        } catch(e:CancellationException) {
            throw e
        } catch(_:Exception) {
            usageError=true
        } finally {
            usageLoading=false
        }
    }
    if(confirm) {
        FrostedAlertDialog(
            onDismissRequest={confirm=false},
            title={Text(stringResource(Strings.disk_quota_clean))},
            text={Text(stringResource(Strings.disk_quota_clean_hint))},
            confirmButton={
                Button(colors=cleanupColors,onClick={ confirm=false; scope.launch { disk.refreshDiskQuota(manualCleanup=true); refresh++ } }) {
                    Text(stringResource(Strings.disk_quota_clean))
                }
            },
            dismissButton={FilledTonalButton(onClick={confirm=false}) { Text(stringResource(Strings.ui_cancellation)) }}
        )
    }
    Card(Modifier.fillMaxWidth().animateContentSize(),shape=RoundedCornerShape(22.dp)) {
        Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(stringResource(Strings.disk_quota_title),style=MaterialTheme.typography.titleLarge)
            status.quota?.let { quota ->
                Text(stringResource(Strings.disk_quota_free,Formatter.formatFileSize(context,quota.free)),style=MaterialTheme.typography.titleMedium)
                Text(stringResource(Strings.disk_quota_used,Formatter.formatFileSize(context,quota.used),Formatter.formatFileSize(context,quota.total)),style=MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(
                    progress={ quota.fraction },modifier=Modifier.fillMaxWidth(),
                    color=if(critical) MaterialTheme.colorScheme.error else if(low) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    drawStopIndicator={}
                )
            }
            Surface(
                modifier=Modifier.fillMaxWidth(),
                shape=RoundedCornerShape(14.dp),
                color=MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(Strings.disk_quota_app_title),style=MaterialTheme.typography.titleSmall)
                    usage?.let {
                        val size=Formatter.formatFileSize(context,it.bytes)
                        Text(if(it.partial) stringResource(Strings.disk_quota_app_partial,size) else size,
                            style=MaterialTheme.typography.titleMedium)
                    }
                    if(usageLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if(usageError) SettingsHint(stringResource(if(usage==null) Strings.disk_quota_app_error else Strings.disk_quota_app_stale))
                    Text(stringResource(Strings.disk_quota_app_hint),style=MaterialTheme.typography.bodySmall)
                }
            }
            AnimatedVisibility(critical || low) {
                Surface(
                    Modifier.fillMaxWidth().cardBackdrop(16.dp),shape=RoundedCornerShape(16.dp),
                    color=frostedTint(if(critical) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.tertiaryContainer)
                ) {
                    Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Text(stringResource(if(status.level==DiskQuotaLevel.FULL) Strings.disk_quota_full else Strings.disk_quota_near))
                        if(critical && status.cleanupChecked && status.removed==0) Text(stringResource(Strings.disk_quota_no_copies))
                        FilledTonalButton(onClick={ uriHandler.openUri("https://disk.yandex.ru/") }) { Text(stringResource(Strings.disk_quota_open)) }
                    }
                }
            }
            if(status.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(stringResource(Strings.storage_delete_queue,state.emergencyAttachmentDeletes.size),style=MaterialTheme.typography.bodyMedium)
            if(status.error) SettingsHint(stringResource(when {
                status.cleanupFailed -> Strings.disk_quota_cleanup_error
                status.needsQuotaPermission -> Strings.disk_quota_scope_hint
                else -> Strings.disk_quota_error
            }))
            if(status.needsQuotaPermission && requestAccess!=null) {
                Button(onClick=requestAccess) { Text(stringResource(Strings.disk_quota_allow_info)) }
            }
            if(status.cleanupChecked && !status.loading && !status.cleanupFailed) SettingsHint(
                if(status.removed>0) stringResource(Strings.disk_quota_removed,status.removed) else stringResource(Strings.disk_quota_none)
            )
            Toggle(stringResource(Strings.disk_quota_clean_title),state.cleanDiskCopiesAtQuota) { enabled ->
                scope.launch {
                    repo.cleanDiskCopiesAtQuota(enabled)
                    if(enabled) {
                        disk.refreshDiskQuota()
                        refresh++
                    }
                }
            }
            SettingsHint(stringResource(Strings.disk_quota_clean_hint))
            SettingsHint(stringResource(Strings.disk_quota_phone_hint))
            FilledTonalButton(enabled=!status.loading && !usageLoading,onClick={
                refresh++
                scope.launch { disk.refreshDiskQuota() }
            }) {
                Text(stringResource(Strings.disk_quota_check))
            }
            Button(colors=cleanupColors,enabled=!status.loading && state.diskPath.isNotEmpty(),onClick={confirm=true}) {
                Text(stringResource(Strings.disk_quota_clean))
            }
        }
    }
}

@Composable internal fun DiskQuotaNotice(disk:DiskTransport,open:()->Unit) {
    val status by disk.quotaStatus.collectAsState()
    val notify=LocalSettingsActionFeedback.current
    val currentOpen by rememberUpdatedState(open)
    val low=stringResource(Strings.disk_quota_near)
    val full=stringResource(Strings.disk_quota_full)
    val label=stringResource(Strings.disk_quota_view)
    LaunchedEffect(status.level) {
        when(status.level) {
            DiskQuotaLevel.LOW,DiskQuotaLevel.CRITICAL -> notify(low,label) { currentOpen() }
            DiskQuotaLevel.FULL -> notify(full,label) { currentOpen() }
            else -> Unit
        }
    }
}
