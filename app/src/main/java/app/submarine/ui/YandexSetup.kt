package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import app.submarine.net.YandexAuthorization
import app.submarine.net.YandexAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val DISK_FOLDER_DELETE_SECONDS=15

@Composable fun YandexSetup(botSetup:Boolean=false,onSignedIn:(()->Unit)?=null) {
    val context = LocalContext.current
    val disk = remember { (context.applicationContext as app.submarine.SubmarineApp).disk }
    val repository = remember { (context.applicationContext as app.submarine.SubmarineApp).repository }
    val repositoryState by repository.state.collectAsState()
    val prepared = repositoryState.diskUrl.isNotEmpty()
    var deleteDialog by remember { mutableStateOf(false) }
    var deleteCountdown by remember { mutableIntStateOf(DISK_FOLDER_DELETE_SECONDS) }
    val account = remember { YandexAccount(context) }
    val scope = rememberCoroutineScope()
    var expanded by rememberSaveable { mutableStateOf(false) }
    var code by remember { mutableStateOf("") }
    var codeError by remember { mutableStateOf<String?>(null) }
    var status by rememberSaveable { mutableStateOf(context.getString(LocalizedStrings.ui_checking_yandex_sign_in)) }
    var resultTitle by rememberSaveable { mutableStateOf<String?>(null) }
    var resultSuccess by rememberSaveable { mutableStateOf(false) }
    var resultText by rememberSaveable { mutableStateOf("") }
    var signedIn by remember { mutableStateOf(false) }
    var authorizationRevision by remember { mutableIntStateOf(0) }
    var settingQuotaAccess by rememberSaveable { mutableStateOf(false) }
    var renewingBotAccess by rememberSaveable { mutableStateOf(false) }
    val quotaCodeField=remember { BringIntoViewRequester() }
    val canEnterCode=!signedIn || settingQuotaAccess || renewingBotAccess
    var checkingAccount by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    fun updateCode(value: String) {
        val normalized = YandexAuthorization.normalizeCodeInput(value)
        if(normalized != null) { code = normalized; codeError = null }
        else codeError = context.getString(LocalizedStrings.ui_copy_the_verification_code_only_leave_out)
    }
    fun action(title: String = context.getString(LocalizedStrings.ui_check_yandex_disk), notify: Boolean = true, signIn: Boolean = false, block: suspend () -> Unit) {
        if(busy) return
        scope.launch { busy = true
            try { block(); if(notify) { resultSuccess = true; resultTitle = if(signIn) context.getString(LocalizedStrings.ui_signed_in) else title; resultText = status } }
            catch(e: CancellationException) { throw e }
            catch(e: Exception) {
                resultSuccess = false
                status = e.message ?: "Не удалось выполнить действие"
                resultTitle = if(signIn) context.getString(LocalizedStrings.ui_could_not_sign_in) else "Действие не выполнено"
                resultText = status
            }
            finally { busy = false }
        }
    }
    resultTitle?.let { title ->
        FrostedAlertDialog(onDismissRequest = { resultTitle = null },icon = { Icon(if(resultSuccess) Icons.Outlined.CheckCircle else Icons.Outlined.Cancel,null,modifier = Modifier.size(42.dp),tint = if(resultSuccess) Color(0xFF56C98B) else MaterialTheme.colorScheme.error) },title = { Text(title) },
            text = { Text(resultText) },confirmButton = { TextButton(onClick = { resultTitle = null }) { Text(stringResource(LocalizedStrings.ui_i_understand)) } })
    }
    LaunchedEffect(deleteDialog) { if(deleteDialog) { while(deleteCountdown > 0) { delay(1000); deleteCountdown-- } } }
    if(deleteDialog) FrostedAlertDialog(onDismissRequest = { deleteDialog = false },icon = { Icon(Icons.Outlined.DeleteForever,null,tint = MaterialTheme.colorScheme.error) },title = { Text(stringResource(LocalizedStrings.ui_delete_the_submarine_folder)) },text = { Text(stringResource(LocalizedStrings.ui_only_the_submarine_sharing_folder_the_encrypted)) },confirmButton = {
        TextButton(enabled = deleteCountdown == 0 && !busy,onClick = { deleteDialog = false; action("Папка удалена") { status = disk.deletePrepared() } }) { Text(if(deleteCountdown > 0) stringResource(LocalizedStrings.delete_confirmation_countdown,deleteCountdown) else stringResource(LocalizedStrings.ui_delete_the_folder)) }
    },dismissButton = { TextButton(onClick = { deleteDialog = false }) { Text(stringResource(LocalizedStrings.ui_cancellation)) } })
    LaunchedEffect(account) {
        try {
            signedIn=account.isSignedIn()
            renewingBotAccess=botSetup && prepared && account.hasPendingSignIn()
            if(status==context.getString(LocalizedStrings.ui_checking_yandex_sign_in))
                status=if(prepared && !signedIn && botSetup && !renewingBotAccess) "Доступ к Диску нужно обновить" else account.status()
        } catch(e:CancellationException) {
            throw e
        } catch(_:Exception) {
            status=context.getString(LocalizedStrings.yandex_saved_sign_in_failed)
        } finally { checkingAccount=false }
    }
    LaunchedEffect(settingQuotaAccess) { if(settingQuotaAccess) quotaCodeField.bringIntoView() }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(stringResource(LocalizedStrings.ui_yandex_disk),Modifier.padding(horizontal=settingsTextInset),style = MaterialTheme.typography.titleLarge)
            Text(status)
            if(!checkingAccount && !signedIn && prepared) {
                SettingsHint(stringResource(LocalizedStrings.ui_your_exchange_folder_is_saved_sign_in))
            } else {
                SettingsHint(stringResource(LocalizedStrings.ui_submarine_requests_access_to_its_own_app))
            }
            Button(enabled = !busy && !checkingAccount && (!signedIn || botSetup),onClick = { action("Открытие Яндекса",notify = false) {
                val url = account.begin()
                if(botSetup && (prepared || signedIn)) renewingBotAccess=true
                code=""
                codeError=null
                context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))
                status = context.getString(LocalizedStrings.ui_allow_access_on_the_yandex_page_then)
            } }) { Text(if(botSetup && (signedIn || prepared)) "Обновить вход в Яндекс" else stringResource(LocalizedStrings.ui_sign_in_with_yandex)) }
            if(renewingBotAccess) SettingsHint("Выберите тот же аккаунт Яндекса, который использует бот. После подтверждения снова экспортируйте файл для роутера.")
            OutlinedTextField(code,::updateCode,
                label = { Text(stringResource(LocalizedStrings.ui_yandex_verification_code)) },singleLine = true,enabled = !busy && !checkingAccount && canEnterCode,
                isError = codeError != null,keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(),modifier = Modifier.fillMaxWidth().bringIntoViewRequester(quotaCodeField),
                supportingText = { Text(codeError ?: stringResource(LocalizedStrings.yandex_code_length,code.length)) })
            TextButton(enabled = !busy && !checkingAccount && canEnterCode,onClick = {
                // Read only on an explicit tap; do not observe or log the clipboard.
                val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
                val text = if(clip != null && clip.itemCount > 0) clip.getItemAt(0).text else null
                if(text.isNullOrBlank()) codeError = context.getString(LocalizedStrings.yandex_code_missing)
                else updateCode(text.toString())
            }) { Text(stringResource(LocalizedStrings.ui_paste_verification_code)) }
            Button(enabled = !busy && !checkingAccount && canEnterCode && code.isNotEmpty() && codeError == null,onClick = { action(signIn = true) {
                val submitted = code; code = ""
                val expectedDisk=if(botSetup && prepared) repositoryState.diskPath to repositoryState.diskUrl else null
                account.complete(submitted,expectedDisk)
                authorizationRevision++
                signedIn = true
                onSignedIn?.invoke()
                settingQuotaAccess=false
                renewingBotAccess=false
                status = if(expectedDisk!=null) "Вход обновлён. Экспортируйте новый файл для роутера"
                else if(prepared) {
                    try {
                        disk.checkPrepared()
                    } catch(e: CancellationException) {
                        throw e
                    } catch(e: Exception) {
                        context.getString(LocalizedStrings.yandex_signed_in_check_failed,e.message ?: context.getString(LocalizedStrings.yandex_folder_check_failed))
                    }
                } else if(botSetup) disk.prepare() else context.getString(LocalizedStrings.ui_signed_in_select_set_up_yandex_disk)
            } }) { Text(stringResource(LocalizedStrings.ui_confirm_sign_in)) }
            if(settingQuotaAccess) FilledTonalButton(enabled=!busy,onClick={
                settingQuotaAccess=false
                code=""
                codeError=null
            }) { Text(stringResource(LocalizedStrings.ui_cancellation)) }
            if(renewingBotAccess) FilledTonalButton(enabled=!busy,onClick={action(notify=false) {
                account.cancelPendingSignIn()
                renewingBotAccess=false
                code=""
                codeError=null
                status=account.status()
            }}) { Text("Отменить обновление входа") }
            Text(if(busy) stringResource(LocalizedStrings.yandex_request_running) else status,style = MaterialTheme.typography.bodySmall)
            SettingsHint(stringResource(LocalizedStrings.ui_a_separate_submarine_folder_with_encrypted_data))
            OutlinedButton(enabled = signedIn && !busy && !prepared,onClick = { action("Обмен через Диск") { status = disk.prepare() } }) { Text(if(prepared) context.getString(LocalizedStrings.ui_yandex_disk_exchange_is_ready) else context.getString(LocalizedStrings.ui_set_up_yandex_disk_exchange)) }
            OutlinedButton(enabled = !busy && signedIn,onClick = { action { status = disk.checkPrepared() } }) { Text(stringResource(LocalizedStrings.ui_check_the_app_folder)) }
            SettingsHint(stringResource(LocalizedStrings.ui_verification_is_necessary_after_preparation_checks_access))
            if(!botSetup) FilledTonalButton(colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,contentColor=MaterialTheme.colorScheme.onErrorContainer),enabled = signedIn && !busy && repositoryState.diskPath.isNotEmpty(),onClick = { deleteCountdown = DISK_FOLDER_DELETE_SECONDS; deleteDialog = true }) { Text(stringResource(LocalizedStrings.ui_remove_submarine_folder_from_disk)) }
            if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if(!botSetup) FilledTonalButton(enabled = !busy && signedIn,onClick = { action("Вход удалён с телефона") { account.disconnect(); signedIn = false; settingQuotaAccess=false; code = ""; status = "Вход удалён с телефона. Отозвать разрешение можно в настройках Яндекс ID. Файлы на Диске не удалены." } }) { Text(stringResource(LocalizedStrings.ui_sign_out_on_this_device)) }
            ExpandableSetting(expanded,spacing=10.dp,header={
                FilledTonalButton(onClick = { expanded = !expanded }) { Text(stringResource(LocalizedStrings.ui_setup_help)) }
            }) {
                SettingsHint(stringResource(LocalizedStrings.ui_clientid_submarine_is_already_set_up_no))
                SettingsHint(stringResource(LocalizedStrings.ui_for_oauth_application_owner_1_s_resolution, YandexAuthorization.SCOPE, YandexAuthorization.REDIRECT))
                SettingsHint(stringResource(LocalizedStrings.ui_the_code_is_only_valid_for_a))
            }
        }
    }
    if(signedIn && !botSetup) DiskQuotaSettings(disk,repository,authorizationRevision,requestAccess=if(busy || settingQuotaAccess) null else ({
        action(context.getString(LocalizedStrings.disk_quota_allow_info),notify=false) {
            val url=account.beginDiskStorageInfo()
            context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)))
            settingQuotaAccess=true
            status=context.getString(LocalizedStrings.ui_allow_access_on_the_yandex_page_then)
        }
    }))
}
