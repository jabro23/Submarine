package app.submarine.ui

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
            Text("Кэш вложений",Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleMedium)
            Text(sizes?.let { "На устройстве: ${Formatter.formatShortFileSize(context,it.first)}\nВ памяти: ${Formatter.formatShortFileSize(context,it.second)}" } ?: "Подсчитываем размер…")
            SettingsHint("Готовые превью ускоряют открытие чатов. Очистка не удаляет сообщения и оригиналы вложений.")
            OutlinedButton(enabled = !clearing && sizes?.let { it.first + it.second > 0 } == true,onClick = {
                keepGifs=true; confirm=true
            }) { Icon(Icons.Outlined.DeleteOutline,null); Spacer(Modifier.width(8.dp)); Text(if(clearing) "Очищаем…" else "Очистить кэш") }
            if(confirm) FrostedAlertDialog(onDismissRequest={confirm=false},title={Text("Очистить кэш?")},text={Column {
                RadioSetting("Сохранить GIF",keepGifs) { keepGifs=true }
                RadioSetting("Очистить всё",!keepGifs) { keepGifs=false }
                SettingsHint(if(keepGifs) "Удалятся только превью. Коллекция GIF останется в меню смайликов." else "Сохранённые GIF тоже будут удалены. Вложения в переписке сохранятся.")
            } },dismissButton={TextButton(onClick={confirm=false}){Text("Отмена")}},confirmButton={TextButton(onClick={
                confirm=false
                scope.launch {
                    clearing = true
                    try { repo.attachmentCache.clear(keepGifs); sizes = repo.attachmentCache.sizes(); feedback("Кэш очищен",true) }
                    catch(e: CancellationException) { throw e }
                    catch(_: Exception) { feedback("Не удалось полностью очистить кэш. Повторите попытку.",false); sizes = repo.attachmentCache.sizes() }
                    finally { clearing = false }
                }
            }) { Text("Очистить") } })
        }
    }
}
