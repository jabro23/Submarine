package app.submarine.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Train
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.R
import app.submarine.TrainReminders
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.data.TrainStore
import app.submarine.net.TrainApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json

@Composable internal fun TrainMacroSettingsEntry(repo:Repository,options:TrainMacroOptions) {
    val context=LocalContext.current
    val store=remember(context.applicationContext) { TrainStore.get(context) }
    val api=remember { TrainApi() }
    val scope=rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var key by remember { mutableStateOf("") }
    var keyReady by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(horizontal=settingsTextInset),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        FilledTonalButton(onClick={open=true},modifier=Modifier.weight(1f)) {
            Icon(Icons.Outlined.Train,null,Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Column {
                Text(stringResource(R.string.train_macro_title))
                Text("Настроить",style=MaterialTheme.typography.labelSmall)
            }
        }
        Switch(checked=options.enabled,onCheckedChange={ enabled ->
            scope.launch { repo.updateTrainMacro(options.copy(enabled=enabled)) }
        },modifier=Modifier.semantics { contentDescription="Макрос электричек" })
    }
    LaunchedEffect(open) {
        if(open) {
            key=runInterruptible(Dispatchers.IO) { store.key(repo.identity.id) }
            keyReady=true
        } else keyReady=false
    }
    if(open && keyReady) TrainMacroPreferences(repo,options,store,api,key,{open=false},{key=it},{})
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun TrainMacroPreferences(repo:Repository,options:TrainMacroOptions,store:TrainStore,api:TrainApi,
    savedKey:String,close:()->Unit,onKey:(String)->Unit,onClear:()->Unit) = MacroPopupBackdrop {
    val context=LocalContext.current
    val handler=LocalUriHandler.current
    val scope=rememberCoroutineScope()
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var exactAlarms by remember { mutableStateOf(TrainReminders.hasExactPermission(context)) }
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_RESUME) exactAlarms=TrainReminders.hasExactPermission(context)
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var draft by remember(savedKey) { mutableStateOf(savedKey) }
    var show by remember { mutableStateOf(false) }
    var command by remember(options.command) { mutableStateOf(options.command) }
    var working by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    fun perform(block:suspend ()->Unit) { scope.launch {
        working=true
        status=""
        try { block() } catch(e:CancellationException) { throw e }
        catch(e:Exception) { status=if(e is IllegalArgumentException) "Проверьте параметры макроса" else trainError(e) }
        finally { working=false }
    } }
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if(uri!=null) perform {
            val saved=Json.encodeToString(TrainMacroOptions.serializer(),options)
            runInterruptible(Dispatchers.IO) { requireNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(saved.encodeToByteArray()) } }
            status="Настройки сохранены"
        }
    }
    val import=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) perform {
            val value=runInterruptible(Dispatchers.IO) {
                requireNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                    val bytes=ByteArray(24_001)
                    var size=0
                    while(size<bytes.size) {
                        val read=input.read(bytes,size,bytes.size-size)
                        if(read<0) break
                        size+=read
                    }
                    require(size<=24_000)
                    Json.decodeFromString<TrainMacroOptions>(bytes.decodeToString(0,size))
                }
            }
            repo.updateTrainMacro(value)
            status="Настройки загружены"
        }
    }
    FrostedAlertDialog(onDismissRequest=close,title={Text(stringResource(R.string.train_macro_title))},text={
        val scroll=rememberScrollState()
        Column(Modifier.fillMaxWidth().heightIn(max=530.dp).verticalEdgeFade(scroll).verticalScroll(scroll).padding(vertical=6.dp),
            verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("Запуск из чата",style=MaterialTheme.typography.titleSmall)
            Toggle("Включить макрос",options.enabled) { enabled -> perform { repo.updateTrainMacro(options.copy(enabled=enabled)) } }
            OutlinedTextField(command,{command=it.take(25)},Modifier.fillMaxWidth(),singleLine=true,
                label={Text("Команда")},shape=RoundedCornerShape(18.dp),enabled=!working)
            if(command!=options.command) FilledTonalButton(onClick={perform {repo.updateTrainMacro(options.copy(command=command.trim()))}},enabled=!working) {
                Text("Сохранить команду")
            }
            HorizontalDivider()
            Text("Подключение к Яндексу",style=MaterialTheme.typography.titleSmall)
            SettingsHint("В кабинете разработчика найдите «API Яндекс Расписаний» (обычно на второй странице). Нажмите «Подключить», скопируйте выданный ключ и вставьте его сюда.")
            OutlinedTextField(draft,{draft=it.take(160)},Modifier.fillMaxWidth(),singleLine=true,label={Text("API-ключ")},
                visualTransformation=if(show) VisualTransformation.None else PasswordVisualTransformation(),
                shape=RoundedCornerShape(18.dp),trailingIcon={IconButton(onClick={show=!show}) {
                    Icon(if(show) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,if(show) "Скрыть ключ" else "Показать ключ")
                }})
            Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
                Button(enabled=!working && draft!=savedKey,modifier=Modifier.fillMaxWidth(),onClick={perform {
                    val value=draft.trim()
                    runInterruptible(Dispatchers.IO) { store.saveKey(repo.identity.id,value) }
                    onKey(value)
                    status="Ключ сохранён"
                }}) { Text("Сохранить ключ") }
                FilledTonalButton(enabled=!working && draft.isNotBlank(),modifier=Modifier.fillMaxWidth(),onClick={perform {
                    runInterruptible(Dispatchers.IO) { api.copyright(draft.trim()) }
                    status="Подключение работает"
                }}) { Text("Проверить подключение") }
                FilledTonalButton(onClick={handler.openUri("https://developer.tech.yandex.ru/")},modifier=Modifier.fillMaxWidth()) { Text("Получить API-ключ") }
            }
            if(working) LinearProgressIndicator(Modifier.fillMaxWidth())
            if(status.isNotBlank()) Text(status,style=MaterialTheme.typography.labelMedium)
            HorizontalDivider()
            Text("Оформление расписания",style=MaterialTheme.typography.titleSmall)
            Toggle("Белый фон расписания",options.whiteScheduleBackground,enabled=!working) { enabled ->
                perform { repo.updateTrainMacro(options.copy(whiteScheduleBackground=enabled)) }
            }
            HorizontalDivider()
            Text(stringResource(R.string.train_departure_alerts),style=MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                trainWarningMinutes.forEach { minute ->
                    val selected=minute in options.reminders.minutes
                    MacroFilterChip(selected,onClick={
                        val minutes=if(selected) options.reminders.minutes-minute else options.reminders.minutes+minute
                        perform { repo.updateTrainMacro(options.copy(reminders=options.reminders.copy(minutes=minutes))) }
                    },enabled=!working,label={Text(stringResource(R.string.train_warning_minutes,minute))})
                }
            }
            Toggle("Звук предупреждения",options.reminders.sound,enabled=!working) { enabled ->
                perform { repo.updateTrainMacro(options.copy(reminders=options.reminders.copy(sound=enabled))) }
            }
            Toggle("Вибрация предупреждения",options.reminders.vibration,enabled=!working) { enabled ->
                perform { repo.updateTrainMacro(options.copy(reminders=options.reminders.copy(vibration=enabled))) }
            }
            if(!exactAlarms) {
                SettingsHint(stringResource(R.string.train_exact_alarms_hint))
                FilledTonalButton(onClick={
                    runCatching { context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        Uri.fromParts("package",context.packageName,null))) }
                }) { Text(stringResource(R.string.train_allow_exact_alarms)) }
            }
            HorizontalDivider()
            Text("Обновление расписания",style=MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                TRAIN_REFRESH_RATES.forEach { rate -> MacroFilterChip(rate==options.refreshMinutes,
                    onClick={perform { repo.updateTrainMacro(options.copy(refreshMinutes=rate)) }},enabled=!working,
                    label={Text(when(rate) { -1 -> "Вручную"; 0 -> "При открытии"; 60 -> "Каждый час"; else -> "$rate мин" })}) }
            }
            HorizontalDivider()
            Text("Настройки и кэш",style=MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                FilledTonalButton(enabled=!working,onClick={export.launch("submarine-trains.json")}) { Text("Экспорт настроек") }
                FilledTonalButton(enabled=!working,onClick={import.launch(arrayOf("application/json","text/plain"))}) { Text("Импорт настроек") }
                FilledTonalButton(enabled=!working,onClick={perform {
                    runInterruptible(Dispatchers.IO) { store.clearSchedules() }
                    repo.updateTrainValues(options,emptyMap())
                    onClear(); status="Кэш расписаний очищен"
                }}) { Text("Очистить кэш расписаний") }
            }
            FilledTonalButton(onClick={handler.openUri("https://rasp.yandex.ru/")},modifier=Modifier.fillMaxWidth()) {
                Text("Данные предоставлены сервисом Яндекс Расписания")
            }
        }
    },confirmButton={FilledTonalButton(onClick=close) { Text(stringResource(R.string.ui_close)) }})
}
