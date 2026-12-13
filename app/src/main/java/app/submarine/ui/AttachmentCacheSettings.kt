package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.submarine.data.Repository
import app.submarine.data.attachmentCacheRetentionOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable fun AttachmentCacheSettings(repo: Repository, focusStorageMode: Boolean = false) {
    val storageMode = remember { BringIntoViewRequester() }
    LaunchedEffect(focusStorageMode) {
        if (focusStorageMode) {
            withFrameNanos { }
            storageMode.bringIntoView()
        }
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by repo.state.collectAsState()
    val app=context.applicationContext as? app.submarine.SubmarineApp
    val protection=app?.appLock?.state?.collectAsState()?.value
    val allowed=protection==null || protection.ready && !protection.enabled
    var sizes by remember { mutableStateOf<Pair<Long,Long>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var keepGifs by remember { mutableStateOf(true) }
    var intervalsOpen by remember { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    LaunchedEffect(repo) { sizes = repo.attachmentCache.sizes() }
    fun changeCache(error: Int, block: suspend () -> Unit) {
        clearing=true
        scope.launch {
            try {
                block()
                sizes=repo.attachmentCache.sizes()
            } catch(e: CancellationException) {
                throw e
            } catch(_: Exception) {
                feedback(context.getString(error),false)
            } finally {
                clearing=false
            }
        }
    }
    val intervalLabels=attachmentCacheRetentionOptions.zip(listOf(
        LocalizedStrings.attachment_cache_1hour,LocalizedStrings.attachment_cache_1day,
        LocalizedStrings.attachment_cache_7days,LocalizedStrings.attachment_cache_30days,
        LocalizedStrings.attachment_cache_never
    )).toMap()
    Surface(shape = RoundedCornerShape(22.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(LocalizedStrings.ui_cash_of_investment),Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleMedium)
            Text(sizes?.let { "На устройстве: ${Formatter.formatShortFileSize(context,it.first)}\nВ памяти: ${Formatter.formatShortFileSize(context,it.second)}" } ?: "Подсчитываем размер…")
            Box(Modifier.bringIntoViewRequester(storageMode)) {
                Toggle(stringResource(LocalizedStrings.attachment_cache_plaintext),state.cacheDecryptedAttachments && allowed,enabled=!clearing && allowed) { enabled ->
                    changeCache(LocalizedStrings.attachment_cache_clear_failed) {
                        repo.cacheDecryptedAttachments(enabled)
                        if(!enabled) feedback(context.getString(LocalizedStrings.attachment_cache_plaintext_cleared),true)
                    }
                }
            }
            SettingsHint(stringResource(LocalizedStrings.attachment_cache_private_hint))
            Box {
                OutlinedButton(onClick={intervalsOpen=true},enabled=!clearing) {
                    Text(stringResource(LocalizedStrings.attachment_cache_expiry,
                        stringResource(intervalLabels[state.attachmentCacheRetentionHours] ?: LocalizedStrings.attachment_cache_7days)))
                }
                FrostedDropdownMenu(expanded=intervalsOpen,onDismissRequest={intervalsOpen=false}) {
                    intervalLabels.forEach { (hours,label) ->
                        DropdownMenuItem(text={Text(stringResource(label))},onClick={
                            intervalsOpen=false
                            changeCache(LocalizedStrings.attachment_cache_clear_failed) {
                                repo.attachmentCacheRetentionHours(hours)
                                repo.attachmentCache.prune(hours,repo.persistentOriginalsAllowed())
                            }
                        })
                    }
                }
            }
            OutlinedButton(enabled = !clearing && sizes?.let { it.first + it.second > 0 } == true,onClick = {
                keepGifs=true; confirm=true
            }) { Icon(Icons.Outlined.DeleteOutline,null); Spacer(Modifier.width(8.dp)); Text(if(clearing) stringResource(LocalizedStrings.ui_cleaning_up) else stringResource(LocalizedStrings.ui_clear_the_cache)) }
            if(confirm) FrostedAlertDialog(onDismissRequest={confirm=false},title={Text(stringResource(LocalizedStrings.ui_clear_the_cache_2))},text={Column {
                RadioSetting(stringResource(LocalizedStrings.extra_save_the_gif),keepGifs) { keepGifs=true }
                RadioSetting(stringResource(LocalizedStrings.extra_clear_everything),!keepGifs) { keepGifs=false }
                SettingsHint(stringResource(if(keepGifs) LocalizedStrings.attachment_cache_keep_saved_hint else LocalizedStrings.attachment_cache_clear_all_hint))
            } },dismissButton={FilledTonalButton(onClick={confirm=false}){Text(stringResource(LocalizedStrings.ui_cancellation))}},confirmButton={Button(onClick={
                confirm=false
                changeCache(LocalizedStrings.attachment_cache_clear_failed) {
                    repo.attachmentCache.clear(keepGifs)
                    feedback(context.getString(LocalizedStrings.attachment_cache_cleared),true)
                }
            }) { Text(stringResource(LocalizedStrings.ui_clean_up)) } })
        }
    }
}
