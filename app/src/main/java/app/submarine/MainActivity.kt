package app.submarine

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.google.zxing.BarcodeFormat
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import app.submarine.net.CallPhase
import app.submarine.net.LinkState
import app.submarine.net.ServiceAccess
import app.submarine.ui.*
import kotlinx.coroutines.*
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
    private val requestedChat = mutableStateOf<String?>(null)
    private val requestedCall = mutableStateOf<String?>(null)
    private fun acceptRequestedCallIfUnlocked() {
        val app = application as SubmarineApp
        val lock = app.appLock.state.value
        if(!lock.ready || lock.locked || lock.covered) return
        val id = requestedCall.value ?: return
        val call = app.calls.state.value
        if(call?.id == id && call.phase == CallPhase.INCOMING) app.calls.accept()
        requestedCall.value = null
    }
    override fun onUserLeaveHint() { super.onUserLeaveHint(); AudioNotice.visibility(false) }
    override fun onResume() { super.onResume(); AudioNotice.visibility(true); acceptRequestedCallIfUnlocked(); BackgroundConnection.visible = true; BackgroundConnection.start(this) }
    override fun onPause() { BackgroundConnection.visible = false; BackgroundConnection.releaseTransportIfUnused(application as SubmarineApp); super.onPause() }
    override fun onSaveInstanceState(outState:Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("verifiedPendingAnswer",requestedCall.value)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); requestedChat.value = intent.getStringExtra("chat"); requestedCall.value = (application as SubmarineApp).incomingCalls.takeAnswer(intent); acceptRequestedCallIfUnlocked() }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        val app = application as SubmarineApp
        requestedChat.value = intent.getStringExtra("chat")
        requestedCall.value = app.incomingCalls.takeAnswer(intent) ?: savedInstanceState?.getString("verifiedPendingAnswer")
        acceptRequestedCallIfUnlocked()
        setContent { AppLockGate(app.appLock) {
            LaunchedEffect(requestedCall.value) { acceptRequestedCallIfUnlocked() }
            // After unlocking, consume the answer before composing the old INCOMING screen.
            if(requestedCall.value == null) {
                Submarine(app.repository, app.transport,requestedChat.value) { requestedChat.value = null }
            } else {
                Surface(Modifier.fillMaxSize()) {}
            }
        } }

    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun Submarine(repo: Repository, transport: DirectTransport,requestedChat: String?,handledChat: () -> Unit) {
    val state by repo.state.collectAsStateWithLifecycle()
    val ready by repo.ready.collectAsStateWithLifecycle()
    val failure by repo.failure.collectAsStateWithLifecycle()
    val links by transport.links.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val calls = remember { (context.applicationContext as SubmarineApp).calls }
    val callState by calls.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val screenStates = rememberSaveableStateHolder()
    val networkStatus = rememberServiceAccess()
    val serviceAccess = networkStatus.access
    var tab by rememberSaveable { mutableStateOf("chats") }
    var chat by rememberSaveable { mutableStateOf<String?>(null) }
    var addChoice by remember { mutableStateOf(false) }
    var groupPage by rememberSaveable { mutableStateOf<String?>(null) }
    var invite by remember { mutableStateOf(false) }
    var dive by rememberSaveable { mutableStateOf(true) }
    var messageMenu by remember { mutableStateOf<Message?>(null) }
    var forwarding by remember { mutableStateOf<List<Message>?>(null) }
    var forwardingFrom by remember { mutableStateOf<String?>(null) }
    var forwardingGroup by remember { mutableStateOf<String?>(null) }
    var forwardingBusy by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<List<Message>?>(null) }
    var selectedMessages by remember(chat) { mutableStateOf<Set<String>>(emptySet()) }
    var media by remember { mutableStateOf<Message?>(null) }
    var export by remember { mutableStateOf<Message?>(null) }
    var saveChoice by remember { mutableStateOf<List<Message>>(emptyList()) }
    var saveCurrent by remember { mutableStateOf<Message?>(null) }
    var exportAlbum by remember { mutableStateOf<List<Message>>(emptyList()) }
    var editHost by remember { mutableStateOf<Peer?>(null) }
    var quote by remember { mutableStateOf("") }
    var replyReference by remember { mutableStateOf<ReplyReference?>(null) }
    var editing by remember { mutableStateOf<Message?>(null) }
    var draft by rememberSaveable(chat) { mutableStateOf("") }
    var selectedFiles by remember(chat) { mutableStateOf<List<Attachment>>(emptyList()) }
    var attachmentSheet by remember { mutableStateOf(false) }
    var pickingChat by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var exportChat by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingPeer by remember { mutableStateOf<Peer?>(null) }
    var clearChat by remember { mutableStateOf<String?>(null) }
    fun action(block: suspend () -> Unit) { scope.launch { try { block() } catch(e: CancellationException) { throw e } catch(e: Exception) { snack.showSnackbar(e.message ?: "Не удалось выполнить действие") } } }
    fun openChat(id: String) { chat = id; quote = ""; replyReference = null; editing = null; selectedFiles = emptyList() }
    fun openChatList() { chat = null }
    fun beginForward(message: List<Message>) { forwardingGroup = groupPage; groupPage = null; forwardingFrom = chat; forwarding = message; selectedMessages = emptySet(); chat = null; tab = "chats" }
    fun cancelForward() { if(!forwardingBusy) { forwarding = null; chat = forwardingFrom; groupPage = forwardingGroup; forwardingGroup = null; forwardingFrom = null } }
    fun chooseRecipient(id: String) {
        val message = forwarding
        if(message == null) openChat(id)
        else if(!forwardingBusy) {
            forwardingBusy = true
            action {
            try { repo.forward(message,id); forwarding = null; forwardingFrom = null; forwardingGroup = null; if(state.groups.any {it.id==id}) groupPage=id else openChat(id); snack.showSnackbar(if(message.size==1) "Сообщение переслано" else "Переслано сообщений: ${message.size}") }
            finally { forwardingBusy = false }
            }
        }
    }
    fun copy(value: String) { (context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(ClipData.newPlainText("Submarine",value)); action { snack.showSnackbar("Приглашение скопировано") } }
    LaunchedEffect(requestedChat,ready) { if(ready && requestedChat != null) { if(state.peers.any { it.id == requestedChat }) { openChat(requestedChat); dive = false }; handledChat() } }
    DisposableEffect(chat,lifecycle) {
        val observer = LifecycleEventObserver { _,event ->
            if(event == Lifecycle.Event.ON_RESUME) MessageNotifications.visibleChat = chat
            else if(event == Lifecycle.Event.ON_PAUSE) MessageNotifications.visibleChat = null
        }
        lifecycle.addObserver(observer)
        if(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) MessageNotifications.visibleChat = chat
        onDispose { lifecycle.removeObserver(observer); MessageNotifications.visibleChat = null }
    }
    DisposableEffect(lifecycle,ready) {
        val observer = LifecycleEventObserver { _, event -> if(event == Lifecycle.Event.ON_RESUME && ready) transport.start() else if(event == Lifecycle.Event.ON_PAUSE) BackgroundConnection.releaseTransportIfUnused(context.applicationContext as SubmarineApp) }
        lifecycle.addObserver(observer)
        if(ready && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) transport.start()
        onDispose { lifecycle.removeObserver(observer); BackgroundConnection.releaseTransportIfUnused(context.applicationContext as SubmarineApp) }
    }
    LaunchedEffect(chat,state.events.size,ready,state.sendReadReceipts) { if(ready && chat != null && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) runCatching { repo.read(chat!!) }.onFailure { snack.showSnackbar("Не удалось сохранить отметку прочтения") } }
    fun importSelection(uris: List<Uri>) { if(uris.isNotEmpty()) action {
        require(uris.size <= 10) { "За один раз можно выбрать до 10 файлов" }
        busy = true
        try { require(editing==null || uris.size==1) { "Для замены выберите одно вложение" }; val files = uris.map { repo.importFile(it) }; if(chat == pickingChat) { selectedFiles = files; attachmentSheet = false } }
        finally { busy = false }
    } }
    var publicWarning by remember { mutableStateOf(false) }
    var publicChat by rememberSaveable { mutableStateOf<String?>(null) }
    var uploadInfo by remember { mutableStateOf<String?>(null) }
    var uploadFraction by remember { mutableStateOf<Float?>(null) }
    val largePicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val recipient=publicChat
        if(uri!=null && recipient!=null) action {
            busy=true; uploadFraction=null; uploadInfo="Подготовка загрузки…"
            try {
                val api=app.submarine.net.DiskApi(app.submarine.net.YandexAccount(context))
                val (name,url)=api.shareLarge(context.contentResolver,uri) { sent,total ->
                    val amount=android.text.format.Formatter.formatFileSize(context,sent)
                    uploadFraction=if(total>0 && sent<total) (sent.toFloat()/total).coerceIn(0f,1f) else null
                    uploadInfo=if(total>0 && sent==total) "Публикуем ссылку…" else if(total>0) "Загрузка на Диск · "+(100.0*sent/total).toInt()+"% · "+amount else "Загрузка на Диск · "+amount
                }
                repo.send(recipient,"Файл без шифрования · "+name+"\n"+url)
            } finally {busy=false; uploadInfo=null}
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { importSelection(it) }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(10)) { importSelection(it) }

    val historySaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val id = exportChat; exportChat = null
        if(uri != null && id != null) action {
            withContext(Dispatchers.IO) {
                val text = exportHistory(repo.state.value,id,repo.identity.id)
                context.contentResolver.openOutputStream(uri,"wt")?.bufferedWriter(Charsets.UTF_8)?.use { it.write(text) } ?: error("Не удалось открыть файл")
            }
            snack.showSnackbar("История сохранена в TXT")
        }
    }
    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val value = export; export = null
        if(uri != null && value?.base?.attachment != null) action {
            val bytes = repo.attachmentBytes(value.base.origin,value.base.attachment)
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("Не удалось открыть файл") }
            snack.showSnackbar("Файл сохранён")
        }
    }
    val albumSaver = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        val items = exportAlbum; exportAlbum = emptyList()
        if(tree != null && items.isNotEmpty()) action {
            var saved = 0
            withContext(Dispatchers.IO) {
                val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,android.provider.DocumentsContract.getTreeDocumentId(tree))
                for(item in items) {
                    val file = item.base.attachment ?: continue
                    try {
                        val bytes = repo.attachmentBytes(item.base.origin,file)
                        val target = android.provider.DocumentsContract.createDocument(context.contentResolver,parent,file.mime,file.name.replace('/','_').replace('\\','_')) ?: error("Не удалось создать файл")
                        try { context.contentResolver.openOutputStream(target,"wt")?.use { it.write(bytes) } ?: error("Не удалось открыть файл") }
                        catch(e: Exception) { runCatching { android.provider.DocumentsContract.deleteDocument(context.contentResolver,target) }; throw e }
                        saved++
                    } catch(e: CancellationException) { throw e }
                    catch(e: Exception) { error("Сохранено $saved из ${items.size}. ${e.message ?: "Ошибка записи"}") }
                }
            }
            snack.showSnackbar("Сохранено фото: $saved")
        }
    }
    fun saveOne(message: Message) { message.base.attachment?.let { export = message; saver.launch(it.name.replace('/','_').replace('\\','_')) } }
    fun requestSave(message: Message) {
        val gif=message.base.attachment
        if(gif?.isGif==true) {
            if(state.saveGifInCache) action {
                repo.attachmentCache.saveGif(repo.attachmentBytes(message.base.origin,gif))
                snack.showSnackbar("GIF сохранена в меню смайликов")
            } else saveOne(message)
            return
        }
        if(gif?.mime?.startsWith("audio/")==true){saveOne(message);return}
        val photos = albumPhotosForSaving(state,message,repo.identity.id)
        if(photos.size > 1) { saveCurrent = message; saveChoice = photos } else saveOne(message)
    }
    BackHandler(chat != null || dive || forwarding != null || tab != "chats") { if(forwarding != null) cancelForward() else if(dive) dive = false else if(chat != null) chat = null else tab = if(tab == "settings") "chats" else if(tab in setOf("details","security")) "about" else "settings" }
    val dark = resolvedDark(state)
    val activity=remember(state.showActivity,state.events,state.callHistory,state.groups,state.statusActivity) { if(state.showActivity) activityTimes(state) else null }
    CompositionLocalProvider(LocalNickTints provides state.nickTints,LocalAudioChat provides (groupPage ?: chat),LocalActivityTimes provides activity,LocalMessageTextRight provides false) {
    SubmarineTheme(dark,state.themePalette,state.fontScale,state.fontStyle,state.boldText) {
        if (ready && state.checkUpdatesOnLaunch) UpdatePrompt()
        SideEffect {
            (context as? android.app.Activity)?.window?.let { window ->
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarDividerColor = android.graphics.Color.TRANSPARENT
                window.isNavigationBarContrastEnforced = false
                window.isStatusBarContrastEnforced = false
                WindowCompat.getInsetsController(window,window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
        }
        DisposableEffect(repo) { onDispose { SharedAudio.close() } }
        LaunchedEffect(callState?.id) { if(callState!=null) SharedAudio.close() }
        androidx.compose.animation.Crossfade(targetState = dive && failure == null,animationSpec = tween(600),label = "welcomeToChats") { showIntro ->
        if(showIntro) {
            DiveScreen(state.detailedSubmarine) { dive = false }
            return@Crossfade
        }
        if(!ready) {
            Surface(Modifier.fillMaxSize()) { Column(Modifier.fillMaxSize().padding(30.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.Center) {
                PixelSubmarine(Modifier.size(180.dp,120.dp)); Text(failure ?: "Открываем защищённую историю…",style = MaterialTheme.typography.bodyLarge)
                if(failure == null) LinearProgressIndicator(Modifier.padding(top = 24.dp))
            } }
            return@Crossfade
        }
        if(!state.profileComplete) {
            ProfileWelcome(repo)
            return@Crossfade
        }
        AnimatedContent(targetState = chat, modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopStart,
            transitionSpec = {
                val forward = targetState != null
                val direction = if(forward) 1 else -1
                ((fadeIn(tween(220)) + slideInHorizontally(tween(260)) { direction * it / 10 }) togetherWith
                    (fadeOut(tween(160)) + slideOutHorizontally(tween(260)) { -direction * it / 12 })).using(null)
            }, label = "dialogTransition") { screenId ->
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if(screenId != null || tab == "chats") SceneWallpaper(repo,if(screenId != null) state.chatWallpaper else state.listWallpaper)
        Scaffold(modifier = Modifier.fillMaxSize(),containerColor = Color.Transparent,contentColor = MaterialTheme.colorScheme.onBackground, snackbarHost = { SnackbarHost(snack) { data -> Snackbar(snackbarData=data,modifier=Modifier.padding(horizontal=16.dp,vertical=8.dp),shape=RoundedCornerShape(20.dp),containerColor=MaterialTheme.colorScheme.secondaryContainer,contentColor=MaterialTheme.colorScheme.onSecondaryContainer) } },floatingActionButton = {
            val showHelm = screenId == null && tab == "chats" && forwarding == null
            val playerInset by androidx.compose.animation.core.animateDpAsState(
                if(showHelm) 72.dp else 0.dp, tween(320), label="playerAboveHelm"
            )
            Box(contentAlignment=Alignment.BottomEnd) {
                FloatingControlVisibility(visible=showHelm) {
                    FloatingActionButton(onClick={ tab="settings" },modifier=Modifier.size(56.dp),shape=RoundedCornerShape(24.dp),
                        containerColor=MaterialTheme.colorScheme.primary,contentColor=MaterialTheme.colorScheme.onPrimary) { HelmIcon() }
                }
                if(screenId==null && groupPage==null) AudioMiniPlayer(Modifier.padding(bottom=playerInset))
            }
        }) { padding ->
            AnimatedContent(targetState = tab, modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.TopStart,
                transitionSpec = { (fadeIn(tween(220)) togetherWith fadeOut(tween(160))).using(null) },
                label = "sectionTransition") { section ->
              val destination = section to screenId
              screenStates.SaveableStateProvider(destination.second ?: destination.first) {
                val screenChat = destination.second
                Box(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize()) {
                if(screenChat == null && destination.first != "chats") Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { tab = if(destination.first == "settings") "chats" else if(destination.first in setOf("details","security")) "about" else "settings" }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack,"Назад") }
                    Text(if(destination.first == "settings") "К сообщениям" else if(destination.first in setOf("details","security")) "О приложении" else "Настройки",style = MaterialTheme.typography.labelLarge)
                }
                Box(Modifier.weight(1f)) {
                if(screenChat != null) {
                    val chat = screenChat
                    val peer = state.peers.find { it.id == chat }
                    val items = remember(state.events,state.hiddenMessages,state.delivered,chat) { messages(state,chat!!,repo.identity.id) }
                    ChatScreen(repo,chat!!,peer,items,links[chat],draft,{ draft = it },quote,editing != null,selectedFiles,busy,
                        back = { openChatList() },
                        discardAttachment={ voice -> selectedFiles=selectedFiles.filterNot { it.id==voice.id } },
                        onGif={ selectedFiles=if(editing!=null) listOf(it) else (selectedFiles+it).take(10) },
                        cancel = { quote = ""; replyReference = null; editing = null; selectedFiles = emptyList(); draft = "" },
                        attach = { attachmentSheet = true },attachmentPickerOpen=attachmentSheet,
                        send = { if(!busy && (draft.isNotBlank() || selectedFiles.isNotEmpty())) action {
                            busy = true
                            try { val currentChat = chat ?: return@action; if(editing != null) repo.edit(editing!!,draft,selectedFiles.singleOrNull()) else if(selectedFiles.isNotEmpty()) repo.sendAlbum(currentChat,draft,quote,selectedFiles,replyReference) else repo.send(currentChat,draft,quote,replyTo = replyReference)
                                draft = ""; quote = ""; replyReference = null; editing = null; selectedFiles = emptyList()
                            } finally { busy = false }
                        } },
                        videoCall={chat?.let {calls.start(it,true)}},call = { chat?.let {calls.start(it)} }, exportHistory = { exportChat = chat; historySaver.launch("Submarine-${java.time.LocalDate.now()}.txt") }, clearHistory = { clearChat = chat }, replySelection = { items.singleOrNull { it.base.id in selectedMessages }?.let { message -> quote = message.text.ifBlank { message.base.attachment?.name.orEmpty() }; replyReference = ReplyReference(message.base.messageId,message.base.origin,message.text.take(500),message.base.attachment?.name.orEmpty()); editing = null; selectedMessages = emptySet() } }, forwardSelection = { items.filter { it.base.id in selectedMessages }.takeIf { it.size in 1..20 && it.none { m->m.deleted } }?.let(::beginForward) }, selected = selectedMessages, toggle = { message -> selectedMessages = if(message.base.id in selectedMessages) selectedMessages - message.base.id else selectedMessages + message.base.id }, clearSelection = { selectedMessages = emptySet() }, deleteSelection = { confirmDelete = items.filter { it.base.id in selectedMessages } }, editSelection = { items.singleOrNull { it.base.id in selectedMessages }?.let { editing = it; selectedFiles=listOfNotNull(it.base.attachment); draft = it.text; quote = ""; replyReference = null; selectedMessages = emptySet() } }, menu = { if(!it.deleted || state.extraQuickActions) messageMenu = it }, open = { media = it }, save = ::requestSave, info = { if(peer != null) editHost = peer },openGroup={groupPage=it},removeContact = { deletingPeer = peer },manualRead = peer != null && !state.sendReadReceipts,reportRead = { action { repo.reportRead(chat); snack.showSnackbar("Подтверждения прочтения добавлены в очередь") } })
                } else when(destination.first) {
                    "chats" -> ChatsScreen(repo,state,links,serviceAccess,networkStatus,onChat = ::chooseRecipient,forwarding = forwarding,forwardingBusy = forwardingBusy,cancelForward = ::cancelForward,add = { addChoice = true },openGroup={groupPage=it},dive = { dive = true },network = { tab = "network" })
                    "network" -> NetworkScreen(repo,transport,state,links,add = { invite = true },edit = { editHost = it },dive = { dive = true })
                    "settings" -> SettingsHome { tab = it }
                    "quick" -> SettingsFeedbackHost { QuickSetup(repo) }
                    "appearance" -> SettingsFeedbackHost { GeneralSettings(repo,state,true) }
                    "notifications" -> SettingsFeedbackHost { NotificationSettings(repo) }
                    "calls" -> SettingsFeedbackHost { CallSettings(repo,state) }
                    "general" -> SettingsFeedbackHost { GeneralSettings(repo,state) }
                    "about" -> SettingsFeedbackHost(lowerNotice=true) { AboutScreen(repo,details = { tab = "details" },security = { tab = "security" }) }
                    "security" -> SecurityScreen()
                    "details" -> FeatureDetailsScreen()
                    "profile" -> SettingsFeedbackHost { ProfileScreen(repo,state,settings = { dark,read,typing -> action { repo.settings(dark,read,typing) } },invite = { invite = true }) }
                }
                } } }
              }
            }
        }
        }
        }
        deletingPeer?.let { peer -> DeleteContactDialog(peer.displayName,onDismiss = { deletingPeer = null },onDelete = { history -> action { (context.applicationContext as SubmarineApp).disk.removeContact(peer.id,history); context.getSystemService(android.app.NotificationManager::class.java).cancel(peer.id,1); if(callState?.peer == peer.id) calls.end(); deletingPeer = null; editHost = null; chat = null; tab = "chats"; snack.showSnackbar("Контакт удалён") } }) }
        if(uploadInfo!=null) AlertDialog(onDismissRequest={},title={Text("Яндекс Диск")},text={Column { Text(uploadInfo.orEmpty()); Spacer(Modifier.height(8.dp)); uploadFraction?.let { fraction -> LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth()) } ?: LinearProgressIndicator(Modifier.fillMaxWidth()) }},confirmButton={})
        if(publicWarning) AlertDialog(onDismissRequest={publicWarning=false},title={Text("Загрузить без шифрования?")},text={Text("Яндекс и любой обладатель ссылки смогут открыть файл. Чтобы отозвать доступ, удалите публикацию на Диске. В чат будет отправлена ссылка.")},confirmButton={TextButton(onClick={publicWarning=false; largePicker.launch(arrayOf("*/*"))}) { Text("Выбрать файл") }},dismissButton={TextButton(onClick={publicWarning=false}) { Text("Отмена") }})
        if(attachmentSheet) RecentPhotoSheet(busy = busy,onLarge={publicChat=chat; attachmentSheet=false; publicWarning=true},onDismiss = { attachmentSheet = false },onSelect = { pickingChat = chat; importSelection(it) },onDocuments = { pickingChat = chat; picker.launch(arrayOf("*/*")) },onSystemPicker = { pickingChat = chat; photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) })
        if(addChoice) AddConversationSheet({addChoice=false},{addChoice=false; invite=true},{addChoice=false; groupPage=""})
        groupPage?.let { GroupPage(repo,state,it.ifEmpty { null },open={media=it},save=::requestSave,forward=::beginForward) { groupPage=null } }
        if(invite) InviteDialog(repo,onClose = { invite = false },copy = ::copy,share = {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT,repo.invitation()) },"Пригласить в Submarine"))
        },add = { value,host -> action { repo.addPeer(value,host); invite = false; snack.showSnackbar("Контакт добавлен. Передайте ему своё приглашение.") } })
        editHost?.let { peer ->
            AlertDialog(onDismissRequest = { editHost = null },title = { Text("Информация о контакте") },text = { Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Avatar(peer.displayName,photo = peer.avatar,actor=peer.id)
                Text(peer.displayName,Modifier.nickShimmer(peer.id,MaterialTheme.colorScheme.surfaceContainerHigh),color=nickColor(peer.id,MaterialTheme.colorScheme.surfaceContainerHigh),style = MaterialTheme.typography.titleLarge)
                if(peer.status.isNotBlank()) Text(peer.status)
                LocalActivityTimes.current?.get(peer.id)?.let { Text("Последняя активность по событиям: "+SimpleDateFormat("dd.MM.yyyy HH:mm",Locale.getDefault()).format(Date(it))) }
                Text("Ключ контакта",style = MaterialTheme.typography.labelLarge)
                Text(peer.id.chunked(8).joinToString(" "),style = MaterialTheme.typography.bodySmall)
                Text("Сверьте этот ключ с собеседником по доверенному каналу.",style = MaterialTheme.typography.bodySmall)
            } },confirmButton = { TextButton(onClick = { editHost = null }) { Text("Закрыть") } })
        }
        callState?.let { call -> val callPeer = state.peers.find { it.id == call.peer }
            CallScreen(call,callPeer,calls,state.callRecordingEnabled,state.experimentalVideo) { Avatar(callPeer?.displayName ?: "",photo = callPeer?.avatar.orEmpty(),size = 96.dp,actor=callPeer?.id) }
        }
        messageMenu?.let { message ->
            MessageMenuDialog("Сообщение",if(message.deleted) "Сообщение удалено" else message.text.ifBlank { message.base.attachment?.name.orEmpty() },{messageMenu=null}) {
                if(!message.deleted) ReactionPicker(message.reactions[repo.identity.id]) { emoji -> action { repo.react(message,emoji) }; messageMenu=null }
                if(!message.deleted) {
                    val chatId=message.base.chatId
                    val active=state.chatPins[chatId]?.get(message.base.id)?.active==true
                    PinQuickAction(active) { messageMenu=null; action { repo.pinMessage(chatId,message.base.id,!active) } }
                }
                if(!message.deleted) CopyMessageLinkCommand(message.text) { showNotice ->
                    messageMenu=null
                    if(showNotice) action { snack.showSnackbar("Ссылка скопирована") }
                }
                if(!message.deleted && message.base.attachment?.canSaveFromQuickMenu()==true)
                    QuickCommand(if(message.base.attachment.isGif) "Скачать GIF" else "Сохранить",Icons.Outlined.SaveAlt) { messageMenu=null;requestSave(message) }
                if(state.extraQuickActions) {
                    QuickCommand("Ответить",Icons.AutoMirrored.Outlined.Reply) { quote = message.text.ifBlank { message.base.attachment?.name.orEmpty() }; replyReference = ReplyReference(message.base.messageId,message.base.origin,message.text.take(500),message.base.attachment?.name.orEmpty()); editing = null; messageMenu = null }
                    QuickCommand("Выделить",Icons.Outlined.CheckCircle) { selectedMessages = setOf(message.base.id); messageMenu = null }
                    QuickCommand("Удалить",Icons.Outlined.DeleteOutline,danger=true) { confirmDelete = listOf(message); messageMenu = null }
                    QuickCommand("Переслать",Icons.AutoMirrored.Outlined.Forward) { beginForward(listOf(message)); messageMenu = null }
                    if(message.base.origin == repo.identity.id && !message.deleted) {
                        QuickCommand("Редактировать",Icons.Outlined.Edit) { editing = message; selectedFiles=listOfNotNull(message.base.attachment); draft = message.text; quote = ""; replyReference = null; messageMenu = null }
                        
                    }
                }
            }
        }
        clearChat?.let { id -> AlertDialog(onDismissRequest = { clearChat = null },title = { Text("Очистить историю?") },text = { Text("Все сообщения этого диалога будут скрыты на вашем устройстве. У собеседника переписка останется. При необходимости сначала экспортируйте её в TXT.") },confirmButton = { TextButton(onClick = { action { repo.clearHistory(id); clearChat = null; selectedMessages = emptySet(); editing = null; quote = ""; replyReference = null; draft = "" } }) { Text("Очистить у себя") } },dismissButton = { TextButton(onClick = { clearChat = null }) { Text("Отмена") } }) }
        confirmDelete?.let { chosen -> AlertDialog(onDismissRequest = { confirmDelete = null },title = { Text("Удалить сообщений: ${chosen.size}?") },text = { Column {
            Text("Удаление у себя скрывает сообщения только на этом устройстве.")
            DialogAction("У себя",Icons.Outlined.DeleteOutline) { action { repo.deleteMessages(chosen,false); confirmDelete = null; selectedMessages = emptySet() } }
            if(chosen.all { it.base.origin == repo.identity.id && !it.deleted } && chosen.any { it.base.chatId != repo.identity.id }) {
                DialogAction("У всех",Icons.Outlined.DeleteForever) { action { repo.deleteMessages(chosen,true); confirmDelete = null; selectedMessages = emptySet(); snack.showSnackbar("Удаление добавлено в очередь") } }
                Text("Запрос дойдёт при восстановлении связи. Сохранённые копии останутся.",style = MaterialTheme.typography.bodySmall)
            } else if(chosen.any { it.base.origin != repo.identity.id }) Text("У всех можно удалить только свои сообщения.",style = MaterialTheme.typography.bodySmall)
        } },confirmButton = { TextButton(onClick = { confirmDelete = null }) { Text("Отмена") } }) }

        if(saveChoice.isNotEmpty()) AlertDialog(onDismissRequest = { saveChoice = emptyList(); saveCurrent = null },title = { Text("Сохранить фото") },text = {
            Column {
                DialogAction("Все фото · ${saveChoice.size} шт.",Icons.Outlined.Collections) { exportAlbum = saveChoice; saveChoice = emptyList(); saveCurrent = null; albumSaver.launch(null) }
                DialogAction("Только это фото",Icons.Outlined.Image) { val item = saveCurrent; saveChoice = emptyList(); saveCurrent = null; if(item != null) saveOne(item) }
            }
        },confirmButton = { TextButton(onClick = { saveChoice = emptyList(); saveCurrent = null }) { Text("Отмена") } },shape = RoundedCornerShape(24.dp))
        media?.let { message -> val file = message.base.attachment
            val album=remember(state.events,state.hiddenMessages,message.base.albumId,message.base.chatId,message.base.origin) { albumPhotosForSaving(state,message,repo.identity.id) }
            val index=album.indexOfFirst { it.base.id==message.base.id }
            val gifAuthor=if(file?.mime=="image/gif") state.groups.find { it.id==message.base.chatId }?.lines?.find { it.id==message.base.id }?.author ?: message.base.origin else null
            if(file != null) MediaViewer(repo,message,allowSave=gifAuthor!=repo.identity.id,close = { media = null },
                position=if(album.size>1) "${index+1} / ${album.size}" else "", album=album,onPage={media=it},save = { requestSave(message) },
                external = { action {
                    openAttachmentExternally(context,repo,message.base.origin,file)
                } })
        }
        }
    }
}

}

@Composable private fun Caption(text: String) { Text(text,color = MaterialTheme.colorScheme.onSurfaceVariant,fontSize = 10.sp,letterSpacing = 2.sp) }
private val avatarImages=object:android.util.LruCache<String,android.graphics.Bitmap>(3*1024*1024) {
    override fun sizeOf(key:String,value:android.graphics.Bitmap)=value.allocationByteCount
}

@Composable internal fun Avatar(name: String,saved: Boolean = false,photo: String = "",size: androidx.compose.ui.unit.Dp = 50.dp, actor:String?=null) {
    val image=key(photo) { produceState(avatarImages.get(photo)?.asImageBitmap(),photo) {
        if(value==null && photo.length in 1..65_536) value=kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            (avatarImages.get(photo) ?: runCatching { app.submarine.net.smallLinkBitmap(android.util.Base64.decode(photo,android.util.Base64.NO_WRAP)) }.getOrNull()?.also { avatarImages.put(photo,it) })?.asImageBitmap()
        }
    }.value }
    Box(Modifier.size(size)) {
    Box(Modifier.size(size).clip(LocalAvatarShape.current).background(MaterialTheme.colorScheme.secondaryContainer),contentAlignment = Alignment.Center) {
        if(!saved && image != null) Image(image,null,Modifier.fillMaxSize(),contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        else if(saved) Icon(Icons.Outlined.BookmarkBorder,null,tint = MaterialTheme.colorScheme.primary) else Text(name.take(1).uppercase(),fontSize = 21.sp,color = MaterialTheme.colorScheme.primary)
    }
        val activity=LocalActivityTimes.current
        if(activity!=null && actor!=null) ActivityDot(activity[actor] ?: 0L,Modifier.align(Alignment.BottomEnd))
    }
}
@OptIn(ExperimentalFoundationApi::class)
@Composable private fun ChatsScreen(repo: Repository,state: VaultState,links: Map<String,LinkState>,serviceAccess: ServiceAccess,networkStatus: app.submarine.net.NetworkStatus,onChat: (String)->Unit,forwarding: List<Message>?,forwardingBusy: Boolean,cancelForward: ()->Unit,add: ()->Unit,openGroup:(String)->Unit,dive: ()->Unit,network: ()->Unit) {
    val orderScope=rememberCoroutineScope()
    var ordering by remember { mutableStateOf(false) }
    var ordered by remember { mutableStateOf(emptyList<String>()) }
    val groups=remember(state.groups) { state.groups.filterNot { it.closed }.associateBy { "group-"+it.id } }
    val contacts=remember(state.peers) { state.peers.associateBy { it.id } }
    val eventsByChat=remember(state.events) { state.events.groupBy { it.chatId } }
    val lastCalls=remember(state.callHistory) { state.callHistory.groupBy { it.peer }.mapValues { (_,calls) -> calls.maxBy { it.timestamp } } }
    val available=remember(groups,contacts,forwarding==null) { (if(forwarding==null) groups.keys.toList() else groups.filterValues { !it.invited }.keys.toList()) + contacts.keys }
    val keys=remember(available,state.chatOrder,ordered,ordering) { orderedChatKeys(available,if(ordering) ordered else state.chatOrder) }
    val currentKeys by rememberUpdatedState(keys)
    val bannerContext = LocalContext.current
    val bannerPreferences = remember { bannerContext.getSharedPreferences("ui_preferences",android.content.Context.MODE_PRIVATE) }
    var showWelcome by remember { mutableStateOf(!bannerPreferences.getBoolean("welcome_dismissed",false)) }
    var scene by remember { mutableStateOf(false) }
    if(scene) AlertDialog(onDismissRequest = { scene = false },title = { Text("Состояние сети") },
        text = { Column(horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(24.dp)) {
            ConnectionSubmarine(serviceAccess,Modifier.size(220.dp),state.detailedSubmarine)
            NetworkStatusRow("Доступ к глобальной сети",networkStatus.google)
            NetworkStatusRow("Доступ к API Яндекс Диска",networkStatus.disk)

        } },confirmButton = { FilledTonalButton(onClick={scene=false},shape=RoundedCornerShape(16.dp),modifier=Modifier.heightIn(min=48.dp)) { Text("Закрыть") } })
    val chatsScroll = rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize().scrollDecoration(chatsScroll,transparentEdges = state.listWallpaper.isNotEmpty()),state = chatsScroll,contentPadding = PaddingValues(bottom = 104.dp)) {
        if(forwarding != null) stickyHeader {
            Surface(color = MaterialTheme.colorScheme.primaryContainer,shape = RoundedCornerShape(bottomStart = 24.dp,bottomEnd = 24.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.AutoMirrored.Outlined.Forward,null)
                        Text("Выберите получателя",Modifier.weight(1f).padding(horizontal = 12.dp),style = MaterialTheme.typography.titleLarge)
                        IconButton(enabled = !forwardingBusy,onClick = cancelForward) { Icon(Icons.Outlined.Close,"Отменить пересылку") }
                    }
                    Text(forwarding.singleOrNull()?.let { chatPreview(it.text,it.base.attachment).ifBlank { "Сообщение" } } ?: "Выбрано сообщений: ${forwarding.size}",maxLines = 2,overflow = TextOverflow.Ellipsis)
                    Text("Нажмите на чат, чтобы переслать сообщение",style = MaterialTheme.typography.bodySmall)
                    if(forwardingBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        if(forwarding == null) item { Row(Modifier.fillMaxWidth().padding(24.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.SpaceBetween) {
            Column { Caption("НА СВОЕЙ ВОЛНЕ"); ConnectionWordmark(serviceAccess,state.wordmarkMode,state.wordmarkSeconds) }
            IconButton(onClick = { scene = true },modifier = Modifier.size(96.dp,72.dp)) { ConnectionSubmarine(serviceAccess,Modifier.size(72.dp),state.detailedSubmarine) }
        } }
        if(forwarding == null) item { Row(Modifier.fillMaxWidth().padding(start = 24.dp,end = 16.dp,top = 18.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.SpaceBetween) { Text("Сообщения",style = MaterialTheme.typography.titleMedium); Row { if(ordering || keys.size>1) IconButton(onClick={ if(ordering) { val ids=keys; orderScope.launch { repo.orderChats(ids); ordering=false } } else {ordered=keys; ordering=true} }) { androidx.compose.animation.Crossfade(ordering,label="order") { edit -> Icon(if(edit) Icons.Outlined.Check else Icons.Outlined.Edit,if(edit) "Сохранить порядок" else "Изменить порядок") } }; IconButton(onClick = add) { Icon(Icons.Outlined.Add,"Добавить") } } } }
        if(state.showSavedChat) item { ChatRow("Сохранённое",remember(eventsByChat,state.hiddenMessages) { messages(state,repo.identity.id,repo.identity.id,eventsByChat[repo.identity.id].orEmpty()).lastOrNull() }?.let { if(it.deleted) "Сообщение удалено" else chatPreview(it.text,it.base.attachment) } ?: "Заметки и файлы на этом устройстве",true,false) { onChat(repo.identity.id) } }
        items(keys,key={it}) { key ->
            val group=groups[key]
            val peer=contacts[key]
            Row(Modifier.fillMaxWidth().animateItem(),verticalAlignment=Alignment.CenterVertically) { Box(Modifier.weight(1f)) {
                if(group!=null) ChatRow(group.title,if(group.invited) "Приглашение в группу" else group.lines.lastOrNull {it.id !in group.hiddenLines}?.let { chatPreview(it.text,it.attachment) } ?: "Групповой чат",false,false) { if(!ordering && !forwardingBusy) { if(forwarding!=null) onChat(group.id) else openGroup(group.id) } }
                else if(peer!=null) {
                    val history=remember(eventsByChat[peer.id],state.hiddenMessages,peer.id) { messages(state,peer.id,repo.identity.id,eventsByChat[peer.id].orEmpty()) }
                    val unread=remember(history,state.seen) { history.count { it.base.origin==peer.id && !it.deleted && it.base.id !in state.seen } }
                    val last=history.lastOrNull()
                    val lastCall=lastCalls[peer.id]
            ChatRow(peer.displayName + remember(peer.status) { statusEmoji(peer.status) },if(lastCall != null && lastCall.timestamp > (last?.base?.timestamp ?: 0)) callDescription(lastCall) else last?.let { if(it.deleted) "Сообщение удалено" else chatPreview(it.text,it.base.attachment) } ?: peer.status.ifBlank { "Начните разговор" },false,links[peer.id]?.connected == true,unread,peer.avatar,peer.id) { if(!ordering) onChat(peer.id) }
                }
            }; AnimatedVisibility(ordering) { Icon(Icons.Outlined.Menu,"Перетащить "+(group?.title ?: peer?.displayName.orEmpty()),Modifier.size(48.dp).pointerInput(key) {
                var offset=0f
                detectDragGestures(onDragStart={offset=0f}) { change,delta ->
                    change.consume(); offset+=delta.y
                    if(kotlin.math.abs(offset)>=48.dp.toPx()) {
                        val draft=currentKeys
                        val from=draft.indexOf(key)
                        if(from>=0) {
                            val to=(from+if(offset>0) 1 else -1).coerceIn(draft.indices)
                            if(from!=to) ordered=draft.toMutableList().apply { add(to,removeAt(from)) }
                        }
                        offset=0f
                    }
                }
            }.padding(10.dp)) } }
        }
        if(showWelcome && forwarding == null) item { Surface(color = MaterialTheme.colorScheme.surfaceContainer,shape = RoundedCornerShape(22.dp),modifier = Modifier.padding(24.dp).fillMaxWidth()) {
            Column(Modifier.padding(22.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Caption("ВАШ КРУГ ОБЩЕНИЯ"); Text("Ближе друг к другу.",style = MaterialTheme.typography.titleLarge) }
                    IconButton(onClick = { showWelcome = false; bannerPreferences.edit().putBoolean("welcome_dismissed",true).apply() }) { Icon(Icons.Outlined.Close,"Скрыть подсказку знакомства") }
                }
                Text("Обменяйтесь приглашениями через QR или с помощью ссылок",style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = add,contentPadding = PaddingValues(0.dp)) { Text("Добавить друга"); Icon(Icons.Outlined.NorthEast,null,Modifier.padding(start = 8.dp).size(16.dp)) }
            }
        } }
    }
}
private fun chatPreview(text: String, file: Attachment?): String = text.ifBlank {
    if (file?.mime == "audio/x-submarine-voice") "Голосовое сообщение" else file?.name.orEmpty()
}

@Composable private fun ChatRow(name: String,preview: String,saved: Boolean,online: Boolean,unread: Int = 0,photo: String = "",actor:String?=null,click: ()->Unit) {
    val shape = RoundedCornerShape(22.dp)
    Surface(onClick = click,shape = shape,color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = .58f),contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp,MaterialTheme.colorScheme.outline.copy(alpha = .12f)),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 4.dp).clip(shape)) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 14.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Avatar(name,saved,photo,actor=actor)
        Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(5.dp)) { Text(name,color=nickColor(actor,MaterialTheme.colorScheme.surfaceContainer),modifier=Modifier.nickShimmer(actor,MaterialTheme.colorScheme.surfaceContainer),fontWeight = FontWeight.SemiBold); Text(preview,maxLines = 1,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if(unread > 0) Badge { Text(if(unread > 99) "99+" else unread.toString()) }

    }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun ChatScreen(repo: Repository,chat: String,peer: Peer?,messages: List<Message>,link: LinkState?,draft: String,onDraft: (String)->Unit,quote: String,editing: Boolean,files: List<Attachment>,busy: Boolean,back: ()->Unit,cancel: ()->Unit,attach: ()->Unit,send: ()->Unit,call: ()->Unit,exportHistory: ()->Unit,clearHistory: ()->Unit,replySelection: ()->Unit,forwardSelection: ()->Unit,selected: Set<String>,toggle: (Message)->Unit,clearSelection: ()->Unit,deleteSelection: ()->Unit,editSelection: ()->Unit,menu: (Message)->Unit,open: (Message)->Unit,save: (Message)->Unit,info: ()->Unit,openGroup:(String)->Unit={},removeContact: ()->Unit = {},manualRead: Boolean = false,reportRead: ()->Unit = {},videoCall:()->Unit={},attachmentPickerOpen:Boolean=false,discardAttachment:(Attachment)->Unit={cancel()},onGif:((Attachment)->Unit)?=null) {
    val deliveryState by repo.state.collectAsStateWithLifecycle()
    val uploaded by (LocalContext.current.applicationContext as SubmarineApp).disk.uploaded.collectAsStateWithLifecycle()
    val timeline = remember(messages,deliveryState.callHistory,chat) { chatTimeline(messages,deliveryState.callHistory,chat) }
    val bubbleWidths=remember(chat) { BubbleWidths() }
    val displayedWidths=remember(chat) { BubbleWidths() }
    val ranges=remember(timeline,deliveryState.mergeMinuteMessages,bubbleWidths) {
        if(deliveryState.mergeMinuteMessages) MinuteLayoutIndex(timeline,{it.messages.firstOrNull()?.base?.origin},{it.timestamp},{bubbleWidths[it.key] ?: 0},{it.messages.firstOrNull()?.base?.forwarded==true}) else null
    }
    val appended=rememberAppendedTail(chat,timeline) { it.key }
                fun seamAt(index:Int):Boolean {
                    if(ranges?.get(index)?.let { index>it.first }==true) return true
                    if(!deliveryState.mergeMinuteMessages || index<=0 || index>=timeline.size) return false
                    val a=timeline[index-1]
                    val b=timeline[index]
                    if(a.key in bubbleWidths && b.key in bubbleWidths) return false
                    return a.messages.firstOrNull()?.base?.let { prev -> b.messages.firstOrNull()?.base?.let { prev.origin==it.origin && prev.forwarded==it.forwarded } }==true && a.timestamp/60_000==b.timestamp/60_000
                }
                
    val queuedCount = deliveryState.events.count { it.chatId == chat && it.kind == Kind.MESSAGE && it.id in deliveryState.outbox && it.id !in uploaded }
    BackHandler(selected.isNotEmpty()) { clearSelection() }
    var historyMenu by remember { mutableStateOf(false) }
    val chatScope = rememberCoroutineScope()
    var aliasDraft by rememberSaveable(chat) { mutableStateOf<String?>(null) }
    var aliasError by remember(chat) { mutableStateOf<String?>(null) }
    if(peer!=null && aliasDraft!=null) AlertDialog(onDismissRequest={aliasDraft=null},title={Text("Переименовать контакт")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(aliasDraft.orEmpty(),{aliasDraft=it.take(64); aliasError=null},label={Text("Имя на этом устройстве")},placeholder={Text(peer.name)},singleLine=true)
            Text("Оставьте поле пустым, чтобы использовать имя из профиля.",style=MaterialTheme.typography.bodySmall)
            aliasError?.let {Text(it,color=MaterialTheme.colorScheme.error)}
        }
    },confirmButton={TextButton(onClick={val name=aliasDraft.orEmpty(); chatScope.launch {
        try { repo.renamePeer(peer.id,name); aliasDraft=null } catch(e:CancellationException) {throw e} catch(e:Exception) {aliasError=e.localizedMessage ?: "Не удалось сохранить имя"}
    }}) {Text("Сохранить")}},dismissButton={TextButton(onClick={aliasDraft=null}) {Text("Отмена")}})
    val position = rememberChatScrollPosition("${repo.identity.id}/chat/$chat", remember(timeline) { timeline.map { it.key } })
    val list = position.list
    val pins=remember(chat) { PinBrowser() }
    val marks=deliveryState.chatPins[chat].orEmpty()
    val pinnedRows=remember(timeline,marks) {
        if(marks.isEmpty()) emptyList() else buildList {
            timeline.forEachIndexed { index,entry -> entry.messages.forEach { m ->
                marks[m.base.id]?.takeIf { it.active && !m.deleted }?.let { add(PinnedRow(m.base.id,index,pinExcerpt(m.text,m.base.attachment),m.base.timestamp,it.order)) }
            } }
        }
    }
    val visibleIds by remember(list) { derivedStateOf { list.layoutInfo.visibleItemsInfo.map { it.key }.toSet() } }
    var followingLatest by remember(chat) { mutableStateOf(position.openedAtEnd) }
    var autoScrolling by remember(chat) { mutableStateOf(false) }
    var pendingNew by remember(chat) { mutableStateOf<Set<String>>(emptySet()) }
    var previousIds by remember(chat) { mutableStateOf(messages.map { it.base.id }.toSet()) }
    var scrollRequest by remember(chat) { mutableIntStateOf(0) }
    val messageIds = remember(messages) { messages.map { it.base.id }.toSet() }
    LaunchedEffect(list) {
        snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling,canForward) ->
            if(scrolling && !autoScrolling) {
                followingLatest = !canForward
                if(followingLatest) pendingNew = emptySet()
            }
        }
    }
    LaunchedEffect(messageIds) {
        val added = messages.filter { it.base.id !in previousIds }
        previousIds = messageIds
        pendingNew = pendingNew.intersect(messageIds)
        if(added.isNotEmpty()) {
            if(followingLatest || added.any { it.base.origin == repo.identity.id }) {
                followingLatest = true; pendingNew = emptySet(); scrollRequest++
            } else pendingNew = pendingNew + added.map { it.base.id }
        }
    }
    // Status text and decoded previews can change item heights after the first scroll.
    // Keep the end anchored only while the user is following the latest messages.
    LaunchedEffect(scrollRequest,messages,deliveryState.callHistory) {
        if(pins.selected==null && !pins.listing && followingLatest && timeline.isNotEmpty() && !list.isScrollInProgress && !autoScrolling) {
            autoScrolling = true
            try { withFrameNanos { }; list.scrollToItem(timeline.size) }
            finally { autoScrolling = false }
            if(scrollRequest>0) list.followGrowingTail(timeline.size) { followingLatest }
        }
    }
    PinJumpEffect(pins,pinnedRows,list) { followingLatest=false }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(8.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = { if(!pins.back()) back() }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack,"Назад") }; Avatar(peer?.displayName ?: "Сохранённое",peer == null,peer?.avatar.orEmpty(),actor=peer?.id)
            Column(Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable(onClick=info).padding(horizontal=4.dp)) {
                ChatHeaderName(peer?.displayName ?: "Сохранённое",Modifier.nickShimmer(peer?.id),color=nickColor(peer?.id))
                val diskContact=peer?.diskUrl?.isNotEmpty()==true
                val context=LocalContext.current
                val hints=remember {context.getSharedPreferences("chat-header-hints",android.content.Context.MODE_PRIVATE)}
                val hintKey="${repo.identity.id}/$chat"
                var showHint by remember(hintKey,diskContact) {mutableStateOf(diskContact && !hints.getBoolean(hintKey,false))}
                LaunchedEffect(hintKey,showHint) {
                    if(showHint) {
                        hints.edit().putBoolean(hintKey,true).apply()
                        kotlinx.coroutines.delay(1800)
                        showHint=false
                    }
                }
                val subtitle=when {
                    peer==null -> "Только на устройстве"
                    showHint -> "через Яндекс Диск"
                    peer.status.isNotBlank() -> peer.status
                    diskContact -> ""
                    link?.connected==true -> "на связи"
                    else -> "ожидаем соединение"
                }
                androidx.compose.animation.Crossfade(subtitle,modifier=Modifier.animateContentSize(animationSpec=tween(240),alignment=Alignment.TopStart),label="groupOrProfileStatus") { value ->
                    if(value.isNotEmpty()) ContactSubtitle(value)
                }
            }
            PinButtonsVisibility(deliveryState.pinShortcut && pinnedRows.isNotEmpty()) { LatestPinButton(pinnedRows,pins) }
            AnimatedVisibility(peer!=null && deliveryState.callsEnabled && deliveryState.experimentalVideo && deliveryState.videoShortcut) {
                IconButton(onClick=videoCall) { Icon(Icons.Outlined.Videocam,"Видеовызов") }
            }
            AnimatedVisibility(peer!=null && deliveryState.callsEnabled) {
                IconButton(onClick=call) { Icon(Icons.Outlined.Call,"Позвонить") }
            }
            Box {
                IconButton(onClick = { historyMenu = true }) { Icon(Icons.Outlined.MoreVert,"Меню диалога") }
                DropdownMenu(expanded = historyMenu,onDismissRequest = { historyMenu = false },shape = RoundedCornerShape(20.dp)) {
                    DropdownMenuItem(text={Text("Закрепления")},leadingIcon={Icon(Icons.Outlined.PushPin,null)},onClick={historyMenu=false;pins.listing=true})
                    if(manualRead) DropdownMenuItem(text = { Text("Сообщить о прочтении") },leadingIcon = { Icon(Icons.Outlined.DoneAll,null) },onClick = { historyMenu = false; reportRead() })
                    DropdownMenuItem(text = { Text("Экспорт истории") },onClick = { historyMenu = false; exportHistory() },leadingIcon = { Icon(Icons.Outlined.SaveAlt,null) })
                    DropdownMenuItem(text = { Text("Очистить историю") },onClick = { historyMenu = false; clearHistory() },leadingIcon = { Icon(Icons.Outlined.DeleteOutline,null) })
                    if(peer != null) DropdownMenuItem(text = { Text("Информация о контакте") },leadingIcon = { Icon(Icons.Outlined.PersonOutline,null) },onClick = { historyMenu = false; info() })
                    if(peer != null) DropdownMenuItem(text = { Text("Переименовать контакт") },leadingIcon={ Icon(Icons.Outlined.Edit,null) },onClick={historyMenu=false; aliasError=null; aliasDraft=peer.localName.ifBlank { peer.name }})
                    if(peer != null) DropdownMenuItem(text = { Text("Удалить контакт",color = MaterialTheme.colorScheme.error) },leadingIcon = { Icon(Icons.Outlined.PersonRemove,null,tint = MaterialTheme.colorScheme.error) },onClick = { historyMenu = false; removeContact() })
                }
            }
        }
        
        PinNavigation(pins,pinnedRows)
        Box(Modifier.weight(1f).fillMaxWidth()) {
        LazyColumn(Modifier.fillMaxSize().followComposer(list).scrollDecoration(list,transparentEdges = deliveryState.chatWallpaper.isNotEmpty()),state = list,contentPadding = PaddingValues(16.dp)) {
            if(timeline.isEmpty()) item { Text("Здесь начинается ваша переписка.",Modifier.padding(16.dp),color = MaterialTheme.colorScheme.onSurfaceVariant) }
            itemsIndexed(timeline,key = { _,entry -> entry.key }) { index,entry ->
                val joinAbove=seamAt(index)
                val tightTop=joinAbove && !deliveryState.showEachMessageTime
                val tightBottom=seamAt(index+1) && !deliveryState.showEachMessageTime
                val gap by androidx.compose.animation.core.animateDpAsState(if(index==0 || joinAbove) 0.dp else 12.dp,tween(220),label="Message spacing")
                Column(Modifier.fillMaxWidth().expandJoinedRow(entry.key,joinAbove,appended).padding(top=gap)) {
                if(entry.call != null) CallHistoryBubble(entry.call)
                else {
                val group = entry.messages
                val author=group.first().base.origin
                val run=ranges?.get(index)
                val reflow=run?.all { i ->
                    timeline[i].messages.singleOrNull()?.let { it.base.attachment==null && it.base.replyTo==null && it.base.quote.isEmpty() && !it.text.contains("://") && groupInvitationPreview(it.text)==null }==true
                }==true
                val runWidth=if(reflow) run!!.minOf { bubbleWidths[timeline[it].key] ?: 0 } else run?.maxOf { bubbleWidths[timeline[it].key] ?: 0 } ?: 0
                val mine=author==repo.identity.id
                fun neighbourWidth(i:Int)=timeline.getOrNull(i)?.takeIf { it.messages.firstOrNull()?.base?.let { base -> base.origin==author && base.forwarded==group.first().base.forwarded }==true }?.let { displayedWidths[it.key] }
                val bubbleShape=messageBubbleShape(deliveryState.bubbleStyle,mine,displayedWidths[entry.key],
                    neighbourWidth(index-1),neighbourWidth(index+1),
                    outgoingCallBelow=timeline.getOrNull(index+1)?.call?.incoming==false,joinAbove=joinAbove,joinBelow=seamAt(index+1))
                val measure=Modifier.onSizeChanged {
                    displayedWidths[entry.key]=it.width
                    if(run==null) bubbleWidths[entry.key]=it.width
                }
                val record:((Int)->Unit)?=if(run!=null) { width -> bubbleWidths[entry.key]=width } else null
                if(group.size > 1) AlbumBubble(repo,group,group.first().base.id in visibleIds,menu,open,toggle,save,selected,uploaded,deliveryState.deliveryMode,bubbleShape,measure,runWidth,record,showTimes=!tightBottom,lastTimeOnly=tightTop,highlight=pins.highlight)
                else {
                val message = group.single()
                Row(Modifier.fillMaxWidth().clip(bubbleShape).combinedClickable(onClick={if(selected.isNotEmpty()) toggle(message) else menu(message)},onLongClick={toggle(message)}),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = if(mine) Arrangement.End else Arrangement.Start) {
                    Surface(shape = bubbleShape,border = if(message.base.id in selected) BorderStroke(1.5.dp,MaterialTheme.colorScheme.primary) else null,color = if(message.base.id in selected) MaterialTheme.colorScheme.primaryContainer else if(message.base.forwarded && !message.deleted) forwardedBackground() else if(mine) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,modifier = measure.widthIn(max = 290.dp).clip(bubbleShape).flashPin(pins.highlight==message.base.id).combinedClickable(onClick = { if(selected.isNotEmpty()) toggle(message) else menu(message) },onLongClick = { toggle(message) })) {
                        val gifMessage = !message.deleted && message.base.attachment?.mime == "image/gif"
                        MessageBubbleContent(
                            modifier=Modifier.padding(top=if(tightTop) 1.dp else 8.dp,bottom=if(tightBottom) 1.dp else if(gifMessage) 4.dp else 8.dp),
                            reflow=reflow,showFooterTime=!tightBottom,
                            runWidth=runWidth,naturalWidth=record,
                            spacing=if(gifMessage) 3.dp else 4.dp,
                            timestamp=(if(message.edited && !message.deleted) "изменено · " else "") + remember(message.base.timestamp,androidx.compose.ui.platform.LocalConfiguration.current) { SimpleDateFormat("HH:mm",Locale.getDefault()).format(Date(message.base.timestamp)) },
                            delivery=if(mine) deliveryLabel(message,repo.identity.id,uploaded) else null,
                            saveGif=null,
                            reactions=if(message.deleted || message.reactions.isEmpty()) null else { { ReactionList(message.reactions,{ if(it==repo.identity.id) "Вы" else peer?.displayName.orEmpty() },photo={ id -> if(id==repo.identity.id) repo.state.value.avatar else repo.state.value.peers.find {it.id==id}?.avatar.orEmpty() }) { emoji -> chatScope.launch { repo.react(message,emoji) } } } },
                            mode=deliveryState.deliveryMode
                        ) {
                            if(message.deleted) Text("Сообщение удалено",color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else {
                                if(message.base.albumId.isNotEmpty()) Text("Альбом",style = MaterialTheme.typography.labelSmall,color = MaterialTheme.colorScheme.primary)
                                if(message.base.forwarded) ForwardedLabel()
                                if(message.base.replyTo != null) {
                                    val reference = message.base.replyTo
                                    val original = messages.find { it.base.messageId == reference.messageId && it.base.origin == reference.author }
                                    Surface(color = MaterialTheme.colorScheme.surfaceVariant,shape = RoundedCornerShape(14.dp),modifier = Modifier.fillMaxWidth().clickable(enabled = original != null) {
                                        val index = timeline.indexOfFirst { entry -> entry.messages.any { it.base.id == original?.base?.id } }
                                        if(index >= 0) { followingLatest = false; chatScope.launch { list.animateScrollToItem(index) } }
                                    }) {
                                        Column(Modifier.padding(10.dp),verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                            Text(if(reference.author == repo.identity.id) "Вы" else peer?.displayName ?: "Собеседник",style = MaterialTheme.typography.labelMedium,color = MaterialTheme.colorScheme.primary)
                                            Text(if(original?.deleted == true) "Сообщение удалено" else original?.text?.ifEmpty { reference.attachmentName } ?: reference.excerpt.ifEmpty { reference.attachmentName },maxLines = 2,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.bodySmall)
                                            if(reference.attachmentName.isNotEmpty() && original?.deleted != true) Text("📎 ${reference.attachmentName}",maxLines = 1,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                } else if(message.base.quote.isNotEmpty()) Surface(color = MaterialTheme.colorScheme.surfaceVariant,shape = RoundedCornerShape(14.dp)) { Text(message.base.quote,Modifier.padding(10.dp),maxLines = 3,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.bodySmall) }
                                message.base.attachment?.takeUnless { it.mime==app.submarine.net.LINK_PREVIEW_MIME }?.let { AttachmentPreview(repo,message.base.origin,it,messageId=message.base.id,visible = message.base.id in visibleIds,onLongPress = { toggle(message) },selecting = selected.isNotEmpty(),save = if(mine || gifMessage) null else { { save(message) } }) { if(selected.isNotEmpty()) toggle(message) else open(message) } }
                                val invitePreview=groupInvitationPreview(message.text)
                                val invitation=invitePreview?.let { preview -> deliveryState.groups.find { it.id==preview.id && !it.closed && it.admin==message.base.origin } }
                                if(invitePreview!=null) GroupInvitationCard(invitation?.title ?: invitePreview.title,invitation?.invited==true,canOpen=invitation!=null) {
                                    openGroup(invitePreview.id)
                                }
                                if(message.text.startsWith("Файл без шифрования · ") && app.submarine.net.validPublicFileUrl(message.text.substringAfterLast('\n'))) { val opener=androidx.compose.ui.platform.LocalUriHandler.current; TextButton(onClick={opener.openUri(message.text.substringAfterLast('\n'))}) { Text("Открыть файл на Диске") } }
                                if(invitePreview==null && message.text.isNotEmpty()) {
                                    MessageTextWithLinkPreview(message.text)
                                    WebLinkCard(message.text,message.base.attachment,repo,message.base.origin,selected.isNotEmpty()) { toggle(message) }
                                }
                            }


                        }
                    }
                }

                }
            }
            }
            }
            item(key = "chat-bottom") { Spacer(Modifier.height(13.dp)) }
        }
        var lastQueuedCount by remember(chat) { mutableIntStateOf(queuedCount) }
        SideEffect { if(queuedCount > 0) lastQueuedCount = queuedCount }
        FloatingControlVisibility(queuedCount > 0 && selected.isEmpty(),Modifier.align(Alignment.TopCenter).padding(horizontal = 16.dp,vertical = 8.dp)) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainer,shape = RoundedCornerShape(50),shadowElevation = 3.dp) {
                Text("Ожидают отправки: ${if(queuedCount > 0) queuedCount else lastQueuedCount}",Modifier.padding(horizontal = 14.dp,vertical = 7.dp),style = MaterialTheme.typography.labelSmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        FloatingControlVisibility(editing,Modifier.align(Alignment.TopCenter).padding(8.dp)) {
            Surface(shape=RoundedCornerShape(24.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh,shadowElevation=4.dp) {
                Row(Modifier.padding(start=16.dp,end=4.dp),verticalAlignment=Alignment.CenterVertically) {
                    Text("Редактирование",style=MaterialTheme.typography.labelMedium)
                    IconButton(onClick=cancel){Icon(Icons.Outlined.Close,"Отменить редактирование")}
                }
            }
        }
        val lastAuthor=timeline.lastOrNull()?.messages?.lastOrNull()?.base?.origin
        Column(Modifier.fillMaxSize()) {
            val chosen=remember(messages,selected) { messages.filter {it.base.id in selected} }
            val single=chosen.singleOrNull()?.takeUnless {it.deleted}
            SelectionHeaderExtension(selected.size,messages.size,if(single?.base?.origin==repo.identity.id) 3 else 2,clearSelection,deleteSelection) {
                SelectionActionSlot(single!=null) { MessageAction("Ответить",Icons.AutoMirrored.Outlined.Reply,replySelection,enabled=single!=null) }
                val canForward=chosen.isNotEmpty() && chosen.none {it.deleted}
                SelectionActionSlot(canForward) { MessageAction("Переслать",Icons.AutoMirrored.Outlined.Forward,forwardSelection,enabled=canForward && chosen.size<=20) }
                SelectionActionSlot(single?.base?.origin==repo.identity.id) { MessageAction("Изменить",Icons.Outlined.EditNote,editSelection,enabled=single?.base?.origin==repo.identity.id) }
            }
            ChatAudioMiniPlayer(lastAuthor!=null && lastAuthor!=repo.identity.id && !list.canScrollForward)
        }
        FloatingControlVisibility(visible = !followingLatest && list.canScrollForward,
            modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp)) {
            FilledTonalButton(onClick = {
                if(!autoScrolling) chatScope.launch {
                    autoScrolling=true
                    followingLatest=true
                    try {
                        list.animateScrollToItem(timeline.size)
                        val lastIndex=list.layoutInfo.totalItemsCount-1
                        if(lastIndex>timeline.size && list.canScrollForward) list.animateScrollToItem(lastIndex)
                    } finally {
                        autoScrolling=false
                        followingLatest=!list.canScrollForward
                        if(followingLatest) pendingNew=emptySet()
                    }
                }
            }) {
                if(pendingNew.isNotEmpty()) { Text("К новым · ${pendingNew.size}"); Spacer(Modifier.width(6.dp)) }
                Icon(Icons.Outlined.ArrowDownward,if(pendingNew.isEmpty()) "К последним сообщениям" else "К новым сообщениям")
            }
        }
        }
        MessageComposer(chat,draft,onDraft,editing,quote,files,busy,cancel,attach,send,repo=repo,onGif=onGif,discardAttachment=discardAttachment,attachmentPickerOpen=attachmentPickerOpen)
    }
}

@Composable internal fun MessageComposer(chat:String,draft:String,onDraft:(String)->Unit,editing:Boolean,quote:String,files:List<Attachment>,busy:Boolean,cancel:()->Unit,attach:()->Unit,send:()->Unit,limit:Int=16_000,repo:Repository?=null,onGif:((Attachment)->Unit)?=null,discardAttachment:(Attachment)->Unit={cancel()},attachmentPickerOpen:Boolean=false) {
    var editorValue by remember(chat) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(draft)) }
    val editorFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(draft,editing) {
        if(editorValue.text != draft) editorValue = androidx.compose.ui.text.input.TextFieldValue(draft,androidx.compose.ui.text.TextRange(draft.length))
    }
    LaunchedEffect(editing) {
        if(editing) { editorValue = editorValue.copy(selection = androidx.compose.ui.text.TextRange(draft.length)); editorFocus.requestFocus() }
    }
    var emojiOpen by remember(chat) { mutableStateOf(false) }
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val imeHeight = composerImeHeight()
    var lastKeyboardHeight by remember { mutableStateOf(310.dp) }
    var keyboardHandoff by remember(chat) { mutableStateOf(false) }
    var emojiFromKeyboard by remember(chat) { mutableStateOf(false) }
    var handoffHeight by remember(chat) { mutableStateOf(310.dp) }
    // IME insets animate independently of our panel. Hold the occupied height across
    // a handoff instead of taking the maximum of two crossing height animations.
    LaunchedEffect(imeHeight,emojiOpen,keyboardHandoff) {
        if(!emojiOpen && imeHeight > 0.dp) {
            delay(220) // Learn only a settled IME height, never an intermediate frame.
            if(imeHeight > 150.dp) lastKeyboardHeight = imeHeight
            keyboardHandoff = false
        } else if(keyboardHandoff && imeHeight == 0.dp) {
            delay(2000)
            // A hardware keyboard or rejected show request must not leave a blank panel.
            keyboardHandoff = false; emojiFromKeyboard = true; emojiOpen = true
        }
    }
    val panelHeight by androidx.compose.animation.core.animateDpAsState(if(emojiOpen) lastKeyboardHeight else 0.dp,tween(240),label = "composerPanelHeight")
    val focusManager=androidx.compose.ui.platform.LocalFocusManager.current
    val pickerSpace=remember(chat) { Animatable(0f) }
    var heldHeight by remember(chat) {mutableStateOf(0.dp)}
    LaunchedEffect(attachmentPickerOpen) {
        if(attachmentPickerOpen) pickerSpace.snapTo(heldHeight.value)
        else if(heldHeight>0.dp) {
            pickerSpace.snapTo(heldHeight.value)
            heldHeight=0.dp
            pickerSpace.animateTo(0f,tween(220))
        }
    }
    val occupiedInputHeight = maxOf(heldHeight,pickerSpace.value.dp,when {
        keyboardHandoff -> maxOf(imeHeight,handoffHeight)
        emojiOpen && emojiFromKeyboard -> lastKeyboardHeight
        else -> maxOf(imeHeight,panelHeight)
    })
    BackHandler(emojiOpen || keyboardHandoff) { emojiOpen = false; keyboardHandoff = false; keyboard?.hide() }
        var recording by remember(chat) {mutableStateOf(false)}
        val recordingFraction by androidx.compose.animation.core.animateFloatAsState(if(recording) 1f else 0f,tween(180),label="recordingControls")
        val voice=files.firstOrNull { it.mime=="audio/x-submarine-voice" }
        if(quote.isNotEmpty() && !editing) Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(start = 16.dp),verticalAlignment = Alignment.CenterVertically) { Text(if(editing) "Редактирование" else "Ответ: $quote",Modifier.weight(1f),maxLines = 1,overflow = TextOverflow.Ellipsis,style = MaterialTheme.typography.labelMedium); IconButton(onClick = cancel) { Icon(Icons.Outlined.Close,"Отменить") } }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(8.dp)) {
            val density=androidx.compose.ui.platform.LocalDensity.current
            val measurer=androidx.compose.ui.text.rememberTextMeasurer()
            val bodyStyle=MaterialTheme.typography.bodyLarge
            val textStyle=bodyStyle.copy(lineHeight=bodyStyle.fontSize*1.2f)
            // Always test the original horizontal layout, so widening the field cannot immediately undo stacking.
            val baseline=with(density) {(maxWidth-182.dp).roundToPx().coerceAtLeast(1)}
            val stacked=remember(draft,baseline,textStyle,measurer) {
                draft.isNotEmpty() && measurer.measure(draft,textStyle,maxLines=3,
                    constraints=androidx.compose.ui.unit.Constraints(maxWidth=baseline)).lineCount>=3
            }
            val stack by androidx.compose.animation.core.animateFloatAsState(if(stacked) 1f else 0f,tween(220),label="composerStack")
            val toolsWidth=96.dp-48.dp*stack
            val extraWidth=minOf(60.dp,toolsWidth)*recordingFraction
            if(repo!=null) DraftAttachmentsOverlay(repo,files) {if(!busy) discardAttachment(it)}
            var inputPixels by remember {mutableIntStateOf(0)}
            val inputHeight=if(inputPixels==0) 56.dp else with(density) {inputPixels.toDp()}
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Box(Modifier.width(toolsWidth-extraWidth).height(inputHeight).clipToBounds()
                    .graphicsLayer { alpha=1f-recordingFraction }) {
                    IconButton(modifier=Modifier.align(Alignment.CenterStart).offset(y=(-24).dp*stack).size(48.dp),
                        onClick={
                            heldHeight=occupiedInputHeight
                            emojiOpen=false; keyboardHandoff=false
                            focusManager.clearFocus(); keyboard?.hide()
                            attach()
                        },enabled=!busy && !recording) {
                        Icon(Icons.Outlined.AttachFile,"Прикрепить фото, GIF или файл")
                    }
                    IconButton(modifier=Modifier.align(Alignment.CenterStart).offset(x=48.dp*(1f-stack),y=24.dp*stack).size(48.dp),
                        enabled=!busy && !recording,onClick={
            if(emojiOpen) {
                    handoffHeight = occupiedInputHeight
                    keyboardHandoff = true; emojiOpen = false; editorFocus.requestFocus(); keyboard?.show()
                } else {
                    emojiFromKeyboard = imeHeight > 0.dp
                    if(emojiFromKeyboard) lastKeyboardHeight = imeHeight
                    keyboardHandoff = false; emojiOpen = true; keyboard?.hide()
                }
            }) { Icon(if(emojiOpen) Icons.Outlined.Keyboard else Icons.Outlined.SentimentSatisfied,if(emojiOpen) "Открыть клавиатуру" else "Выбрать эмодзи") }
                }
                Box(Modifier.weight(1f)) {
                    OutlinedTextField(editorValue,{ if(it.text.length<=limit) {editorValue=it;onDraft(it.text)} },
                        placeholder={Text("Сообщение…",maxLines=1,overflow=TextOverflow.Ellipsis)},
                        modifier=Modifier.fillMaxWidth().onSizeChanged {inputPixels=it.height}
                            .animateContentSize(tween(180)).heightIn(min=if(stacked) 96.dp else 56.dp).focusRequester(editorFocus),
                        textStyle=textStyle,shape=RoundedCornerShape(23.dp),maxLines=5,enabled=!busy)
                }
                if(repo!=null && repo.state.collectAsState().value.voiceMessages && !busy && !editing && voice==null && files.size<10 && onGif!=null)
                    key(chat) {VoiceRecordButton(repo,draft.isNotBlank() || files.isNotEmpty(),send,onGif,extraWidth,inputHeight) {recording=it}}
                else Box(Modifier.padding(start=6.dp).width(48.dp+extraWidth).height(inputHeight),contentAlignment=Alignment.CenterEnd) {
                    IconButton(onClick=send,enabled=!busy && (draft.isNotBlank() || files.isNotEmpty())) {
                        if(busy) CircularProgressIndicator(Modifier.size(22.dp)) else Icon(Icons.AutoMirrored.Outlined.Send,"Отправить",tint=MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(occupiedInputHeight).then(Modifier.clipToBounds())) {
        androidx.compose.animation.AnimatedVisibility(visible = emojiOpen,modifier = Modifier.align(Alignment.BottomCenter),
            enter = androidx.compose.animation.slideInVertically(tween(240)) { it/3 } + fadeIn(tween(180)),
            exit = androidx.compose.animation.slideOutVertically(tween(180)) { it/3 } + fadeOut(tween(140))) {
        EmojiPicker(modifier = Modifier.fillMaxWidth().requiredHeight(lastKeyboardHeight),repo=repo,onGif=if(!editing && !busy && files.size<10 && onGif!=null) { file -> onGif(file); emojiOpen=false } else null) { emoji ->
            val start = editorValue.selection.min
            val end = editorValue.selection.max
            val updated = editorValue.text.replaceRange(start,end,emoji)
            if(updated.length <= limit && !busy) {
                editorValue = androidx.compose.ui.text.input.TextFieldValue(updated,androidx.compose.ui.text.TextRange(start+emoji.length))
                onDraft(updated); true
            } else false
        }
        }
        }
}

@Composable private fun NetworkScreen(repo: Repository,transport: DirectTransport,state: VaultState,links: Map<String,LinkState>,add: ()->Unit,edit: (Peer)->Unit,dive: ()->Unit) {
    val disk = (LocalContext.current.applicationContext as SubmarineApp).disk
    val uploaded by disk.uploaded.collectAsStateWithLifecycle()
    val pending = remember(state.events, state.outbox) { state.events.filter { it.id in state.outbox } }
    val awaitingReceipt = pending.count { it.id in uploaded }
    val waiting = pending.size - awaitingReceipt
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val networkScroll = rememberScrollState()
    Column(Modifier.fillMaxSize().scrollDecoration(networkScroll).verticalScroll(networkScroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Caption("ОСТАВАТЬСЯ НА СВЯЗИ"); Text("Соединение",style = MaterialTheme.typography.headlineLarge)
        Surface(color = MaterialTheme.colorScheme.surfaceContainer,shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Очередь отправки", style = MaterialTheme.typography.titleMedium)
                if (waiting > 0) QueueCount("К отправке", waiting)
                if (awaitingReceipt > 0) QueueCount("Ожидают доставки", awaitingReceipt)
                if (pending.isEmpty()) Text("Очередь пуста", style = MaterialTheme.typography.headlineSmall)
                if (state.diskUrl.isEmpty())
                    Text("Для обмена подключите Яндекс Диск.", style = MaterialTheme.typography.bodyMedium)
                SettingsActionButton("Подробности обмена") { showDetails = true }
            }
        }

        val diagnosticScope=rememberCoroutineScope()
        var cancelId by remember { mutableStateOf<String?>(null) }
        cancelId?.let { id -> AlertDialog(onDismissRequest={cancelId=null},title={Text("Отменить дальнейшую отправку?")},text={Text("Уже переданная копия может дойти до собеседника.")},confirmButton={TextButton(onClick={cancelId=null;diagnosticScope.launch { disk.cancelEvent(id) }}){Text("Отменить отправку")}},dismissButton={TextButton(onClick={cancelId=null}){Text("Назад")}}) }
        if (showDetails) {
            ExchangeDetails(state, pending, uploaded, disk,
                onClose = { showDetails = false },
                onRetry = { id -> diagnosticScope.launch { disk.retryEvent(id) } },
                onCancel = { id -> cancelId = id; showDetails = false })
        }
        YandexSetup()
        OutlinedButton(onClick = add,modifier = Modifier.fillMaxWidth()) { Text("Приглашения и QR") }
    }
}

@Composable private fun ProfileScreen(repo: Repository,state: VaultState,settings: (Boolean,Boolean,Boolean)->Unit,invite: ()->Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    var editingProfile by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val feedback=LocalSettingsFeedback.current
    val scroll = rememberScrollState()
    fun savePhoto(uri: Uri?) { scope.launch { saving = true; try { repo.setAvatar(uri); feedback("Фото профиля сохранено",true) } catch(e: Exception) { feedback(e.message ?: "Не удалось сохранить фото",false) } finally { saving = false } } }
    var croppingAvatar by remember { mutableStateOf<Uri?>(null) }
    val avatarPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { croppingAvatar = it }
    croppingAvatar?.let { uri -> AvatarCropper(uri,onDismiss = { croppingAvatar = null },onCrop = { bitmap ->
        croppingAvatar = null
        scope.launch {
            saving = true
            var file: java.io.File? = null
            try {
                val avatarUri = withContext(Dispatchers.IO) {
                    val directory = java.io.File(context.cacheDir,"exports").apply { mkdirs() }
                    val target = java.io.File(directory,"avatar-${newId()}.png"); file = target
                    target.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
                    FileProvider.getUriForFile(context,"${context.packageName}.files",target)
                }
                repo.setAvatar(avatarUri); feedback("Фото профиля сохранено",true)
            } catch(e: CancellationException) { throw e } catch(e: Exception) { feedback(e.message ?: "Не удалось сохранить фото",false) }
            finally { bitmap.recycle(); file?.delete(); saving = false }
        }
    }) }

    var name by remember(state.name) { mutableStateOf(state.name) }; var status by remember(state.status) { mutableStateOf(state.status) }
    Column(Modifier.fillMaxSize().imePadding().scrollDecoration(scroll).verticalScroll(scroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Caption("ВАША ЧАСТЬ ОКЕАНА"); Text("Профиль",style = MaterialTheme.typography.headlineLarge) }
            IconButton(enabled = !saving,onClick = { editingProfile = !editingProfile; name = state.name; status = state.status; if(!editingProfile) { focus.clearFocus(); keyboard?.hide() } }) { Icon(if(editingProfile) Icons.Outlined.Close else Icons.Outlined.Edit,if(editingProfile) "Отменить редактирование профиля" else "Редактировать профиль") }
        }
        ExpandableSetting(editingProfile,spacing=18.dp,header={ Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
            Avatar(state.name,photo=state.avatar,size=96.dp)
            if(state.nickTints[repo.identity.id]?.mode?.let { it!=WordmarkMode.PLAIN }==true) Text(state.name,Modifier.nickShimmer(repo.identity.id),style=MaterialTheme.typography.titleMedium)
        } }) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp,Alignment.CenterHorizontally)) {
            TextButton(enabled = editingProfile && !saving,onClick = { avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text("Изменить фото") }
            if(state.avatar.isNotEmpty()) TextButton(enabled = editingProfile && !saving,onClick = { savePhoto(null) }) { Text("Убрать фото") }
        }
        }
        OutlinedTextField(name,{ if(it.length <= 32) name = it },textStyle=LocalTextStyle.current.copy(color=nickColor(repo.identity.id)),enabled = editingProfile && !saving,label = { Text("Ник") },singleLine = true,modifier = Modifier.fillMaxWidth(),shape = RoundedCornerShape(14.dp))
        OutlinedTextField(status,{ if(it.length <= 80) status = it },enabled = editingProfile && !saving,label = { Text("Статус") },modifier = Modifier.fillMaxWidth(),shape = RoundedCornerShape(14.dp))
        Button(onClick = {
            focus.clearFocus(); keyboard?.hide()
            scope.launch { saving = true; try { repo.profile(name,status); editingProfile = false; feedback("Профиль сохранён",true) } catch(e: Exception) { feedback(e.message ?: "Не удалось сохранить профиль",false) } finally { saving = false } }
        },enabled = editingProfile && !saving && name.isNotBlank(),modifier = Modifier.fillMaxWidth()) { Text("Сохранить") }
        OutlinedButton(onClick = invite,modifier = Modifier.fillMaxWidth()) { Text("Моё приглашение") }
        ProfileTransferButton(repo)
        Text("Мой ключ",style = MaterialTheme.typography.labelLarge)
        Text(repo.identity.id.chunked(8).joinToString(" "),style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
@Composable private fun Setting(label: String,value: Boolean,change: (Boolean)->Unit) { Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) { Text(label,Modifier.weight(1f)); Switch(value,change) } }
@Composable private fun DialogAction(label: String,icon: ImageVector,action: ()->Unit) { TextButton(onClick = action,modifier = Modifier.fillMaxWidth()) { Icon(icon,null,Modifier.size(20.dp)); Spacer(Modifier.width(12.dp)); Text(label,Modifier.weight(1f)) } }

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun InviteDialog(repo: Repository,onClose: ()->Unit,copy: (String)->Unit,share: ()->Unit,add: (Invitation,String)->Unit) {
    val inviteState by repo.state.collectAsStateWithLifecycle()
    var input by remember { mutableStateOf("") }; var parsed by remember { mutableStateOf<Invitation?>(null) }; var host by remember { mutableStateOf("") }; var error by remember { mutableStateOf<String?>(null) }
    var shareTab by remember { mutableStateOf(true) }
    var manual by remember { mutableStateOf(false) }
    var largeQr by remember { mutableStateOf(false) }
    val invitation = remember(inviteState.diskUrl,inviteState.name) { repo.invitation() }
    val bitmap = remember(invitation) { runCatching { BarcodeEncoder().encodeBitmap(invitation,BarcodeFormat.QR_CODE,1024,1024).asImageBitmap() }.getOrNull() }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { value -> runCatching { repo.parseInvitation(value) }
            .onSuccess { input = value; shareTab = false; parsed = it; host = it.hosts.firstOrNull().orEmpty(); error = null }
            .onFailure { error = "Это не корректное приглашение Submarine" } }
    }
    if(largeQr && bitmap != null) androidx.compose.ui.window.Dialog(onDismissRequest = { largeQr = false },properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = Color.White,shape = RoundedCornerShape(24.dp),modifier = Modifier.fillMaxWidth().padding(8.dp)) {
            Column(Modifier.padding(12.dp),horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Text("QR приглашения",Modifier.weight(1f),color = Color.Black)
                    IconButton(onClick = { largeQr = false }) { Icon(Icons.Outlined.Close,"Закрыть QR",tint = Color.Black) }
                }
                Image(bitmap,"Крупный QR приглашения",Modifier.fillMaxWidth().aspectRatio(1f))
                Text("Держите второй телефон чуть дальше, чтобы код целиком попал в рамку.",Modifier.padding(12.dp),color = Color.Black,style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val inviteScroll = rememberScrollState()
    ModalBottomSheet(onDismissRequest = onClose,sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().scrollDecoration(inviteScroll).verticalScroll(inviteScroll).padding(horizontal = 24.dp).padding(bottom = 28.dp),verticalArrangement = Arrangement.spacedBy(20.dp),horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Caption("ВАШ КРУГ"); Text("Обмен контактами",style = MaterialTheme.typography.headlineSmall) }
                IconButton(onClick = onClose) { Icon(Icons.Outlined.Close,"Закрыть") }
            }
            Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilterChip(selected = shareTab,onClick = { shareTab = true },label = { Text("Мой QR") },modifier = Modifier.weight(1f))
                FilterChip(selected = !shareTab,onClick = { shareTab = false },label = { Text("Добавить друга") },modifier = Modifier.weight(1f))
            }
            if(shareTab && inviteState.diskUrl.isEmpty()) {
                Icon(Icons.Outlined.CloudQueue,null,Modifier.size(56.dp),tint = MaterialTheme.colorScheme.primary)
                Text("Сначала подключите обмен через Диск",style = MaterialTheme.typography.titleMedium)
                Text("В разделе «Связь» войдите в Яндекс и нажмите «Подготовить обмен через Диск». После этого здесь появится приглашение без IP-адреса.")
            } else if(shareTab) {
                Avatar(inviteState.name,photo = inviteState.avatar)
                Text(inviteState.name,style = MaterialTheme.typography.titleLarge)
                Surface(color = Color.White,shape = RoundedCornerShape(28.dp)) {
                    Box(Modifier.padding(18.dp),contentAlignment = Alignment.Center) {
                        if(bitmap != null) Image(bitmap,"QR приглашения Submarine — увеличить",Modifier.fillMaxWidth().aspectRatio(1f).clickable { largeQr = true })
                        else Text("Не удалось создать QR",color = Color.Black)
                    }
                }
                Text("Пусть друг отсканирует этот код в Submarine. Затем добавьте его приглашение у себя.",style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(onClick = { copy(invitation) },modifier = Modifier.weight(1f)) { Text("Копировать") }
                    Button(onClick = share,modifier = Modifier.weight(1f)) { Text("Поделиться") }
                }
            } else if(parsed == null) {
                Icon(Icons.Outlined.QrCodeScanner,null,Modifier.size(56.dp),tint = MaterialTheme.colorScheme.primary)
                Text("Ближе одним сканированием",style = MaterialTheme.typography.titleMedium)
                Button(onClick = { scan.launch(ScanOptions().setCaptureActivity(SubmarineQrActivity::class.java).setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Наведите камеру на QR Submarine").setBeepEnabled(false).setOrientationLocked(false)) },modifier = Modifier.fillMaxWidth()) { Text("Открыть камеру") }
                TextButton(onClick = { manual = !manual }) { Text("У меня есть ссылка-приглашение") }
                if(manual) {
                    OutlinedTextField(input,{ input = it; error = null },label = { Text("Вставьте приглашение") },modifier = Modifier.fillMaxWidth(),maxLines = 4,shape = RoundedCornerShape(16.dp))
                    FilledTonalButton(onClick = { runCatching { repo.parseInvitation(input.trim()) }.onSuccess { parsed = it; host = it.hosts.firstOrNull().orEmpty() }.onFailure { error = it.message } },modifier = Modifier.fillMaxWidth()) { Text("Продолжить") }
                }
            } else {
                Avatar(parsed!!.name)
                Text(parsed!!.name,style = MaterialTheme.typography.titleLarge)
                Surface(color = MaterialTheme.colorScheme.surfaceVariant,shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Ключ собеседника",style = MaterialTheme.typography.labelLarge)
                        Text(parsed!!.fingerprint.chunked(8).joinToString(" "),fontSize = 12.sp)
                        Text("Сверьте ключ через доверенный канал перед добавлением.",style = MaterialTheme.typography.bodySmall)
                    }
                }
                if(parsed?.version == 1 && parsed?.hosts.isNullOrEmpty()) OutlinedTextField(host,{ host = it },label = { Text("Адрес из приглашения") },singleLine = true)
                Button(onClick = { add(parsed!!,host.trim()) },enabled = host.isNotBlank() || parsed?.version == 2,modifier = Modifier.fillMaxWidth()) { Text("Подтвердить и добавить") }
                TextButton(onClick = { parsed = null }) { Text("Другое приглашение") }
            }
            error?.let { Text(it,color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable private fun DiveScreen(detailed: Boolean,close: ()->Unit) {
    LaunchedEffect(Unit) { delay(2400); close() }
    Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.Center) {
                Caption("SUBMARINE")
                Spacer(Modifier.height(12.dp))
                Text("На своей волне",style = MaterialTheme.typography.headlineLarge)

                Spacer(Modifier.height(36.dp))
                ConnectionSubmarine(ServiceAccess.GOOGLE,Modifier.size(260.dp),detailed)
                Spacer(Modifier.height(28.dp))
                Text((androidx.compose.ui.platform.LocalContext.current.applicationContext as app.submarine.SubmarineApp).launchSlogan,modifier = Modifier.fillMaxWidth(),textAlign = androidx.compose.ui.text.style.TextAlign.Center,color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))

            }
        }
}

/** Fade and scale overlays without expanding or shrinking the surrounding layout. */
@Composable private fun FloatingControlVisibility(visible: Boolean,modifier: Modifier = Modifier,content: @Composable () -> Unit) {
    AnimatedVisibility(visible = visible,modifier = modifier,
        enter = fadeIn(tween(220)) + scaleIn(tween(220),initialScale = 0.88f),
        exit = fadeOut(tween(180)) + scaleOut(tween(180),targetScale = 0.88f)) { content() }
}

internal fun statusEmoji(status: String): String = buildString {
    if (status.isEmpty()) return@buildString
    val iter = android.icu.text.BreakIterator.getCharacterInstance()
    iter.setText(status)
    var start = iter.first()
    var end = iter.next()
    var count = 0
    while (end != android.icu.text.BreakIterator.DONE && count < 3) {
        val cluster = status.substring(start, end)
        val isEmoji = cluster.codePoints().anyMatch { cp ->
            cp == 0x20E3 || (cp > 127 && android.icu.lang.UCharacter.hasBinaryProperty(cp, android.icu.lang.UProperty.EMOJI))
        }
        if (isEmoji) {
            if (count == 0) append(' ')
            append(cluster)
            count++
        }
        start = end
        end = iter.next()
    }
}


internal suspend fun openAttachmentExternally(context:android.content.Context,repo:Repository,author:String,file:Attachment) {
    val bytes = repo.attachmentBytes(author,file)
    val target = withContext(Dispatchers.IO) { val dir = File(context.cacheDir,"exports").apply { mkdirs() }; File(dir,file.id + "-" + file.name.replace(Regex("[^\\p{L}\\p{N}._-]"),"_").take(100)).apply { writeBytes(bytes) } }
    val uri = FileProvider.getUriForFile(context,context.packageName + ".files",target)
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri,file.mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); clipData = ClipData.newRawUri("Submarine",uri) },"Открыть вложение"))
}
