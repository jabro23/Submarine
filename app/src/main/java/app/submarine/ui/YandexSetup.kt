package app.submarine.ui

import android.content.Intent
import android.content.ClipboardManager
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.submarine.net.YandexAuthorization
import app.submarine.net.YandexAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable fun YandexSetup() {
    val context = LocalContext.current
    val disk = remember { (context.applicationContext as app.submarine.SubmarineApp).disk }
    val repository = remember { (context.applicationContext as app.submarine.SubmarineApp).repository }
    val repositoryState by repository.state.collectAsState()
    val prepared = repositoryState.diskUrl.isNotEmpty()
    var deleteDialog by remember { mutableStateOf(false) }
    var deleteCountdown by remember { mutableIntStateOf(15) }
    val account = remember { YandexAccount(context) }
    val scope = rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var codeError by remember { mutableStateOf<String?>(null) }
    var status by rememberSaveable { mutableStateOf("Проверяем сохранённый вход…") }
    var resultTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var resultSuccess by rememberSaveable { mutableStateOf(false) }
    var resultText by rememberSaveable { mutableStateOf("") }
    var signedIn by remember { mutableStateOf(false) }
    var checkingAccount by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    fun updateCode(value: String) {
        val normalized = YandexAuthorization.normalizeCodeInput(value)
        if(normalized != null) { code = normalized; codeError = null }
        else codeError = "Скопируйте код подтверждения без ссылки и пояснений. OAuth-токен сюда не подходит."
    }
    fun action(title: String = "Проверка Яндекс Диска", notify: Boolean = true, block: suspend () -> Unit) {
        if(busy) return
        scope.launch { busy = true
            try { block(); if(notify) { resultSuccess = true; resultTitle = if(title == "Вход в Яндекс") "Вход выполнен" else title; resultText = status } }
            catch(e: CancellationException) { throw e }
            catch(e: Exception) {
                resultSuccess = false
                status = e.message ?: "Не удалось выполнить действие"
                resultTitle = if(title == "Вход в Яндекс") "Не удалось войти" else "Действие не выполнено"
                resultText = status
            }
            finally { busy = false }
        }
    }
    resultTitle?.let { title ->
        FrostedAlertDialog(onDismissRequest = { resultTitle = null },icon = { Icon(if(resultSuccess) Icons.Outlined.CheckCircle else Icons.Outlined.Cancel,null,modifier = Modifier.size(42.dp),tint = if(resultSuccess) Color(0xFF56C98B) else MaterialTheme.colorScheme.error) },title = { Text(title) },
            text = { Text(resultText) },confirmButton = { TextButton(onClick = { resultTitle = null }) { Text("Понятно") } })
    }
    LaunchedEffect(deleteDialog) { if(deleteDialog) { deleteCountdown = 15; while(deleteCountdown > 0) { delay(1000); deleteCountdown-- } } }
    if(deleteDialog) FrostedAlertDialog(onDismissRequest = { deleteDialog = false },icon = { Icon(Icons.Outlined.DeleteForever,null,tint = MaterialTheme.colorScheme.error) },title = { Text("Удалить папку Submarine?") },text = { Text("Будет удалена только папка обмена Submarine: зашифрованные сообщения и вложения в ней. Личные файлы и локальная история на телефоне останутся. Не полученные собеседником данные могут быть потеряны, старые приглашения перестанут работать.") },confirmButton = {
        TextButton(enabled = deleteCountdown == 0 && !busy,onClick = { deleteDialog = false; action("Папка удалена") { status = disk.deletePrepared() } }) { Text(if(deleteCountdown > 0) "Удалить через $deleteCountdown с" else "Удалить папку") }
    },dismissButton = { TextButton(onClick = { deleteDialog = false }) { Text("Отмена") } })
    LaunchedEffect(account) { try { signedIn = account.isSignedIn() } catch(e: CancellationException) { throw e } catch(_: Exception) { status = "Не удалось открыть сохранённый вход. Данные не сброшены." } finally { checkingAccount = false }; if(status == "Проверяем сохранённый вход…") try { status = account.status() } catch(e: CancellationException) { throw e } catch(_: Exception) { status = "Не удалось открыть сохранённый вход. Данные не сброшены." } }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Яндекс Диск",Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleLarge)
            Text(status)
            SettingsHint("Войдите в свой аккаунт. Запрашивается только доступ к папке приложения. После входа подготовьте папку для защищённого обмена.")
            Button(enabled = !busy && !checkingAccount && !signedIn,onClick = { action("Открытие Яндекса",notify = false) {
                val url = account.begin()
                context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))
                status = "Разрешите доступ на странице Яндекса, затем вернитесь и введите код."
            } }) { Text("Войти через Яндекс") }
            OutlinedTextField(code,::updateCode,
                label = { Text("Код подтверждения Яндекса") },singleLine = true,enabled = !busy && !checkingAccount && !signedIn,
                isError = codeError != null,keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(),modifier = Modifier.fillMaxWidth(),
                supportingText = { Text(codeError ?: "Введено символов: ${code.length}. Код может содержать буквы и цифры.") })
            TextButton(enabled = !busy && !checkingAccount && !signedIn,onClick = {
                // Read only on an explicit tap; do not observe or log the clipboard.
                val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                val text = if(clip != null && clip.itemCount > 0) clip.getItemAt(0).text else null
                if(text.isNullOrBlank()) codeError = "В буфере нет текста кода. Скопируйте код на странице Яндекса."
                else updateCode(text.toString())
            }) { Text("Вставить код из буфера") }
            Button(enabled = !busy && !checkingAccount && !signedIn && code.isNotEmpty() && codeError == null,onClick = { action("Вход в Яндекс") {
                val submitted = code; code = ""
                account.complete(submitted); signedIn = true; status = "Яндекс принял код. Вход выполнен, токен сохранён зашифрованным. Теперь нажмите «Подготовить обмен через Диск»."
            } }) { Text("Подтвердить вход") }
            Text(if(busy) "Выполняем запрос к Яндексу…" else status,style = MaterialTheme.typography.bodySmall)
            SettingsHint("Будет опубликована отдельная папка Submarine с зашифрованными данными. Личные файлы не публикуются. Содержимое сообщений защищено ключами устройств.")
            OutlinedButton(enabled = signedIn && !busy && !prepared,onClick = { action("Обмен через Диск") { status = disk.prepare() } }) { Text(if(prepared) "Обмен через Диск подготовлен" else "Подготовить обмен через Диск") }
            OutlinedButton(enabled = !busy && signedIn,onClick = { action { status = disk.checkPrepared() } }) { Text("Проверить папку приложения") }
            SettingsHint("Проверка нужна после подготовки: проверяет доступ к Диску и наличие папки Submarine.")
            FilledTonalButton(colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,contentColor=MaterialTheme.colorScheme.onErrorContainer),enabled = signedIn && !busy && repositoryState.diskPath.isNotEmpty(),onClick = { deleteCountdown = 15; deleteDialog = true }) { Text("Удалить папку Submarine с Диска") }
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            FilledTonalButton(enabled = !busy && signedIn,onClick = { action("Вход удалён с телефона") { account.disconnect(); signedIn = false; code = ""; status = "Вход удалён с телефона. Отозвать разрешение можно в настройках Яндекс ID. Файлы на Диске не удалены." } }) { Text("Забыть вход на этом телефоне") }
            ExpandableSetting(expanded,spacing=10.dp,header={
                FilledTonalButton(onClick = { expanded = !expanded }) { Text("Помощь с настройкой") }
            }) {
                SettingsHint("ClientID Submarine уже настроен. Регистрировать приложение каждому пользователю не нужно.")
                SettingsHint("Для владельца OAuth-приложения: разрешение ${YandexAuthorization.SCOPE}; Redirect URI: ${YandexAuthorization.REDIRECT}. Client Secret в APK не используется.")
                SettingsHint("Код действует ограниченное время. Если вы закрыли вход или получили ошибку, начните заново. Автоматическое продление входа пока не подключено.")
            }
        }
    }
}
