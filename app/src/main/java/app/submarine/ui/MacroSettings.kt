package app.submarine.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.Alignment
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DataObject
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings
import app.submarine.SubmarineApp
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable private fun DancerChoices(selected:PixelPet,choose:(PixelPet)->Unit) {
    val colors=MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().selectableGroup(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        for(row in PixelPet.entries.filter { it.dancer>=0 }.chunked(3)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                for(pet in row) {
                    val checked=pet==selected
                    Surface(Modifier.weight(1f).selectable(checked,role=Role.RadioButton,onClick={choose(pet)}),
                        shape=RoundedCornerShape(18.dp),color=if(checked) colors.secondaryContainer else colors.surfaceContainerHigh,
                        border=if(checked) BorderStroke(1.5.dp,colors.primary) else null) {
                        Column(Modifier.padding(vertical=8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                            DancerIcon(pet,checked,Modifier.size(58.dp))
                            Text(stringResource(pet.show),style=MaterialTheme.typography.labelLarge,maxLines=1)
                        }
                    }
                }
            }
        }
    }
}

@Composable internal fun MacroSettings(repo:Repository) = PopupControlTheme(MaterialTheme.colorScheme.surface) {
    val context=LocalContext.current
    val disk=(context.applicationContext as SubmarineApp).disk
    val scope=rememberCoroutineScope()
    val feedback=LocalSettingsFeedback.current
    val state by repo.state.collectAsState()
    val scroll=rememberScrollState()
    var pendingDelete by remember { mutableStateOf<String?>(null) }
    var refreshing by remember { mutableStateOf<String?>(null) }
    fun copy(text:String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Submarine",text))
        feedback(context.getString(Strings.macro_template_copied),true)
    }
    fun report(error:Exception) {
        val failure=error as? MacroFailure
        val message=context.getString(failure?.problem?.messageResource() ?: Strings.macro_invalid)
        val source=failure?.stage?.takeIf { it.contains(".json") }
        feedback(if(source==null) message else "$message\n$source",false)
    }
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) scope.launch {
            try {
                val key=repo.importChatMacro(uri)
                feedback(context.getString(Strings.macro_imported),true)
                disk.prefetchImportedMacro(key)
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { report(e) }
        }
    }
    pendingDelete?.let { id ->
        FrostedAlertDialog(
            onDismissRequest={pendingDelete=null},
            title={Text(stringResource(Strings.macro_delete))},
            text={Text(state.chatMacros.find { it.key==id }?.definition?.name.orEmpty())},
            confirmButton={Button(
                onClick={pendingDelete=null; scope.launch { repo.removeChatMacro(id) }},
                shape=RoundedCornerShape(16.dp),
                colors=ButtonDefaults.buttonColors(
                    containerColor=MaterialTheme.colorScheme.error,
                    contentColor=MaterialTheme.colorScheme.onError
                )
            ) {
                Text(stringResource(Strings.macro_delete))
            }},
            dismissButton={FilledTonalButton(onClick={pendingDelete=null}) { Text(stringResource(Strings.ui_cancellation)) }}
        )
    }
    Column(Modifier.fillMaxSize().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp).animateContentSize(),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        Text(stringResource(Strings.macro_title),style=MaterialTheme.typography.headlineLarge)
        SettingsHint(stringResource(Strings.macro_help))
        Toggle(stringResource(Strings.macro_show_composer),state.showComposerMacros) { visible ->
            scope.launch { repo.showComposerMacros(visible) }
        }
        Toggle(stringResource(Strings.train_macro_service_commands),state.showComposerServiceCommands) { visible ->
            scope.launch { repo.showComposerServiceCommands(visible) }
        }
        SettingsHint(stringResource(Strings.train_macro_service_commands_hint))
        TrainMacroSettingsEntry(repo,state.trainMacro)
        Toggle(stringResource(Strings.weather_macro_title),state.weatherMacroEnabled) { enabled ->
            scope.launch { repo.enableWeatherMacro(enabled) }
        }
        val kinds=state.enabledPetKinds ?: if(state.petMacrosEnabled) PetKind.entries.toSet() else emptySet()
        for((kind,label) in listOf(PetKind.CAT to Strings.macro_cat,PetKind.OCTOPUS to Strings.macro_octopus)) {
            Toggle(stringResource(label),kind in kinds) { enabled -> scope.launch { repo.enablePetKind(kind,enabled) } }
        }
        ExpandableSetting(PetKind.DANCER in kinds,header={
            Toggle(stringResource(Strings.macro_dancer),PetKind.DANCER in kinds) { enabled ->
                scope.launch { repo.enablePetKind(PetKind.DANCER,enabled) }
            }
        }) {
            DancerChoices(state.selectedDancer()) { pet -> scope.launch { repo.selectDancer(pet.name) } }
        }
        Toggle("Радиограммы в меню макросов",radioMacroEnabled(),enabled=radioSendingEnabled()) { enabled ->
            setRadioMacroEnabled(context,enabled)
        }
        app.submarine.widget.MacroWidgetEntry(state)
        Toggle(stringResource(Strings.macro_auto_emoji),state.autoMacroEmoji) { enabled ->
            scope.launch { repo.autoMacroEmoji(enabled) }
        }
        SettingsHint(stringResource(Strings.macro_auto_emoji_hint))
        Toggle(stringResource(Strings.macro_auto_units),state.autoMacroUnits) { enabled ->
            scope.launch { repo.autoMacroUnits(enabled) }
        }
        SettingsHint(stringResource(Strings.macro_auto_units_hint))
        Button(onClick={picker.launch(arrayOf("application/json","text/plain","application/octet-stream"))}) {
            Text(stringResource(Strings.macro_import))
        }
        MacroExamplesMenu(::copy)
        SettingsHint(stringResource(Strings.macro_data_hint))
        state.chatMacros.forEach { entry ->
            val macro=entry.definition
            key(entry.key) {
                Card(Modifier.fillMaxWidth().cardBackdrop(22.dp),shape=RoundedCornerShape(22.dp)) {
                    Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text(macro.name,style=MaterialTheme.typography.titleMedium)
                        if(macro.description.isNotBlank()) SettingsHint(macro.description)
                        if(macro.command.isNotEmpty()) {
                            Text(macro.command,color=MaterialTheme.colorScheme.primary)
                            Text(macro.reply,style=MaterialTheme.typography.bodyMedium)
                            SettingsHint(stringResource(when {
                                !macro.groups -> Strings.macro_scope_direct
                                !macro.direct -> Strings.macro_scope_group
                                else -> Strings.macro_scope_both
                            }))
                        }
                        Toggle(stringResource(Strings.macro_enabled),entry.enabled) { enabled ->
                            scope.launch { repo.enableChatMacro(entry.key,enabled) }
                        }
                        if(macro.command.isNotEmpty()) {
                            Toggle(stringResource(Strings.macro_show_command),entry.showCommandInComposer) { visible ->
                                scope.launch { repo.showMacroCommandInComposer(entry.key,visible) }
                            }
                        }
                        macro.source?.let { source ->
                            SettingsHint("app:/${source.file} · ${source.field}")
                            val sample=state.macroSourceValues[source.cacheKey]
                            val raw=sample?.value ?: entry.number
                            val value=raw?.let { macro.displayValue(it,state.autoMacroEmoji)
                                .appendMacroUnit(macro.measurementUnit(it,state.autoMacroUnits)) }
                            Text(value ?: "—",style=MaterialTheme.typography.titleMedium,
                                maxLines=4,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            if(sample?.failed==true && sample.value!=null) {
                                SettingsHint(stringResource(Strings.macro_cached_value))
                            }
                            var variable by remember(macro.variable) { mutableStateOf(macro.variable.orEmpty()) }
                            val nameValid=if(variable.isEmpty()) macro.command.isNotEmpty() else validMacroVariable(variable)
                            OutlinedTextField(
                                variable,{variable=it.take(24)},modifier=Modifier.fillMaxWidth(),singleLine=true,
                                isError=!nameValid,label={ Text(stringResource(Strings.macro_variable_name)) }
                            )
                            if(variable!=macro.variable.orEmpty()) FilledTonalButton(enabled=nameValid,onClick={
                                scope.launch {
                                    try { repo.setMacroVariable(entry.key,variable.ifEmpty { null }) }
                                    catch(e:CancellationException) { throw e }
                                    catch(e:Exception) { report(e) }
                                }
                            }) { Text(stringResource(Strings.ui_save)) }
                            FilledTonalButton(onClick={
                                copy(macro.variable?.let(::macroToken) ?: macroStatusToken(macro.command))
                            }) {
                                Text(stringResource(Strings.macro_status_code))
                            }
                        }
                        if(state.macroSourcesFor(entry).isNotEmpty()) {
                            Button(shape=RoundedCornerShape(16.dp),enabled=refreshing==null,onClick={
                                refreshing=entry.key
                                scope.launch {
                                    try { disk.refreshMacro(entry.key); feedback(context.getString(Strings.macro_data_updated),true) }
                                    catch(e:CancellationException) { throw e }
                                    catch(e:Exception) { report(e) }
                                    finally { refreshing=null }
                                }
                            }) { Text(stringResource(Strings.macro_refresh_data)) }
                            if(refreshing==entry.key) LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                        FilledTonalButton(
                            onClick={pendingDelete=entry.key},
                            shape=RoundedCornerShape(16.dp),
                            colors=ButtonDefaults.filledTonalButtonColors(
                                containerColor=MaterialTheme.colorScheme.errorContainer,
                                contentColor=MaterialTheme.colorScheme.onErrorContainer
                            )
                        ) { Text(stringResource(Strings.macro_delete)) }
                    }
                }
            }
        }
    }
}

@Composable internal fun MacroExamplesMenu(copy:(String)->Unit) {
    var expanded by remember { mutableStateOf(false) }
    val rotation by animateFloatAsState(if(expanded) 180f else 0f,tween(200),label="Examples menu arrow")
    Box {
        FilledTonalButton(onClick={ expanded=!expanded },shape=RoundedCornerShape(16.dp)) {
            Icon(Icons.Outlined.DataObject,null,Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(Strings.macro_examples))
            Spacer(Modifier.width(6.dp))
            Icon(Icons.Outlined.ExpandMore,null,Modifier.size(20.dp).rotate(rotation))
        }
        FrostedDropdownMenu(expanded,{ expanded=false },fadeScrollEdges=true) {
            for((label,example) in listOf(
                Strings.macro_template to MACRO_EXAMPLE,
                Strings.macro_data_example to MACRO_DATA_EXAMPLE,
                Strings.macro_weather_example to MACRO_WEATHER_EXAMPLE,
                Strings.macro_time_example to MACRO_TIME_EXAMPLE,
                Strings.macro_combined_example to MACRO_COMBINED_EXAMPLE
            )) {
                DropdownMenuItem(
                    text={ Text(stringResource(label)) },
                    trailingIcon={ Icon(Icons.Outlined.ContentCopy,stringResource(Strings.macro_copy_example),Modifier.size(18.dp)) },
                    onClick={ expanded=false; copy(example) }
                )
            }
        }
    }
}

private fun MacroProblem.messageResource():Int=when(this) {
    MacroProblem.INVALID_JSON -> Strings.macro_error_json
    MacroProblem.NAME -> Strings.macro_error_name
    MacroProblem.COMMAND -> Strings.macro_error_command
    MacroProblem.REPLY -> Strings.macro_error_reply
    MacroProblem.SCOPE -> Strings.macro_error_scope
    MacroProblem.COOLDOWN -> Strings.macro_error_cooldown
    MacroProblem.VARIABLE -> Strings.macro_error_variable
    MacroProblem.DESCRIPTION -> Strings.macro_error_description
    MacroProblem.EMOJI -> Strings.macro_error_emoji
    MacroProblem.UNIT -> Strings.macro_error_unit
    MacroProblem.SOURCE_FILE -> Strings.macro_error_source_file
    MacroProblem.SOURCE_FIELD -> Strings.macro_error_source_field
    MacroProblem.REFRESH_INTERVAL -> Strings.macro_error_interval
    MacroProblem.DUPLICATE_COMMAND -> Strings.macro_error_duplicate_command
    MacroProblem.DUPLICATE_VARIABLE -> Strings.macro_error_duplicate_variable
    MacroProblem.LIMIT -> Strings.macro_error_limit
    MacroProblem.FILE_NOT_FOUND -> Strings.macro_error_file_missing
    MacroProblem.ACCESS_DENIED -> Strings.macro_error_access
    MacroProblem.AUTHORIZATION -> Strings.macro_error_auth
    MacroProblem.NETWORK -> Strings.macro_error_network
    MacroProblem.SERVER -> Strings.macro_error_server
    MacroProblem.RATE_LIMIT -> Strings.macro_error_rate
    MacroProblem.MISSING_FIELD -> Strings.macro_error_missing_field
    MacroProblem.EMPTY_VALUE -> Strings.macro_error_empty
    MacroProblem.UNSUPPORTED_VALUE -> Strings.macro_error_type
    MacroProblem.NO_SOURCE -> Strings.macro_error_no_source
}

private val MACRO_EXAMPLE="""
{
  "name": "Проверка связи",
  "description": "Простой автоответ без внешних данных. Опция direct включает команду в личных чатах, groups — в группах, которыми вы управляете. cooldownSeconds задаёт паузу между ответами.",
  "command": "/ping",
  "reply": "На связи",
  "direct": true,
  "groups": false,
  "cooldownSeconds": 60
}
""".trimIndent()

private val MACRO_DATA_EXAMPLE="""
{
  "name": "Радиационный фон",
  "description": "Файл radiation.json в корне app:/, рядом с папками профилей. Поле dose содержит значение в мкР/ч, например 12.0. Интервал от 300 до 86400 секунд; 0 — только ручное обновление. Переменную можно вставить в сообщение или статус.",
  "variable": "radiation",
  "unit": "мкР/ч",
  "command": "/rad",
  "reply": "Радиационный фон · {{radiation}} мкР/ч",
  "direct": true,
  "groups": false,
  "cooldownSeconds": 60,
  "source": {
    "file": "radiation.json",
    "field": "dose",
    "refreshSeconds": 300
  }
}
""".trimIndent()

private val MACRO_WEATHER_EXAMPLE="""
{
  "name": "Почасовой прогноз",
  "description": "Поле hourly_text файла weather.json содержит готовый текст с переносами строк.",
  "variable": "forecast_hourly",
  "command": "/wh",
  "reply": "{{forecast_hourly}}",
  "source": {"file":"weather.json","field":"hourly_text","refreshSeconds":600}
}
""".trimIndent()

private val MACRO_TIME_EXAMPLE="""
{
  "name": "Время обновления",
  "description": "Переменная без автоответа, например для статуса. Поле updated содержит дату и время строкой.",
  "variable": "rad_updated",
  "source": {"file":"radiation.json","field":"updated","refreshSeconds":300}
}
""".trimIndent()

private val MACRO_COMBINED_EXAMPLE="""
{
  "name": "Время обновления Aqwa",
  "description": "Подключите переменные rad_updated из radiation.json и weather_updated из weather.json.",
  "command": "/updated",
  "reply": "Радиация · {{rad_updated}}\nПогода · {{weather_updated}}"
}
""".trimIndent()
