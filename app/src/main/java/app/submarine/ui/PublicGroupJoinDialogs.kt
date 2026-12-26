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
import androidx.compose.material.icons.outlined.CheckCircle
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.submarine.R.string as LocalizedStrings
import app.submarine.core.*
import app.submarine.net.GroupJoinPreview
import app.submarine.net.GroupJoinHealthError
import app.submarine.net.PublicGroupJoinClient
import app.submarine.net.PythonAnywhereAccount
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
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

private enum class ReceiverSetupMode { AUTOMATIC, MANUAL_HOSTING, OWN_SERVER }
private enum class InvitationAction { PRIMARY, SECONDARY, DESTRUCTIVE }
private const val GROUP_LINK_NETWORK_HINT="Подача и рассмотрение заявок по ссылке доступны, когда открывается сайт приглашений. В режиме «Только Яндекс» сайт PythonAnywhere может быть недоступен."

@Composable internal fun GroupLinkAdminDialog(
    group:SubGroup,links:List<PublicGroupLink>,client:PublicGroupJoinClient,close:()->Unit,
    receiverOrigin:String?=null,renewalDays:Map<String,Long> = emptyMap(),
    provisionKeys:Map<String,String> = emptyMap(),
    signedOutHosting:Set<String> = emptySet(),
    decisions:List<InvitationDecision> = emptyList()
) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val requests by client.pending.collectAsState()
    val repo=(context.applicationContext as app.submarine.SubmarineApp).repository
    val sharedState by repo.state.collectAsState()
    var sharedSettings by remember { mutableStateOf(false) }
    if(sharedSettings) InvitationHostingDialog(repo,client) { sharedSettings=false }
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
        if(sharedState.invitationHosting?.origin.orEmpty().let { it.isBlank() || it==installed.origin }) {
            client.configureSharedHosting(installed.origin,installed.provision,token.trim(),installed.renewalDay)
        }
        repeat(4) { attempt ->
            try {
                origin=client.configureReceiver(group.id,installed.origin,installed.provision,installed.renewalDay)
                setupKey=""
                setupCheckError=null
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
        title={FittedInvitationText("Ссылка на группу")},
        icon={Icon(Icons.Outlined.Link,null)},
        modifier=Modifier.systemBarsPadding().imePadding(),
        properties=DialogProperties(decorFitsSystemWindows=false),
        minimumContainerOpacity=.60f,
        text={
            AnimatedContent(setup,label="Настройки приглашений",modifier=Modifier.fillMaxWidth(),transitionSpec={
                (fadeIn(tween(220)) togetherWith fadeOut(tween(180))).using(
                    SizeTransform(clip=true) { _,_ -> tween(240) })
            }) { settings ->
                val scroll=rememberScrollState()
                Column(Modifier.fillMaxWidth().heightIn(max=530.dp).verticalEdgeFade(scroll).verticalScroll(scroll),
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    if(settings) {
                        InvitationButton(INVITATION_HOSTING_TITLE,Modifier.fillMaxWidth(),enabled=!busy,fitLabel=true) { sharedSettings=true }
                        val connectedAccount=Uri.parse(setupOrigin).host?.takeIf {
                            pythonAnywherePanel(setupOrigin)!=null && setupOrigin !in signedOutHosting &&
                                (sharedState.invitationHosting?.origin==setupOrigin || !provisionKeys[setupOrigin].isNullOrBlank())
                        }
                        GroupReceiverSetup(group.title,setupMode,{setupMode=it},setupOrigin,{setupOrigin=it;error=null},
                            setupKey,{setupKey=it},busy,connectedAccount=connectedAccount,
                            signOutHosting={
                                if(sharedState.invitationHosting?.origin==setupOrigin && sharedState.publicContactOrigin==setupOrigin)
                                    sharedSettings=true
                                else run { client.signOutHosting(group.id,setupOrigin) }
                            },
                            showError={error=it},installHosting=::installHosting) {
                            SettingsHint(GROUP_LINK_NETWORK_HINT)
                            val server=runCatching { groupJoinOrigin(setupOrigin) }.getOrNull()
                            val panel=server?.let(::pythonAnywherePanel)
                            if(server!=null && panel!=null) {
                                renewalDays[server]?.let { Text("Срок действия: ${LocalDate.ofEpochDay(it)}") }
                                InvitationButton("Проверить срок и продлить",Modifier.fillMaxWidth(),enabled=!busy,fitLabel=true) {
                                    if(sharedState.invitationHosting?.origin==server) sharedSettings=true
                                    else context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(panel)))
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
                            Column(verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                Text("Копировать ссылку",style=MaterialTheme.typography.labelMedium)
                                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    InvitationButton("Для Submarine",Modifier.weight(1f),enabled=!busy,fitLabel=true) {
                                        context.getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText("Submarine",groupJoinAppLink(active.url)))
                                    }
                                    InvitationButton("URL",enabled=!busy) {
                                        context.getSystemService(ClipboardManager::class.java)
                                            .setPrimaryClip(ClipData.newPlainText("Submarine",active.url))
                                    }
                                }
                            }
                            InvitationButton("Поделиться",Modifier.fillMaxWidth(),enabled=!busy) {
                                context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                    type="text/plain"
                                    putExtra(Intent.EXTRA_TEXT,groupJoinAppLink(active.url))
                                },null))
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
                            InvitationButton("Настроить сервер",Modifier.fillMaxWidth(),enabled=!busy,fitLabel=true,
                                action=if(origin.isBlank()) InvitationAction.PRIMARY else InvitationAction.SECONDARY,onClick=::openSetup)
                        }
                        if(links.any { !it.creating }) {
                            SettingsHint(GROUP_LINK_NETWORK_HINT)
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
                                        GroupJoinDecisionButtons(enabled=!busy,pending=decisions.firstOrNull { it.review==request }) { approve ->
                                            run { client.decide(group.id,request,approve) }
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

@Composable private fun FittedInvitationText(label:String) {
    val inheritedStyle=LocalTextStyle.current
    val fontSize=if(inheritedStyle.fontSize.isSp) inheritedStyle.fontSize else 22.sp
    val style=inheritedStyle.copy(fontSize=fontSize)
    val measurer=rememberTextMeasurer()
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val naturalWidth=measurer.measure(label,style=style,maxLines=1,softWrap=false).size.width.coerceAtLeast(1)
        val scale=((constraints.maxWidth-1).toFloat()/naturalWidth).coerceIn(.65f,1f)
        Text(label,Modifier.fillMaxWidth(),style=style,fontSize=(fontSize.value*scale).sp,
            textAlign=TextAlign.Center,maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
    }
}

@Composable private fun InvitationButton(label:String,modifier:Modifier=Modifier,enabled:Boolean=true,
    action:InvitationAction=InvitationAction.SECONDARY,fitLabel:Boolean=false,waiting:Boolean=false,onClick:()->Unit) {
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
        if(waiting) {
            CircularProgressIndicator(Modifier.size(14.dp),strokeWidth=2.dp,color=LocalContentColor.current)
            Spacer(Modifier.width(6.dp))
            Box(Modifier.weight(1f)) { FittedInvitationText(label) }
        } else if(fitLabel) FittedInvitationText(label)
        else Text(label,maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
    }
}

@Composable internal fun GroupJoinDecisionButtons(enabled:Boolean,contact:Boolean=false,
    pending:InvitationDecision?=null,decide:(Boolean)->Unit) {
    Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            val canChoose=enabled && pending==null
            InvitationButton(stringResource(LocalizedStrings.ui_reject),Modifier.weight(1f),enabled=canChoose,fitLabel=true,
                waiting=pending?.let { !it.approved && !it.refused }==true) {
                decide(false)
            }
            InvitationButton(if(contact) "Принять" else stringResource(LocalizedStrings.group_proposal_approve),
                Modifier.weight(1f),enabled=canChoose,fitLabel=true,action=InvitationAction.PRIMARY,
                waiting=pending?.let { it.approved && !it.refused }==true) {
                decide(true)
            }
        }
        if(pending!=null) {
            SettingsHint(if(pending.refused) "Сервер отклонил ответ" else "Ответ ожидает связи с сервером")
        }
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
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Text(when {
                check==null -> "Проверяем сервер…"
                failure!=null -> "Сервер недоступен"
                else -> "Сервер доступен"
            },maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
            AnimatedVisibility(check?.isSuccess==true,enter=fadeIn(tween(160)),exit=fadeOut(tween(120))) {
                Icon(Icons.Outlined.CheckCircle,null,Modifier.size(17.dp),tint=MaterialTheme.colorScheme.primary)
            }
        }
        AnimatedContent(failure,label="Ошибка проверки сервера",contentKey={it!=null},transitionSpec={
            (fadeIn(tween(190)) togetherWith fadeOut(tween(140))).using(SizeTransform(clip=true) { _,_ -> tween(220) })
        }) { problem ->
            if(problem==null) Spacer(Modifier.height(0.dp))
            else Column(Modifier.padding(top=6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                ReceiverHealthProblem(problem)
                InvitationButton("Проверить ещё раз",onClick=retry)
            }
        }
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
                InvitationButton("Дата продления",Modifier.weight(1f),enabled=!busy,fitLabel=true) { pickerOpen=true }
                if(date!=null) InvitationButton("Убрать",enabled=!busy) { save(null) }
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
    connectedAccount:String?,signOutHosting:()->Unit,
    showError:(String)->Unit,installHosting:(String,String,Boolean)->Unit,allowOwnServer:Boolean=true,
    receiverStatus:@Composable ()->Unit
) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    val focus=LocalFocusManager.current
    var guide by remember { mutableStateOf(origin.isBlank() || origin.startsWith("http://")) }
    var newAccount by remember { mutableStateOf(false) }
    var europe by remember { mutableStateOf(origin.contains(".eu.pythonanywhere.com",ignoreCase=true)) }
    var accountName by remember { mutableStateOf(Uri.parse(origin).host?.takeIf { pythonAnywherePanel(origin)!=null }
        ?.substringBefore('.').orEmpty()) }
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
        if(allowOwnServer) FilterChip(selected=mode==ReceiverSetupMode.OWN_SERVER,enabled=!busy,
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
                            if(connectedAccount==null) Text(if(newAccount) "Выберите Start running Python online, затем Create a Beginner account. Подтвердите почту и войдите."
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
        AnimatedContent(connectedAccount,Modifier.fillMaxWidth(),label="Аккаунт PythonAnywhere",transitionSpec={
            (fadeIn(tween(190)) togetherWith fadeOut(tween(140))).using(SizeTransform(clip=true) { _,_ -> tween(220) })
        }) { account ->
        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(12.dp)) {
        if(account!=null) {
            Text("Аккаунт подключён",style=MaterialTheme.typography.titleSmall)
            SettingsHint(account)
            InvitationButton("Выйти",Modifier.fillMaxWidth(),enabled=!busy,action=InvitationAction.DESTRUCTIVE) {
                focus.clearFocus()
                accountName=""
                apiToken=""
                signOutHosting()
            }
        } else {
        InvitationOptionsRow {
            FilterChip(selected=!newAccount,onClick={newAccount=false},label={Text("Уже есть аккаунт")})
            FilterChip(selected=newAccount,onClick={newAccount=true},label={Text("Создать аккаунт")})
        }
        InvitationButton(if(newAccount) "Открыть регистрацию" else "Войти в аккаунт и получить API-токен",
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
            trailingIcon={TextButton(onClick={apiToken=clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()}) { Text("Вставить") }},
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
        }
        }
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

@Composable internal fun ContactInvitationsDialog(state:VaultState,client:PublicGroupJoinClient,close:()->Unit,
    reviewFirst:Boolean=false) {
    val context=LocalContext.current
    val repo=(context.applicationContext as app.submarine.SubmarineApp).repository
    val scope=rememberCoroutineScope()
    val reviews by client.pendingContacts.collectAsState()
    val groups by client.pending.collectAsState()
    val hosting=state.invitationHosting
    val origin=hosting?.origin.orEmpty()
    val active=state.publicContactLinks.lastOrNull { it.active(System.currentTimeMillis()/1000) }
    val provision=state.publicGroupReceiverProvisionKeys[origin].orEmpty()
    var showHosting by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var checked by remember(origin) { mutableStateOf<Boolean?>(null) }
    var duration by remember { mutableStateOf(GroupLinkDuration.WEEK) }
    var autoApprove by remember { mutableStateOf(false) }
    val scroll=rememberScrollState()
    fun perform(block:suspend ()->Unit) {
        if(busy) return
        busy=true;error=null
        scope.launch {
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { error=groupJoinError(e) }
            finally { busy=false }
        }
    }
    LaunchedEffect(origin,hosting?.contactsEnabled) {
        checked=null
        if(origin.isNotBlank() && hosting?.contactsEnabled==true) {
            checked=try { client.checkContactReceiver(origin);true }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { false }
        }
    }
    LaunchedEffect(reviewFirst) {
        if(reviewFirst) { client.refreshContacts();client.refresh() }
    }
    if(showHosting) {
        InvitationHostingDialog(repo,client) { showHosting=false }
        return
    }
    FrostedAlertDialog(onDismissRequest={if(!busy) close()},title={FittedInvitationText(if(reviewFirst) "Заявки и приглашения" else "Быстрый обмен контактами")},
        icon={Icon(Icons.Outlined.Link,null)},modifier=Modifier.systemBarsPadding().imePadding(),
        properties=DialogProperties(decorFitsSystemWindows=false),minimumContainerOpacity=.60f,text={
            Column(Modifier.fillMaxWidth().heightIn(max=530.dp).verticalEdgeFade(scroll).verticalScroll(scroll),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                CompositionLocalProvider(LocalCardBackdrop provides null,LocalScrolledBackdrop provides null) {
                    InvitationHostingMenuOption(state,enabled=!busy) { showHosting=true }
                    SettingsHint(when {
                        origin.isBlank() -> "Сервер не настроен"
                        hosting?.contactsEnabled!=true -> "Сервер для контактов отключён"
                        checked==true -> "Сервер для контактов доступен"
                        checked==false -> "Не удалось связаться с сервером"
                        else -> "Проверяем доступность сервера…"
                    })
                    if(hosting!=null && PythonAnywhereAccount.from(origin)!=null) {
                        HostingRenewalControls(repo,hosting,state.publicGroupReceiverRenewalDays[origin],busy,::perform)
                        if(!hosting.hasApiAccess) SettingsHint("Настройте доступ к API в разделе PythonAnywhere.")
                        else if(hosting.renewalIntervalDays!=null && !hosting.webVerified)
                            SettingsHint("Для автопродления войдите в PythonAnywhere.")
                    }
                }
                if(reviews.isNotEmpty()) SettingsHeading("Заявки в контакты")
                for(request in reviews) key(request.url,request.request) {
                    GroupJoinRequestCard(request,enabled=!busy,contact=true,pendingDecision=state.invitationDecisions.firstOrNull { it.review==request }) { approve ->
                        perform { client.decideContact(request,approve) }
                    }
                }
                for((group,requests) in groups) if(requests.isNotEmpty()) {
                    SettingsHeading(state.groups.find { it.id==group }?.title ?: "Заявки в группу")
                    for(request in requests) key(request.url,request.request) {
                        GroupJoinRequestCard(request,enabled=!busy,contact=false,pendingDecision=state.invitationDecisions.firstOrNull { it.review==request }) { approve ->
                            perform { client.decide(group,request,approve) }
                        }
                    }
                }
                if(state.outgoingContactJoins.isNotEmpty()) {
                    SettingsHeading("Отправленные заявки")
                    state.outgoingContactJoins.forEach { request ->
                        Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Column(Modifier.fillMaxWidth().padding(12.dp)) {
                                Text(request.descriptor.admin.name,style=MaterialTheme.typography.titleSmall)
                                Text(when {
                                    request.declined -> "Отклонена или срок действия истёк"
                                    request.submitted -> "Ожидает подтверждения"
                                    else -> "Ожидает отправки"
                                },style=MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                SettingsHint("Поделитесь одной ссылкой. Получатель отправит заявку, а после подтверждения контакт появится у вас обоих.")
                if(active!=null) {
                    Text("Действует до: "+groupLinkExpiryValue(active.expires),style=MaterialTheme.typography.labelLarge)
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        InvitationButton("Копировать",Modifier.weight(1f),fitLabel=true) {
                            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Submarine",active.url))
                        }
                        InvitationButton("Поделиться",Modifier.weight(1f),fitLabel=true,action=InvitationAction.PRIMARY) {
                            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type="text/plain";putExtra(Intent.EXTRA_TEXT,active.url) },"Приглашение в контакты"))
                        }
                    }
                    InvitationButton("Отозвать ссылку",Modifier.fillMaxWidth(),enabled=!busy,action=InvitationAction.DESTRUCTIVE) { perform { client.revoke(active) } }
                } else if(hosting?.contactsEnabled==true && provision.isNotBlank() && state.diskUrl.isNotBlank()) {
                    InvitationOptionsRow {
                        GroupLinkDuration.entries.forEach { option ->
                            FilterChip(duration==option,{duration=option},label={Text(when(option) {
                                GroupLinkDuration.DAY -> "День";GroupLinkDuration.WEEK -> "Неделя"
                                GroupLinkDuration.MONTH -> "Месяц";GroupLinkDuration.UNLIMITED -> "Без срока"
                            })})
                        }
                    }
                    if(duration!=GroupLinkDuration.UNLIMITED) {
                        Toggle("Автоматически принимать по этой ссылке (до 8 заявок)",autoApprove,enabled=!busy) { autoApprove=it }
                    }
                    InvitationButton("Создать двустороннюю ссылку",Modifier.fillMaxWidth(),enabled=!busy && checked==true,action=InvitationAction.PRIMARY) {
                        perform { client.createContactLink(origin,duration,provision,autoApprove && duration!=GroupLinkDuration.UNLIMITED) }
                    }
                } else SettingsHint("Для создания двусторонней ссылки подключите совместимый сервер для личных контактов и Яндекс Диск.")
                InvitationButton("Обновить заявки",Modifier.fillMaxWidth(),enabled=!busy) { perform {
                    if(origin.isNotBlank() && hosting?.contactsEnabled==true) {
                        checked=null
                        checked=try { client.checkContactReceiver(origin);true } catch(e:CancellationException) { throw e } catch(_:Exception) { false }
                    }
                    client.refreshContacts(true);client.refresh()
                } }
                GroupJoinFeedback(busy,error)
            }
        },confirmButton={InvitationButton("Закрыть",enabled=!busy,onClick=close)})
}

@Composable internal fun GroupLinkGuestDialog(url:String,diskReady:Boolean,client:PublicGroupJoinClient,close:()->Unit,
    openDisk:()->Unit,submitted:(String)->Unit) {
    val scope=rememberCoroutineScope()
    val contact=contactJoinAddress(url)!=null
    var preview by remember(url) { mutableStateOf<GroupJoinPreview?>(null) }
    var busy by remember(url) { mutableStateOf(false) }
    var handingOff by remember(url) { mutableStateOf(false) }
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
    val blocked=busy || handingOff
    FrostedAlertDialog(onDismissRequest={if(!blocked) close()},title={FittedInvitationText(
        if(contact) "Приглашение в контакты" else "Приглашение в группу")},
        icon={Icon(Icons.Outlined.GroupAdd,null)},
        minimumContainerOpacity=.60f,
        text={
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                AnimatedContent(preview,Modifier.fillMaxWidth(),label="Групповое приглашение",transitionSpec={
                    (fadeIn(tween(220)) togetherWith fadeOut(tween(160))).using(
                        SizeTransform(clip=true) { _,_ -> tween(240) })
                }) { current ->
                    if(current==null) {
                        val origin=(groupJoinAddress(url) ?: contactJoinAddress(url))?.origin.orEmpty()
                        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            Text("Проверить ссылку?",Modifier.fillMaxWidth())
                            if(origin.isNotBlank()) Text("Сервер приглашений: ${Uri.parse(origin).host ?: origin}",
                                Modifier.fillMaxWidth(),style=MaterialTheme.typography.bodySmall,
                                color=MaterialTheme.colorScheme.onSurfaceVariant)
                            SettingsHint(if(contact) "Для подачи заявки нужен доступ к PythonAnywhere. В режиме «Только Яндекс» попросите обычную ссылку или QR."
                                else GROUP_LINK_NETWORK_HINT)
                        }
                    } else Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp),
                        horizontalAlignment=Alignment.CenterHorizontally) {
                        Text(current.descriptor.title,Modifier.fillMaxWidth(),style=MaterialTheme.typography.titleLarge,
                            textAlign=TextAlign.Center)
                        if(!contact) Text("Администратор: ${current.descriptor.admin.name}",Modifier.fillMaxWidth(),textAlign=TextAlign.Center)
                        Text(if(contact) "Контакт появится у вас обоих после подтверждения заявки."
                            else "Заявку рассмотрит администратор. Группа откроется после подтверждения вступления.",
                            Modifier.fillMaxWidth(),textAlign=TextAlign.Center,style=MaterialTheme.typography.bodySmall,
                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                        if(!diskReady) Text("Для обмена сообщениями подключите Яндекс Диск.",Modifier.fillMaxWidth(),
                            textAlign=TextAlign.Center,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                GroupJoinFeedback(blocked,error)
            }
        },
        confirmButton={
            val current=preview
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                InvitationButton("Закрыть",Modifier.weight(1f),enabled=!blocked,onClick=close)
                val action=if(current==null) "Проверить ссылку" else if(diskReady) "Подать заявку" else "Подключить Диск"
                InvitationButton(action,Modifier.weight(1.50f),enabled=!blocked,action=InvitationAction.PRIMARY) {
                    if(current==null) run { preview=client.preview(url) }
                    else if(!diskReady) openDisk()
                    else run {
                        client.apply(current)
                        handingOff=true
                        submitted(current.descriptor.group)
                    }
                }
            }
        })
}

@Composable private fun GroupJoinFeedback(busy:Boolean,error:String?) {
    Column(Modifier.fillMaxWidth()) {
        Box(Modifier.fillMaxWidth().height(4.dp)) { if(busy) LinearProgressIndicator(Modifier.fillMaxSize()) }
        AnimatedVisibility(error!=null,enter=expandVertically(tween(210),expandFrom=Alignment.Top)+fadeIn(tween(160)),
            exit=shrinkVertically(tween(210),shrinkTowards=Alignment.Top)+fadeOut(tween(160))) {
            Text(error.orEmpty(),Modifier.padding(top=6.dp),color=MaterialTheme.colorScheme.error)
        }
    }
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
    is UnknownHostException -> "Телефон не может найти сервер приглашений. Проверьте подключение к интернету."
    is SocketTimeoutException -> "Сервер приглашений не ответил вовремя. Попробуйте ещё раз."
    is SSLException -> "Не удалось установить защищённое соединение с сервером приглашений."
    is java.io.IOException -> "Не удалось связаться с сервером приглашений. Проверьте подключение и попробуйте ещё раз."
    else -> error.message ?: "Не удалось выполнить запрос"
}
