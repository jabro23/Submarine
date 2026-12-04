package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.text.format.Formatter
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.submarine.data.Repository
import app.submarine.net.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable internal fun SharedDiskSettings(repo:Repository) {
    var open by remember { mutableStateOf(false) }
    OutlinedButton(onClick={open=true}) {
        Icon(Icons.Outlined.CloudQueue,null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(LocalizedStrings.ui_large_files_on_the_disk))
    }
    if(open) SharedDiskDialog(repo) { open=false }
}

@Composable private fun SharedDiskDialog(repo:Repository,close:()->Unit) {
    val context=LocalContext.current
    val api=remember(context) { DiskApi(YandexAccount(context)) }
    val scope=rememberCoroutineScope()
    val state by repo.state.collectAsState()
    var listing by remember { mutableStateOf<SharedDiskListing?>(null) }
    var busy by remember { mutableStateOf(true) }
    var notice by remember { mutableStateOf("") }
    var targets by remember { mutableStateOf(emptyList<SharedDiskFile>()) }
    var choosing by remember { mutableStateOf(false) }
    var policy by remember { mutableStateOf<Int?>(null) }
    val periods=remember { linkedMapOf(0 to "Без автоудаления",1 to "1 день",3 to "3 дня",7 to "Неделя",30 to "Месяц (30 дней)") }
    val days=if(state.sharedFileFolder==listing?.folder) state.sharedFileDays else 0
    suspend fun refresh() {
        busy=true
        notice=""
        try { listing=api.sharedFiles() }
        catch(e:CancellationException) { throw e }
        catch(e:Exception) { listing=null; notice=e.localizedMessage ?: "Не удалось получить список файлов" }
        finally { busy=false }
    }
    LaunchedEffect(api) { refresh() }
    FrostedAlertDialog(onDismissRequest={if(!busy || listing==null) close()},shape=RoundedCornerShape(26.dp),
        title={Text(stringResource(LocalizedStrings.ui_large_files_on_the_disk))},
        text={ Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(stringResource(LocalizedStrings.ui_the_files_are_accessible_through_public_links),style=MaterialTheme.typography.bodySmall)
            Box {
                FilledTonalButton(enabled=listing!=null && !busy,onClick={choosing=true}) { Text(stringResource(LocalizedStrings.ui_storage)+periods[days]) }
                FrostedDropdownMenu(expanded=choosing,onDismissRequest={choosing=false}) {
                    periods.forEach { (value,label) -> DropdownMenuItem(text={Text(label)},onClick={choosing=false; if(value!=days) policy=value}) }
                }
            }
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if(notice.isNotEmpty()) Text(notice,style=MaterialTheme.typography.bodySmall)
            val files=listing?.files.orEmpty()
            if(!busy && listing!=null && files.isEmpty()) Text(stringResource(LocalizedStrings.ui_there_are_no_files_sent_on_the))
            LazyColumn(Modifier.weight(1f,fill=false)) {
                items(files,key={it.key}) { file ->
                    Row(Modifier.fillMaxWidth().padding(vertical=5.dp),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(file.title,maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            val date=if(file.created>0) " · "+DateFormat.getDateInstance().format(Date(file.created)) else ""
                            Text(Formatter.formatShortFileSize(context,file.size)+date,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        FilledTonalIconButton(enabled=!busy,onClick={targets=listOf(file)}) { Icon(Icons.Outlined.DeleteOutline,stringResource(LocalizedStrings.ui_delete_3)+file.title) }
                    }
                }
            }
            if(files.isNotEmpty()) FilledTonalButton(enabled=!busy,onClick={targets=files},
                colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,contentColor=MaterialTheme.colorScheme.onErrorContainer)) {
                Text(stringResource(LocalizedStrings.ui_delete_all_files))
            }
        } },confirmButton={
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(modifier=Modifier.weight(1f),enabled=!busy,onClick={scope.launch { refresh() }},contentPadding=PaddingValues(horizontal=8.dp)) { Text(stringResource(LocalizedStrings.ui_update)) }
                Button(modifier=Modifier.weight(1f),enabled=!busy || listing==null,onClick=close,contentPadding=PaddingValues(horizontal=8.dp)) { Text(stringResource(LocalizedStrings.ui_close)) }
            }
        })
    if(targets.isNotEmpty()) FrostedAlertDialog(onDismissRequest={targets=emptyList()},title={Text(stringResource(LocalizedStrings.ui_remove_it_from_disc))},
        text={Text(if(targets.size==1) targets.first().title else "Выбрано файлов: ${targets.size}. Их публичные ссылки перестанут работать.")},
        dismissButton={TextButton(onClick={targets=emptyList()}) {Text(stringResource(LocalizedStrings.ui_cancellation))}},confirmButton={TextButton(onClick={
            val selected=targets; targets=emptyList(); busy=true; notice=""
            scope.launch {
                var deleted=0
                var problem=""
                try {
                    for(file in selected) { api.removeSharedFile(file.key); deleted++ }
                } catch(e:CancellationException) { throw e }
                catch(e:Exception) { problem=e.localizedMessage ?: "Ошибка Диска" }
                refresh()
                notice=listOf("Удалено: $deleted из ${selected.size}",problem,notice).filter {it.isNotBlank()}.joinToString("\n")
            }
        }) {Text(stringResource(LocalizedStrings.ui_delete_2))} })
    policy?.let { value ->
        FrostedAlertDialog(onDismissRequest={policy=null},title={Text(stringResource(LocalizedStrings.ui_change_the_shelf_life))},
            text={Text(if(value==0) "Автоудаление будет выключено." else "Срок считается от загрузки и действует также для уже отправленных файлов. При следующей фоновой проверке файлы старше выбранного срока будут удалены. Сохранённые собеседником копии останутся.")},
            dismissButton={TextButton(onClick={policy=null}) {Text(stringResource(LocalizedStrings.ui_cancellation))}},confirmButton={TextButton(onClick={
                val folder=listing?.folder ?: return@TextButton
                policy=null; busy=true
                scope.launch {
                    try { repo.sharedFileRetention(folder,value); notice="Срок хранения сохранён" }
                    catch(e:CancellationException){ throw e }
                    catch(e:Exception){ notice=e.localizedMessage ?: "Не удалось сохранить срок" }
                    finally { busy=false }
                }
            }) {Text(stringResource(LocalizedStrings.ui_apply))} })
    }
}
