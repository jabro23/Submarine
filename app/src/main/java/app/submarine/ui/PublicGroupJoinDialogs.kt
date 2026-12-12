package app.submarine.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.GroupAdd
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.submarine.core.*
import app.submarine.net.GroupJoinPreview
import app.submarine.net.GroupJoinHealthError
import app.submarine.net.PublicGroupJoinClient
import app.submarine.net.PythonAnywhereGroupInstaller
import app.submarine.net.pythonAnywherePanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.security.SecureRandom

private enum class ReceiverSetupMode { AUTOMATIC, MANUAL_HOSTING, OWN_SERVER }
private enum class InvitationAction { PRIMARY, SECONDARY, DESTRUCTIVE }

@Composable internal fun GroupLinkAdminDialog(
    group:SubGroup,links:List<PublicGroupLink>,client:PublicGroupJoinClient,close:()->Unit,
    receiverOrigin:String?=null,renewalDays:Map<String,Long> = emptyMap(),
    provisionKeys:Map<String,String> = emptyMap()
) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val requests by client.pending.collectAsState()
    val now by produceState(System.currentTimeMillis()/1000) {
        while(true) { delay(1000); value=System.currentTimeMillis()/1000 }
    }
    val draft=links.lastOrNull { it.creating }
    val active=links.lastOrNull { it.active(now) }
    val today=Instant.ofEpochSecond(now).atZone(ZoneId.systemDefault()).toLocalDate()
    var origin by remember(receiverOrigin) { mutableStateOf(groupJoinAddress((draft ?: active)?.url.orEmpty())?.origin
        ?: receiverOrigin ?: groupJoinAddress(links.lastOrNull()?.url.orEmpty())?.origin.orEmpty()) }
    var provision by remember { mutableStateOf("") }
    val savedProvision=provisionKeys[origin].orEmpty()
    var duration by remember { mutableStateOf(GroupLinkDuration.entries.firstOrNull { it.id==draft?.duration } ?: GroupLinkDuration.WEEK) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var askingToRevoke by remember { mutableStateOf(false) }
    var setup by remember(group.id) { mutableStateOf(false) }
    var setupMode by remember(group.id) { mutableStateOf(ReceiverSetupMode.AUTOMATIC) }
    var setupOrigin by remember(group.id) { mutableStateOf("") }
    var setupKey by remember(group.id) { mutableStateOf("") }
    var setupCheckError by remember(setupOrigin) { mutableStateOf<GroupJoinHealthError?>(null) }
    var receiverCheck by remember(origin) { mutableStateOf<Result<String>?>(null) }
    var receiverRetry by remember(origin) { mutableIntStateOf(0) }
    fun leaveSetup() {
        setup=false
        setupKey=""
        setupCheckError=null
        error=null
    }
    fun openSetup() {
        setupOrigin=receiverOrigin ?: origin
        setupMode=if(setupOrigin.isNotBlank() && pythonAnywherePanel(setupOrigin)==null)
            ReceiverSetupMode.OWN_SERVER else ReceiverSetupMode.AUTOMATIC
        setupCheckError=null
        error=null
        setup=true
    }
    fun retryReceiver() {
        receiverCheck=null
        receiverRetry++
    }
    val qr by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null,active?.url) {
        value=active?.url?.let { url ->
            withContext(Dispatchers.Default) { invitationQrBitmap(groupJoinAppLink(url),false).asImageBitmap() }
        }
    }
    fun run(job:suspend ()->Unit) {
        if(busy) return
        busy=true
        error=null
        scope.launch {
            try { job() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { error=groupJoinError(e) }
            finally { busy=false }
        }
    }
    fun installHosting(name:String,token:String,europe:Boolean)=run {
        val installed=PythonAnywhereGroupInstaller(context.assets).install(name,token,europe)
        setupOrigin=installed.origin
        repeat(4) { attempt ->
            try {
                origin=client.configureReceiver(group.id,installed.origin,installed.provision,installed.renewalDay)
                leaveSetup()
                return@run
            } catch(e:CancellationException) {
                throw e
            } catch(e:Exception) {
                if(attempt==3) throw e
                delay(1800)
            }
        }
    }
    LaunchedEffect(group.id) { run { client.refresh(group.id) } }
    LifecycleResumeEffect(origin,receiverRetry) {
        val check=if(origin.isBlank()) null else scope.launch {
            receiverCheck=null
            receiverCheck=try {
                Result.success(client.checkReceiver(origin))
            } catch(e:CancellationException) {
                throw e
            } catch(e:Exception) {
                Result.failure(e)
            }
        }
        onPauseOrDispose { check?.cancel() }
    }
    FrostedAlertDialog(onDismissRequest={ if(!busy) { if(setup) leaveSetup() else close() } },
        title={Text("Ссылка на вступление")},
        icon={Icon(Icons.Outlined.Link,null)},
        modifier=Modifier.systemBarsPadding().imePadding(),
        properties=DialogProperties(decorFitsSystemWindows=false),
        text={
            AnimatedContent(setup,label="Настройки приглашений",modifier=Modifier.fillMaxWidth(),transitionSpec={
                (fadeIn(tween(220)) togetherWith fadeOut(tween(180))).using(
                    SizeTransform(clip=true) { _,_ -> tween(240) })
            }) { settings ->
                val scroll=rememberScrollState()
                Column(Modifier.fillMaxWidth().heightIn(max=530.dp).verticalEdgeFade(scroll).verticalScroll(scroll),
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    if(settings) {
                        GroupReceiverSetup(group.title,setupMode,{setupMode=it},setupOrigin,{setupOrigin=it;error=null},
                            setupKey,{setupKey=it},busy,
                            showError={error=it},installHosting=::installHosting) {
                            val server=runCatching { groupJoinOrigin(setupOrigin) }.getOrNull()
                            val panel=server?.let(::pythonAnywherePanel)
                            if(server!=null && panel!=null) {
                                PythonAnywhereRenewal(panel,today,renewalDays[server],busy) { day ->
                                    run { client.saveReceiverRenewal(group.id,server,day) }
                                }
                            }
                            if(server!=null && server==origin) ReceiverHealthStatus(receiverCheck,::retryReceiver)
                        }
                        setupCheckError?.let { ReceiverHealthProblem(it) }
                    } else {
                        if(origin.isNotBlank()) {
                            ReceiverHealthStatus(receiverCheck,::retryReceiver)
                        }
                        if(active!=null) {
                            Column(verticalArrangement=Arrangement.spacedBy(3.dp)) {
                                Text(if(active.expires==null) "Срок действия" else "Действует до:",
                                    maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis,
                                    style=MaterialTheme.typography.labelMedium)
                                Text(groupLinkExpiryValue(active.expires),maxLines=1,softWrap=false,
                                    overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                            }
                            Box(Modifier.align(Alignment.CenterHorizontally).size(174.dp).clip(RoundedCornerShape(18.dp))
                                .background(Color.White).padding(10.dp)) {
                                qr?.let { image ->
                                    InvitationQrImage(image,"QR-код приглашения",Modifier.fillMaxSize())
                                }
                            }
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                InvitationButton("Копировать",modifier=Modifier.weight(1f),enabled=!busy,onClick={
                                    context.getSystemService(ClipboardManager::class.java)
                                        .setPrimaryClip(ClipData.newPlainText("Submarine",groupJoinAppLink(active.url)))
                                })
                                InvitationButton("Поделиться",modifier=Modifier.weight(1f),enabled=!busy,onClick={
                                    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                        type="text/plain"
                                        putExtra(Intent.EXTRA_TEXT,groupJoinAppLink(active.url))
                                    },null))
                                })
                            }
                            InvitationButton("Копировать ссылку для браузера",Modifier.fillMaxWidth(),enabled=!busy) {
                                context.getSystemService(ClipboardManager::class.java)
                                    .setPrimaryClip(ClipData.newPlainText("Submarine",active.url))
                            }
                            if(askingToRevoke) {
                                Text("Отозвать ссылку? Новые заявки перестанут поступать.")
                                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    InvitationButton("Отмена",enabled=!busy) { askingToRevoke=false }
                                    InvitationButton("Отозвать",enabled=!busy,action=InvitationAction.DESTRUCTIVE) {
                                        run { client.revoke(active); askingToRevoke=false }
                                    }
                                }
                            } else InvitationButton("Отозвать ссылку",Modifier.fillMaxWidth(),enabled=!busy,
                                action=InvitationAction.DESTRUCTIVE) { askingToRevoke=true }
                        } else {
                            if(origin.isBlank()) {
                                SettingsHint("Сначала подключите сервер приглашений. Он будет принимать заявки, даже когда телефон офлайн.")
                            } else {
                                SettingsHint("Сервер приглашений: $origin")
                                Text("Срок действия",style=MaterialTheme.typography.titleSmall)
                                InvitationOptionsRow {
                                    GroupLinkDuration.entries.forEach { period ->
                                        FilterChip(selected=duration==period,onClick={duration=period},enabled=draft==null && !busy,
                                            label={Text(period.label(),maxLines=1,softWrap=false)})
                                    }
                                }
                                if(savedProvision.isBlank()) {
                                    OutlinedTextField(provision,{provision=it},label={Text("Ключ создания ссылок")},
                                        singleLine=true,visualTransformation=PasswordVisualTransformation(),
                                        shape=RoundedCornerShape(16.dp),modifier=Modifier.fillMaxWidth(),enabled=!busy)
                                }
                                InvitationButton(if(draft==null) "Создать ссылку" else "Повторить создание",
                                    modifier=Modifier.fillMaxWidth(),action=InvitationAction.PRIMARY,onClick={run {
                                    client.create(group.id,origin,duration,provision.trim().ifBlank { savedProvision })
                                    provision=""
                                }},enabled=!busy && (provision.isNotBlank() || savedProvision.isNotBlank()))
                            }
                        }
                        if(draft==null) {
                            InvitationButton("Настроить сервер приглашений",Modifier.fillMaxWidth(),enabled=!busy,
                                action=if(origin.isBlank()) InvitationAction.PRIMARY else InvitationAction.SECONDARY,onClick=::openSetup)
                        }
                        if(links.any { !it.creating }) {
                            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                                    Text("Заявки",modifier=Modifier.weight(1f),style=MaterialTheme.typography.titleMedium)
                                    InvitationButton("Обновить",enabled=!busy) { run { client.refresh(group.id) } }
                            }
                            val awaiting=requests[group.id].orEmpty()
                            if(awaiting.isEmpty()) SettingsHint("Ожидающих заявок нет")
                            for(request in awaiting) key(request.url,request.request) {
                                val shape=RoundedCornerShape(20.dp)
                                Surface(Modifier.fillMaxWidth(),shape=shape,
                                    color=MaterialTheme.colorScheme.surfaceContainerHighest) {
                                    Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                                        Text(request.guest.name,style=MaterialTheme.typography.titleSmall)
                                        Text(request.guest.fingerprint.take(12),style=MaterialTheme.typography.labelSmall,
                                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                                        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                            FilledTonalButton(onClick={run { client.decide(group.id,request,false) }},
                                                enabled=!busy,modifier=Modifier.weight(1f)) { Text("Отклонить") }
                                            Button(onClick={run { client.decide(group.id,request,true) }},
                                                enabled=!busy,modifier=Modifier.weight(1f)) { Text("Одобрить") }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    GroupJoinFeedback(busy,error)
                }
            }
        },confirmButton={
            if(setup) {
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.End)) {
                    InvitationButton("Назад",enabled=!busy,onClick=::leaveSetup)
                    if(setupMode!=ReceiverSetupMode.AUTOMATIC) {
                        InvitationButton("Проверить и сохранить",Modifier.weight(1f),
                            enabled=setupOrigin.isNotBlank() && !busy,action=InvitationAction.PRIMARY) {
                            run {
                                setupCheckError=null
                                try {
                                    origin=client.configureReceiver(group.id,setupOrigin)
                                } catch(e:GroupJoinHealthError) {
                                    setupCheckError=e
                                    return@run
                                }
                                if(setupKey.isNotEmpty()) provision=setupKey
                                leaveSetup()
                            }
                        }
                    }
                }
            } else InvitationButton("Готово",enabled=!busy,action=InvitationAction.PRIMARY,onClick=close)
        })
}

@Composable private fun InvitationButton(label:String,modifier:Modifier=Modifier,enabled:Boolean=true,
    action:InvitationAction=InvitationAction.SECONDARY,onClick:()->Unit) {
    val scheme=MaterialTheme.colorScheme
    val (background,foreground)=when(action) {
        InvitationAction.PRIMARY -> scheme.primary to scheme.onPrimary
        InvitationAction.SECONDARY -> androidx.compose.ui.graphics.lerp(scheme.surface,scheme.primary,.23f) to scheme.onSurface
        InvitationAction.DESTRUCTIVE -> scheme.error to scheme.onError
    }
    Button(onClick,modifier,enabled,shape=RoundedCornerShape(16.dp),
        colors=ButtonDefaults.buttonColors(containerColor=background,contentColor=foreground,
            disabledContainerColor=background.copy(alpha=.44f),disabledContentColor=foreground.copy(alpha=.72f)),
        contentPadding=PaddingValues(horizontal=10.dp,vertical=8.dp)) {
        Text(label,maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
    }
}

@Composable private fun InvitationOptionsRow(content:@Composable RowScope.()->Unit) {
    val scroll=rememberScrollState()
    Row(Modifier.fillMaxWidth().horizontalEdgeFade(scroll).horizontalScroll(scroll),
        horizontalArrangement=Arrangement.spacedBy(6.dp),content=content)
}

@Composable private fun ReceiverHealthStatus(check:Result<String>?,retry:()->Unit) {
    val failure=check?.exceptionOrNull()
    Column {
        Text(when {
            check==null -> "Проверяем сервер…"
            failure!=null -> "Сервер недоступен"
            else -> "Сервер доступен"
        },maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
        InvitationButton("Проверить ещё раз",enabled=check!=null,onClick=retry)
        if(failure!=null) ReceiverHealthProblem(failure)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun PythonAnywhereRenewal(panel:String,today:LocalDate,renewalDay:Long?,busy:Boolean,save:(Long?)->Unit) {
    val uriHandler=LocalUriHandler.current
    var pickerOpen by remember(panel) { mutableStateOf(false) }
    var browserFailed by remember(panel) { mutableStateOf(false) }
    val date=renewalDay?.let(LocalDate::ofEpochDay)
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHighest) {
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("Продление PythonAnywhere",style=MaterialTheme.typography.titleSmall)
            if(date==null) {
                SettingsHint("Посмотрите дату в разделе Web у своего сайта и сохраните её здесь.")
            } else {
                val days=date.toEpochDay()-today.toEpochDay()
                val countdown=when {
                    days<0 -> "Срок по сохранённой дате прошёл"
                    days==0L -> "Продление сегодня"
                    else -> "До продления: $days дн."
                }
                Text(countdown,color=if(days<=3) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                Text(date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG)),style=MaterialTheme.typography.bodyMedium)
                SettingsHint("После продления обновите дату из панели Web.")
            }
            InvitationButton("Открыть панель Web",Modifier.fillMaxWidth()) {
                try { uriHandler.openUri(panel) }
                catch(_:IllegalArgumentException) { browserFailed=true }
            }
            if(browserFailed) SettingsHint("Откройте в браузере $panel")
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                InvitationButton(if(date==null) "Указать дату" else "Изменить дату",Modifier.weight(1.55f),
                    enabled=!busy) { pickerOpen=true }
                if(date!=null) InvitationButton("Убрать",Modifier.weight(1f),enabled=!busy) { save(null) }
            }
        }
    }
    if(pickerOpen) {
        val selected=(date ?: today).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli()
        val picker=rememberDatePickerState(initialSelectedDateMillis=selected)
        DatePickerDialog(onDismissRequest={pickerOpen=false},confirmButton={
            TextButton(enabled=picker.selectedDateMillis!=null && !busy,onClick={
                picker.selectedDateMillis?.let { save(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()) }
                pickerOpen=false
            }) { Text("Сохранить") }
        },dismissButton={TextButton(onClick={pickerOpen=false}) { Text("Отмена") }}) {
            DatePicker(picker,title={Text("Дата продления",modifier=Modifier.padding(16.dp))},showModeToggle=false)
        }
    }
}

@Composable private fun ReceiverHealthProblem(failure:Throwable) {
    val uriHandler=LocalUriHandler.current
    val panel=(failure as? GroupJoinHealthError)?.hostingPanel
    var browserFailed by remember(panel) { mutableStateOf(false) }
    Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHighest) {
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text(groupJoinError(failure),color=MaterialTheme.colorScheme.onSurface)
            if(panel!=null) {
                SettingsHint("В разделе Web выберите свой сайт и нажмите Run until…. Если сайт только создан, завершите установку.")
                InvitationButton("Открыть Web для продления",Modifier.fillMaxWidth()) {
                    try { uriHandler.openUri(panel) }
                    catch(_:IllegalArgumentException) { browserFailed=true }
                }
                if(browserFailed) SettingsHint("Откройте в браузере $panel")
            }
        }
    }
}

@Composable private fun GroupReceiverSetup(
    groupTitle:String,mode:ReceiverSetupMode,selectMode:(ReceiverSetupMode)->Unit,
    origin:String,editOrigin:(String)->Unit,key:String,editKey:(String)->Unit,busy:Boolean,
    showError:(String)->Unit,installHosting:(String,String,Boolean)->Unit,receiverStatus:@Composable ()->Unit
) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val focus=LocalFocusManager.current
    var guide by remember { mutableStateOf(origin.isBlank() || origin.startsWith("http://")) }
    var newAccount by remember { mutableStateOf(false) }
    var europe by remember { mutableStateOf(origin.contains(".eu.pythonanywhere.com",ignoreCase=true)) }
    var accountName by remember { mutableStateOf("") }
    var apiToken by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    LaunchedEffect(status) { if(status.isNotEmpty()) { delay(1600); status="" } }
    val clipboard=context.getSystemService(ClipboardManager::class.java)
    val saveInstaller=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if(uri!=null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.assets.open("submarine-invites.pyz").use { input ->
                        checkNotNull(context.contentResolver.openOutputStream(uri)).use { output -> input.copyTo(output) }
                    }
                }
                status="Файл установки сохранён"
            } catch(e:CancellationException) {
                throw e
            } catch(_:Exception) {
                showError("Не удалось сохранить файл установки")
            }
        }
    }
    Text("Сервер приглашений",style=MaterialTheme.typography.titleMedium)
    SettingsHint(groupTitle)
    receiverStatus()
    InvitationOptionsRow {
        FilterChip(selected=mode!=ReceiverSetupMode.OWN_SERVER,enabled=!busy,
            onClick={selectMode(ReceiverSetupMode.AUTOMATIC)},label={Text("PythonAnywhere")})
        FilterChip(selected=mode==ReceiverSetupMode.OWN_SERVER,enabled=!busy,
            onClick={selectMode(ReceiverSetupMode.OWN_SERVER)},label={Text("Свой сервер")})
    }
    Column(Modifier.fillMaxWidth()) {
        InvitationButton(if(guide) "Свернуть инструкцию" else "Показать инструкцию",
            Modifier.fillMaxWidth()) { guide=!guide }
        AnimatedVisibility(guide,
            enter=expandVertically(tween(220),expandFrom=Alignment.Top)+fadeIn(tween(180)),
            exit=shrinkVertically(tween(220),shrinkTowards=Alignment.Top)+fadeOut(tween(180))) {
            Surface(Modifier.padding(top=6.dp).fillMaxWidth(),shape=RoundedCornerShape(20.dp),
                color=MaterialTheme.colorScheme.surfaceContainerHighest) {
                Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    when(mode) {
                        ReceiverSetupMode.AUTOMATIC -> {
                            Text(if(newAccount) "Выберите Start running Python online, затем Create a Beginner account. Подтвердите почту и войдите."
                                else "В Account → API token скопируйте токен. Если его ещё нет, нажмите Create a new API token.")
                            SettingsHint("Сервер принимает зашифрованные заявки, пока телефон офлайн. Бесплатный сайт продлевается в разделе Web.")
                        }
                        ReceiverSetupMode.MANUAL_HOSTING ->
                            Text("Загрузите файл установки в домашнюю папку через Files. В Consoles → Bash выполните скопированную команду и следуйте подсказкам.")
                        ReceiverSetupMode.OWN_SERVER ->
                            Text("Установите серверный комплект Submarine на OpenWrt или другой сервер. Для приглашений из интернета нужен HTTPS-адрес. Скопируйте ключ в закрытые настройки сервера.")
                    }
                }
            }
        }
    }
    if(mode==ReceiverSetupMode.AUTOMATIC) {
        InvitationOptionsRow {
            FilterChip(selected=!newAccount,onClick={newAccount=false},label={Text("Уже есть аккаунт")})
            FilterChip(selected=newAccount,onClick={newAccount=true},label={Text("Создать аккаунт")})
        }
        InvitationButton(if(newAccount) "Открыть регистрацию" else "Войти в PythonAnywhere",
            Modifier.fillMaxWidth(),enabled=!busy) {
            val address=if(newAccount) "https://www.pythonanywhere.com/"
                else if(europe) "https://eu.pythonanywhere.com/account/#api_token"
                else "https://www.pythonanywhere.com/account/#api_token"
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(address)))
            } catch(_:android.content.ActivityNotFoundException) {
                showError("Откройте pythonanywhere.com в браузере")
            }
        }
        OutlinedTextField(accountName,{accountName=it},label={Text("Имя аккаунта")},singleLine=true,
            shape=RoundedCornerShape(16.dp),modifier=Modifier.fillMaxWidth(),enabled=!busy)
        OutlinedTextField(apiToken,{apiToken=it},label={Text("API-токен")},singleLine=true,
            visualTransformation=PasswordVisualTransformation(),shape=RoundedCornerShape(16.dp),
            modifier=Modifier.fillMaxWidth(),enabled=!busy)
        FilterChip(selected=europe,onClick={europe=!europe},enabled=!busy,label={Text("Европейский аккаунт (EU)")})
        InvitationButton("Установить автоматически",Modifier.fillMaxWidth(),
            enabled=!busy && accountName.isNotBlank() && apiToken.isNotBlank(),action=InvitationAction.PRIMARY) {
            installHosting(accountName,apiToken,europe)
            apiToken=""
        }
        InvitationButton("Ручная установка",Modifier.fillMaxWidth(),enabled=!busy) {
            selectMode(ReceiverSetupMode.MANUAL_HOSTING)
        }
    } else {
        if(mode==ReceiverSetupMode.MANUAL_HOSTING) {
            InvitationButton("Сохранить файл установки",Modifier.fillMaxWidth(),enabled=!busy) {
                saveInstaller.launch("submarine-invites.pyz")
            }
            InvitationButton("Скопировать команду",Modifier.fillMaxWidth(),enabled=!busy) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Установка Submarine","python3.13 ~/submarine-invites.pyz"))
                status="Команда скопирована"
            }
        }
        InvitationButton(if(key.isEmpty()) "Сгенерировать ключ" else "Скопировать ключ",
            Modifier.fillMaxWidth(),enabled=!busy) {
            val secret=key.ifEmpty {
                groupJoinBase64(ByteArray(32).also { SecureRandom().nextBytes(it) }).also(editKey)
            }
            clipboard.setPrimaryClip(ClipData.newPlainText("Ключ сервера приглашений",secret).apply {
                description.extras=android.os.PersistableBundle().apply {
                    putBoolean("android.content.extra.IS_SENSITIVE",true)
                }
            })
            status="Ключ скопирован"
        }
        AnimatedVisibility(status.isNotEmpty()) { SettingsHint(status) }
        OutlinedTextField(origin,editOrigin,label={Text("HTTPS-адрес сервера")},
            placeholder={Text("https://адрес-сервера")},singleLine=true,
            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Uri,imeAction=ImeAction.Done),
            keyboardActions=KeyboardActions(onDone={focus.clearFocus()}),
            enabled=!busy,shape=RoundedCornerShape(16.dp),modifier=Modifier.fillMaxWidth())
    }
}

@Composable internal fun GroupLinkGuestDialog(url:String,diskReady:Boolean,client:PublicGroupJoinClient,close:()->Unit,
    openDisk:()->Unit,submitted:(String)->Unit) {
    val scope=rememberCoroutineScope()
    var preview by remember(url) { mutableStateOf<GroupJoinPreview?>(null) }
    var busy by remember(url) { mutableStateOf(false) }
    var error by remember(url) { mutableStateOf<String?>(null) }
    fun run(action:suspend ()->Unit) {
        if(busy) return
        busy=true
        error=null
        scope.launch {
            try { action() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { error=groupJoinError(e) }
            finally { busy=false }
        }
    }
    FrostedAlertDialog(onDismissRequest={if(!busy) close()},title={Text("Приглашение в группу")},
        icon={Icon(Icons.Outlined.GroupAdd,null)},
        text={
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                AnimatedContent(preview,label="Групповое приглашение") { current ->
                    if(current==null) {
                        val origin=groupJoinAddress(url)?.origin.orEmpty()
                        Text("Проверить ссылку на приёмнике $origin?")
                    } else Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text(current.descriptor.title,style=MaterialTheme.typography.titleLarge)
                        Text("Администратор: ${current.descriptor.admin.name}")
                        SettingsHint("Заявку рассмотрит администратор. Группа откроется после подтверждения вступления.")
                        if(!diskReady) SettingsHint("Для обмена с группой подключите Яндекс Диск.")
                    }
                }
                GroupJoinFeedback(busy,error)
            }
        },
        confirmButton={
            val current=preview
            Button(enabled=!busy,onClick={
                if(current==null) run { preview=client.preview(url) }
                else if(!diskReady) openDisk()
                else run { client.apply(current); submitted(current.descriptor.group) }
            }) { Text(if(current==null) "Проверить ссылку" else if(diskReady) "Подать заявку" else "Подключить Диск") }
        },dismissButton={TextButton(onClick=close,enabled=!busy) {Text("Закрыть")}})
}

@Composable private fun GroupJoinFeedback(busy:Boolean,error:String?) {
    AnimatedVisibility(busy) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    AnimatedVisibility(error!=null) { Text(error.orEmpty(),color=MaterialTheme.colorScheme.error) }
}

private fun groupLinkExpiryValue(expires:Long?):String {
    if(expires==null) return "До отзыва"
    val format=DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM,FormatStyle.SHORT)
    return format.format(Instant.ofEpochSecond(expires).atZone(ZoneId.systemDefault()))
}

private fun GroupLinkDuration.label()=when(this) {
    GroupLinkDuration.DAY -> "День"
    GroupLinkDuration.WEEK -> "Неделя"
    GroupLinkDuration.MONTH -> "Месяц"
    GroupLinkDuration.UNLIMITED -> "Бессрочно"
}

private fun groupJoinError(error:Throwable)=when(error) {
    is java.io.IOException -> "Не удалось связаться с приёмником. Попробуйте ещё раз."
    else -> error.message ?: "Не удалось выполнить запрос"
}
