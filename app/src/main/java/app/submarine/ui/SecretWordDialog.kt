package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.*
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.submarine.BuildConfig
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable internal fun SecretWordDialog(repo:Repository,closed:(Boolean?)->Unit) {
    val transition=remember { MutableTransitionState(false).apply { targetState=true } }
    var word by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var saving by remember { mutableStateOf(false) }
    var unlocked by remember { mutableStateOf<Boolean?>(null) }
    var cancelReady by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(750); cancelReady=true }
    val scope=rememberCoroutineScope()
    val focus=remember { FocusRequester() }
    val keyboard=LocalSoftwareKeyboardController.current
    fun dismiss() { keyboard?.hide(); transition.targetState=false }
    fun submit() {
        if(saving || !transition.targetState) return
        if(word!=BuildConfig.APPEARANCE_UNLOCK_WORD) { unlocked=false; word=""; dismiss(); return }
        saving=true
        scope.launch {
            try { repo.unlockAppearance(); unlocked=true; dismiss() }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { saving=false; error="Не удалось сохранить настройку. Попробуйте ещё раз." }
        }
    }
    LaunchedEffect(transition.isIdle,transition.targetState) {
        if(transition.isIdle && !transition.targetState) closed(unlocked)
    }
    Dialog(onDismissRequest={if(!saving && cancelReady) dismiss()}) {
        AnimatedVisibility(visibleState=transition,
            enter=fadeIn(tween(200))+scaleIn(initialScale=.92f,animationSpec=tween(250)),
            exit=fadeOut(tween(160))+scaleOut(targetScale=.96f,animationSpec=tween(180))) {
            Surface(shape=RoundedCornerShape(28.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.fillMaxWidth().padding(22.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
                    Box(Modifier.size(44.dp).background(MaterialTheme.colorScheme.primaryContainer,CircleShape),contentAlignment=Alignment.Center) {
                        Icon(Icons.Outlined.Key,null,tint=MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                    Text(stringResource(LocalizedStrings.ui_secret_word),style=MaterialTheme.typography.headlineSmall)
                    OutlinedTextField(word,{ word=it.take(64); error="" },modifier=Modifier.fillMaxWidth().focusRequester(focus),
                        label={Text(stringResource(LocalizedStrings.ui_enter_the_word))},enabled=!saving,singleLine=true,shape=RoundedCornerShape(15.dp),
                        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Ascii,imeAction=ImeAction.Done),
                        keyboardActions=KeyboardActions(onDone={submit()}),isError=error.isNotEmpty(),
                        supportingText=if(error.isEmpty()) null else { {Text(error)} })
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.End) {
                        TextButton(enabled=!saving && cancelReady,onClick={dismiss()}) {Text(stringResource(LocalizedStrings.ui_cancellation))}
                        Spacer(Modifier.width(8.dp))
                        Button(enabled=!saving && word.isNotEmpty(),onClick={submit()}) {Text(stringResource(LocalizedStrings.ui_open))}
                    }
                    LaunchedEffect(Unit) { focus.requestFocus(); keyboard?.show() }
                }
            }
        }
    }
}
