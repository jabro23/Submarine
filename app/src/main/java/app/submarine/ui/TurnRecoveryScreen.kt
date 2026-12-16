package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CallEnd
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.submarine.core.validVkCallLink
import app.submarine.net.CallState
import app.submarine.net.VkLoginRequired
import app.submarine.net.VkVerificationRequired
import app.submarine.net.trustedVkPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun TurnRecoveryScreen(call: CallState, name: String, close: () -> Unit, retry: () -> Unit) {
    var settingsOpen by rememberSaveable(call.id) { mutableStateOf(false) }
    val context=LocalContext.current
    val submarine=context.applicationContext as app.submarine.SubmarineApp
    val turnStatus by submarine.vkTurn.state.collectAsState()
    val vault by submarine.repository.state.collectAsState()
    val invitation=vault.contactVkInvites[call.peer]?.link.orEmpty()
    var openError by remember(invitation) { mutableStateOf(false) }
    val expired = turnStatus.message == app.submarine.net.VK_LINK_EXPIRED
    val scope=rememberCoroutineScope()
    var checking by remember(call.id) { mutableStateOf(false) }
    var checkStatus by rememberSaveable(call.id) { mutableStateOf("") }
    var verificationPage by rememberSaveable(call.id) { mutableStateOf<String?>(null) }
    val checkedMessage=stringResource(LocalizedStrings.vk_turn_updated)
    val verificationMessage=stringResource(LocalizedStrings.vk_verify_turn_connection)
    fun openCheck(page:String?) {
        verificationPage=page?.takeIf(::trustedVkPage)
            ?: turnStatus.link.takeIf(::validVkCallLink)
        if(verificationPage==null) settingsOpen=true
    }
    verificationPage?.let { page ->
        VkTurnSettings(authorizationPage=page,onAuthorized={
            checkStatus=checkedMessage
            verificationPage=null
        },onAuthorizationError={ reason ->
            checkStatus=reason
            verificationPage=null
            settingsOpen=true
        },onClose={ verificationPage=null })
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal=24.dp,vertical=12.dp),
        verticalArrangement=Arrangement.spacedBy(8.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        val scroll=rememberScrollState()
        Column(Modifier.weight(1f).fillMaxWidth().verticalEdgeFade(scroll).verticalScroll(scroll),
            verticalArrangement=Arrangement.spacedBy(12.dp),horizontalAlignment=Alignment.CenterHorizontally) {
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.errorContainer) {
            Icon(Icons.Outlined.CallEnd, null, Modifier.padding(18.dp).size(32.dp))
        }
        Text(stringResource(LocalizedStrings.ui_couldn_t_connect), Modifier.fillMaxWidth(), textAlign=androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.headlineSmall)
        if (name.isNotBlank()) Text(name, style = MaterialTheme.typography.titleMedium)
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
            Column(Modifier.fillMaxWidth().animateContentSize().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if(expired) app.submarine.net.VK_LINK_EXPIRED else call.detail)
                AnimatedContent(checkStatus,transitionSpec={fadeIn() togetherWith fadeOut()},label="VK TURN check result") { status ->
                    if(status.isNotEmpty()) Text(status,style=MaterialTheme.typography.labelLarge)
                }
            }
        }
        Button(enabled=turnStatus.ready && !checking && verificationPage==null,onClick={
            scope.launch {
                if(!turnStatus.enabled || !validVkCallLink(turnStatus.link) || expired) {
                    settingsOpen=true
                    return@launch
                }
                checking=true
                checkStatus=""
                try {
                    submarine.vkTurn.refresh()
                    checkStatus=checkedMessage
                } catch(e:CancellationException) { throw e }
                catch(e:VkVerificationRequired) {
                    checkStatus=verificationMessage
                    openCheck(e.page)
                } catch(e:VkLoginRequired) {
                    checkStatus=verificationMessage
                    openCheck(e.page)
                } catch(e:Exception) {
                    checkStatus=submarine.vkTurn.state.value.message
                    settingsOpen=true
                } finally { checking=false }
            }
        }) {
            AnimatedContent(checking,transitionSpec={fadeIn() togetherWith fadeOut()},label="VK TURN check") { busy ->
                Text(stringResource(if(busy) LocalizedStrings.vk_turn_checking else LocalizedStrings.vk_check_turn))
            }
        }
        FilledTonalButton(onClick = { settingsOpen = !settingsOpen }) {
            Text(stringResource(if(settingsOpen) LocalizedStrings.ui_hide_the_vk_settings
                else if(expired) LocalizedStrings.ui_replace_the_reference_vk else LocalizedStrings.vk_turn_open_settings))
        }
        AnimatedVisibility(settingsOpen, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            VkTurnSettings()
        }
        if(!call.incoming && app.submarine.core.validVkCallLink(invitation)) {
            FilledTonalButton(onClick={
                try {
                    context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,android.net.Uri.parse(invitation)))
                } catch (_:android.content.ActivityNotFoundException) { openError=true }
            }) { Text(stringResource(LocalizedStrings.ui_open_the_call_of_the_interlocutor_in)) }
            if(openError) Text(stringResource(LocalizedStrings.ui_install_a_vk_or_browser_to_open))
        }
        }
        if (!call.incoming) Button(onClick = retry) { Text(stringResource(LocalizedStrings.ui_repeat_the_call)) }
        FilledTonalButton(onClick = close) { Text(stringResource(LocalizedStrings.ui_close)) }
    }
}

@Composable
internal fun VkVerificationCard(page:String,onError:(String)->Unit,close:()->Unit) {
    var fullPage by rememberSaveable(page) { mutableStateOf(false) }
    var ready by remember(page) { mutableStateOf(false) }
    var needsInput by remember(page) { mutableStateOf(false) }
    LaunchedEffect(page,ready) {
        if(!ready) { kotlinx.coroutines.delay(8000); needsInput=true }
    }
    VkPageDialog(!fullPage,close,if(fullPage && !ready) null else if(fullPage) "К проверке" else if(ready) "Вся страница" else "Открыть VK",{ fullPage=!fullPage }) {
        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                    androidx.compose.ui.viewinterop.AndroidView(factory={ ctx -> android.webkit.WebView(ctx).apply {
                        val guestNameScript=ctx.assets.open("vk-guest-name.js").bufferedReader().use { it.readText() }
                        settings.javaScriptEnabled=true
                        settings.domStorageEnabled=true
                        settings.allowFileAccess=false
                        settings.allowContentAccess=false
                        settings.builtInZoomControls=true
                        settings.displayZoomControls=false
                        settings.userAgentString="Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
                        settings.useWideViewPort=true
                        settings.loadWithOverviewMode=true
                        val origins=setOf("https://vk.ru","https://*.vk.ru","https://vk.com","https://*.vk.com")
                        observeVkChallenge(origins,
                            onVisible = { if (!ready) { ready=true; fullPage=false } },
                            onExpiredLink = { onError(app.submarine.net.VK_LINK_EXPIRED) })
                        webViewClient=object:android.webkit.WebViewClient() {
                            override fun onReceivedError(view:android.webkit.WebView,request:android.webkit.WebResourceRequest,error:android.webkit.WebResourceError) {
                                if(request.isForMainFrame) onError("Не удалось загрузить страницу проверки VK.")
                            }
                            override fun onReceivedHttpError(view:android.webkit.WebView,request:android.webkit.WebResourceRequest,response:android.webkit.WebResourceResponse) {
                                if(request.isForMainFrame && response.statusCode>=400) onError("Страница проверки VK недоступна (HTTP ${response.statusCode}).")
                            }
                            override fun onPageFinished(view:android.webkit.WebView,url:String) {
                                if(app.submarine.core.validVkCallLink(url)) view.evaluateJavascript(guestNameScript,null)
                                view.focusVkChallenge(!fullPage)
                            }
                            override fun shouldOverrideUrlLoading(view:android.webkit.WebView,request:android.webkit.WebResourceRequest):Boolean =
                                request.isForMainFrame && !app.submarine.net.trustedVkPage(request.url.toString())
                        }
                        loadUrl(page)
                    } },modifier=Modifier.fillMaxSize(),onRelease={ it.stopLoading();it.destroy() },update={
                        it.visibility=if(ready || fullPage) android.view.View.VISIBLE else android.view.View.INVISIBLE
                        it.isVerticalScrollBarEnabled=fullPage
                        it.overScrollMode=android.view.View.OVER_SCROLL_NEVER
                        it.isHorizontalScrollBarEnabled=fullPage
                        it.settings.textZoom=if(fullPage) 100 else 92
                        it.focusVkChallenge(!fullPage)
                    })
            androidx.compose.animation.AnimatedVisibility(!ready && !fullPage,enter=fadeIn(),exit=fadeOut()) {
                Column(Modifier.padding(20.dp),horizontalAlignment=Alignment.CenterHorizontally,
                    verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    if(!needsInput) CircularProgressIndicator()
                    Text(if(needsInput) stringResource(LocalizedStrings.ui_the_check_hasn_t_come_up_yet) else stringResource(LocalizedStrings.ui_vk_requires_inspection_preparation),
                        textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                }
            }
        }
    }
}
