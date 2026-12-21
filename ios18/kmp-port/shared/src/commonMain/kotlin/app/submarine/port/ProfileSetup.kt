package app.submarine.port

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

@Composable
internal fun ProfileSetup(
    palette: String,
    initialName: String,
    initialStatus: String,
    avatar: ImageBitmap?,
    saving: Boolean,
    loadingPhoto: Boolean,
    issue: String?,
    onEdit: (String, String) -> Unit,
    onPickPhoto: () -> Unit,
    onRemovePhoto: () -> Unit,
    onSave: (String, String) -> Unit,
    onBack: () -> Unit
) {
    var name by rememberSaveable { mutableStateOf(initialName) }
    var status by rememberSaveable { mutableStateOf(initialStatus) }
    val nextField = remember { FocusRequester() }
    val namePosition = remember { BringIntoViewRequester() }
    val statusPosition = remember { BringIntoViewRequester() }
    var nameFocused by remember { mutableStateOf(false) }
    var statusFocused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val valid = name.trim().isNotEmpty() && !saving && !loadingPhoto
    fun save() {
        if (valid) {
            focus.clearFocus()
            onSave(name, status)
        }
    }
    SubmarinePortTheme(palette) {
        BoxWithConstraints(
            Modifier.fillMaxSize().safeDrawingPadding().imePadding(),
            contentAlignment = Alignment.Center
        ) {
            val available = maxHeight
            val scroll = rememberScrollState()
            LaunchedEffect(available, nameFocused, statusFocused) {
                // The keyboard and rotation can change the viewport after focus was assigned.
                withFrameNanos { }
                if (statusFocused) statusPosition.bringIntoView()
                else if (nameFocused) namePosition.bringIntoView()
            }
            Column(
                Modifier.widthIn(max = 480.dp).fillMaxWidth().onboardingScrollFade(scroll).verticalScroll(scroll)
                    .heightIn(min = available).padding(24.dp),
                verticalArrangement = Arrangement.Center
            ) {
                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text("Ваш профиль", Modifier.align(Alignment.CenterHorizontally), style = MaterialTheme.typography.headlineLarge)
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            Box(Modifier.size(84.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                                if (avatar != null) {
                                    Image(avatar, contentDescription = "Фото профиля", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                } else {
                                    Text(name.trim().take(1).uppercase().ifEmpty { "?" }, style = MaterialTheme.typography.headlineMedium)
                                }
                                if (loadingPhoto) CircularProgressIndicator(Modifier.size(28.dp))
                            }
                            FilledTonalButton(onClick = onPickPhoto, enabled = !saving) {
                                Text(if (avatar == null) "Добавить фото" else "Изменить фото")
                            }
                            if (avatar != null) {
                                TextButton(onClick = onRemovePhoto, enabled = !saving && !loadingPhoto) { Text("Убрать фото") }
                            }
                        }
                        val shape = RoundedCornerShape(16.dp)
                        OutlinedTextField(
                            name, { name = it.take(32); onEdit(name, status) },
                            Modifier.fillMaxWidth().bringIntoViewRequester(namePosition)
                                .onFocusChanged { nameFocused = it.isFocused },
                            enabled = !saving, label = { Text("Имя") }, singleLine = true, shape = shape,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                            keyboardActions = KeyboardActions(onNext = { nextField.requestFocus() })
                        )
                        OutlinedTextField(
                            status, { status = it.take(80); onEdit(name, status) },
                            Modifier.fillMaxWidth().bringIntoViewRequester(statusPosition).focusRequester(nextField)
                                .onFocusChanged { statusFocused = it.isFocused },
                            enabled = !saving, label = { Text("Статус (необязательно)") }, singleLine = true, shape = shape,
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { save() })
                        )
                        if (issue != null) Text(issue, color = MaterialTheme.colorScheme.error)
                        Button(onClick = { save() }, modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp), enabled = valid) {
                            Text(if (saving) "Создаём профиль…" else "Сохранить профиль")
                        }
                        FilledTonalButton(onClick = onBack, modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp), enabled = !saving) {
                            Text("Назад")
                        }
                    }
                }
            }
        }
    }
}
