package app.submarine.ui

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.SubmarineApp
import app.submarine.data.AppLock
import kotlinx.coroutines.*

@Composable private fun PasswordField(value: String,label: String,enabled: Boolean = true,change: (String)->Unit) {
    OutlinedTextField(value,{ if(it.length <= 128) change(it) },label = { Text(label) },singleLine = true,enabled = enabled,
        visualTransformation = PasswordVisualTransformation(),keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),modifier = Modifier.fillMaxWidth())
}

@Composable fun AppLockGate(lock: AppLock,content: @Composable ()->Unit) {
    val status by lock.state.collectAsStateWithLifecycle()
    val activity = requireNotNull(androidx.activity.compose.LocalActivity.current)
    val app = activity.application as SubmarineApp
    val vault by app.repository.state.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val saved = rememberSaveableStateHolder()
    DisposableEffect(lock,lifecycle) {
        val observer = LifecycleEventObserver { _,event -> if(event == Lifecycle.Event.ON_RESUME) lock.resume() else if(event == Lifecycle.Event.ON_STOP) lock.cancelBiometric() }
        lifecycle.addObserver(observer); lock.resume()
        onDispose { lifecycle.removeObserver(observer); lock.cancelBiometric() }
    }
    SideEffect {
        if(status.enabled || !status.ready) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    if(status.ready && !status.locked && !status.covered) saved.SaveableStateProvider("unlocked") { content() }
    else SubmarineTheme(resolvedDark(vault),vault.themePalette,vault.fontScale,vault.fontStyle,vault.boldText) {
        BackHandler { activity.moveTaskToBack(true) }
        var password by remember { mutableStateOf("") }
        var error by remember { mutableStateOf<String?>(null) }
        var busy by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()
        var autoRequested by remember { mutableStateOf(false) }
        val lifecycleState by lifecycle.currentStateFlow.collectAsState()
        LaunchedEffect(status.ready,status.covered,status.autoBiometric,status.biometric,lifecycleState) {
            if(status.covered) autoRequested = false
            if(status.ready && status.locked && !status.covered && status.biometric && status.autoBiometric && !autoRequested && lifecycleState.isAtLeast(Lifecycle.State.RESUMED)) {
                autoRequested = true
                lock.biometric(activity) { error = it }
            }
        }
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(28.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(16.dp,Alignment.CenterVertically)) {
                Icon(Icons.Outlined.Lock,null,Modifier.size(48.dp),tint = MaterialTheme.colorScheme.primary)
                Text("Submarine",style = MaterialTheme.typography.headlineLarge)
                Text("Приложение заблокировано",style = MaterialTheme.typography.titleMedium)
                if(!status.ready) { if(status.error == null) CircularProgressIndicator() else Text(status.error!!,color = MaterialTheme.colorScheme.error) }
                else if(!status.covered) {
                    PasswordField(password,"Пароль",!busy) { password = it }
                    error?.let { Text(it,color = MaterialTheme.colorScheme.error) }
                    Button(enabled = password.isNotEmpty() && !busy,onClick = {
                        busy = true
                        scope.launch { try { lock.unlock(password); password = ""; error = null } catch(e: CancellationException) { throw e } catch(e: Exception) { error = e.message ?: "Не удалось войти" } finally { busy = false } }
                    },modifier = Modifier.fillMaxWidth()) { Text(if(busy) "Проверяем…" else "Разблокировать") }
                    if(status.biometric) OutlinedButton(enabled = !busy,onClick = { lock.biometric(activity) { error = it } },modifier = Modifier.fillMaxWidth()) { Text("Войти по биометрии") }
                }
            }
        }
    }
}

@Composable fun AppLockSettings() {
    val context = LocalContext.current
    val activity = requireNotNull(androidx.activity.compose.LocalActivity.current)
    val lock = (context.applicationContext as SubmarineApp).appLock
    val state by lock.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var operation by remember { mutableStateOf<String?>(null) }
    var old by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    fun show(value: String) { old = ""; password = ""; repeat = ""; error = null; operation = value }
    Text("Защита входа",style = MaterialTheme.typography.titleMedium,color = MaterialTheme.colorScheme.primary)
    Text(if(state.enabled) "Пароль включён" else "Пароль не установлен",style = MaterialTheme.typography.bodyMedium)
    ExpandableSetting(state.enabled,header={
        OutlinedButton(onClick = { show("password") }) { Text(if(state.enabled) "Изменить пароль" else "Установить пароль") }
    }) {
        ExpandableSetting(state.biometric,header={
        Toggle("Разблокировка по биометрии",state.biometric) { show(if(it) "biometric-on" else "biometric-off") }
        }) { Toggle("Автоматически запрашивать биометрию",state.autoBiometric) { value -> scope.launch { try { lock.autoBiometric(value) } catch(_: Exception) { feedback("Не удалось сохранить настройку",false) } } } }
        SettingsHint("Отпечаток или другая сильная биометрия, настроенная в Android. Пароль остаётся запасным способом входа.")
        Text("Блокировать после выключения экрана",style = MaterialTheme.typography.titleSmall)
        for((value,label) in listOf(0L to "Сразу",30_000L to "Через 30 секунд",60_000L to "Через 1 минуту",300_000L to "Через 5 минут")) {
            RadioSetting(label,state.timeout==value) { scope.launch { try { lock.timeout(value) } catch(_: Exception) { feedback("Не удалось сохранить таймаут",false) } } }
        }
        SettingsHint("После полного перезапуска пароль требуется всегда. До истечения таймаута можно вернуться без повторного ввода. Содержимое скрыто на выключенном экране; снимки экрана и предпросмотр в недавних приложениях защищены.")
        TextButton(onClick = { show("disable") }) { Text("Отключить пароль") }
    }
    SettingsHint("Пароль блокирует экран приложения. Для шифрования истории используется отдельный ключ Android. Фоновая доставка продолжает работать. Чтобы скрыть текст сообщений в уведомлениях, отключите предпросмотр.")
    if(operation != null) FrostedAlertDialog(onDismissRequest = { if(!busy) operation = null },title = { Text(when(operation) { "password" -> if(state.enabled) "Изменить пароль" else "Установить пароль"; "disable" -> "Отключить защиту"; else -> "Настроить биометрию" }) },text = {
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if(state.enabled) PasswordField(old,"Текущий пароль",!busy) { old = it }
            if(operation == "password") {
                PasswordField(password,"Новый пароль",!busy) { password = it }
                PasswordField(repeat,"Повторите пароль",!busy) { repeat = it }
                SettingsHint("От 6 до 128 символов. Запомните пароль: восстановить его без удаления данных приложения нельзя.")
            }
            error?.let { Text(it,color = MaterialTheme.colorScheme.error) }
        }
    },confirmButton = {
        TextButton(enabled = !busy,onClick = {
            val op = operation; busy = true
            scope.launch {
                try {
                    when(op) {
                        "password" -> { require(password == repeat) { "Пароли не совпадают" }; lock.setPassword(old,password); feedback("Пароль сохранён",true) }
                        "disable" -> { lock.disable(old); feedback("Защита входа отключена",true) }
                        "biometric-off" -> { lock.checkPassword(old); lock.biometricEnabled(false); feedback("Биометрия отключена",true) }
                        "biometric-on" -> { lock.checkPassword(old); lock.biometric(activity,enrolling = true) { feedback(it ?: if(lock.state.value.biometric) "Биометрия включена" else "Биометрия не включена",it==null && lock.state.value.biometric) } }
                    }
                    old = ""; password = ""; repeat = ""; operation = null
                } catch(e: CancellationException) { throw e } catch(e: Exception) { error = e.message ?: "Не удалось сохранить" } finally { busy = false }
            }
        }) { Text(if(busy) "Проверяем…" else "Подтвердить") }
    },dismissButton = { TextButton(enabled = !busy,onClick = { operation = null; old = ""; password = ""; repeat = "" }) { Text("Отмена") } })
}
