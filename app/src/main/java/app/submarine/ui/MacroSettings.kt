package app.submarine.ui

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R.string as Strings
import app.submarine.SubmarineApp
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable internal fun MacroSettings(repo:Repository) {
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
    val picker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) scope.launch {
            try {
                repo.importChatMacro(uri)
                feedback(context.getString(Strings.macro_imported),true)
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { feedback(context.getString(Strings.macro_invalid),false) }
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
        Button(onClick={picker.launch(arrayOf("application/json","text/plain","application/octet-stream"))}) {
            Text(stringResource(Strings.macro_import))
        }
        FilledTonalButton(onClick={
            copy(MACRO_EXAMPLE)
        }) { Text(stringResource(Strings.macro_template)) }
        FilledTonalButton(onClick={copy(MACRO_DATA_EXAMPLE)}) { Text(stringResource(Strings.macro_data_example)) }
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
                        macro.source?.let { source ->
                            SettingsHint("Aqwa/${source.file} · ${source.field}")
                            Text(entry.number ?: "—",style=MaterialTheme.typography.titleMedium)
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
                                    catch(_:Exception) { feedback(context.getString(Strings.macro_variable_error),false) }
                                }
                            }) { Text(stringResource(Strings.ui_save)) }
                            FilledTonalButton(enabled=entry.enabled && refreshing==null,onClick={
                                refreshing=entry.key
                                scope.launch {
                                    try { disk.refreshMacro(entry.key) }
                                    catch(e:CancellationException) { throw e }
                                    catch(_:Exception) { feedback(context.getString(Strings.macro_data_error),false) }
                                    finally { refreshing=null }
                                }
                            }) { Text(stringResource(Strings.disk_quota_check)) }
                            if(refreshing==entry.key) LinearProgressIndicator(Modifier.fillMaxWidth())
                            FilledTonalButton(onClick={
                                copy(macro.variable?.let(::macroToken) ?: macroStatusToken(macro.command))
                            }) {
                                Text(stringResource(Strings.macro_status_code))
                            }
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
  "description": "Положите в Aqwa/radiation.json файл с числом в поле dose, например {\"dose\":0.11}. refreshSeconds 900 обновляет данные каждые 15 минут; 0 оставляет ручное обновление. Вставьте {{radiation}} в сообщение, чтобы сохранить текущее число в истории, или в статус профиля либо группы, чтобы число обновлялось у получателей. Чтобы использовать только переменную, удалите поля command и reply. В reply можно сочетать несколько переменных разных макросов.",
  "variable": "radiation",
  "command": "/radiation",
  "reply": "Радиационный фон · {{radiation}} мкЗв/ч",
  "direct": true,
  "groups": false,
  "cooldownSeconds": 60,
  "source": {
    "file": "radiation.json",
    "field": "dose",
    "refreshSeconds": 900
  }
}
""".trimIndent()
