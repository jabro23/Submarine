package app.submarine.ui

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudQueue
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.submarine.core.VaultState
import app.submarine.net.PublicGroupJoinClient
import app.submarine.net.PythonAnywhereAccount
import app.submarine.net.PythonAnywhereGroupInstaller
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

internal const val INVITATION_HOSTING_TITLE="PythonAnywhere для групп и контактов"

internal fun hostingSummary(state:VaultState):String {
    val origin=state.invitationHosting?.origin.orEmpty()
    if(origin.isBlank()) return "Настроить сервер приглашений"
    val day=state.publicGroupReceiverRenewalDays[origin] ?: return origin
    return "Осталось ${(day-LocalDate.now().toEpochDay()).coerceAtLeast(0)} дн."
}

@Composable internal fun InvitationHostingMenuOption(state:VaultState,enabled:Boolean=true,open:()->Unit) {
    MenuOption(Icons.Outlined.CloudQueue,INVITATION_HOSTING_TITLE,hostingSummary(state),open,enabled)
}

@Composable internal fun HostingRenewalControls(repo:Repository,settings:app.submarine.core.InvitationHosting,
    expiry:Long?,busy:Boolean,perform:(suspend ()->Unit)->Unit) {
    Toggle("Автопродление",settings.renewalIntervalDays!=null,enabled=!busy && settings.canAutoRenew) { enabled ->
        perform { repo.updateInvitationHosting(settings.origin) { it.copy(renewalIntervalDays=20.takeIf { enabled },
            nextRenewalDay=(LocalDate.now().toEpochDay()+20).takeIf { enabled }) } }
    }
    AnimatedVisibility(settings.renewalIntervalDays!=null && settings.canAutoRenew) {
        Column {
            var expanded by remember { mutableStateOf(false) }
            Box {
                FilledTonalButton(onClick={expanded=true},enabled=!busy && settings.canAutoRenew,colors=popupButtonColors()) { Text("Каждые ${settings.renewalIntervalDays} дн.") }
                FrostedDropdownMenu(expanded=expanded,onDismissRequest={expanded=false}) {
                    (1..30).forEach { day -> DropdownMenuItem(text={Text("$day дн.")},onClick={
                        expanded=false
                        perform { repo.updateInvitationHosting(settings.origin) { it.copy(renewalIntervalDays=day,
                            nextRenewalDay=LocalDate.now().toEpochDay()+day) } }
                    }) }
                }
            }
            settings.nextRenewalDay?.let { due ->
                Text("Ближайшая проверка: ${LocalDate.ofEpochDay(minOf(due,expiry?.minus(1) ?: due))}")
            }
        }
    }
}

@Composable internal fun InvitationHostingDialog(repo:Repository,client:PublicGroupJoinClient,close:()->Unit) {
    val context=LocalContext.current
    val state by repo.state.collectAsState()
    val settings=state.invitationHosting ?: app.submarine.core.InvitationHosting()
    val account=PythonAnywhereAccount.from(settings.origin)
    val expiry=state.publicGroupReceiverRenewalDays[settings.origin]
    val scope=rememberCoroutineScope()
    var name by remember(settings.origin) { mutableStateOf(account?.name.orEmpty()) }
    var europe by remember(settings.origin) { mutableStateOf(account?.europe ?: false) }
    var token by remember(settings.origin) { mutableStateOf("") }
    var editApi by remember(settings.origin) { mutableStateOf(false) }
    var health by remember(settings.origin) { mutableStateOf<String?>(null) }
    var server by remember(settings.origin) { mutableStateOf(if(account==null) settings.origin else "") }
    var provision by remember { mutableStateOf("") }
    var advanced by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var webLogin by remember(settings.origin) { mutableStateOf(false) }
    var returnedFromPanel by androidx.compose.runtime.saveable.rememberSaveable(settings.origin) { mutableStateOf(false) }
    val clipboard=context.getSystemService(ClipboardManager::class.java)
    fun perform(block:suspend ()->Unit) {
        if(busy) return
        busy=true;error=null
        scope.launch {
            try { block() }
            catch(e:CancellationException) { throw e }
            catch(e:Exception) { error=e.message ?: "Не удалось выполнить действие" }
            finally { busy=false }
        }
    }
    fun open(url:String) { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url))) }
        .onFailure { error="Не удалось открыть браузер" } }
    LifecycleResumeEffect(settings.origin,settings.hasApiAccess) {
        val force=returnedFromPanel
        returnedFromPanel=false
        if(settings.hasApiAccess) perform { client.refreshHosting(force) }
        onPauseOrDispose {}
    }
    if(webLogin && account!=null && settings.hasApiAccess) HostingWebLogin(account,close={webLogin=false}) { cookie ->
        perform {
            client.confirmHostingSession(settings.origin,cookie)
            webLogin=false
        }
    }
    FrostedAlertDialog(onDismissRequest={if(!busy) close()},title={Text(INVITATION_HOSTING_TITLE)},
        modifier=Modifier.systemBarsPadding().imePadding(),properties=DialogProperties(decorFitsSystemWindows=false),
        minimumContainerOpacity=.65f,text={
            val scroll=rememberScrollState()
            Column(Modifier.fillMaxWidth().heightIn(max=550.dp).verticalEdgeFade(scroll).verticalScroll(scroll),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                if(account!=null) {
                    Text(account.name,style=MaterialTheme.typography.titleLarge)
                    Text(if(account.europe) "Европейский регион (EU)" else "Международный регион (US)")
                    Text(settings.origin,style=MaterialTheme.typography.bodySmall)
                    if(settings.hasApiAccess) FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,onClick={
                        perform {
                            val updated=PythonAnywhereGroupInstaller(context.assets).install(account.name,settings.token,account.europe,upgrade=true)
                            client.configureSharedHosting(updated.origin,updated.provision,settings.token,updated.renewalDay)
                        }
                    },colors=popupButtonColors()) { Text("Обновить сервер") }
                    if(expiry!=null) {
                        Text("Срок действия: ${LocalDate.ofEpochDay(expiry)}")
                        Text("Осталось ${(expiry-LocalDate.now().toEpochDay()).coerceAtLeast(0)} дн.")
                    } else SettingsHint("Срок действия не получен.")
                    FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,onClick={perform {
                        if(settings.groupsEnabled || !settings.contactsEnabled) client.checkReceiver(settings.origin)
                        if(settings.contactsEnabled) client.checkContactReceiver(settings.origin)
                        health="Сервер доступен"
                        if(settings.hasApiAccess) client.refreshHosting(force=true)
                    }},colors=popupButtonColors()) {
                        Text(if(settings.hasApiAccess) "Проверить сервер и срок действия" else "Проверить сервер")
                    }
                    health?.let { Text(it) }
                    FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,onClick={returnedFromPanel=true;open(account.panel)},
                        colors=ButtonDefaults.filledTonalButtonColors(containerColor=Color(0xFF317047),contentColor=Color.White)) { Text("Продлить сервер") }
                    if(!settings.hasApiAccess) {
                        SettingsHint(if(settings.apiRejected) "Доступ к API отклонён. Обновите токен для проверки срока и автопродления."
                            else "Сервер подключён. Для автоматической проверки срока и продления нужен доступ к API.")
                        FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,colors=popupButtonColors(),
                            onClick={editApi=!editApi; token=""}) {
                            Text(if(editApi) "Скрыть настройки API" else if(settings.apiRejected) "Обновить токен" else "Подключить API")
                        }
                        if(editApi) {
                            OutlinedTextField(token,{token=it},label={Text("API-токен")},singleLine=true,
                                visualTransformation=PasswordVisualTransformation(),modifier=Modifier.fillMaxWidth(),
                                trailingIcon={TextButton(onClick={token=clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty()}) { Text("Вставить") }})
                            FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy && token.isNotBlank(),
                                colors=popupButtonColors(),onClick={perform {
                                    client.connectHostingApi(settings.origin,token.trim())
                                    editApi=false
                                    token=""
                                }}) { Text("Проверить и сохранить токен") }
                        }
                    } else if(settings.canAutoRenew) {
                        Text("Веб-сессия подтверждена",color=Color(0xFF4CAF70))
                        FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,onClick={perform { client.renewHosting() }},colors=popupButtonColors()) {
                            Text("Продлить автоматически сейчас")
                        }
                    } else {
                        if(settings.lastRenewalAttempt>0) SettingsHint("Веб-сессия истекла. Войдите повторно, чтобы восстановить автопродление.")
                        FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,onClick={webLogin=true},colors=popupButtonColors()) {
                            Text("Войти для автопродления")
                        }
                    }
                    HostingRenewalControls(repo,settings,expiry,busy,::perform)
                } else if(settings.origin.isNotBlank()) {
                    Text("Свой сервер",style=MaterialTheme.typography.titleLarge)
                    Text(settings.origin)
                } else {
                    FilledTonalButton(onClick={open("https://${if(europe) "eu" else "www"}.pythonanywhere.com/account/#api_token")},colors=popupButtonColors(),modifier=Modifier.fillMaxWidth()) {
                        Text("Войти в аккаунт и получить API-токен")
                    }
                    OutlinedTextField(name,{name=it},label={Text("Имя аккаунта")},singleLine=true,modifier=Modifier.fillMaxWidth())
                    OutlinedTextField(token,{token=it},label={Text("API-токен")},singleLine=true,visualTransformation=PasswordVisualTransformation(),
                        trailingIcon={TextButton(onClick={ token=clipboard?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim().orEmpty() }) { Text("Вставить") }},
                        modifier=Modifier.fillMaxWidth())
                    FilterChip(europe,{europe=!europe},label={Text("Европейский аккаунт (EU)")})
                    FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy && name.isNotBlank() && token.isNotBlank(),onClick={
                        perform {
                            val credential=token.trim()
                            val installed=PythonAnywhereGroupInstaller(context.assets).install(name,credential,europe,upgrade=true)
                            client.configureSharedHosting(installed.origin,installed.provision,credential,installed.renewalDay)
                            token=""
                        }
                    },colors=popupButtonColors()) { Text("Подключить") }
                    TextButton(onClick={advanced=!advanced},modifier=Modifier.fillMaxWidth()) { Text("Свой сервер (расширенные настройки)") }
                    AnimatedVisibility(advanced) {
                        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(server,{server=it},label={Text("HTTPS-адрес")},singleLine=true,modifier=Modifier.fillMaxWidth())
                            OutlinedTextField(provision,{provision=it},label={Text("Ключ создания ссылок")},visualTransformation=PasswordVisualTransformation(),singleLine=true,modifier=Modifier.fillMaxWidth())
                            FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy && server.isNotBlank() && provision.isNotBlank(),
                                colors=popupButtonColors(),onClick={perform { client.configureSharedHosting(server,provision.trim()) }}) { Text("Проверить и сохранить") }
                        }
                    }
                }
                if(settings.origin.isNotBlank()) {
                    Toggle("Для личных контактов",settings.contactsEnabled,enabled=!busy) { enabled ->
                        perform { if(enabled) client.checkContactReceiver(settings.origin);repo.updateInvitationHosting(settings.origin) { it.copy(contactsEnabled=enabled) } }
                    }
                    Toggle("Для групп",settings.groupsEnabled,enabled=!busy) { enabled ->
                        perform { if(enabled) client.checkReceiver(settings.origin);repo.updateInvitationHosting(settings.origin) { it.copy(groupsEnabled=enabled) } }
                    }
                    FilledTonalButton(modifier=Modifier.fillMaxWidth(),enabled=!busy,onClick={
                        perform {
                            account?.let { site ->
                                val manager=CookieManager.getInstance()
                                manager.getCookie(site.panel)?.split(';')?.forEach { value ->
                                    val key=value.substringBefore('=').trim()
                                    if(key.isNotBlank()) {
                                        for(path in listOf("/","/user/${site.name}/","/user/${site.name}/webapps/"))
                                            manager.setCookie(site.portal,"$key=; Max-Age=0; Path=$path")
                                    }
                                }
                                manager.flush()
                            }
                            repo.signOutPublicContactHosting(settings.origin)
                        }
                    },colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,contentColor=MaterialTheme.colorScheme.onErrorContainer)) {
                        Text("Выйти из аккаунта")
                    }
                }
                if(busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                error?.let { Text(it,color=MaterialTheme.colorScheme.error) }
            }
        },confirmButton={
            val window=(LocalView.current.parent as? DialogWindowProvider)?.window
            SideEffect { window?.setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL) }
            FilledTonalButton(onClick=close,enabled=!busy,colors=popupButtonColors()) { Text("Закрыть") }
        })
}

@Composable private fun HostingWebLogin(account:PythonAnywhereAccount,close:()->Unit,confirmed:(String)->Unit) {
    val onConfirmed by rememberUpdatedState(confirmed)
    var submitted by remember { mutableStateOf(false) }
    Dialog(onDismissRequest=close,properties=DialogProperties(usePlatformDefaultWidth=false)) {
        Surface(Modifier.fillMaxSize().systemBarsPadding()) {
            Column {
                TextButton(onClick=close) { Text("Закрыть вход PythonAnywhere") }
                AndroidView(factory={ context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled=true
                        settings.domStorageEnabled=true
                        settings.allowFileAccess=false
                        settings.allowContentAccess=false
                        webViewClient=object:WebViewClient() {
                            override fun shouldOverrideUrlLoading(view:WebView,request:WebResourceRequest):Boolean =
                                request.url.scheme!="https" || request.url.host!=account.host
                            override fun onPageFinished(view:WebView,url:String?) {
                                val address=Uri.parse(url.orEmpty())
                                if(!submitted && address.scheme=="https" && address.host==account.host &&
                                    address.path.orEmpty().startsWith("/user/${account.name}/webapps")) {
                                    val cookie=CookieManager.getInstance().getCookie(account.panel)
                                    if(!cookie.isNullOrBlank()) { submitted=true;onConfirmed(cookie) }
                                } else if(!submitted && address.path.orEmpty()=="/user/${account.name}/") {
                                    view.loadUrl(account.panel)
                                }
                            }
                        }
                        loadUrl(account.panel)
                    }
                },modifier=Modifier.fillMaxWidth().weight(1f),onRelease={it.destroy()})
            }
        }
    }
}
