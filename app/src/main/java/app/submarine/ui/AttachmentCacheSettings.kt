package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.text.format.Formatter
import androidx.compose.animation.*
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.submarine.data.Repository
import app.submarine.data.AttachmentVaultUsage
import app.submarine.data.AttachmentCleanupProgress
import app.submarine.data.attachmentCacheRetentionOptions
import app.submarine.data.attachmentOriginalLimitOptions
import app.submarine.core.attachmentUnusedDays
import app.submarine.core.attachmentSpaceOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable fun AttachmentCacheSettings(repo: Repository, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by repo.state.collectAsState()
    val app=context.applicationContext as? app.submarine.SubmarineApp
    val protection=app?.appLock?.state?.collectAsState()?.value
    val allowed=protection==null || protection.ready && !protection.enabled
    var sizes by remember { mutableStateOf<Pair<Long,Long>?>(null) }
    var originals by remember { mutableStateOf<AttachmentVaultUsage?>(null) }
    var progress by remember { mutableStateOf<AttachmentCleanupProgress?>(null) }
    var cleanupJob by remember { mutableStateOf<Job?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var confirmArchive by remember { mutableStateOf(false) }
    var keepGifs by remember { mutableStateOf(true) }
    var intervalsOpen by remember { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    val policy=state.attachmentStoragePolicy
    LaunchedEffect(repo,clearing,state.attachmentCleanupPending) {
        if(!clearing) {
            sizes=repo.attachmentCache.sizes()
            originals=repo.attachmentVaultUsage()
        }
    }
    fun changeCache(error:Int,block:suspend ()->Unit):Job {
        clearing=true
        return scope.launch {
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { feedback(context.getString(error),false) }
            finally {
                clearing=false
                progress=null
                cleanupJob=null
            }
        }
    }
    val intervalLabels=attachmentCacheRetentionOptions.zip(listOf(
        LocalizedStrings.attachment_cache_1hour,LocalizedStrings.attachment_cache_1day,
        LocalizedStrings.attachment_cache_7days,LocalizedStrings.attachment_cache_30days,
        LocalizedStrings.attachment_cache_never
    )).toMap()
    @Composable fun limitLabel(limit:Int)=if(limit==0) stringResource(LocalizedStrings.attachment_vault_unlimited)
        else Formatter.formatShortFileSize(context,limit*1024L*1024L)
    @Composable fun choice(label:String,value:Int,options:List<Int>,format:@Composable (Int)->String,select:(Int)->Unit) {
        var open by remember { mutableStateOf(false) }
        Box {
            FilledTonalButton(onClick={open=true},enabled=!clearing,colors=popupButtonColors()) {
                Text("$label · ${format(value)}")
            }
            FrostedDropdownMenu(expanded=open,onDismissRequest={open=false}) {
                options.forEach { option ->
                    DropdownMenuItem(text={Text(format(option))},onClick={open=false;select(option)})
                }
            }
        }
    }
    Surface(modifier = modifier, shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(LocalizedStrings.storage_space_used),Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleMedium)
            Text(sizes?.let { "На устройстве: ${Formatter.formatShortFileSize(context,it.first)}\nВ памяти: ${Formatter.formatShortFileSize(context,it.second)}" } ?: "Подсчитываем размер…")
            originals?.let {
                Text(stringResource(LocalizedStrings.attachment_vault_usage,
                    Formatter.formatShortFileSize(context,it.localBytes),
                    Formatter.formatShortFileSize(context,it.archivedBytes)),style=MaterialTheme.typography.bodyMedium)
            }
            app?.disk?.let { disk ->
                val quota by disk.quotaStatus.collectAsState()
                quota.quota?.let { Text(stringResource(LocalizedStrings.storage_disk_free,Formatter.formatFileSize(context,it.free))) }
                FilledTonalButton(onClick={scope.launch { disk.refreshDiskQuota() }},enabled=!quota.loading,colors=popupButtonColors()) {
                    Text(stringResource(LocalizedStrings.disk_quota_check))
                }
            }
            HorizontalDivider()
            Toggle(stringResource(LocalizedStrings.storage_auto_unused),policy.autoCleanUnused,enabled=!clearing) { enabled ->
                scope.launch { repo.attachmentStoragePolicy { it.copy(autoCleanUnused=enabled) } }
            }
            AnimatedVisibility(policy.autoCleanUnused) {
                choice(stringResource(LocalizedStrings.storage_unused_age),policy.unusedDays,attachmentUnusedDays,
                    { if(it==0) stringResource(LocalizedStrings.storage_limits_only) else stringResource(LocalizedStrings.storage_days,it) }) { days ->
                    scope.launch { repo.attachmentStoragePolicy { it.copy(unusedDays=days) } }
                }
            }
            SettingsHint(stringResource(LocalizedStrings.storage_unused_hint))
            Text(stringResource(LocalizedStrings.storage_phone),style=MaterialTheme.typography.titleMedium)
            choice(stringResource(LocalizedStrings.attachment_vault_phone_limit),policy.phoneLimitMiB,attachmentSpaceOptions,{limitLabel(it)}) { value ->
                scope.launch { repo.attachmentStoragePolicy { it.copy(phoneLimitMiB=value) } }
            }
            if(policy.autoCleanUnused || policy.emergencyEnabled || state.autoOffloadAttachments) {
                choice(stringResource(LocalizedStrings.storage_minimum),policy.phoneMinimumMiB,attachmentSpaceOptions,{limitLabel(it)}) { value ->
                    scope.launch { repo.attachmentStoragePolicy { it.copy(phoneMinimumMiB=value) } }
                }
            }
            Text(stringResource(LocalizedStrings.storage_disk_limits),style=MaterialTheme.typography.titleMedium)
            choice(stringResource(LocalizedStrings.attachment_vault_phone_limit),policy.diskLimitMiB,attachmentSpaceOptions,{limitLabel(it)}) { value ->
                scope.launch { repo.attachmentStoragePolicy { it.copy(diskLimitMiB=value) } }
            }
            choice(stringResource(LocalizedStrings.storage_minimum),policy.diskMinimumMiB,attachmentSpaceOptions,{limitLabel(it)}) { value ->
                scope.launch { repo.attachmentStoragePolicy { it.copy(diskMinimumMiB=value) } }
            }
            Toggle(stringResource(LocalizedStrings.storage_emergency),policy.emergencyEnabled,enabled=!clearing) { enabled ->
                scope.launch { repo.attachmentStoragePolicy { it.copy(emergencyEnabled=enabled) } }
            }
            SettingsHint(stringResource(LocalizedStrings.storage_emergency_hint))
            Text(stringResource(LocalizedStrings.storage_delete_queue,state.emergencyAttachmentDeletes.size),style=MaterialTheme.typography.bodyMedium)
            Text(stringResource(LocalizedStrings.storage_cache),style=MaterialTheme.typography.titleMedium)
            Toggle(stringResource(LocalizedStrings.storage_keep_gifs),policy.preserveGifCache,enabled=!clearing) { enabled ->
                scope.launch { repo.attachmentStoragePolicy { it.copy(preserveGifCache=enabled) } }
            }
            Toggle(stringResource(LocalizedStrings.attachment_cache_plaintext),state.cacheDecryptedAttachments && allowed,enabled=!clearing && allowed) { enabled ->
                changeCache(LocalizedStrings.attachment_cache_clear_failed) {
                    repo.cacheDecryptedAttachments(enabled)
                    if(!enabled) feedback(context.getString(LocalizedStrings.attachment_cache_plaintext_cleared),true)
                }
            }
            SettingsHint(stringResource(LocalizedStrings.attachment_cache_private_hint))
            Box {
                FilledTonalButton(onClick={intervalsOpen=true},enabled=!clearing,colors=popupButtonColors()) {
                    Text(stringResource(LocalizedStrings.attachment_cache_expiry,
                        stringResource(intervalLabels[state.attachmentCacheRetentionHours] ?: LocalizedStrings.attachment_cache_7days)))
                }
                FrostedDropdownMenu(expanded=intervalsOpen,onDismissRequest={intervalsOpen=false}) {
                    intervalLabels.forEach { (hours,label) ->
                        DropdownMenuItem(text={Text(stringResource(label))},onClick={
                            intervalsOpen=false
                            changeCache(LocalizedStrings.attachment_cache_clear_failed) {
                                repo.attachmentCacheRetentionHours(hours)
                                repo.attachmentCache.prune(hours,repo.persistentOriginalsAllowed(),policy.preserveGifCache)
                            }
                        })
                    }
                }
            }
            Text(stringResource(LocalizedStrings.storage_archive_optional),style=MaterialTheme.typography.titleMedium)
            Toggle(stringResource(LocalizedStrings.attachment_vault_auto),state.autoOffloadAttachments,enabled=!clearing) { enabled ->
                scope.launch { repo.autoOffloadAttachments(enabled) }
            }
            SettingsHint(stringResource(LocalizedStrings.attachment_vault_auto_hint))
            AnimatedVisibility(state.autoOffloadAttachments,enter=fadeIn()+expandVertically(),exit=fadeOut()+shrinkVertically()) {
                Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    choice(stringResource(LocalizedStrings.attachment_vault_phone_limit),state.attachmentOriginalLimitMiB,attachmentOriginalLimitOptions,{limitLabel(it)}) { value ->
                        scope.launch { repo.attachmentOriginalLimitMiB(value) }
                    }
                    choice(stringResource(LocalizedStrings.storage_archive_age),policy.archiveAfterHours,attachmentCacheRetentionOptions,
                        { if(it==0) stringResource(LocalizedStrings.storage_limits_only) else stringResource(intervalLabels.getValue(it)) }) { hours ->
                        scope.launch { repo.attachmentStoragePolicy { it.copy(archiveAfterHours=hours) } }
                    }
                }
            }
            FilledTonalButton(enabled=!clearing,onClick={confirmArchive=true},colors=popupButtonColors()) {
                Text(stringResource(LocalizedStrings.storage_archive_now))
            }
            FilledTonalButton(enabled = !clearing && (sizes?.let { it.first + it.second > 0 } == true || (originals?.localBytes ?: 0)>0 || (originals?.archivedCount ?: 0)>0),onClick = {
                keepGifs=true; confirm=true
            },colors=popupButtonColors()) {
                Icon(Icons.Outlined.DeleteOutline,null)
                Spacer(Modifier.width(8.dp))
                Text(if(clearing) stringResource(LocalizedStrings.ui_cleaning_up) else stringResource(LocalizedStrings.storage_clean_now))
            }
            AnimatedVisibility(clearing && cleanupJob!=null,enter=fadeIn()+expandVertically(),exit=fadeOut()+shrinkVertically()) {
                Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    val current=progress
                    if(current!=null && current.total>0) {
                        val fraction by animateFloatAsState((current.processed.toFloat()/current.total).coerceIn(0f,1f),label="archiveCleanup")
                        LinearProgressIndicator(progress={ fraction },modifier=Modifier.fillMaxWidth(),drawStopIndicator={})
                        Text(stringResource(LocalizedStrings.attachment_vault_progress,current.processed,current.total,
                            Formatter.formatShortFileSize(context,current.savedBytes)))
                    } else LinearProgressIndicator(modifier=Modifier.fillMaxWidth())
                    FilledTonalButton(onClick={
                        scope.launch {
                            repo.attachmentCleanupPending(false)
                            repo.unusedCleanupPending(false)
                            cleanupJob?.cancel()
                        }
                    },colors=popupButtonColors()) {
                        Text(stringResource(LocalizedStrings.ui_cancellation))
                    }
                }
            }
            AnimatedVisibility((state.attachmentCleanupPending || state.unusedCleanupPending) && !clearing,enter=fadeIn()+expandVertically(),exit=fadeOut()+shrinkVertically()) {
                Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    SettingsHint(stringResource(if(state.attachmentCleanupPending) LocalizedStrings.attachment_vault_pending else LocalizedStrings.storage_unused_pending))
                    FilledTonalButton(onClick={scope.launch { repo.attachmentCleanupPending(false);repo.unusedCleanupPending(false) }},colors=popupButtonColors()) {
                        Text(stringResource(LocalizedStrings.ui_cancellation))
                    }
                }
            }
            if(confirm) ActionConfirmationDialog(title=stringResource(LocalizedStrings.ui_clear_the_cache_2),
                confirmLabel=stringResource(LocalizedStrings.ui_clean_up),enabled=true,destructive=true,
                close={confirm=false},delaySeconds=DESTRUCTIVE_CONFIRMATION_SECONDS,
                countdownLabel=LocalizedStrings.attachment_vault_countdown,confirm={
                    confirm=false
                    cleanupJob=changeCache(LocalizedStrings.attachment_cache_clear_failed) {
                        val before=repo.attachmentCache.sizes().first
                        repo.attachmentCache.clear(keepGifs)
                        val saved=repo.cleanUnusedAttachments(manual=true)
                        val cached=(before-repo.attachmentCache.sizes().first).coerceAtLeast(0)
                        feedback(context.getString(LocalizedStrings.storage_clean_result,
                            Formatter.formatShortFileSize(context,saved+cached),Formatter.formatShortFileSize(context,saved)),true)
                    }
                }) { _ ->
                RadioSetting(stringResource(LocalizedStrings.extra_save_the_gif),keepGifs) { keepGifs=true }
                RadioSetting(stringResource(LocalizedStrings.extra_clear_everything),!keepGifs) { keepGifs=false }
                SettingsHint(stringResource(if(keepGifs) LocalizedStrings.attachment_cache_keep_saved_hint else LocalizedStrings.attachment_cache_clear_all_hint))
                SettingsHint(stringResource(LocalizedStrings.storage_unused_hint))
            }
            if(confirmArchive) ActionConfirmationDialog(title=stringResource(LocalizedStrings.storage_archive_now),
                confirmLabel=stringResource(LocalizedStrings.storage_archive_now),enabled=true,destructive=true,
                close={confirmArchive=false},delaySeconds=DESTRUCTIVE_CONFIRMATION_SECONDS,
                countdownLabel=LocalizedStrings.attachment_vault_countdown,confirm={
                    confirmArchive=false
                    cleanupJob=changeCache(LocalizedStrings.attachment_cache_clear_failed) {
                        val result=repo.cleanAttachmentVault(manual=true) { progress=it }
                        feedback(context.getString(if(result.interrupted) LocalizedStrings.attachment_vault_partial else LocalizedStrings.attachment_vault_cleaned,
                            Formatter.formatShortFileSize(context,result.savedBytes),result.retained),!result.interrupted)
                    }
                }) { _ -> SettingsHint(stringResource(LocalizedStrings.attachment_vault_clear_hint)) }
        }
    }
}
