package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.webkit.*
import androidx.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.submarine.SubmarineApp
import app.submarine.core.validVkCallLink
import kotlinx.coroutines.launch
import org.json.JSONObject

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun VkTurnSettings(
    authorizationPage: String? = null,
    onAuthorized: (app.submarine.core.TurnConfiguration) -> Unit = {},
    onAuthorizationError: (String) -> Unit = {},
    onClose: () -> Unit = {}
) {
    val context=LocalContext.current
    val store=(context.applicationContext as SubmarineApp).vkTurn
    val repository=(context.applicationContext as SubmarineApp).repository
    val vault by repository.state.collectAsState()
    val state by store.state.collectAsState()
    val scope=rememberCoroutineScope()
    var link by remember(state.link) { mutableStateOf(state.link) }
    var open by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(false) }
    var challenge by remember { mutableStateOf(false) }
    var timedOut by remember { mutableStateOf(false) }
    var sessionLink by remember { mutableStateOf("") }
    LaunchedEffect(open,challenge,manual) {
        if(open && !challenge && !manual) {
            kotlinx.coroutines.delay(25000)
            timedOut=true
            if(authorizationPage != null) onAuthorizationError("VK не завершил подключение за 25 секунд. Выберите способ подключения.")
        }
    }
    LaunchedEffect(open, challenge, authorizationPage) {
        if (open && challenge && authorizationPage != null) {
            kotlinx.coroutines.delay(300_000)
            onAuthorizationError("Проверка VK не завершена. Можно повторить подключение.")
        }
    }
    val linkField=remember { BringIntoViewRequester() }
    var linkFocused by remember { mutableStateOf(false) }
    val imeHeight=WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(linkFocused,imeHeight) {
        if(linkFocused && imeHeight>0) {
            withFrameNanos { }
            linkField.bringIntoView()
        }
    }
    val locked = state.prepared && !editing
    LaunchedEffect(state.prepared,open) {
        if(authorizationPage == null && open && state.prepared) { open=false; editing=false }
    }
    var error by remember { mutableStateOf("") }
    fun act(block:suspend ()->Unit) { scope.launch { error=""; runCatching { block() }.onFailure {
        if(it is kotlinx.coroutines.CancellationException) throw it
        error="Не удалось выполнить действие. Проверьте ссылку и подключение к VK."
        if(authorizationPage != null) onAuthorizationError(error)
    } } }
    LaunchedEffect(Unit) { act { store.load() } }
    var receivedRequest by remember { mutableStateOf(false) }
    var receivedServers by remember { mutableStateOf(false) }
    var completing by remember { mutableStateOf(false) }
    LaunchedEffect(authorizationPage) {
        if (authorizationPage != null) {
            try {
                store.load()
                sessionLink = if (validVkCallLink(authorizationPage)) authorizationPage else store.state.value.link
                require(validVkCallLink(sessionLink)) { "Добавьте ссылку VK в настройках звонков." }
                store.configure(store.state.value.enabled, sessionLink)
                open = true
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onAuthorizationError(e.message ?: "Не удалось открыть подключение VK.")
            }
        }
    }
    LaunchedEffect(receivedRequest, receivedServers) {
        if (authorizationPage != null && receivedRequest && receivedServers && !completing) {
            completing = true
            try {
                val configuration = store.outgoing()
                requireNotNull(configuration) { "VK TURN выключен в настройках." }
                onAuthorized(configuration)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onAuthorizationError(e.message ?: "Не удалось подготовить параметры звонка.")
            }
        }
    }
    if (authorizationPage == null) Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("VK TURN",Modifier.padding(horizontal=settingsTextInset),style=MaterialTheme.typography.titleLarge)
            Toggle(stringResource(LocalizedStrings.ui_use_vk_turn_for_calls),state.enabled,enabled=state.ready) { value -> act { store.configure(value,state.link) } }
            Toggle(stringResource(LocalizedStrings.ui_share_my_link_to_the_call),state.sharing,enabled=state.ready && (state.sharing || (validVkCallLink(state.link) && state.message!=app.submarine.net.VK_LINK_EXPIRED))) { value -> act { store.shareLink(value) } }
            SettingsHint(stringResource(LocalizedStrings.ui_the_link_is_transmitted_only_to_the))
            Toggle(stringResource(LocalizedStrings.ui_accept_an_up_to_date_link_to),vault.acceptVkInvites) { enabled -> act { repository.acceptVkInvites(enabled) } }
            SettingsHint(stringResource(LocalizedStrings.ui_saves_a_backup_link_from_the_caller))
            SettingsHint(stringResource(LocalizedStrings.ui_turn_on_vk_turn_on_both_phones))
            Text(stringResource(LocalizedStrings.ui_how_to_create_a_call_link), style = MaterialTheme.typography.titleSmall)
            SettingsHint(stringResource(LocalizedStrings.ui_1_in_vk_open_calls_and_select))
            OutlinedTextField(link,{link=it.trim()},enabled=state.ready && !open && !locked,singleLine=true,label={Text(stringResource(LocalizedStrings.ui_link_to_vk_call))},modifier=Modifier.fillMaxWidth().bringIntoViewRequester(linkField).onFocusChanged { linkFocused=it.isFocused })
            if(state.prepared) TextButton(onClick={
                if(editing) link=state.link
                editing=!editing
            }) { Text(if(editing) "Отмена" else "Изменить") }
            Button(onClick={ act { store.configure(state.enabled,link); sessionLink=link; manual=false; timedOut=false; challenge=false; open=true } },enabled=state.ready && !open && !locked && validVkCallLink(link) && (!state.prepared || link!=state.link)) { Text(stringResource(LocalizedStrings.ui_connect_to_vk_pass_captcha)) }
            if(open) {
                Text(if(timedOut) "VK не завершил подключение за 25 секунд." else "Подключаемся к VK…")
                Row {
                    TextButton(onClick={manual=true}) { Text(stringResource(LocalizedStrings.ui_open_manually)) }
                    TextButton(onClick={open=false}) { Text(stringResource(LocalizedStrings.ui_cancel)) }
                }
            }
            if(state.prepared) OutlinedButton(onClick={act {store.refresh()} }) { Text(stringResource(LocalizedStrings.ui_update_parameters)) }
            Text(error.ifEmpty {state.message},style=MaterialTheme.typography.bodySmall)
        }
    }
    if(open) {
        val showPage=manual || challenge
        var fullPage by remember(sessionLink) { mutableStateOf(false) }
        val web=remember(sessionLink) { WebView(context).apply {
                settings.javaScriptEnabled=true; settings.domStorageEnabled=true; settings.allowFileAccess=false; settings.allowContentAccess=false
                settings.useWideViewPort=true; settings.loadWithOverviewMode=true
                settings.builtInZoomControls=true; settings.displayZoomControls=false
                settings.userAgentString="Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                val origins=setOf("https://vk.ru","https://vk.com","https://calls.vk.ru","https://calls.vk.com","https://calls.okcdn.ru")
                webViewClient=object: WebViewClient() {
                    override fun onReceivedError(view:WebView,request:WebResourceRequest,error:WebResourceError) {
                        if(request.isForMainFrame && authorizationPage != null)
                            onAuthorizationError("Не удалось загрузить VK. Проверьте подключение к сети.")
                    }
                    override fun onReceivedHttpError(view:WebView,request:WebResourceRequest,response:WebResourceResponse) {
                        if(request.isForMainFrame && response.statusCode>=400 && authorizationPage != null)
                            onAuthorizationError("VK недоступен (HTTP "+response.statusCode+").")
                    }
                    override fun onPageFinished(view:WebView,url:String) { if(manual) view.evaluateJavascript("window.submarineManual=true",null) }
                    override fun shouldOverrideUrlLoading(view:WebView, request:WebResourceRequest):Boolean {
                        val url=request.url
                        return url.scheme!="https" || !(url.host.orEmpty() in setOf("vk.com","vk.ru","calls.okcdn.ru") || listOf(".vk.com",".vk.ru").any { url.host.orEmpty().endsWith(it) })
                    }
                }
                if(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    val challengeOrigins=origins + setOf("https://id.vk.ru","https://id.vk.com","https://login.vk.ru")
                    observeVkChallenge(challengeOrigins, onVisible = { challenge=true },
                        onHidden = { alpha=0f; challenge=false; manual=false },
                        onExpiredLink = { act { store.expired(sessionLink); open=false; if(authorizationPage != null) onAuthorizationError(app.submarine.net.VK_LINK_EXPIRED) } })
                    WebViewCompat.addWebMessageListener(this,"SubmarineLab",origins) { _,msg,_,_,_ ->
                        val data=runCatching {JSONObject(msg.data.orEmpty())}.getOrNull()

                        if(data!=null && data.optString("kind") in setOf("refreshRequest","servers")) act {
                            store.capture(sessionLink,data)
                            if(data.optString("kind")=="refreshRequest") receivedRequest=true
                            if(data.optString("kind")=="servers") receivedServers=true
                        }
                    }
                    WebViewCompat.addDocumentStartJavaScript(this,context.assets.open("vk-call.js").bufferedReader().use {it.readText()},origins)
                    WebViewCompat.addDocumentStartJavaScript(this,context.assets.open("vk-guest.js").bufferedReader().use {it.readText()},origins)
                    loadUrl(sessionLink)
                } else error="Для подключения обновите Android System WebView."
        } }
        val root=androidx.compose.ui.platform.LocalView.current.rootView.findViewById<android.view.ViewGroup>(android.R.id.content)
        DisposableEffect(web) {
            onDispose {
                (web.parent as? android.view.ViewGroup)?.removeView(web)
                web.stopLoading()
                web.destroy()
            }
        }
        if(!showPage) DisposableEffect(web,root) {
            web.importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            web.alpha=0f
            (web.parent as? android.view.ViewGroup)?.removeView(web)
            root.addView(web,0,android.view.ViewGroup.LayoutParams(-1,-1))
            onDispose { if(web.parent===root) root.removeView(web) }
        }
        val focused=challenge && !fullPage
        if(showPage) VkPageDialog(focused,{open=false; if(authorizationPage != null) onClose()},
            if(challenge && fullPage) "К проверке" else if(challenge) "Вся страница" else "Начать заново",
            {
                manual=true
                if(challenge) fullPage=!fullPage else web.loadUrl(sessionLink)
            }) {
                if(challenge && fullPage) TextButton(onClick={manual=true; web.loadUrl(sessionLink)},modifier=Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(LocalizedStrings.ui_start_over)) }
                AndroidView(factory={
                    (web.parent as? android.view.ViewGroup)?.removeView(web)
                    web.isFocusableInTouchMode=true
                    web.alpha=1f
                    web.importantForAccessibility=android.view.View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                    web
                },update={
                    it.settings.loadWithOverviewMode=true
                    it.settings.useWideViewPort=true
                    it.settings.textZoom=if(focused) 92 else 100
                    it.isVerticalScrollBarEnabled=!focused
                    it.isHorizontalScrollBarEnabled=!focused
                    it.overScrollMode=if(focused) android.view.View.OVER_SCROLL_NEVER else android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS
                    if(manual || challenge) it.evaluateJavascript("window.submarineManual=true",null)
                    it.focusVkChallenge(focused)
                },modifier=Modifier.fillMaxSize())

        }
    }
}




