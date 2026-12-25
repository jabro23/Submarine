package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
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

@Composable private fun LockActionButton(
    enabled:Boolean, error:String?, label:String, onClick:()->Unit
) {
    val scheme=MaterialTheme.colorScheme
    val container by animateColorAsState(
        if(enabled) scheme.primary else scheme.onSurface.copy(alpha=.12f),tween(200),label="Lock button fill")
    val content by animateColorAsState(
        if(enabled) scheme.onPrimary else scheme.onSurface.copy(alpha=.38f),tween(200),label="Lock button label")
    var lastError by remember { mutableStateOf("") }
    SideEffect { if(error!=null) lastError=error }
    Column(Modifier.fillMaxWidth()) {
        AnimatedVisibility(error!=null,
            enter=fadeIn(tween(190))+expandVertically(tween(220),expandFrom=Alignment.Top),
            exit=fadeOut(tween(150))+shrinkVertically(tween(210),shrinkTowards=Alignment.Top)) {
            Text(error ?: lastError,Modifier.padding(bottom=12.dp),color=scheme.error)
        }
        Button(onClick=onClick,enabled=enabled,modifier=Modifier.fillMaxWidth(),
            colors=ButtonDefaults.buttonColors(
                containerColor=container,disabledContainerColor=container,
                contentColor=content,disabledContentColor=content
            )) { Text(label) }
    }
}

@Composable private fun PinPad(value:String,label:String,limit:Int,enabled:Boolean,change:(String)->Unit) {
    val delete=stringResource(LocalizedStrings.lock_pin_delete)
    Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(label,style=MaterialTheme.typography.titleMedium)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            repeat(limit) { index ->
                Surface(Modifier.size(12.dp),shape=RoundedCornerShape(50),
                    color=if(index<value.length) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant) {}
            }
        }
        for(row in listOf("123","456","789"," 0⌫")) {
            Row(Modifier.widthIn(max=300.dp).fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                for(key in row) {
                    if(key==' ') { Spacer(Modifier.weight(1f)); continue }
                    val interaction=remember { MutableInteractionSource() }
                    val pressed by interaction.collectIsPressedAsState()
                    FilledTonalButton(
                        onClick={ change(if(key=='⌫') value.dropLast(1) else value+key) },
                        enabled=enabled && (if(key=='⌫') value.isNotEmpty() else value.length<limit),
                        interactionSource=interaction,shape=RoundedCornerShape(16.dp),
                        modifier=Modifier.weight(1f).height(48.dp).then(if(key=='⌫') Modifier.semantics { contentDescription=delete } else Modifier),
                        colors=if(pressed) ButtonDefaults.filledTonalButtonColors(
                            containerColor=MaterialTheme.colorScheme.primary,contentColor=MaterialTheme.colorScheme.onPrimary)
                        else ButtonDefaults.filledTonalButtonColors()
                    ) { Text(key.toString(),style=MaterialTheme.typography.titleLarge) }
                }
            }
        }
    }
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
    val unlocked=status.ready && !status.locked && !status.covered
    Box(Modifier.fillMaxSize()) {
    if(unlocked) saved.SaveableStateProvider("unlocked") { content() }
    AnimatedVisibility(!unlocked,enter=fadeIn(),exit=fadeOut()) {
    SubmarineTheme(resolvedDark(vault),vault.themePalette,vault.fontScale,vault.fontStyle,vault.boldText) {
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
                androidx.compose.foundation.Image(rememberLauncherIcon(72.dp), null, Modifier.size(72.dp))
                Text("Submarine",style = MaterialTheme.typography.headlineLarge)
                Text(stringResource(LocalizedStrings.ui_app_blocked),style = MaterialTheme.typography.titleMedium)
                if(!status.ready) { if(status.error == null) CircularProgressIndicator() else Text(status.error!!,color = MaterialTheme.colorScheme.error) }
                else if(!status.covered) {
                    if(status.pinLength>0) PinPad(password,stringResource(LocalizedStrings.lock_pin),status.pinLength,!busy) { password=it }
                    else PasswordField(password,"Пароль",!busy) { password = it }
                    LockActionButton(
                        enabled=!unlocked && password.isNotEmpty() && (status.pinLength==0 || password.length==status.pinLength) && !busy,
                        error=error,label=stringResource(if(busy) LocalizedStrings.ui_checking_out else LocalizedStrings.ui_unblock)
                    ) {
                        error=null
                        busy = true
                        scope.launch { try { lock.unlock(password); password = ""; error = null } catch(e: CancellationException) { throw e } catch(e: Exception) { password=""; error = e.message ?: "Не удалось войти" } finally { busy = false } }
                    }
                    if(status.biometric) OutlinedButton(enabled = !busy,onClick = { lock.biometric(activity) { error = it } },modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_enter_biometrics)) }
                }
            }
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
    var pinStep by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    fun show(value:String) { old=""; password=""; repeat=""; error=null; pinStep=0; operation=value }
    Text(stringResource(LocalizedStrings.ui_entrance_protection),style = MaterialTheme.typography.titleMedium,color = MaterialTheme.colorScheme.primary)
    Text(if(state.pinLength>0) stringResource(LocalizedStrings.lock_pin_enabled) else
        if(state.enabled) stringResource(LocalizedStrings.ui_password_on) else stringResource(LocalizedStrings.ui_password_not_set),
        style=MaterialTheme.typography.bodyMedium)
    ExpandableSetting(state.enabled,header={
        Column {
            OutlinedButton(onClick = { show("password") }) {
                Text(stringResource(if(state.enabled && state.pinLength==0) LocalizedStrings.ui_change_the_password else LocalizedStrings.ui_set_the_password))
            }
            OutlinedButton(onClick={ show("pin"); pinStep=if(state.enabled) 0 else 1 }) {
                Text(stringResource(if(state.pinLength>0) LocalizedStrings.lock_pin_change else LocalizedStrings.lock_pin_set))
            }
        }
    }) {
        if(android.os.Build.VERSION.SDK_INT >= 29) ExpandableSetting(state.biometric,header={
        Toggle(stringResource(LocalizedStrings.ui_unlocking_biometrics),state.biometric) { show(if(it) "biometric-on" else "biometric-off") }
        }) { Toggle(stringResource(LocalizedStrings.ui_automatically_request_biometrics),state.autoBiometric) { value -> scope.launch { try { lock.autoBiometric(value) } catch(_: Exception) { feedback("Не удалось сохранить настройку",false) } } } }
        if(android.os.Build.VERSION.SDK_INT >= 29) SettingsHint(stringResource(LocalizedStrings.ui_a_fingerprint_or_other_strong_biometrics_configured))
        Text(stringResource(LocalizedStrings.ui_block_after_turning_off_the_screen),style = MaterialTheme.typography.titleSmall)
        for((value,label) in listOf(0L to "Сразу",30_000L to "Через 30 секунд",60_000L to "Через 1 минуту",300_000L to "Через 5 минут")) {
            RadioSetting(label,state.timeout==value) { scope.launch { try { lock.timeout(value) } catch(_: Exception) { feedback("Не удалось сохранить таймаут",false) } } }
        }
        SettingsHint(stringResource(LocalizedStrings.ui_after_a_full_restart_the_password_is))
        FilledTonalButton(onClick={ show("disable") }) {
            Text(stringResource(if(state.pinLength>0) LocalizedStrings.lock_pin_disable else LocalizedStrings.ui_turn_off_the_password))
        }
    }
    SettingsHint(stringResource(LocalizedStrings.ui_password_locks_the_app_screen_uses_a))
    operation?.let { op ->
        val pin=op=="pin"
        val currentReady=!state.enabled || if(state.pinLength>0) old.length==state.pinLength else old.isNotEmpty()
        val canConfirm=when {
            pin && pinStep==1 -> password.length in 4..6
            pin && pinStep==2 -> repeat.length==password.length
            op=="password" -> currentReady && password.length>=6 && repeat.isNotEmpty()
            else -> currentReady
        }
        MediaDialogWithAction(close={show(""); operation=null},allowDismiss=!busy,animateBackground=true) { active,dismiss ->
            Surface(Modifier.padding(22.dp).widthIn(max=420.dp).fillMaxWidth(),shape=RoundedCornerShape(26.dp),
                color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text(stringResource(when(op) {
                        "pin" -> if(state.pinLength>0) LocalizedStrings.lock_pin_change else LocalizedStrings.lock_pin_set
                        "password" -> if(state.enabled && state.pinLength==0) LocalizedStrings.ui_change_the_password else LocalizedStrings.ui_set_the_password
                        "disable" -> LocalizedStrings.ui_disable_the_defenses
                        else -> LocalizedStrings.ui_set_up_biometrics
                    }),style=MaterialTheme.typography.headlineSmall)
                    AnimatedContent(pinStep,transitionSpec={fadeIn() togetherWith fadeOut()},label="PIN step") { step ->
                        Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            if(state.enabled && (!pin || step==0)) {
                                if(state.pinLength>0) PinPad(old,stringResource(LocalizedStrings.lock_pin_current),state.pinLength,active && !busy) { old=it }
                                else PasswordField(old,stringResource(LocalizedStrings.lock_current_password),active && !busy) { old=it }
                            }
                            if(pin && step==1) PinPad(password,stringResource(LocalizedStrings.lock_pin_new),6,active && !busy) { password=it }
                            if(pin && step==2) PinPad(repeat,stringResource(LocalizedStrings.lock_pin_repeat),password.length,active && !busy) { repeat=it }
                            if(op=="password") {
                                PasswordField(password,"Новый пароль",active && !busy) { password=it }
                                PasswordField(repeat,"Повторите пароль",active && !busy) { repeat=it }
                                SettingsHint(stringResource(LocalizedStrings.ui_from_6_to_128_characters_remember_the))
                            }
                        }
                    }
                    LockActionButton(enabled=active && !busy && canConfirm,error=error,
                        label=stringResource(when {
                            busy -> LocalizedStrings.ui_checking_out
                            pin && pinStep<2 -> LocalizedStrings.lock_next
                            else -> LocalizedStrings.ui_confirm
                        })) {
                        error=null
                        if(pin && pinStep<2) {
                            pinStep++
                        } else if(pin && password!=repeat) {
                            error=context.getString(LocalizedStrings.lock_pin_mismatch)
                            repeat=""
                        } else {
                            busy=true
                            scope.launch {
                                try {
                                    when(op) {
                                        "pin" -> {
                                            lock.setPin(old,password)
                                            feedback(context.getString(LocalizedStrings.lock_pin_saved),true)
                                        }
                                        "password" -> { require(password==repeat) { "Пароли не совпадают" }; lock.setPassword(old,password); feedback("Пароль сохранён",true) }
                                        "disable" -> { lock.disable(old); feedback("Защита входа отключена",true) }
                                        "biometric-off" -> { lock.checkPassword(old); lock.biometricEnabled(false); feedback("Биометрия отключена",true) }
                                        "biometric-on" -> lock.checkPassword(old)
                                    }
                                    dismiss(if(op=="biometric-on") {
                                        { lock.biometric(activity,enrolling=true) { feedback(it ?: if(lock.state.value.biometric) "Биометрия включена" else "Биометрия не включена",it==null && lock.state.value.biometric) } }
                                    } else null)
                                } catch(e:CancellationException) { throw e }
                                catch(e:Exception) {
                                    error=e.message ?: "Не удалось сохранить"
                                    if(pin) { old=""; repeat=""; pinStep=if(state.enabled) 0 else 1 }
                                } finally { busy=false }
                            }
                        }
                    }
                    FilledTonalButton(onClick={ dismiss(null) },enabled=active && !busy,modifier=Modifier.fillMaxWidth()) {
                        Text(stringResource(LocalizedStrings.ui_cancellation))
                    }
                }
            }
        }
    }
}
