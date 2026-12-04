package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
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
                Text(stringResource(LocalizedStrings.ui_app_blocked),style = MaterialTheme.typography.titleMedium)
                if(!status.ready) { if(status.error == null) CircularProgressIndicator() else Text(status.error!!,color = MaterialTheme.colorScheme.error) }
                else if(!status.covered) {
                    PasswordField(password,"Пароль",!busy) { password = it }
                    error?.let { Text(it,color = MaterialTheme.colorScheme.error) }
                    Button(enabled = password.isNotEmpty() && !busy,onClick = {
                        busy = true
                        scope.launch { try { lock.unlock(password); password = ""; error = null } catch(e: CancellationException) { throw e } catch(e: Exception) { error = e.message ?: "Не удалось войти" } finally { busy = false } }
                    },modifier = Modifier.fillMaxWidth()) { Text(if(busy) stringResource(LocalizedStrings.ui_checking_out) else stringResource(LocalizedStrings.ui_unblock)) }
                    if(status.biometric) OutlinedButton(enabled = !busy,onClick = { lock.biometric(activity) { error = it } },modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_enter_biometrics)) }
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
    Text(stringResource(LocalizedStrings.ui_entrance_protection),style = MaterialTheme.typography.titleMedium,color = MaterialTheme.colorScheme.primary)
    Text(if(state.enabled) stringResource(LocalizedStrings.ui_password_on) else stringResource(LocalizedStrings.ui_password_not_set),style = MaterialTheme.typography.bodyMedium)
    ExpandableSetting(state.enabled,header={
        OutlinedButton(onClick = { show("password") }) { Text(if(state.enabled) stringResource(LocalizedStrings.ui_change_the_password) else stringResource(LocalizedStrings.ui_set_the_password)) }
    }) {
        ExpandableSetting(state.biometric,header={
        Toggle(stringResource(LocalizedStrings.ui_unlocking_biometrics),state.biometric) { show(if(it) "biometric-on" else "biometric-off") }
        }) { Toggle(stringResource(LocalizedStrings.ui_automatically_request_biometrics),state.autoBiometric) { value -> scope.launch { try { lock.autoBiometric(value) } catch(_: Exception) { feedback("Не удалось сохранить настройку",false) } } } }
        SettingsHint(stringResource(LocalizedStrings.ui_a_fingerprint_or_other_strong_biometrics_configured))
        Text(stringResource(LocalizedStrings.ui_block_after_turning_off_the_screen),style = MaterialTheme.typography.titleSmall)
        for((value,label) in listOf(0L to "Сразу",30_000L to "Через 30 секунд",60_000L to "Через 1 минуту",300_000L to "Через 5 минут")) {
            RadioSetting(label,state.timeout==value) { scope.launch { try { lock.timeout(value) } catch(_: Exception) { feedback("Не удалось сохранить таймаут",false) } } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_after_a_full_restart_the_password_is))
        TextButton(onClick = { show("disable") }) { Text(stringResource(LocalizedStrings.ui_turn_off_the_password)) }
    }
    SettingsHint(stringResource(LocalizedStrings.ui_password_locks_the_app_screen_uses_a))
    if(operation != null) FrostedAlertDialog(onDismissRequest = { if(!busy) operation = null },title = { Text(when(operation) { "password" -> if(state.enabled) stringResource(LocalizedStrings.ui_change_the_password) else stringResource(LocalizedStrings.ui_set_the_password); "disable" -> stringResource(LocalizedStrings.ui_disable_the_defenses); else -> stringResource(LocalizedStrings.ui_set_up_biometrics) }) },text = {
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if(state.enabled) PasswordField(old,"Текущий пароль",!busy) { old = it }
            if(operation == "password") {
                PasswordField(password,"Новый пароль",!busy) { password = it }
                PasswordField(repeat,"Повторите пароль",!busy) { repeat = it }
                SettingsHint(stringResource(LocalizedStrings.ui_from_6_to_128_characters_remember_the))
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
        }) { Text(if(busy) stringResource(LocalizedStrings.ui_checking_out) else stringResource(LocalizedStrings.ui_confirm)) }
    },dismissButton = { TextButton(enabled = !busy,onClick = { operation = null; old = ""; password = ""; repeat = "" }) { Text(stringResource(LocalizedStrings.ui_cancellation)) } })
}
