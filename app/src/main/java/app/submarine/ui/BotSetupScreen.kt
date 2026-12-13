package app.submarine.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.InviteDialog
import app.submarine.Avatar
import app.submarine.SubmarineApp
import app.submarine.Diagnostics
import app.submarine.R.string as LocalizedStrings
import app.submarine.core.GroupWire
import app.submarine.core.codec
import app.submarine.core.isGroupWire
import app.submarine.core.groupJoinAddress
import app.submarine.core.contactApplicantName
import app.submarine.core.pendingContactApplicants
import app.submarine.net.YandexAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun BotSetupScreen(app:SubmarineApp,invitation:String?,invitationHandled:()->Unit) {
    val context=LocalContext.current
    val repo=app.repository
    val state by repo.state.collectAsStateWithLifecycle()
    val ready by repo.ready.collectAsStateWithLifecycle()
    val failure by repo.failure.collectAsStateWithLifecycle()
    val account=remember { YandexAccount(context) }
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val preferences=remember { context.getSharedPreferences("bot-handoff",Context.MODE_PRIVATE) }
    val scope=rememberCoroutineScope()
    val snackbar=remember { SnackbarHostState() }
    val diskSettings=remember { BringIntoViewRequester() }
    var configExported by remember { mutableStateOf(preferences.getBoolean("exported",false)) }
    var mobileExchange by remember { mutableStateOf(false) }
    var confirmMobileExchange by remember { mutableStateOf(false) }
    var groupInvite by rememberSaveable { mutableStateOf<String?>(null) }
    val exchangeEnabled = !configExported || mobileExchange
    var setupDisk by rememberSaveable { mutableStateOf(false) }
    var editing by rememberSaveable { mutableStateOf(false) }
    var exchange by rememberSaveable { mutableStateOf(false) }
    var signedIn by remember { mutableStateOf<Boolean?>(null) }
    val diskConfigured = state.diskUrl.isNotBlank()
    val diskSignInRequired = diskConfigured && signedIn == false
    var name by rememberSaveable { mutableStateOf("") }
    var status by rememberSaveable { mutableStateOf("") }
    var avatarDraft by remember { mutableStateOf<String?>(null) }
    var loadingAvatar by remember { mutableStateOf(false) }
    var exportGroup by remember { mutableStateOf<String?>(null) }
    var importUri by remember { mutableStateOf<android.net.Uri?>(null) }
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    var pendingPassword by remember { mutableStateOf<CharArray?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun action(block:suspend ()->Unit) {
        scope.launch {
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { snackbar.showSnackbar(e.message ?: "Не удалось выполнить действие") }
        }
    }
    val photoPicker=rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if(uri!=null) action {
            loadingAvatar=true
            try { avatarDraft=repo.avatarImage(uri) }
            finally { loadingAvatar=false }
        }
    }
    val importPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null) { password=""; importUri=uri }
    }
    val save=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val secret=pendingPassword
        pendingPassword=null
        val group=exportGroup
        exportGroup=null
        if(uri!=null && secret!=null && group!=null) action {
            busy=true
            try {
                repo.exportRouterBot(uri,group,secret)
                val message=if(configExported) "Новый файл для роутера сохранён"
                    else "Файл сохранён. Теперь бот может работать на роутере"
                configExported=true
                mobileExchange=false
                preferences.edit().putBoolean("exported",true).apply()
                snackbar.showSnackbar(message)
            } finally { busy=false; secret.fill('0') }
        } else secret?.fill('0')
    }
    LaunchedEffect(invitation) {
        if (invitation != null && groupJoinAddress(invitation) != null) {
            groupInvite = invitation
            invitationHandled()
        }
    }
    LaunchedEffect(lifecycle,ready,state.diskUrl,exchangeEnabled) {
        if(!ready) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(true) {
                signedIn=try { account.isSignedIn() } catch(e:CancellationException) { throw e } catch(_:Exception) { false }
                if(signedIn == true && diskConfigured && exchangeEnabled) {
                    try {
                        app.publicGroupJoin.refresh()
                        app.disk.syncOnce()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Diagnostics.warning { "Bot exchange delayed: ${e.javaClass.simpleName}" }
                    }
                }
                delay(8_000)
            }
        }
    }
    Scaffold(snackbarHost={ SnackbarHost(snackbar) }) { insets ->
        Column(Modifier.fillMaxSize().padding(insets).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement=Arrangement.spacedBy(16.dp)) {
            Text("Submarine Bot",style=MaterialTheme.typography.headlineLarge)
            AnimatedContent(ready && state.profileComplete,transitionSpec={fadeIn() togetherWith fadeOut()},label="Bot profile") { complete ->
                Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    if(!ready) {
                        failure?.let { Text(it,color=MaterialTheme.colorScheme.error) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else if(!complete || editing) {
                        Text(if(complete) "Профиль бота" else "Добро пожаловать на борт, Bot",style=MaterialTheme.typography.titleLarge)
                        val photo=avatarDraft ?: state.avatar
                        Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally,
                            verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            Avatar(name,photo=photo,size=84.dp)
                            FilledTonalButton(enabled=!loadingAvatar,onClick={
                                photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                            }) { Text(if(photo.isEmpty()) "Выбрать аватар" else "Сменить аватар") }
                            androidx.compose.animation.AnimatedVisibility(photo.isNotEmpty()) {
                                TextButton(enabled=!loadingAvatar,onClick={avatarDraft=""}) { Text("Убрать аватар") }
                            }
                            androidx.compose.animation.AnimatedVisibility(loadingAvatar) {
                                LinearProgressIndicator(Modifier.width(100.dp))
                            }
                        }
                        OutlinedTextField(name,{name=it.take(32)},label={Text("Имя бота")},singleLine=true,modifier=Modifier.fillMaxWidth())
                        OutlinedTextField(status,{status=it.take(80)},label={Text("Статус")},modifier=Modifier.fillMaxWidth())
                        Button(enabled=name.isNotBlank() && !loadingAvatar,onClick={action {
                            if(complete) repo.profile(name,status,avatarDraft) else repo.finishProfileWithAvatar(name,status,avatarDraft.orEmpty())
                            avatarDraft=null
                            editing=false
                        }}) { Text(if(complete) "Сохранить профиль" else "Создать профиль") }
                        if(!complete) FilledTonalButton(enabled=!busy,onClick={importPicker.launch(arrayOf("*/*"))}) {
                            Text("Восстановить из файла для роутера")
                        }
                    } else {
                        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            Avatar(state.name,photo=state.avatar)
                            Text(state.name,style=MaterialTheme.typography.titleLarge)
                        }
                        if(state.status.isNotBlank()) Text(state.status)
                        FilledTonalButton(onClick={name=state.name; status=state.status; avatarDraft=null; editing=true}) { Text("Изменить профиль") }
                    }
                }
            }
            if(ready && state.profileComplete) {
                Column(Modifier.bringIntoViewRequester(diskSettings)) {
                    if (exchangeEnabled && diskSignInRequired) {
                        Text(
                            "Обмен приостановлен. Войдите в Яндекс Диск заново, чтобы получать заявки и сообщения.",
                            modifier = Modifier.padding(bottom = 8.dp),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    FilledTonalButton(onClick = { setupDisk = !setupDisk }) {
                        Text(when {
                            setupDisk -> "Свернуть настройки Диска"
                            diskSignInRequired -> "Войти в Яндекс Диск"
                            else -> "Настроить Яндекс Диск"
                        })
                    }
                    androidx.compose.animation.AnimatedVisibility(setupDisk,
                        enter=expandVertically(tween(220))+fadeIn(tween(180)),
                        exit=shrinkVertically(tween(220))+fadeOut(tween(180))) {
                        Box(Modifier.padding(top=16.dp)) { YandexSetup(botSetup=true,onSignedIn={signedIn=true}) }
                    }
                }
                FilledTonalButton(enabled=state.diskUrl.isNotBlank(),onClick={exchange=true}) { Text("Обменяться ключами с администратором") }
                if (configExported) {
                    Text(when {
                        !mobileExchange -> "Обмен на телефоне остановлен после экспорта"
                        !diskConfigured -> "Настройте Яндекс Диск для обмена на телефоне"
                        signedIn == null -> "Проверяем вход в Яндекс Диск"
                        signedIn == false -> "Обмен на телефоне приостановлен"
                        else -> "Обмен выполняется на телефоне"
                    })
                    OutlinedButton(onClick = {
                        if (mobileExchange) mobileExchange = false else confirmMobileExchange = true
                    }) { Text(if (mobileExchange) "Остановить обмен на телефоне" else "Возобновить обмен на телефоне") }
                }
                state.outgoingGroupJoins.filter { join -> state.groups.none { it.id == join.descriptor.group && !it.invited } }.forEach { join ->
                    Text("${join.descriptor.title} · " + when {
                        join.declined -> "заявка отклонена"
                        join.submitted -> "заявка отправлена, ожидаем ответа"
                        else -> "заявка ожидает отправки"
                    })
                }
                state.groups.filter { !it.closed && it.admin!=repo.identity.id }.forEach { group ->
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            Text(group.title,style=MaterialTheme.typography.titleMedium)
                            if(group.invited) {
                                val waiting=state.events.any { event ->
                                    event.origin==repo.identity.id && event.chatId==group.admin && event.isGroupWire("join") &&
                                        runCatching { codec.decodeFromString(GroupWire.serializer(),event.text).group==group.id }.getOrDefault(false)
                                }
                                AnimatedContent(waiting,modifier=Modifier.fillMaxWidth(),
                                    transitionSpec={fadeIn() togetherWith fadeOut()},label="Group invitation") { awaitingConfirmation ->
                                    if(awaitingConfirmation) {
                                        Row(Modifier.fillMaxWidth().padding(vertical=10.dp),
                                            verticalAlignment=Alignment.CenterVertically,
                                            horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                                            CircularProgressIndicator(Modifier.size(18.dp),strokeWidth=2.dp)
                                            Text("Ожидаем подтверждения",Modifier.weight(1f),style=MaterialTheme.typography.bodyMedium)
                                        }
                                    } else {
                                        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),
                                            verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                            Button(enabled=exchangeEnabled && !waiting,onClick={action { repo.groupAction(group.id,"join"); app.disk.syncOnce() }}) {
                                                Text("Принять приглашение")
                                            }
                                            TextButton(enabled=exchangeEnabled && !waiting,onClick={action { repo.groupAction(group.id,"leave"); app.disk.syncOnce() }}) {
                                                Text("Отклонить",maxLines=1)
                                            }
                                        }
                                    }
                                }
                            } else if(repo.identity.id in group.members) {
                                Text("Вступление подтверждено")
                                group.pendingContactApplicants().forEach { applicant ->
                                    key(applicant) {
                                        var deciding by remember { mutableStateOf(false) }
                                        Text(
                                            stringResource(LocalizedStrings.group_contact_request_from, group.contactApplicantName(applicant)),
                                            style = MaterialTheme.typography.titleSmall
                                        )
                                        GroupJoinDecisionButtons(enabled = exchangeEnabled && !busy && !deciding, contact = true) { accept ->
                                            deciding = true
                                            action {
                                                try {
                                                    if (accept) repo.groupContact(group.id, applicant, accept = true)
                                                    else repo.declineGroupContact(group.id, applicant)
                                                    app.disk.syncOnce()
                                                } finally {
                                                    deciding = false
                                                }
                                            }
                                        }
                                    }
                                }
                                Button(enabled=signedIn == true && !busy,onClick={password=""; confirmation=""; exportGroup=group.id}) {
                                    Text(if(configExported) "Повторить экспорт" else "Экспортировать для роутера")
                                }
                                if(signedIn == false && !(exchangeEnabled && diskSignInRequired)) {
                                    FilledTonalButton(onClick={
                                        setupDisk=true
                                        scope.launch { diskSettings.bringIntoView() }
                                    }) { Text("Войти в Яндекс Диск для экспорта") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (confirmMobileExchange) AlertDialog(
        onDismissRequest = { confirmMobileExchange = false },
        title = { Text("Перенести обмен на телефон?") },
        text = { Text("Сначала остановите экземпляр этого бота на роутере. Два устройства с одним профилем могут одновременно обработать одну доставку.") },
        confirmButton = { Button(onClick = { confirmMobileExchange = false; mobileExchange = true }) { Text("Роутер остановлен") } },
        dismissButton = { TextButton(onClick = { confirmMobileExchange = false }) { Text("Отмена") } }
    )
    if (ready && state.profileComplete) groupInvite?.let { url ->
        GroupLinkGuestDialog(url, state.diskUrl.isNotBlank() && exchangeEnabled, app.publicGroupJoin,
            close = { groupInvite = null },
            openDisk = {
                groupInvite = null
                if (!exchangeEnabled) confirmMobileExchange = true else setupDisk = true
            },
            submitted = { groupInvite = null })
    }
    if(ready && state.profileComplete && state.diskUrl.isNotBlank() && (exchange || invitation?.let { groupJoinAddress(it) == null } == true)) {
        fun close() { exchange=false; invitationHandled() }
        InviteDialog(repo,invitation,true,onClose=::close,
            copy={ context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Submarine Bot",it)) },
            share={context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type="text/plain"; putExtra(Intent.EXTRA_TEXT,repo.invitation())
            },null))},
            add={value,host -> action { repo.addPeer(value,host); close() }},requestViaGroup={_,_,_->},
            openGroupLink={ url -> if (groupJoinAddress(url)!=null) { close(); groupInvite=url } })
    }
    importUri?.let { uri ->
        AlertDialog(onDismissRequest={if(!busy) { importUri=null; password="" }},
            title={Text("Восстановить профиль бота")},
            text={OutlinedTextField(password,{password=it},label={Text("Пароль файла")},
                visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=!busy)},
            confirmButton={Button(enabled=!busy && password.length>=10,onClick={
                val secret=password.toCharArray()
                password=""
                busy=true
                action {
                    try {
                        repo.importRouterBot(uri,secret)
                        configExported=true
                        preferences.edit().putBoolean("exported",true).apply()
                        importUri=null
                        snackbar.showSnackbar("Профиль восстановлен. Обновите вход в Яндекс")
                    } finally { secret.fill('0'); busy=false }
                }
            }) { Text("Восстановить") }},
            dismissButton={FilledTonalButton(enabled=!busy,onClick={importUri=null; password=""}) { Text("Отмена") }})
    }
    if(exportGroup!=null && pendingPassword==null) AlertDialog(
        onDismissRequest={exportGroup=null; password=""; confirmation=""},
        title={Text(if(configExported) "Повторный экспорт" else "Файл для роутера")},
        text={Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("В файле будут ключи бота и доступ к его Диску. Для защиты задайте пароль от 10 символов.")
            if(configExported) Text("Замените файл профиля на роутере новым. Чтобы сохранить текущую настройку запуска, используйте прежний пароль.")
            OutlinedTextField(password,{password=it},label={Text("Пароль")},visualTransformation=PasswordVisualTransformation(),singleLine=true)
            OutlinedTextField(confirmation,{confirmation=it},label={Text("Повторите пароль")},visualTransformation=PasswordVisualTransformation(),singleLine=true)
        }},
        confirmButton={Button(enabled=password.length>=10 && password==confirmation,onClick={
            pendingPassword=password.toCharArray(); password=""; confirmation=""; save.launch("submarine-bot.sbot")
        }) { Text("Сохранить файл") }},
        dismissButton={FilledTonalButton(onClick={exportGroup=null; password=""; confirmation=""}) { Text("Отмена") }}
    )
}
