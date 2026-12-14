package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import android.webkit.*
import androidx.webkit.*
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.PersonAdd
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
import androidx.compose.ui.zIndex
import app.submarine.SubmarineApp
import app.submarine.core.validVkCallLink
import kotlinx.coroutines.launch
import org.json.JSONObject

private const val VK_DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
private const val VK_MOBILE_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

/** VK login can move between m.vk.com, id.vk.com, login.vk.com and oauth.vk.com. */
private fun isVkLoginUrl(value: String): Boolean {
    val uri = runCatching { android.net.Uri.parse(value) }.getOrNull() ?: return false
    val host = uri.host.orEmpty().lowercase(java.util.Locale.ROOT)
    val path = uri.path.orEmpty().lowercase(java.util.Locale.ROOT)
    if (host == "vk.me" || host.endsWith(".vk.me")) return true
    if (host.startsWith("id.vk.") || host.startsWith("login.vk.") ||
        host.startsWith("oauth.vk.") || host.startsWith("connect.vk.")) return true
    if ((host == "m.vk.com" || host == "m.vk.ru") && path.contains("login")) return true
    return Regex("""(?i)(login|signin|auth|oauth)""").containsMatchIn(value)
}

private fun vkLoginHint(context: android.content.Context, stage: String): String = context.getString(when(stage) {
    "sms" -> LocalizedStrings.ui_vk_login_sms
    "digits" -> LocalizedStrings.ui_vk_login_digits
    "qr" -> LocalizedStrings.ui_vk_login_qr
    else -> LocalizedStrings.ui_vk_waiting_login
})

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable fun VkTurnSettings(
    authorizationPage: String? = null,
    onAuthorized: (app.submarine.core.TurnConfiguration) -> Unit = {},
    onAuthorizationError: (String) -> Unit = {},
    onLoginRequired: ((String) -> Unit)? = null,
    onClose: () -> Unit = {},
    openAuthorizationPage: Boolean = false
) {
    val context=LocalContext.current
    val store=(context.applicationContext as SubmarineApp).vkTurn
    val repository=(context.applicationContext as SubmarineApp).repository
    val vault by repository.state.collectAsState()
    val state by store.state.collectAsState()
    val vkSignedIn by VkWebSession.signedIn.collectAsState()
    var vkSigningOut by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    val vkSignIn=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if(result.resultCode==android.app.Activity.RESULT_OK && VkWebSession.refresh()) {
            feedback(context.getString(LocalizedStrings.vk_sign_in_success),true)
        }
    }
    val scope=rememberCoroutineScope()
    var link by remember(state.link) { mutableStateOf(state.link) }
    var open by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var manual by remember { mutableStateOf(openAuthorizationPage) }
    var challenge by remember { mutableStateOf(false) }
    var loginHint by remember { mutableStateOf("") }
    var sessionLink by remember { mutableStateOf("") }
    var shareMenu by remember { mutableStateOf(false) }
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
    var error by remember { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    fun act(block:suspend ()->Unit) { scope.launch { error=""; runCatching { block() }.onFailure {
        if(it is kotlinx.coroutines.CancellationException) throw it
        error=context.getString(LocalizedStrings.ui_vk_error_action)
        if(authorizationPage != null) onAuthorizationError(error)
    } } }
    LaunchedEffect(Unit) { VkWebSession.refresh(); act { store.load() } }
    var receivedRequest by remember { mutableStateOf(false) }
    var receivedServers by remember { mutableStateOf(false) }
    var completing by remember { mutableStateOf(false) }
    LaunchedEffect(authorizationPage) {
        if (authorizationPage != null) {
            try {
                store.load()
                val loginPage = !validVkCallLink(authorizationPage) &&
                    (isVkLoginUrl(authorizationPage) || authorizationPage == app.submarine.net.VK_MOBILE_LOGIN)
                if (loginPage) {
                    open = false
                    onLoginRequired?.invoke(authorizationPage) ?: onClose()
                    return@LaunchedEffect
                }
                sessionLink = when {
                    validVkCallLink(authorizationPage) -> authorizationPage
                    else -> store.state.value.link
                }
                if (!loginPage) require(validVkCallLink(sessionLink)) { context.getString(LocalizedStrings.ui_vk_error_link) }
                if (validVkCallLink(sessionLink)) store.configure(store.state.value.enabled, sessionLink)
                open = true
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onAuthorizationError(e.message ?: context.getString(LocalizedStrings.ui_vk_error_open))
            }
        }
    }
    LaunchedEffect(open, receivedRequest, receivedServers, state.prepared) {
        if (!open || !receivedServers) return@LaunchedEffect
        if (authorizationPage == null) {
            if (!state.prepared) return@LaunchedEffect
            open = false
            editing = false
            feedback(context.getString(LocalizedStrings.vk_turn_ready), true)
        } else if (receivedRequest && !completing) {
            completing = true
            try {
                val configuration = store.outgoing()
                requireNotNull(configuration) { context.getString(LocalizedStrings.ui_vk_error_turn_disabled) }
                onAuthorized(configuration)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                onAuthorizationError(e.message ?: context.getString(LocalizedStrings.ui_vk_error_prepare))
            }
        }
    }
    if (authorizationPage == null) Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(18.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text("VK TURN",Modifier.padding(horizontal=settingsTextInset),style=MaterialTheme.typography.titleLarge)
            Toggle(stringResource(LocalizedStrings.ui_use_vk_turn_for_calls),state.enabled,enabled=state.ready) { value -> act {
                store.configure(value,state.link)
                if(value) repository.defaultVkInviteAcceptance()
            } }
            Toggle(stringResource(LocalizedStrings.ui_share_my_link_to_the_call),state.sharing,enabled=state.ready && (state.sharing || (validVkCallLink(state.link) && state.message!=app.submarine.net.VK_LINK_EXPIRED))) { value -> act { store.shareLink(value) } }
            SettingsHint(stringResource(LocalizedStrings.ui_the_link_is_transmitted_only_to_the))
            Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick={shareMenu=true},
                        enabled=state.ready,
                        modifier=Modifier.fillMaxWidth(),
                        shape=RoundedCornerShape(16.dp)
                    ) {
                        Icon(Icons.Outlined.PersonAdd,null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(LocalizedStrings.ui_vk_trusted_contacts))
                    }
                    val names=vault.peers.filter { it.id in state.shareWith }.map { it.displayName }
                    if(names.isEmpty()) SettingsHint(stringResource(LocalizedStrings.ui_vk_no_trusted_selected))
                    else if(state.sharing) Text(
                        stringResource(LocalizedStrings.ui_vk_sharing_with, names.joinToString(", ").let { if(it.length>120) it.take(117)+"…" else it }),
                        Modifier.padding(horizontal=settingsTextInset),
                        style=MaterialTheme.typography.bodySmall,
                        color=MaterialTheme.colorScheme.primary
                    )
            }
            Toggle(stringResource(LocalizedStrings.ui_accept_an_up_to_date_link_to),vault.acceptVkInvites) { enabled -> act { repository.acceptVkInvites(enabled) } }
            SettingsHint(stringResource(LocalizedStrings.ui_saves_a_backup_link_from_the_caller))
            SettingsHint(stringResource(LocalizedStrings.ui_turn_on_vk_turn_on_both_phones))
            Text(stringResource(LocalizedStrings.ui_how_to_create_a_call_link), style = MaterialTheme.typography.titleSmall)
            SettingsHint(stringResource(LocalizedStrings.ui_1_in_vk_open_calls_and_select))
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                val signInSurface = MaterialTheme.colorScheme.surfaceContainerHighest
                Surface(
                    modifier=Modifier.zIndex(1f),
                    color=signInSurface,
                    shape=RoundedCornerShape(20.dp)
                ) {
                    OutlinedButton(
                        onClick={ vkSignIn.launch(Intent(context,VkAuthActivity::class.java)) },
                        enabled=state.ready && !vkSignedIn && !vkSigningOut,
                        shape=RoundedCornerShape(20.dp)
                    ) {
                        Text(stringResource(LocalizedStrings.ui_vk_sign_in))
                    }
                }
                AnimatedVisibility(
                    visible=vkSignedIn,
                    enter=slideInHorizontally(tween(260)) { -it } + fadeIn(tween(220)),
                    exit=slideOutHorizontally(tween(240)) { -it } + fadeOut(tween(200))
                ) {
                    Button(onClick={confirmSignOut=true},enabled=vkSignedIn && !vkSigningOut,shape=RoundedCornerShape(20.dp),
                        colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error,
                            contentColor=MaterialTheme.colorScheme.onError)) {
                        Text(stringResource(LocalizedStrings.vk_sign_out))
                    }
                }
            }
            SettingsHint(stringResource(LocalizedStrings.ui_vk_sign_in_hint))
            OutlinedTextField(link,{link=it.trim()},enabled=state.ready && !open && !locked,singleLine=true,label={Text(stringResource(LocalizedStrings.ui_link_to_vk_call))},modifier=Modifier.fillMaxWidth().bringIntoViewRequester(linkField).onFocusChanged { linkFocused=it.isFocused })
            if(state.prepared) TextButton(onClick={
                if(editing) link=state.link
                editing=!editing
            }) { Text(if(editing) stringResource(LocalizedStrings.ui_cancel) else stringResource(LocalizedStrings.ui_change)) }
            Button(onClick={ act {
                store.configure(state.enabled,link)
                sessionLink=link
                receivedRequest=false
                receivedServers=false
                manual=false
                loginHint=""
                challenge=false
                open=true
            } },enabled=state.ready && !open && validVkCallLink(link)) {
                Text(stringResource(if(state.prepared && link==state.link) LocalizedStrings.vk_turn_reconnect
                    else LocalizedStrings.ui_connect_to_vk_pass_captcha))
            }
            if(open) {
                Text(loginHint.ifEmpty { stringResource(LocalizedStrings.ui_vk_waiting_login) })
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                    FilledTonalButton(onClick={manual=true},shape=RoundedCornerShape(18.dp)) {
                        Text(stringResource(LocalizedStrings.ui_open_manually))
                    }
                    TextButton(onClick={open=false}) { Text(stringResource(LocalizedStrings.ui_cancel)) }
                }
            }
            if(state.prepared) OutlinedButton(
                enabled=!refreshing,
                onClick={
                    refreshing=true
                    act {
                        try {
                            store.refresh()
                            feedback(context.getString(LocalizedStrings.vk_turn_updated), true)
                        } finally {
                            refreshing=false
                        }
                    }
                }
            ) { Text(stringResource(LocalizedStrings.ui_update_parameters)) }
            if(state.prepared && error.isEmpty()) {
                Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Outlined.Check, null, Modifier.size(16.dp), tint=MaterialTheme.colorScheme.primary)
                    Text(stringResource(LocalizedStrings.vk_turn_ready), style=MaterialTheme.typography.bodySmall)
                }
            } else {
                Text(error.ifEmpty { state.message }, style=MaterialTheme.typography.bodySmall)
            }
        }
    }
    if(confirmSignOut) VkSignOutDialog(close={confirmSignOut=false}) {
        vkSigningOut=true
        VkWebSession.signOut { done ->
            vkSigningOut=false
            if(!done) error=context.getString(LocalizedStrings.vk_sign_out_failed)
        }
    }
    if(shareMenu) VkShareContactsDialog(
        contacts=vault.peers,
        selectedIds=state.shareWith,
        close={shareMenu=false},
        save={ ids -> act { store.setShareWith(ids) } }
    )
    if(open) {
        val showPage=manual || challenge
        LaunchedEffect(sessionLink,showPage) {
            if(!showPage && (vkSignedIn || authorizationPage != null)) {
                kotlinx.coroutines.delay(11_000)
                manual=true
            }
        }
        var fullPage by remember(sessionLink) { mutableStateOf(false) }
        var webGeneration by remember { mutableIntStateOf(0) }
        val web=remember(sessionLink,webGeneration) { WebView(context).apply {
                settings.javaScriptEnabled=true; settings.domStorageEnabled=true; settings.allowFileAccess=false; settings.allowContentAccess=false
                settings.useWideViewPort=true; settings.loadWithOverviewMode=true
                settings.builtInZoomControls=true; settings.displayZoomControls=false
                settings.userAgentString=if(isVkLoginUrl(sessionLink)) VK_MOBILE_UA else VK_DESKTOP_UA
                CookieManager.getInstance().setAcceptCookie(true)
                val origins=setOf(
                    "https://vk.ru","https://vk.com","https://calls.vk.ru","https://calls.vk.com","https://calls.okcdn.ru",
                    "https://m.vk.com","https://m.vk.ru","https://id.vk.com","https://id.vk.ru",
                    "https://login.vk.com","https://login.vk.ru","https://oauth.vk.com","https://oauth.vk.ru",
                    "https://connect.vk.com","https://connect.vk.ru","https://vk.me")
                webViewClient=object: WebViewClient() {
                    override fun onPageStarted(view:WebView,url:String,favicon:android.graphics.Bitmap?) {
                        val loginPage=isVkLoginUrl(url)
                        if(loginPage && authorizationPage != null) {
                            view.stopLoading()
                            open = false
                            onLoginRequired?.invoke(url) ?: onClose()
                            return
                        }
                        if(loginPage) {
                            manual=true
                            if(loginHint.isEmpty()) loginHint=vkLoginHint(context,"login")
                        } else if(validVkCallLink(url)) {
                            loginHint=""
                        }
                        if(loginPage && view.settings.userAgentString != VK_MOBILE_UA) {
                            view.settings.userAgentString=VK_MOBILE_UA
                            view.post { view.reload() }
                        } else if(validVkCallLink(url) && view.settings.userAgentString != VK_DESKTOP_UA) {
                            view.settings.userAgentString=VK_DESKTOP_UA
                            view.post { view.reload() }
                        }
                    }
                    override fun onReceivedError(view:WebView,request:WebResourceRequest,error:WebResourceError) {
                        if(request.isForMainFrame) {
                            loginHint=context.getString(LocalizedStrings.ui_vk_error_load)
                            manual=true
                        }
                    }
                    override fun onReceivedHttpError(view:WebView,request:WebResourceRequest,response:WebResourceResponse) {
                        if(request.isForMainFrame && response.statusCode>=400) {
                            loginHint=context.getString(LocalizedStrings.ui_vk_error_http,response.statusCode)
                            manual=true
                        }
                    }
                    override fun onPageFinished(view:WebView,url:String) {
                        if(manual) view.evaluateJavascript("window.submarineManual=true",null)
                        CookieManager.getInstance().flush()
                    }
                    override fun shouldOverrideUrlLoading(view:WebView, request:WebResourceRequest):Boolean {
                        val url=request.url
                        val host=url.host.orEmpty()
                        val allowed=url.scheme=="https" && (host in setOf("vk.com","vk.ru","vk.me","calls.okcdn.ru") ||
                            listOf(".vk.com",".vk.ru",".vk.me").any { host.endsWith(it) })
                        return !allowed
                    }
                }
                if(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    val challengeOrigins=origins + setOf("https://id.vk.ru","https://id.vk.com","https://login.vk.ru")
                    observeVkChallenge(challengeOrigins, onVisible = { challenge=true },
                        onHidden = { challenge=false },
                        onExpiredLink = { act { store.expired(sessionLink); open=false; if(authorizationPage != null) onAuthorizationError(app.submarine.net.VK_LINK_EXPIRED) } })
                    WebViewCompat.addWebMessageListener(this,"SubmarineLab",origins) { _,msg,_,mainFrame,_ ->
                        val data=runCatching {JSONObject(msg.data.orEmpty())}.getOrNull()
                        if(data!=null) {
                            val kind=data.optString("kind")
                            if(kind=="login") {
                                manual=true
                                loginHint=vkLoginHint(context,data.optString("stage"))
                            } else if(mainFrame && kind in setOf("refreshRequest","servers")) act {
                                store.capture(sessionLink,data)
                                if(kind=="refreshRequest") receivedRequest=true
                                if(kind=="servers") receivedServers=true
                            }
                        }
                    }
                    WebViewCompat.addDocumentStartJavaScript(this,context.assets.open("vk-call.js").bufferedReader().use {it.readText()},origins)
                    val guestScript = context.assets.open("vk-guest.js").bufferedReader().use { it.readText() }
                    WebViewCompat.addDocumentStartJavaScript(this,
                        if(vkSignedIn) "window.submarineSignedIn = true;\n" + guestScript else guestScript, origins)
                    WebViewCompat.addDocumentStartJavaScript(this,context.assets.open("vk-promo.js").bufferedReader().use {it.readText()},origins)
                    fun loadWhenReady(attempt: Int) {
                        if(isAttachedToWindow) loadUrl(sessionLink)
                        else if(attempt < 20) postDelayed({ loadWhenReady(attempt + 1) }, 100)
                    }
                    postDelayed({ loadWhenReady(0) }, 250)
                } else error=context.getString(LocalizedStrings.ui_vk_error_webview)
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
        val offerSignIn=authorizationPage!=null && !vkSignedIn && !challenge && onLoginRequired!=null
        val actionLabel=when {
            challenge && fullPage -> stringResource(LocalizedStrings.ui_vk_check)
            challenge -> stringResource(LocalizedStrings.ui_vk_full_page)
            offerSignIn -> stringResource(LocalizedStrings.ui_vk_sign_in)
            else -> stringResource(LocalizedStrings.ui_start_over)
        }
        if(showPage) VkPageDialog(focused,{open=false; if(authorizationPage != null) onClose()},
            actionLabel,
            {
                manual=true
                if(challenge) fullPage=!fullPage else if(offerSignIn) {
                    open=false
                    onLoginRequired?.invoke(app.submarine.net.VK_MOBILE_LOGIN)
                } else {
                    webGeneration++
                    manual=true
                    challenge=false
                    loginHint=vkLoginHint(context,"login")
                }
            }) {
                if(challenge && fullPage) TextButton(onClick={manual=true; web.loadUrl(sessionLink)},modifier=Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(LocalizedStrings.ui_start_over)) }
                Box(Modifier.fillMaxSize()) {
                    key(web) {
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
                    if(loginHint.isNotEmpty()) Text(loginHint,Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal=12.dp,vertical=4.dp),style=MaterialTheme.typography.bodySmall)
                }

        }
    }
}




