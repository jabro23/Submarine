package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.text.format.Formatter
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable fun AttachmentCacheSettings(repo: Repository) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var sizes by remember { mutableStateOf<Pair<Long,Long>?>(null) }
    var clearing by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    var keepGifs by remember { mutableStateOf(true) }
    val feedback=LocalSettingsFeedback.current
    LaunchedEffect(repo) { sizes = repo.attachmentCache.sizes() }
    Surface(shape = RoundedCornerShape(22.dp),color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(LocalizedStrings.ui_cash_of_investment),Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleMedium)
            Text(sizes?.let { "На устройстве: ${Formatter.formatShortFileSize(context,it.first)}\nВ памяти: ${Formatter.formatShortFileSize(context,it.second)}" } ?: "Подсчитываем размер…")
            SettingsHint(stringResource(LocalizedStrings.ui_ready_previews_speed_up_chat_openings_cleanup))
            OutlinedButton(enabled = !clearing && sizes?.let { it.first + it.second > 0 } == true,onClick = {
                keepGifs=true; confirm=true
            }) { Icon(Icons.Outlined.DeleteOutline,null); Spacer(Modifier.width(8.dp)); Text(if(clearing) stringResource(LocalizedStrings.ui_cleaning_up) else stringResource(LocalizedStrings.ui_clear_the_cache)) }
            if(confirm) FrostedAlertDialog(onDismissRequest={confirm=false},title={Text(stringResource(LocalizedStrings.ui_clear_the_cache_2))},text={Column {
                RadioSetting("Сохранить GIF",keepGifs) { keepGifs=true }
                RadioSetting("Очистить всё",!keepGifs) { keepGifs=false }
                SettingsHint(if(keepGifs) stringResource(LocalizedStrings.ui_only_previews_will_be_removed_the_gif) else stringResource(LocalizedStrings.ui_the_saved_gifs_will_also_be_deleted))
            } },dismissButton={TextButton(onClick={confirm=false}){Text(stringResource(LocalizedStrings.ui_cancellation))}},confirmButton={TextButton(onClick={
                confirm=false
                scope.launch {
                    clearing = true
                    try { repo.attachmentCache.clear(keepGifs); sizes = repo.attachmentCache.sizes(); feedback("Кэш очищен",true) }
                    catch(e: CancellationException) { throw e }
                    catch(_: Exception) { feedback("Не удалось полностью очистить кэш. Повторите попытку.",false); sizes = repo.attachmentCache.sizes() }
                    finally { clearing = false }
                }
            }) { Text(stringResource(LocalizedStrings.ui_clean_up)) } })
        }
    }
}
