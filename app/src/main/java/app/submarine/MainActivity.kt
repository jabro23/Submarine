package app.submarine

import androidx.compose.animation.animateContentSize

import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.IntOffset
import app.submarine.R.string as LocalizedStrings
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.view.OrientationEventListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.PickVisualMediaRequest
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.asImageBitmap
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import app.submarine.net.CallPhase
import app.submarine.net.LinkState
import app.submarine.net.confirmedDirect
import app.submarine.net.ServiceAccess
import app.submarine.ui.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val CONTACT_APPLICATIONS="submarine://contact-applications"
private const val PUSH_APPLICATIONS="submarine://push-requests"

class MainActivity : ComponentActivity() {
    private val requestedInvitation = mutableStateOf<String?>(null)
    private fun invitationFrom(intent: Intent): String? =
        if(!BuildConfig.GROUP_BOT && intent.getBooleanExtra("push-requests",false)) PUSH_APPLICATIONS else
        if(!BuildConfig.GROUP_BOT && intent.getBooleanExtra("contact-applications",false)) CONTACT_APPLICATIONS else
            intent.dataString?.takeIf { intent.action == Intent.ACTION_VIEW &&
                (it.startsWith(INVITATION_LINK_PREFIX) && it.length<MAX_INVITATION_LINK_LENGTH ||
                    it.startsWith(GROUP_JOIN_SCHEME) && groupJoinAddress(it)!=null ||
                    !BuildConfig.GROUP_BOT && it.startsWith(CONTACT_JOIN_SCHEME) && contactJoinAddress(it)!=null) }
    private val requestedChat = mutableStateOf<String?>(null)
    private val requestedDiskSignIn=mutableStateOf(false)
    private val requestedCall = mutableStateOf<String?>(null)
    private var pendingFloatingCall: String? = null
    private fun acceptRequestedCallIfUnlocked() {
        val app = application as SubmarineApp
        if(app.profileSession.signedOut.value) {
            requestedCall.value=null
            return
        }
        val lock = app.appLock.state.value
        if(!lock.ready || lock.locked || lock.covered) return
        val id = requestedCall.value ?: return
        val call = app.calls.state.value
        if(call?.id == id && call.phase == CallPhase.INCOMING) app.calls.accept()
        requestedCall.value = null
    }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if(BuildConfig.GROUP_BOT) return
        AudioNotice.visibility(false)
        val app = application as SubmarineApp
        if(pendingFloatingCall == null && android.provider.Settings.canDrawOverlays(this)) {
            app.calls.state.value?.takeIf { it.phase == CallPhase.ACTIVE }?.let { app.floatingCall.minimize(it.id) }
        }
    }

    private fun minimizeCall(callId: String) {
        val app = application as SubmarineApp
        if(android.provider.Settings.canDrawOverlays(this)) {
            if(!app.floatingCall.minimize(callId))
              android.widget.Toast.makeText(this,LocalizedStrings.call_floating_failed,android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        pendingFloatingCall = callId
        try {
            startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.fromParts("package",packageName,null)))
        } catch (_: RuntimeException) {
            pendingFloatingCall = null
            android.widget.Toast.makeText(this,LocalizedStrings.call_floating_failed,android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    override fun onResume() {
        super.onResume()
        if(!BuildConfig.GROUP_BOT && !(application as SubmarineApp).profileSession.signedOut.value) {
            AudioNotice.visibility(true); acceptRequestedCallIfUnlocked(); BackgroundConnection.visible = true; BackgroundConnection.start(this)
            val floating = (application as SubmarineApp).floatingCall
            floating.onAppResumed()
            val pending = pendingFloatingCall
            pendingFloatingCall = null
            if(pending != null && android.provider.Settings.canDrawOverlays(this)) floating.minimize(pending)
        }
    }
    override fun onPause() {
        if(!BuildConfig.GROUP_BOT) {
            val app=application as SubmarineApp
            MessageDrainService.retain(app)
            BackgroundConnection.visible=false
            BackgroundConnection.releaseTransportIfUnused(app)
        }
        super.onPause()
    }
    override fun onSaveInstanceState(outState:Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("verifiedPendingAnswer",requestedCall.value)
        outState.putString("pendingFloatingCall",pendingFloatingCall)
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        requestedInvitation.value=invitationFrom(intent)
        if(BuildConfig.GROUP_BOT) return
        if(intent.action == OPEN_FLOATING_CALL) (application as SubmarineApp).floatingCall.onOpenIntent()
        notificationChat(intent)?.let { requestedChat.value=it }
        if(intent.getBooleanExtra(OPEN_DISK_SIGN_IN,false)) requestedDiskSignIn.value=true
        requestedCall.value=(application as SubmarineApp).incomingCalls.takeAnswer(intent)
        acceptRequestedCallIfUnlocked()
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        val app = application as SubmarineApp
        if(savedInstanceState==null && isTaskRoot) app.appLock.lockNow()
        requestedInvitation.value = invitationFrom(intent)
        if(BuildConfig.GROUP_BOT) {
            setContent { SubmarineTheme { AppLockGate(app.appLock) {
                BotSetupScreen(app,requestedInvitation.value) { requestedInvitation.value=null; intent.data=null }
            } } }
            return
        }
        requestedChat.value = notificationChat(intent)
        if(intent.action == OPEN_FLOATING_CALL) app.floatingCall.onOpenIntent()
        pendingFloatingCall = savedInstanceState?.getString("pendingFloatingCall")
        requestedDiskSignIn.value=intent.getBooleanExtra(OPEN_DISK_SIGN_IN,false)
        requestedCall.value = app.incomingCalls.takeAnswer(intent) ?: savedInstanceState?.getString("verifiedPendingAnswer")
        acceptRequestedCallIfUnlocked()
        val initialOrientation=app.repository.state.value.requestedScreenOrientation
        if(!app.repository.ready.value || initialOrientation==ActivityInfo.SCREEN_ORIENTATION_PORTRAIT) {
            requestedOrientation=ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        setContent {
            val signedOut by app.profileSession.signedOut.collectAsStateWithLifecycle()
            val rotationPreference=remember(app) { app.repository.state.map { it.requestedScreenOrientation }.distinctUntilChanged() }
            val orientation by rotationPreference.collectAsStateWithLifecycle(initialOrientation)
            val ready by app.repository.ready.collectAsStateWithLifecycle()
            LaunchedEffect(orientation,ready) {
                if(ready) applyRotationPreference(orientation)
            }
            if(signedOut) SubmarineTheme { SignedOutProfileScreen(app::resumeProfile) }
            else AppLockGate(app.appLock) {
            LaunchedEffect(requestedCall.value) { acceptRequestedCallIfUnlocked() }
            // After unlocking, consume the answer before composing the old INCOMING screen.
            if(requestedCall.value == null) {
                Submarine(app.repository,app.transport,requestedChat.value,requestedInvitation.value,
                    invitationHandled={ requestedInvitation.value=null; intent.data=null; intent.removeExtra("contact-applications"); intent.removeExtra("push-requests") },handledChat={
                        requestedChat.value=null
                        this@MainActivity.intent.removeExtra("chat")
                        this@MainActivity.intent.removeExtra("group-applications")
                    },requestedGroupApplications=this@MainActivity.intent.hasExtra("group-applications"),
                    requestedDiskSignIn=requestedDiskSignIn.value,handledDiskSignIn={
                        requestedDiskSignIn.value=false
                        this@MainActivity.intent.removeExtra(OPEN_DISK_SIGN_IN)
                    },minimizeCall=::minimizeCall)
            } else {
                Surface(Modifier.fillMaxSize()) {}
            }
        } }

    }

    private suspend fun applyRotationPreference(orientation:Int) {
        fun request(target:Int) {
            if(requestedOrientation!=target) requestedOrientation=target
        }
        if(orientation!=ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR) {
            request(orientation)
            return
        }
        @Suppress("DEPRECATION")
        val mode=(if(Build.VERSION.SDK_INT>=30) display else windowManager.defaultDisplay)?.mode
        val naturalLandscape=mode!=null && mode.physicalWidth>mode.physicalHeight
        val listener=object:OrientationEventListener(this) {
            override fun onOrientationChanged(degrees:Int) {
                forcedOrientationForAngle(degrees,naturalLandscape)?.let(::request)
            }
        }
        if(!listener.canDetectOrientation()) {
            request(orientation)
            return
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            listener.enable()
            try { awaitCancellation() } finally { listener.disable() }
        }
    }

    private fun notificationChat(intent:Intent):String? =
        intent.getStringExtra("chat")
}

@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable internal fun Submarine(repo: Repository, transport: DirectTransport,requestedChat: String?,requestedInvitation:String?,invitationHandled:()->Unit,handledChat: () -> Unit,requestedGroupApplications:Boolean=false,
    sidebarWallpaperInPanel:Boolean=true,sidebarScrollState:LazyListState?=null,
    requestedDiskSignIn:Boolean=false,handledDiskSignIn:()->Unit={},minimizeCall:((String)->Unit)?=null) {
    val state by repo.state.collectAsStateWithLifecycle()
    var updateRequest by remember { mutableIntStateOf(0) }
    val ready by repo.ready.collectAsStateWithLifecycle()
    val failure by repo.failure.collectAsStateWithLifecycle()
    val links by transport.visibleLinks.collectAsStateWithLifecycle(initialValue=emptyMap())
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val context = LocalContext.current
    val configuration=androidx.compose.ui.platform.LocalConfiguration.current
    val wideLandscape=useLandscapeConversations(configuration.orientation,configuration.screenWidthDp)
    val calls = remember { (context.applicationContext as SubmarineApp).calls }
    val callState by calls.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val screenStates = rememberSaveableStateHolder()
    val networkStatus = rememberServiceAccess()
    val serviceAccess = networkStatus.access
    val submarineApp=context.applicationContext as SubmarineApp
    val hiddenCallId by submarineApp.floatingCall.hiddenCallId.collectAsStateWithLifecycle()
    val callScreenVisible = callState != null && hiddenCallId != callState?.id
    var portholeBounds by remember { mutableStateOf<Rect?>(null) }
    LaunchedEffect(serviceAccess) {
        submarineApp.connectionUptime=submarineApp.connectionUptime.observe(serviceAccess,android.os.SystemClock.elapsedRealtime())
    }
    var tab by rememberSaveable { mutableStateOf("chats") }
    var chat by rememberSaveable { mutableStateOf<String?>(null) }
    var addChoice by remember { mutableStateOf(false) }
    var addingToFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var groupPage by rememberSaveable { mutableStateOf<String?>(null) }
    var groupInvite by rememberSaveable { mutableStateOf<String?>(null) }
    var awaitingInvitationPage by rememberSaveable { mutableStateOf<String?>(null) }
    var groupApplications by rememberSaveable { mutableStateOf<String?>(null) }
    var dive by rememberSaveable { mutableStateOf(true) }
    var invite by rememberSaveable { mutableStateOf(false) }
    var invitationInput by rememberSaveable { mutableStateOf<String?>(null) }
    val invitationGroupReady=state.groups.any { it.id==awaitingInvitationPage }
    LaunchedEffect(awaitingInvitationPage,invitationGroupReady) {
        val destination=awaitingInvitationPage
        if(destination!=null && invitationGroupReady) {
            chat=null
            groupPage=destination
            tab="chats"
            dive=false
        }
    }
    var reviewContactApplications by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(requestedInvitation,ready,state.profileComplete) {
        if(requestedInvitation!=null && ready && state.profileComplete) {
            dive=false
            if(requestedInvitation==CONTACT_APPLICATIONS) reviewContactApplications=true
            else if(requestedInvitation==PUSH_APPLICATIONS) {
                chat=null
                groupPage=null
                tab="push-requests"
            }
            else if(groupJoinAddress(requestedInvitation)!=null || contactJoinAddress(requestedInvitation)!=null) {
                awaitingInvitationPage=null
                groupInvite=requestedInvitation
            } else {
                invitationInput=requestedInvitation
                invite=true
                addingToFolder=null
            }
            invitationHandled()
        }
    }
    var offerQuickSetup by rememberSaveable { mutableStateOf(false) }
    var offerRestoredConnection by rememberSaveable { mutableStateOf(false) }
    var importingProfile by remember(repo) { mutableStateOf(false) }
    var messageMenu by remember { mutableStateOf<Message?>(null) }
    var forwarding by remember { mutableStateOf<List<Message>?>(null) }
    var forwardingFrom by remember { mutableStateOf<String?>(null) }
    var forwardingGroup by remember { mutableStateOf<String?>(null) }
    var forwardingBusy by remember { mutableStateOf(false) }
    var forwardRecipient by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<List<Message>?>(null) }
    var selectedMessages by remember(chat) { mutableStateOf<Set<String>>(emptySet()) }
    var media by remember { mutableStateOf<Message?>(null) }
    var mediaLibraryPhotos by remember { mutableStateOf<List<Message>>(emptyList()) }
    fun openLibraryPhoto(message:Message,photos:List<Message>) {
        mediaLibraryPhotos=photos
        media=message
    }
    fun closeMedia() { media=null; mediaLibraryPhotos=emptyList() }
    var export by remember { mutableStateOf<Message?>(null) }
    var saveChoice by remember { mutableStateOf<List<Message>>(emptyList()) }
    var saveCurrent by remember { mutableStateOf<Message?>(null) }
    var exportAlbum by remember { mutableStateOf<List<Message>>(emptyList()) }
    var editHost by remember { mutableStateOf<Peer?>(null) }
    var attachmentLibrary by remember { mutableStateOf<String?>(null) }
    var attachmentJump by remember { mutableStateOf<Pair<String,String>?>(null) }
    var contactMarksRequest by remember { mutableStateOf<Pair<String,Boolean>?>(null) }
    val profileId=repo.identity.id
    val petKinds=state.enabledPetKinds ?: if(state.petMacrosEnabled) PetKind.entries.toSet() else emptySet()
    val activePets=remember(state.activePets,petKinds) {
        PixelPet.entries.filterTo(linkedSetOf()) { it.kind in petKinds && state.activePets[it.kind]==it.name }
    }
    val recentChatHistories=remember(repo,profileId) { RecentChatHistories() }
    val chatComposers=remember(repo,profileId) { mutableMapOf<String,ChatComposeState>() }
    val groupComposers=remember(repo,profileId) { mutableMapOf<String,GroupComposeState>() }
    val composer=remember(repo,profileId,chat) { chat?.let { chatComposers.getOrPut(it,::ChatComposeState) } ?: ChatComposeState() }
    var replyReference by composer.reply
    val quote=remember(replyReference,chat,state.events) { replyReference?.let { ref ->
        val original=state.events.firstOrNull { it.messageId==ref.messageId && it.origin==ref.author && it.chatId==chat && it.kind==Kind.MESSAGE }
        original?.baseReplyLabel(ref) ?: ref.excerpt.ifBlank { ref.attachmentName }
    }.orEmpty() }
    val editing by composer.edit
    val normalDraft=rememberChatDraft(repo,chat)
    var draft by (if(editing==null) normalDraft else composer.editText)
    var selectedFiles by (if(editing==null) composer.files else composer.editFiles)
    var attachmentSheet by remember { mutableStateOf(false) }
    var pickingChat by rememberSaveable { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var exportChat by rememberSaveable { mutableStateOf<String?>(null) }
    var deletingPeer by remember { mutableStateOf<Peer?>(null) }
    var clearChat by remember { mutableStateOf<String?>(null) }
    fun action(block: suspend () -> Unit) { scope.launch { try { block() } catch(e: CancellationException) { throw e } catch(e: Exception) { snack.showSnackbar(e.message ?: "Не удалось выполнить действие") } } }
    fun openChat(id:String) {
        if(wideLandscape) groupPage=null
        chat=id
    }
    fun openGroup(id:String) {
        if(wideLandscape) chat=null
        groupPage=id
    }
    fun openChatList() { chat = null }
    val internetDisk=transport.disk
    LaunchedEffect(chat,state.internetMessages,state.directProbeOnOpen,internetDisk) {
        if(chat!=null && state.internetMessages && state.directProbeOnOpen) {
            BackgroundConnection.recheckDirectAccess()
        }
        internetDisk?.focusInternetChat(chat.takeIf { state.internetMessages })
    }
    LaunchedEffect(groupPage,internetDisk) { internetDisk?.focusGroup(groupPage) }
    LaunchedEffect(chat,transport) { transport.yggdrasil.focus(chat) }
    DisposableEffect(internetDisk) { onDispose {
        internetDisk?.focusInternetChat(null)
        internetDisk?.focusGroup(null)
        transport.yggdrasil.focus(null)
    } }
    fun openDiskSignIn() {
        groupPage=null
        openChatList()
        tab="quick"
    }
    val diskSignInBlocked by submarineApp.diskSignInBlocked.collectAsStateWithLifecycle()
    LaunchedEffect(ready,requestedDiskSignIn) {
        if(ready && requestedDiskSignIn) {
            openDiskSignIn()
            handledDiskSignIn()
        }
    }
    LaunchedEffect(ready,diskSignInBlocked,requestedDiskSignIn) {
        if(ready && diskSignInBlocked && !requestedDiskSignIn && tab!="quick" &&
            snack.showSnackbar(DiskSignInSnackbarVisuals(
                context.getString(LocalizedStrings.disk_reauth_message),
                context.getString(LocalizedStrings.disk_sign_in_open_action)
            ))==SnackbarResult.ActionPerformed
        ) openDiskSignIn()
    }
    fun beginForward(message: List<Message>) { forwardingGroup = groupPage; groupPage = null; forwardingFrom = chat; forwarding = message; selectedMessages = emptySet(); chat = null; tab = "chats" }
    fun cancelForward() { if(!forwardingBusy) { forwardRecipient=null; forwarding = null; chat = forwardingFrom; groupPage = forwardingGroup; forwardingGroup = null; forwardingFrom = null } }
    fun chooseRecipient(id: String) {
        if(forwarding==null) openChat(id)
        else if(!forwardingBusy && forwardRecipient==null) forwardRecipient=id
    }
    fun confirmForward(id:String) {
        val message=forwarding ?: return
        if(!forwardingBusy) {
            forwardingBusy = true
            action {
            try { repo.forward(message,id); forwarding = null; forwardingFrom = null; forwardingGroup = null; if(state.groups.any {it.id==id}) groupPage=id else openChat(id); snack.showSnackbar(if(message.size==1) "Сообщение переслано" else "Переслано сообщений: ${message.size}") }
            finally { forwardingBusy = false }
            }
        }
    }
    fun copy(value: String) { (context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(ClipData.newPlainText("Submarine",value)); action { snack.showSnackbar("Приглашение скопировано") } }
    var notificationFolderTarget by rememberSaveable { mutableStateOf<String?>(null) }
    val notificationGroup=state.groups.any { it.id==requestedChat && !it.closed }
    val notificationPeer=state.peers.any { it.id==requestedChat }
    LaunchedEffect(requestedChat,ready,notificationGroup,notificationPeer) {
        if(!ready || requestedChat==null || !notificationGroup && !notificationPeer) return@LaunchedEffect
        notificationFolderTarget=if(notificationGroup) "group-$requestedChat" else requestedChat
        groupPage=requestedChat.takeIf { notificationGroup }
        groupApplications=requestedChat.takeIf { notificationGroup && requestedGroupApplications }
        chat=requestedChat.takeIf { !notificationGroup }
        editHost=null
        tab="chats"
        dive=false
        handledChat()
    }
    DisposableEffect(lifecycle,ready) {
        val observer = LifecycleEventObserver { _, event -> if(event == Lifecycle.Event.ON_RESUME && ready) transport.start() else if(event == Lifecycle.Event.ON_PAUSE) BackgroundConnection.releaseTransportIfUnused(context.applicationContext as SubmarineApp) }
        lifecycle.addObserver(observer)
        if(ready && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) transport.start()
        onDispose { lifecycle.removeObserver(observer); BackgroundConnection.releaseTransportIfUnused(context.applicationContext as SubmarineApp) }
    }
    LaunchedEffect(ready,state.keepOnline,lifecycle) {
        if(ready && state.keepOnline) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while(true) {
                repo.refreshOnline()
                kotlinx.coroutines.delay(180_000)
            }
        }
    }

    var preparing by remember { mutableStateOf(false) }
    var oversized by remember { mutableStateOf<app.submarine.data.AttachmentTooLarge?>(null) }
    var publicChat by rememberSaveable { mutableStateOf<String?>(null) }
    fun importSelection(uris: List<Uri>) { if(uris.isNotEmpty()) action {
        require(uris.size <= 10) { "За один раз можно выбрать до 10 файлов" }
        busy = true
        val recipient=pickingChat
        preparing=true; attachmentSheet=false
        try { require(editing==null || uris.size==1) { "Для замены выберите одно вложение" }; val files = uris.map { repo.importFile(it) }; if(chat == recipient) selectedFiles = files }
        catch(e:app.submarine.data.AttachmentTooLarge) { if(chat==recipient) { publicChat=recipient; oversized=e } }
        finally { busy = false; preparing=false }
    } }
    val unresolvedShares by submarineApp.publicFilePublisher.pending.collectAsStateWithLifecycle()
    var deferShareReview by remember(profileId) { mutableStateOf(false) }
    var publicWarning by remember { mutableStateOf(false) }
    var uploadInfo by remember { mutableStateOf<String?>(null) }
    var uploadFraction by remember { mutableStateOf<Float?>(null) }
    fun shareLarge(uri:Uri,recipient:String) { action {
            busy=true; uploadFraction=null; uploadInfo="Подготовка загрузки…"
            try {
                submarineApp.publicFilePublisher.send(uri,recipient) { sent,total ->
                    val amount=android.text.format.Formatter.formatFileSize(context,sent)
                    uploadFraction=if(total>0 && sent<total) (sent.toFloat()/total).coerceIn(0f,1f) else null
                    uploadInfo=if(total>0 && sent==total) "Публикуем ссылку…" else if(total>0) "Загрузка на Диск · "+(100.0*sent/total).toInt()+"% · "+amount else "Загрузка на Диск · "+amount
                }
            } catch(e:CancellationException) {
                throw e
            } catch(e:Exception) {
                scope.launch { submarineApp.publicFilePublisher.reconcile() }
                throw e
            } finally {busy=false; uploadInfo=null}
        }
    }
    val largePicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> publicChat?.let { if(uri!=null) shareLarge(uri,it) } }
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
                val added=repo.attachmentCache.saveGif(repo.attachmentBytes(message.base.origin,gif))
                snack.showSnackbar(context.getString(if(added) LocalizedStrings.gif_library_added else LocalizedStrings.gif_library_already_saved))
            } else saveOne(message)
            return
        }
        if(gif?.mime?.startsWith("audio/")==true){saveOne(message);return}
        val photos = albumPhotosForSaving(state,message,repo.identity.id)
        if(photos.size > 1) { saveCurrent = message; saveChoice = photos } else saveOne(message)
    }
    fun parentSettings(destination:String)=when(destination) {
        "settings","push-requests" -> "chats"
        "details","security" -> "about"
        "attachment-storage" -> "security"
        "attachment-storage-privacy" -> "privacy"
        "macros" -> "general"
        "appearance-radiograms" -> "appearance"
        else -> "settings"
    }
    BackHandler(chat != null || dive || forwarding != null || tab != "chats") {
        when {
            forwarding!=null -> cancelForward()
            dive -> dive=false
            tab!="chats" -> tab=parentSettings(tab)
            else -> chat=null
        }
    }
    val dark = resolvedDark(state)
    val contactHistories=rememberContactHistorySummaries(state,if(ready) repo.identity.id else "",ready,recentChatHistories)
    val groupPacketHistory=rememberGroupPacketHistory(state.events,if(ready) repo.identity.id else "")
    val summaries=contactHistories.value
    val unreadPersonal=remember(summaries,state.peers) { state.peers.associate { it.id to (summaries?.get(it.id)?.unread ?: 0) } }
    val unreadGroups=remember(state.groups,state.groupUnread) {
        state.groups.filter { !it.closed && !it.invited }.associate { it.id to state.unreadGroupLines(it).size }
    }
    val totalUnreadPersonal=unreadPersonal.values.sum()
    val totalUnreadGroups=unreadGroups.values.sum()
    val activity by produceState<Map<String,Long>?>(null,state.showActivity,state.events,state.callHistory,state.groups,state.statusActivity) {
        value=if(state.showActivity) withContext(Dispatchers.Default) { activityTimes(state) } else null
    }
    val chatVideo:@Composable (String,(String)->Boolean,Boolean)->Unit = { id,visible,leaving ->
        val current=media?.takeIf { it.base.chatId==id && it.base.attachment?.mime?.startsWith("video/")==true }
        var previous by remember(id) { mutableStateOf<Message?>(null) }
        SideEffect { if(current!=null) previous=current }
        val active=current!=null && id==(groupPage ?: chat) && !leaving
        AnimatedVisibility(active,enter=androidx.compose.animation.EnterTransition.None,exit=fadeOut(tween(170))) {
            val message=current ?: previous ?: return@AnimatedVisibility
            key(message.base.id) {
                VideoAttachmentPlayer(repo,message,close={media=null},save={requestSave(message)},external={
                    action { openAttachmentExternally(context,repo,message.base.origin,requireNotNull(message.base.attachment)) }
                },forward={ media=null; beginForward(listOf(message)) },sourceVisible=visible(message.base.id),active=active)
            }
        }
    }
    val playerObstacles=remember(chat,groupPage) { PlayerObstacles() }
    val audioPlayerTravel=remember { AudioMiniPlayerTravel() }
    val audioPlayerOverlay=remember { AudioMiniPlayerOverlay() }
    val unreadJump=remember { UnreadChatJump() }
    val hasAudioPlayer=SharedAudio.fileId!=null
    LaunchedEffect(hasAudioPlayer) { if(!hasAudioPlayer) audioPlayerTravel.positioned=false }
    val blurStrength=state.activeInterfaceBlur()
    val conversationWallpaper=state.conversationWallpaper
    val listWallpaperKey=state.effectiveListWallpaper
    val hasCustomWallpaper=if(chat!=null) conversationWallpaper.isNotEmpty() else tab=="chats" && listWallpaperKey.isNotEmpty()
    val blurRadius=if(hasCustomWallpaper) blurStrength else 0f
    val listBackdrop=remember(wideLandscape) { WallpaperBackdrop() }
    val chatBackdrop=remember { WallpaperBackdrop() }
    val activeBackdrop=(if(chat!=null) chatBackdrop else listBackdrop).takeIf {blurRadius>0f}
    val petMacro=if(petKinds.isNotEmpty()) PixelPetMacro(activePets,petKinds,state.selectedDancer()) { pet ->
        action { repo.togglePet(pet.kind,pet.name) }
    } else null
    val dancer=activePets.firstOrNull { it.dancer>=0 }
    val dancerScene=remember(dancer,profileId) { if(dancer!=null) DancerScene() else null }
    val messageZoom=remember(profileId,state.zoomMessageMenu) { if(state.zoomMessageMenu) MessageZoom() else null }
    CompositionLocalProvider(LocalMessageZoom provides messageZoom,LocalDancerScene provides dancerScene,LocalPixelPetMacro provides petMacro,
        LocalPlayerObstacles provides playerObstacles,LocalAudioMiniPlayerTravel provides audioPlayerTravel,LocalAudioMiniPlayerOverlay provides audioPlayerOverlay,
        LocalNickTints provides state.nickTints,LocalAudioChat provides (groupPage ?: chat),
        LocalActivityTimes provides (if(state.showActivity) activity ?: state.statusActivity else null),
        LocalMessageTextRight provides false,LocalLargeReactions provides state.largeReactions,LocalSeparateReactions provides state.separateReactions,
        LocalBlurRadius provides blurRadius,LocalCardBackdrop provides activeBackdrop,LocalBlurMessageBubbles provides state.blurMessageBubbles,
        LocalGlassStyle provides state.glassStyle.forDevice(),LocalGlassOutline provides state.glassOutline,
        LocalPopupGlassSource provides state.popupGlassSource,
        LocalGlassHighlight provides state.glassHighlight,
        LocalOceanWallpaperInverse provides (if(dark) state.invertDarkOceanWallpaper else state.invertLightOceanWallpaper)) {
    SubmarineTheme(dark,state.themePalette,state.fontScale,state.fontStyle,state.boldText) {
        HeldCircleHost {
        SideEffect {
            (context as? android.app.Activity)?.window?.let { window ->
                window.statusBarColor = android.graphics.Color.TRANSPARENT
                window.navigationBarColor = android.graphics.Color.TRANSPARENT
                if(android.os.Build.VERSION.SDK_INT >= 28) window.navigationBarDividerColor = android.graphics.Color.TRANSPARENT
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced = false
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
                WindowCompat.getInsetsController(window,window.decorView).apply {
                    isAppearanceLightStatusBars = !dark
                    isAppearanceLightNavigationBars = !dark
                }
            }
        }
        DisposableEffect(repo) { onDispose { SharedAudio.close() } }
        LaunchedEffect(callState?.id) { if(callState!=null) { SharedAudio.close(); if(media?.base?.attachment?.mime?.startsWith("video/")==true) media=null } }
        val menuHistoryBackdrop=if(chat!=null) key(chat) { rememberScrolledBackdrop() } else null
        val addBackdrop=rememberScrolledBackdrop(addChoice && state.popupGlassSource==PopupGlassSource.SCREEN && blurStrength>0f)
        val listWallpaper=rememberLoadedWallpaper(repo,if(ready || listWallpaperKey.isOceanWallpaper) listWallpaperKey else "",
            eagerPreview=true)
        var warmConversationWallpaper by remember(repo,profileId) { mutableStateOf(false) }
        val chatWallpaper=if(conversationWallpaper==listWallpaperKey) listWallpaper else
            rememberLoadedWallpaper(repo,if(ready && (chat!=null || groupPage!=null || warmConversationWallpaper)) conversationWallpaper else "",
                eagerPreview=true)
        val requestedHistory=chat?.let { rememberPreparedChatHistory(state,it,repo.identity.id,recentChatHistories) }
        val canEnterApp=ready && state.profileComplete && !offerQuickSetup && !dive && failure==null
        val firstWallpaperReady=if(chat!=null) chatWallpaper!=null && requestedHistory!=null
            else tab!="chats" || (listWallpaper!=null && contactHistories.value!=null)
        val appWallpaperReady=rememberWallpaperEntryReady(repo,canEnterApp,firstWallpaperReady)
        var previousShownChat by remember(repo,profileId) { mutableStateOf<String?>(null) }
        val shownChat=when {
            chat==null -> null
            requestedHistory!=null -> chat
            else -> previousShownChat
        }
        SideEffect { previousShownChat=shownChat }
        var showedLoading by remember(repo) { mutableStateOf(false) }
        SideEffect { if(!dive && !ready) showedLoading=true }
        val entryScreen = when {
            dive && failure==null -> "intro"
            !ready -> "loading"
            importingProfile || !state.profileComplete -> "profile"
            offerRestoredConnection -> "restoredOffer"
            offerQuickSetup -> "setupOffer"
            canEnterApp && !appWallpaperReady -> if(showedLoading) "loading" else "intro"
            else -> "app"
        }
        val entryTransition=updateTransition(entryScreen,label="App entry")
        var updateVisible by remember { mutableStateOf(false) }
        val groupNeedsBlur=groupPage?.let { id -> state.groups.any { it.id==id && it.wallpaper!=null } ||
            conversationWallpaper.isNotEmpty() }==true
        val updateBlur=blurStrength.takeIf { hasCustomWallpaper || groupNeedsBlur } ?: 0f
        val updateBackdrop=rememberScrolledBackdrop(updateVisible && updateBlur>0f)
        val splitLayout=wideLandscape && forwarding==null && groupPage!=""
        // An open group and its pets must share a window for the entire entrance and exit.
        val inlineGroup=petKinds.isNotEmpty() && (state.showComposerMacros || activePets.isNotEmpty())
        val historyUncovered=media==null && !callScreenVisible && messageMenu==null && !attachmentSheet &&
            editHost==null && attachmentLibrary==null && confirmDelete==null
        val groupPanel:@Composable (String,Boolean,Boolean)->Unit={ groupId,embedded,active ->
            GroupPage(repo,state,groupId.ifEmpty { null },open={media=it},save=::requestSave,forward=::beginForward,
                preparedPackets=groupPacketHistory,historyUncovered=historyUncovered,
                shareLarge=::shareLarge,chooseLarge={ publicChat=it; publicWarning=true },videoOverlay=chatVideo,
                openDiskSignIn=::openDiskSignIn,sharedWallpaper={chatWallpaper},composer=groupComposers.getOrPut(groupId,::GroupComposeState),
                openLibraryPhoto=::openLibraryPhoto,libraryViewerOpen=mediaLibraryPhotos.isNotEmpty(),
                attachmentJump=attachmentJump?.takeIf { it.first==groupId }?.second,onAttachmentJump={attachmentJump=null},
                openApplications=active && groupApplications==groupId,onApplicationsOpened={groupApplications=null},
                onInvitationPresented=if(active && awaitingInvitationPage==groupId) ({
                    if(awaitingInvitationPage==groupId) {
                        groupInvite=null
                        awaitingInvitationPage=null
                    }
                }) else null,
                updateBackdrop=updateBackdrop.takeIf { active },embedded=embedded,inlineGroup=inlineGroup,active=active,otherUnread=totalUnreadPersonal+totalUnreadGroups-(unreadGroups[groupId] ?: 0),openPeer={ peerId ->
                    groupPage=null
                    tab="chats"
                    openChat(peerId)
                }) { if(groupPage==groupId) groupPage=null }
        }
        if(ready) UpdatePrompt(state.checkUpdatesOnLaunch,updateRequest,
            presentationReady=entryTransition.currentState=="app" && entryTransition.targetState=="app" &&
                !entryTransition.isRunning,sceneBackdrop=updateBackdrop,sceneBlur=updateBlur,
            onVisibilityChanged={ updateVisible=it })
        val visiblePets=if((groupPage==null || splitLayout || inlineGroup) && entryTransition.targetState=="app" && callState==null)
            activePets else emptySet()
        val petTaps=rememberPixelPetTaps()
        val petTapObserver=if(visiblePets.isNotEmpty()) Modifier.observePixelPetTaps(petTaps) else Modifier
        Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().then(if(groupPage==null) Modifier.menuScene() else Modifier)
            .then(petTapObserver).captureScrolledBackdrop(updateBackdrop.takeIf { groupPage==null })) {
        val setupScreens=remember { setOf("profile","setupOffer","restoredOffer") }
        val setupBackdrop=remember { WallpaperBackdrop() }
        val showEntryWallpaper=wideLandscape || listWallpaperKey.isNotEmpty()
        if(entryScreen in setupScreens || entryTransition.currentState in setupScreens ||
            showEntryWallpaper && (entryTransition.currentState!="app" || entryTransition.targetState!="app")) {
            val colors=MaterialTheme.colorScheme
            Box(Modifier.matchParentSize().background(Brush.verticalGradient(listOf(colors.surfaceContainerHigh,colors.background)))) {
                if(listWallpaperKey.isNotEmpty()) {
                    SceneWallpaper(listWallpaper,brightness=state.conversationWallpaperBrightness("list",listWallpaperKey.isOceanWallpaper),
                        regions=setupBackdrop,oceanBase=listWallpaperKey.isOceanWallpaper)
                }
            }
        }
        entryTransition.AnimatedContent(transitionSpec={
            (fadeIn(tween(240))+slideInHorizontally(tween(300)) { it/10 }) togetherWith
                (fadeOut(tween(180))+slideOutHorizontally(tween(300)) { -it/12 })
        }) entry@{ screen ->
        val entrySettled=transition.currentState==androidx.compose.animation.EnterExitState.Visible &&
            transition.targetState==androidx.compose.animation.EnterExitState.Visible
        when(screen) {
            "intro" -> { DiveScreen(state.roundedSubmarine,showEntryWallpaper) { dive = false }; return@entry }
            "loading" -> {
                Surface(Modifier.fillMaxSize(),color=if(showEntryWallpaper) Color.Transparent else MaterialTheme.colorScheme.surface, contentColor=MaterialTheme.colorScheme.onSurface) { Column(Modifier.fillMaxSize().padding(30.dp),
                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                    Image(rememberLauncherIcon(84.dp),null,Modifier.sizeIn(maxWidth=84.dp,maxHeight=84.dp).aspectRatio(1f))
                    Text(failure ?: "Открываем защищённую историю…",Modifier.padding(top=16.dp),style=androidx.compose.material3.Typography().bodyLarge)
                    if(failure == null) LinearProgressIndicator(Modifier.padding(top=24.dp))
                } }
                return@entry
            }
            "profile","restoredOffer","setupOffer" -> {
                CompositionLocalProvider(LocalCardBackdrop provides setupBackdrop.takeIf { listWallpaperKey.isNotEmpty() },
                    LocalBlurRadius provides maxOf(16f,blurStrength)) {
                    when(screen) {
                        "profile" -> ProfileWelcome(repo,openRestoredConnection={ offerRestoredConnection=true },
                            onImportBusyChanged={ importingProfile=it }) { offerQuickSetup=it }
                        "restoredOffer" -> RestoredConnectionOffer { openSetup ->
                            if(openSetup) tab="quick"
                            offerRestoredConnection=false
                        }
                        "setupOffer" -> ProfileSetupOffer(open={ tab="quick"; offerQuickSetup=false },skip={ offerQuickSetup=false })
                        else -> Unit
                    }
                }
                return@entry
            }
        }
        LaunchedEffect(entrySettled) {
            if(entrySettled) warmConversationWallpaper=true
        }
        ConversationWallpaperTheme(chatWallpaper,chat!=null && groupPage==null &&
            state.conversationWallpaperAccent && state.chatWallpaper.isNotEmpty(),dark) {
        SettingsFeedbackHost(noticeModifier=Modifier.statusBarsPadding()) {
        DiskQuotaNotice((context.applicationContext as SubmarineApp).disk) {
            chat=null
            groupPage=null
            tab="network"
        }
        val remindDiskSignIn=rememberDiskSignInReminder(::openDiskSignIn, state.diskUrl.isNotEmpty())
        val helmAngle=rememberHelmAngle(tab=="chats" && forwarding==null && shownChat==null && groupPage==null)
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val listWallpaperBackdrop=listBackdrop.takeIf { listWallpaperKey.isNotEmpty() && blurStrength>0f }
        val listContentBackdrop=rememberScrolledBackdrop(listWallpaperBackdrop!=null)
        val conversationScene:@Composable (String?,Boolean)->Unit={ screenId,dialogSettled ->
        val contactsPane=splitLayout && screenId==null
        val screenHasWallpaper=if(screenId!=null) conversationWallpaper.isNotEmpty() else tab=="chats" && listWallpaperKey.isNotEmpty()
        val screenRadius=if(screenHasWallpaper) blurStrength else 0f
        val sceneBackdrop=(if(screenId!=null) chatBackdrop else listWallpaperBackdrop).takeIf {screenRadius>0f}
        val colors=MaterialTheme.colorScheme
        val sceneColor=if(contactsPane) lerp(colors.background,colors.surfaceContainerHigh,.25f) else colors.background
        CompositionLocalProvider(LocalCardBackdrop provides sceneBackdrop,LocalBlurRadius provides screenRadius,LocalHistoryMediaReady provides dialogSettled) {
        Box(Modifier.fillMaxSize().captureScrolledBackdrop(addBackdrop.takeIf { screenId==null })
            .background(sceneColor)) {
        if(screenId==null && listWallpaperKey.isNotEmpty()) {
            val ocean=listWallpaperKey.isOceanWallpaper
            val brightness=state.conversationWallpaperBrightness("list",ocean)
            if(!contactsPane) {
                SceneWallpaper(listWallpaper,brightness,regions=listWallpaperBackdrop,
                    blurRadius=blurStrength,oceanBase=ocean)
            } else if(sidebarWallpaperInPanel) {
                ContactPaneWallpaper(listWallpaper,brightness,ocean,listWallpaperBackdrop,blurStrength)
            }
        }
        if(screenId!=null && conversationWallpaper.isNotEmpty()) {
            SceneWallpaper(chatWallpaper,brightness=state.conversationWallpaperBrightness("chat",conversationWallpaper.isOceanWallpaper),
                regions=sceneBackdrop,oceanBase=conversationWallpaper.isOceanWallpaper,revealOnEnter=true)
            if(state.conversationChrome==ConversationChrome.FLOATING) WallpaperTopFade()
        }
        if(screenId==null) {
            val settingsCover=animateFloatAsState(if(tab=="chats") 0f else 1f,tween(300),label="Settings background")
            if(tab!="chats" || settingsCover.value>0f) {
                val themeKey="$OCEAN_WALLPAPER/${state.themePalette}"
                val themeWallpaper=if(listWallpaperKey==themeKey) listWallpaper else
                    rememberLoadedWallpaper(repo,themeKey,eagerPreview=true)
                Box(Modifier.matchParentSize().graphicsLayer { alpha=settingsCover.value }) {
                    SceneWallpaper(themeWallpaper,brightness=.80f,oceanBase=true,blurRadius=0f)
                    Box(Modifier.matchParentSize().background(colors.background.copy(alpha=.78f)))
                }
            }
        }
        val screenInsets=if(screenId!=null) WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout)
            else ScaffoldDefaults.contentWindowInsets.union(WindowInsets.displayCutout)
        Scaffold(modifier = Modifier.fillMaxSize(),containerColor = Color.Transparent,contentColor = MaterialTheme.colorScheme.onBackground,
            contentWindowInsets=screenInsets,
            snackbarHost={
                val diskNotice=snack.currentSnackbarData?.visuals is DiskSignInSnackbarVisuals
                if(!splitLayout || screenId==null || diskNotice) SnackbarHost(snack) { data ->
                    if(data.visuals is DiskSignInSnackbarVisuals) DiskSignInSnackbar(data)
                    else Snackbar(
                        snackbarData=data,
                        modifier=Modifier.padding(horizontal=16.dp,vertical=8.dp),
                        shape=RoundedCornerShape(20.dp),
                        containerColor=MaterialTheme.colorScheme.secondaryContainer,
                        contentColor=MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }
            },
            floatingActionButton = {
            val showHelm = screenId == null && tab == "chats" && forwarding == null
            val submarine=context.applicationContext as SubmarineApp
            val pairing by submarine.pushPairing.state.collectAsStateWithLifecycle()
            val pairingCount=maxOf(pairing.queued,pairing.relayQueued)
            val contactApplications by submarine.publicGroupJoin.pendingContacts.collectAsStateWithLifecycle()
            val groupApplications by submarine.publicGroupJoin.pending.collectAsStateWithLifecycle()
            val invitationCount=contactApplications.size+groupApplications.values.sumOf { it.size }
            val disk=submarine.disk
            val restoreProgress by disk.historyRestoreProgress.collectAsStateWithLifecycle()
            val showHistory = screenId==null && groupPage==null && forwarding==null
            val reserveHistory = screenId==null && forwarding==null &&
                (restoreProgress?.running==true || state.diskHistoryPending.isNotEmpty())
            val hasBottomButtons=showHelm || reserveHistory
            val playerInset by androidx.compose.animation.core.animateDpAsState(
                if(hasBottomButtons) 72.dp else 0.dp,
                tween(durationMillis=220,delayMillis=if(hasBottomButtons) 0 else 180),
                label="Home floating player clearance")
            // The outgoing home controls keep their wallpaper through the settings transition.
            val homeBlur=if(listWallpaperKey.isNotEmpty()) blurStrength else 0f
            Box(Modifier.offset(y=if(screenId==null) 10.dp else 0.dp),contentAlignment=Alignment.BottomEnd) {
                Box(contentAlignment=Alignment.BottomEnd) {
                    val restoreOffset by androidx.compose.animation.core.animateDpAsState(
                        if(showHelm) 64.dp else 0.dp,tween(220),label="History button position")
                    FloatingDiskHistoryRestore(enabled=showHistory,modifier=Modifier.padding(end=restoreOffset))
                    FloatingControlVisibility(visible=showHelm) {
                        HomeFloatingButton(listWallpaperBackdrop,listContentBackdrop,homeBlur,onClick={ tab="settings" }) {
                            HelmIcon(helmAngle)
                        }
                    }
                }
                if(screenId==null && (splitLayout || shownChat==null)) {
                    CompositionLocalProvider(LocalScrolledBackdrop provides listContentBackdrop.takeIf { screenRadius>0f }) {
                        Column(Modifier.padding(bottom=playerInset),horizontalAlignment=Alignment.End) {
                            FloatingControlVisibility(showHelm && (splitLayout || groupPage==null) && invitationCount>0,
                                modifier=Modifier.offset(x=5.dp)) {
                                HomeFloatingBadge(invitationCount,red=false) {
                                    HomeFloatingButton(listWallpaperBackdrop,listContentBackdrop,homeBlur,
                                        onClick={ reviewContactApplications=true }) {
                                        Icon(Icons.Outlined.PersonAdd,"Заявки в контакты")
                                    }
                                }
                            }
                            FloatingControlVisibility(showHelm && (splitLayout || groupPage==null) && pairingCount>0,
                                modifier=Modifier.offset(x=5.dp)) {
                                HomeFloatingBadge(pairingCount,red=false) {
                                    HomeFloatingButton(listWallpaperBackdrop,listContentBackdrop,homeBlur,onClick={ tab="push-requests" }) {
                                        Icon(Icons.Outlined.Notifications,stringResource(LocalizedStrings.push_pair_review))
                                    }
                                }
                            }
                            FloatingControlVisibility(showHelm && (splitLayout || groupPage==null) && unreadJump.count>0,
                                modifier=Modifier.offset(x=5.dp)) {
                                HomeFloatingBadge(unreadJump.count,red=true) {
                                    HomeFloatingButton(listWallpaperBackdrop,listContentBackdrop,homeBlur,onClick={ unreadJump.next?.invoke() }) {
                                        Icon(Icons.Outlined.MarkChatUnread,stringResource(LocalizedStrings.next_unread_chat))
                                    }
                                }
                            }
                            if(groupPage==null && shownChat==null) AudioMiniPlayerHomeAnchor(audioPlayerOverlay,settled=dialogSettled)
                        }
                    }
                }
            }
        }) { padding ->
            // Settings pages share the same background while their content crossfades.
            AnimatedContent(targetState = if(screenId==null) tab else "chats", modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.TopStart,
                transitionSpec = {
                    if(screenId==null && (initialState=="chats" || targetState=="chats")) {
                        (fadeIn(tween(300)) togetherWith fadeOut(tween(300))).using(null)
                    } else (fadeIn(tween(220)) togetherWith fadeOut(tween(160))).using(null)
                },
                label = "sectionTransition") { section ->
              val sectionHasWallpaper=if(screenId!=null) conversationWallpaper.isNotEmpty() else section=="chats" && listWallpaperKey.isNotEmpty()
              val sectionRadius=if(sectionHasWallpaper) blurStrength else 0f
              val sectionBackdrop=(if(screenId!=null) chatBackdrop else listWallpaperBackdrop).takeIf {sectionRadius>0f}
              CompositionLocalProvider(LocalCardBackdrop provides sectionBackdrop,LocalBlurRadius provides sectionRadius) {
              val destination = section to screenId
              screenStates.SaveableStateProvider(destination.second ?: destination.first) {
                val screenChat = destination.second
                val contactsScreen=screenChat==null && section=="chats"
                Box(Modifier.fillMaxSize()) {
                if(contactsScreen && contactsPane && !sidebarWallpaperInPanel && listWallpaperKey.isNotEmpty()) {
                    ContactPaneWallpaper(listWallpaper,state.conversationWallpaperBrightness("list",listWallpaperKey.isOceanWallpaper),
                        listWallpaperKey.isOceanWallpaper,listWallpaperBackdrop,blurStrength)
                }
                val layoutDirection=androidx.compose.ui.platform.LocalLayoutDirection.current
                val sectionPadding=if(contactsScreen || screenChat!=null) PaddingValues(
                    start=padding.calculateStartPadding(layoutDirection),
                    top=if(screenChat==null) padding.calculateTopPadding() else 0.dp,
                    end=padding.calculateEndPadding(layoutDirection)
                ) else padding
                Column(Modifier.fillMaxSize().padding(sectionPadding)) {
                if(screenChat == null && destination.first != "chats") Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp),verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { tab = parentSettings(destination.first) }) { Icon(Icons.AutoMirrored.Outlined.ArrowBack,stringResource(LocalizedStrings.ui_get_back)) }
                    Text(if(destination.first in setOf("settings","push-requests")) stringResource(LocalizedStrings.settings_back_to_messages) else if(destination.first in setOf("details","security")) "О приложении" else "Настройки",style = MaterialTheme.typography.labelLarge)
                }
                Box(Modifier.weight(1f)) {
                if(screenChat != null) {
                    val isCurrentChat=screenChat==chat && tab=="chats"
                    val chat = screenChat
                    val peer = state.peers.find { it.id == chat }
                    var displayedHistory by remember(screenChat) { mutableStateOf<PreparedChatHistory?>(null) }
                    val history=if(isCurrentChat) requestedHistory ?: displayedHistory else displayedHistory
                    SideEffect { if(isCurrentChat && requestedHistory!=null) displayedHistory=requestedHistory }
                    if(history!=null) {
                    val items=history.messages
                    LaunchedEffect(isCurrentChat,editing,items) {
                        if(isCurrentChat && editing?.let { edit -> items.none { it.base.id==edit.base.id && !it.deleted } }==true) composer.cancelEdit()
                    }
                    DisposableEffect(isCurrentChat, peer?.id) {
                        onDispose { if (isCurrentChat) peer?.id?.let { transport.noteTyping(it, false) } }
                    }
                    ChatScreen(repo,chat!!,peer,items,links[chat],draft,{ value ->
                        if(isCurrentChat && value!=draft) peer?.id?.let {
                            transport.noteTyping(it, editing==null && value.isNotBlank())
                        }
                        draft = value
                    },quote,editing != null,selectedFiles,busy,
                        back = { openChatList() },otherUnread=totalUnreadPersonal+totalUnreadGroups-(unreadPersonal[screenChat] ?: 0),videoOverlay={ visible -> chatVideo(screenChat,visible,false) },
                        navigationInset=padding.calculateBottomPadding(),
                        statusInset=padding.calculateTopPadding(),
                        sharedHistoryBackdrop=menuHistoryBackdrop.takeIf { isCurrentChat },preparedHistory=history,
                        attachmentJump=attachmentJump?.takeIf { isCurrentChat && it.first==chat }?.second,
                        onAttachmentJump={ attachmentJump=null },
                        showContactMarks=contactMarksRequest?.takeIf { isCurrentChat && requestedHistory!=null && it.first==chat }?.second,
                        onContactMarksShown={ contactMarksRequest=null },
                        showAudioPlayer=dialogSettled && isCurrentChat && groupPage==null,
                        readingVisible=isCurrentChat && groupPage==null && historyUncovered,
                        preparing=preparing && oversized==null,clearAttachments={selectedFiles=emptyList()},discardAttachment={ voice -> selectedFiles=selectedFiles.filterNot { it.id==voice.id } },
                        sendCircle={ file ->
                            if(peer!=null) remindDiskSignIn()
                            repo.send(chat!!,"",attachment=file)
                        },
                        onGif={ selectedFiles=if(editing!=null) listOf(it) else (selectedFiles+it).take(10) },
                        cancel = {
                            if(editing!=null) composer.cancelEdit()
                            else { replyReference=null; selectedFiles=emptyList(); draft="" }
                        },
                        cancelReply={replyReference=null},
                        replyTarget=replyReference,
                        attach = { attachmentSheet = true },attachmentPickerOpen=attachmentSheet,
                        send = { radio ->
                            if(isCurrentChat && !busy && (draft.isNotBlank() || selectedFiles.isNotEmpty())) {
                                val outgoing=draft
                                val attachments=selectedFiles
                                val edit=editing
                                val reply=replyReference
                                busy=true
                                action {
                                    if(peer!=null && edit==null) remindDiskSignIn()
                                    peer?.id?.let { transport.noteTyping(it,false) }
                                    try {
                                        when {
                                            edit!=null -> repo.edit(edit,outgoing,attachments.singleOrNull())
                                            attachments.isNotEmpty() -> repo.sendAlbum(chat,outgoing,quote,attachments,reply)
                                            else -> repo.send(chat,outgoing,quote,replyTo=reply,radiogram=radio)
                                        }
                                        draft=""; replyReference=null; composer.cancelEdit(); selectedFiles=emptyList()
                                    } finally { busy=false }
                                }
                            }
                        },
                        videoCall={chat?.let {calls.start(it,true)}},call = { chat?.let {calls.start(it)} }, exportHistory = { exportChat = chat; historySaver.launch("Submarine-${java.time.LocalDate.now()}.txt") }, clearHistory = { clearChat = chat }, swipeReply={ composer.startReply(it) }, replySelection = { items.singleOrNull { it.base.id in selectedMessages }?.let { message -> composer.startReply(message); selectedMessages = emptySet() } }, forwardSelection = { items.filter { it.base.id in selectedMessages }.takeIf { it.size in 1..20 && it.none { m->m.deleted } }?.let(::beginForward) }, selected = selectedMessages, toggle = { message -> selectedMessages = if(message.base.id in selectedMessages) selectedMessages - message.base.id else selectedMessages + message.base.id }, clearSelection = { selectedMessages = emptySet() }, deleteSelection = { confirmDelete = items.filter { it.base.id in selectedMessages } }, editSelection = { items.singleOrNull { it.base.id in selectedMessages }?.let { composer.startEdit(it); selectedMessages = emptySet() } }, menu = { if(!it.deleted || state.extraQuickActions || messageZoom?.focused==it.base.id) messageMenu = it }, open = { media = it }, save = ::requestSave, info = { if(peer != null) editHost = peer },openGroup=::openGroup,removeContact = { deletingPeer = peer },manualRead = peer != null && !state.sendReadReceipts,reportRead = { action { repo.reportRead(chat); snack.showSnackbar("Подтверждения прочтения добавлены в очередь") } })
                    }
                } else when(destination.first) {
                    "chats" -> {
                        ChatsScreen(repo,state,links,serviceAccess,networkStatus,notificationFolderTarget=notificationFolderTarget,consumeFolderTarget={notificationFolderTarget=null},onChat = ::chooseRecipient,forwarding = forwarding,forwardingBusy = forwardingBusy,cancelForward = ::cancelForward,add = { folder -> addingToFolder=folder; if(folder==null) addChoice=true else invite=true },openGroup=::openGroup,dive = { dive = true },network = { tab = "network" },listContentBackdrop=listContentBackdrop,contactHistories=contactHistories,navigationInset=padding.calculateBottomPadding(),unreadJump=unreadJump,
                            openPublicApplications={ id -> openGroup(id); groupApplications=id },
                            openSidebarGroup=groupPage.takeIf { splitLayout && tab=="chats" },
                            audioHeaderActive=tab=="chats" && (splitLayout || (groupPage==null && shownChat==null)),
                            onPortholeBounds={ portholeBounds=it },scrollState=sidebarScrollState)
                    }
                    "network" -> NetworkScreen(repo,transport,state,links,add = { invite = true },edit = { editHost = it },dive = { dive = true })
                    "settings" -> SettingsHome { tab = it }
                    "quick" -> SettingsFeedbackHost { QuickSetup(repo) }
                    "hosting-search" -> SettingsFeedbackHost { InvitationHostingDialog(repo,submarineApp.publicGroupJoin) { tab="settings" } }
                    "appearance" -> SettingsFeedbackHost { GeneralSettings(repo,state,true,openRadiograms={tab="appearance-radiograms"}) }
                    "notifications" -> SettingsFeedbackHost { NotificationSettings(repo) }
                    "push-requests" -> app.submarine.push.PushPairingScreen()
                    "calls" -> SettingsFeedbackHost { CallSettings(repo,state) }
                    "general" -> SettingsFeedbackHost { GeneralSettings(repo,state,openMacros={tab="macros"}) }
                    "appearance-radiograms" -> {
                        val scroll=rememberScrollState()
                        Column(Modifier.fillMaxSize().verticalEdgeFade(scroll).verticalScroll(scroll).padding(24.dp)) {
                            RadiogramSettings()
                        }
                    }
                    "macros" -> SettingsFeedbackHost { MacroSettings(repo) }
                    "about" -> SettingsFeedbackHost(lowerNotice=true) { AboutScreen(repo, checkUpdate = { updateRequest++ },details = { tab = "details" },security = { tab = "security" }) }
                    "security" -> SettingsFeedbackHost { SecurityScreen { tab = "attachment-storage" } }
                    "attachment-storage", "attachment-storage-search", "attachment-storage-privacy" -> SettingsFeedbackHost { GeneralSettings(repo,state,focusAttachmentStorage=true) }
                    "debug-search" -> SettingsFeedbackHost { GeneralSettings(repo,state,openMacros={ tab="macros" },focusDiagnostics=true) }
                    "privacy" -> SettingsFeedbackHost { PrivacySettings(repo) { tab = "attachment-storage-privacy" } }
                    "details" -> FeatureDetailsScreen()
                    "profile" -> SettingsFeedbackHost { ProfileScreen(repo,state,invite = { invite = true },
                        signOut=submarineApp::signOutOfProfile) }
                }
                } } }
              }
              }
            }
        }
        }
        }
        }
        if(splitLayout) {
            val selected=groupPage?.let { LandscapeConversation(it,true) }
                ?: shownChat?.let { LandscapeConversation(it,false) }
            LandscapeConversations(selected,showConversation=tab=="chats",categoryBlurRadius=blurStrength,
                contacts={ conversationScene(null,entrySettled) }) { route,active,settled ->
                if(route.group) groupPanel(route.id,true,active)
                else conversationScene(route.id,entrySettled && settled)
            }
        } else {
            AnimatedContent(targetState=shownChat.takeIf { tab=="chats" },modifier=Modifier.fillMaxSize(),contentAlignment=Alignment.TopStart,
                transitionSpec={
                    val direction=if(targetState!=null) 1 else -1
                    ((fadeIn(tween(170))+slideInHorizontally(tween(180)) { direction*it/10 }) togetherWith
                        (fadeOut(tween(1,delayMillis=179))+slideOutHorizontally(tween(180)) { -direction*it/12 }))
                        .apply { targetContentZIndex=1f }.using(null)
                },label="dialogTransition") { screenId ->
                val settled=entrySettled && transition.currentState==androidx.compose.animation.EnterExitState.Visible &&
                    transition.targetState==androidx.compose.animation.EnterExitState.Visible
                conversationScene(screenId,settled)
            }
        }
        }
        AudioMiniPlayerLayer(audioPlayerOverlay,positionEnabled=groupPage==null)
        }
        }
        deletingPeer?.let { peer -> DeleteContactDialog(peer.displayName,menuHistoryBackdrop,onDismiss = { deletingPeer = null },onDelete = { history -> action { (context.applicationContext as SubmarineApp).disk.removeContact(peer.id,history); context.getSystemService(android.app.NotificationManager::class.java).cancel(peer.id,1); if(callState?.peer == peer.id) calls.end(); editHost = null; chat = null; tab = "chats"; snack.showSnackbar("Контакт удалён") } }) }
        forwardRecipient?.let { id ->
            val name=state.groups.find { it.id==id }?.title ?: state.peers.find { it.id==id }?.displayName
                ?: stringResource(LocalizedStrings.chat_list_saved_messages)
            MediaDialogWithAction(close={ forwardRecipient=null }) { active,dismiss ->
                Surface(Modifier.padding(24.dp).widthIn(max=400.dp).fillMaxWidth(),shape=RoundedCornerShape(24.dp),
                    color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.padding(22.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(LocalizedStrings.ui_forward_confirm_title),style=MaterialTheme.typography.headlineSmall)
                        Text(stringResource(LocalizedStrings.ui_forward_confirm_recipient,name))
                        Text(stringResource(LocalizedStrings.ui_forward_confirm_count,forwarding?.size ?: 0))
                        Button(onClick={ dismiss { confirmForward(id) } },enabled=active,modifier=Modifier.fillMaxWidth()) {
                            Text(stringResource(LocalizedStrings.ui_send))
                        }
                        FilledTonalButton(onClick={ dismiss(null) },enabled=active,modifier=Modifier.fillMaxWidth()) {
                            Text(stringResource(LocalizedStrings.ui_cancellation))
                        }
                    }
                }
            }
        }
        ImportFeedback(preparing || (forwardingBusy && forwarding?.any { it.base.attachment!=null }==true),oversized,
            historyBackdrop=menuHistoryBackdrop,onDismiss={oversized=null},share={ file ->
            oversized=null; publicChat?.let { shareLarge(file.uri,it) }
        })
        if(attachmentSheet) RecentPhotoSheet(busy = busy,onLarge={publicChat=chat; attachmentSheet=false; publicWarning=true},onDismiss = { attachmentSheet = false },onSelect = { pickingChat = chat; importSelection(it) },onDocuments = { pickingChat = chat; picker.launch(arrayOf("*/*")) },onSystemPicker = { pickingChat = chat; photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },scrolledBackdrop=menuHistoryBackdrop)
        if(addChoice) CompositionLocalProvider(LocalCardBackdrop provides listBackdrop.takeIf { !splitLayout && addBackdrop==null && blurStrength>0f },
            LocalScrolledBackdrop provides null,LocalBlurRadius provides blurStrength) {
            AddConversationSheet({addChoice=false},{addChoice=false; invite=true},{addChoice=false; groupPage=""},addBackdrop)
        }
        if(!splitLayout && tab=="chats") groupPage?.let { groupPanel(it,false,true) }
        if(!deferShareReview && !busy) unresolvedShares.firstOrNull { it.profile==profileId }?.let { item ->
            FrostedAlertDialog(onDismissRequest={ deferShareReview=true },
                title={ Text("Проверить публичный файл") },
                text={ Text("Не удалось подтвердить отправку ссылки на «${item.name}». Файл может быть доступен по ссылке. Если переместить его в корзину Диска, ссылка перестанет работать и у получателя.") },
                confirmButton={ Button(onClick={ action { submarineApp.publicFilePublisher.resolve(item,true) } }) { Text("В корзину Диска") } },
                dismissButton={ TextButton(onClick={ action { submarineApp.publicFilePublisher.resolve(item,false) } }) { Text("Оставить файл") } })
        }
        if(publicWarning) FrostedAlertDialog(onDismissRequest={publicWarning=false},title={Text(stringResource(LocalizedStrings.ui_download_it_without_encryption))},text={Text(stringResource(LocalizedStrings.ui_yandex_and_anyone_who_has_a_link))},icon={Icon(Icons.Outlined.CloudUpload,null)},confirmButton={Button(onClick={publicWarning=false; largePicker.launch(arrayOf("*/*"))}) { Text(stringResource(LocalizedStrings.ui_select_a_file)) }},dismissButton={FilledTonalButton(onClick={publicWarning=false}) { Text(stringResource(LocalizedStrings.ui_cancellation)) }})
        if(uploadInfo!=null) FrostedAlertDialog(onDismissRequest={},title={Text(stringResource(LocalizedStrings.ui_yandex_disk))},text={Column { Text(uploadInfo.orEmpty()); Spacer(Modifier.height(8.dp)); uploadFraction?.let { fraction -> LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth(),drawStopIndicator={}) } ?: LinearProgressIndicator(Modifier.fillMaxWidth()) }},confirmButton={})
        state.contactIntroductions.values.firstOrNull()?.let { request -> key(request.id) { ContactIntroductionNotice(repo,request) } }
        if(reviewContactApplications) ContactInvitationsDialog(state,submarineApp.publicGroupJoin,
            close={reviewContactApplications=false},reviewFirst=true)
        groupInvite?.let { url ->
            GroupLinkGuestDialog(url,state.diskUrl.isNotEmpty(),submarineApp.publicGroupJoin,close={groupInvite=null},
                openDisk={groupInvite=null; openDiskSignIn()},submitted={
                    if(contactJoinAddress(url)!=null) {
                        groupInvite=null
                        action { snack.showSnackbar("Заявка в контакты отправлена") }
                    } else awaitingInvitationPage=it
                })
        }
        if(invite) key(invitationInput,addingToFolder) { InviteDialog(repo,invitationInput,addingToFolder==null,onClose = { invite = false; invitationInput=null; addingToFolder=null },copy = ::copy,share = {
            context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT,repo.invitation()) },"Пригласить в Submarine"))
        },add={value,host -> repo.addPeer(value,host,addingToFolder)},openDiskSetup=::openDiskSignIn,requestViaGroup={group,target,accept ->
            repo.groupContact(group,target,accept)
        },openGroupLink={url ->
            invite=false; invitationInput=null; addingToFolder=null
            awaitingInvitationPage=null; groupInvite=url
        }) }
        editHost?.let { peer ->
            MediaDialogWithAction({ editHost=null },blurBehind=false) { _,dismiss ->
                val shape=RoundedCornerShape(28.dp)
                Surface(Modifier.padding(24.dp).widthIn(max=420.dp).popupBackdrop(shape,menuHistoryBackdrop,10.dp),
                    shape=shape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh,.9f)) {
                    val contact=state.peers.firstOrNull { it.id==peer.id } ?: peer
                    val status=state.peerMacroStatus(contact,macroClock(state.macroProfiles[peer.id]?.text?.isNotEmpty()==true))
                    val pins=state.chatPins[peer.id].orEmpty()
                    val favorites=state.chatFavorites[peer.id].orEmpty()
                    val markedHistory=when {
                        pins.values.none { it.active } && favorites.isEmpty() -> null
                        chat==peer.id -> requestedHistory
                        else -> rememberPreparedChatHistory(state,peer.id,repo.identity.id,recentChatHistories)
                    }
                    val counts=key(peer.id) {
                        produceState(0 to 0,pins,favorites,markedHistory) {
                            value=if(markedHistory==null) 0 to 0 else withContext(Dispatchers.Default) {
                                val favoriteIds=favorites.toHashSet()
                                var pinned=0
                                var bookmarked=0
                                for(message in markedHistory.messages) {
                                    if(message.deleted) continue
                                    val id=message.base.id
                                    if(pins[id]?.active==true) pinned++
                                    if(id in favoriteIds) bookmarked++
                                }
                                pinned to bookmarked
                            }
                        }.value
                    }
                    ContactProfileContent(
                        contact,status,contactPresenceLabel(state.contactPresence[peer.id].takeIf { state.showActivity }),
                        links[peer.id]?.takeIf { it.connected },
                        inspect={ submarineApp.disk.inspectInternetChat(peer.id) },
                        pinCount=counts.first,bookmarkCount=counts.second,
                        showMarks={ bookmarks -> dismiss {
                            tab="chats"
                            contactMarksRequest=peer.id to bookmarks
                            openChat(peer.id)
                        } },
                        attachments={ dismiss { attachmentLibrary=peer.id } },
                        close={ dismiss(null) }
                    )
                }
            }
        }
        attachmentLibrary?.let { peerId ->
            val rows by produceState<List<Message>?>(null,repo,peerId,state.events,state.hiddenMessages) {
                value=withContext(Dispatchers.Default) { messages(state,peerId,repo.identity.id) }
            }
            ConversationAttachments(repo,rows,menuHistoryBackdrop,close={attachmentLibrary=null},open={ message ->
                val file=checkNotNull(message.base.attachment)
                if(file.mime.startsWith("audio/")) SharedAudio.play(context,repo,message.base.origin,file,peerId)
                else {
                    if(file.mime.startsWith("video/")) {
                        tab="chats"
                        openChat(peerId)
                    }
                    media=message
                }
            },openPhoto=::openLibraryPhoto,viewerOpen=mediaLibraryPhotos.isNotEmpty(),jump={
                attachmentJump=peerId to it.base.id
                tab="chats"
                openChat(peerId)
            })
        }
        callState?.let { call -> val callPeer = state.peers.find { it.id == call.peer }
            CallScreen(call,callPeer,calls,state.callRecordingEnabled,state.experimentalVideo,openDiskSignIn=::openDiskSignIn,
                minimized=hiddenCallId==call.id,onMinimize=minimizeCall?.let { action -> { action(call.id) } },
                links=links,showActivity=state.showActivity,contactPresence=state.contactPresence)
        }
        messageMenu?.let { message ->
            MessageMenuDialog(stringResource(LocalizedStrings.extra_message),if(message.deleted) "Сообщение удалено" else radiogramPreview(message.text).ifBlank { message.base.attachment?.name.orEmpty() },
                {messageMenu=null},historyBackdrop=menuHistoryBackdrop,focusId=message.base.id) {
                radiogramText(message.text)?.takeUnless { message.deleted || radioSoundRequired(context) }?.let { text ->
                    QuickCommand("Показать текст без воспроизведения",Icons.Outlined.Visibility) {
                        RadiogramPlayer.reveal(context,radioKey(repo.identity.id,message.base.id,text),text.length)
                        messageMenu=null
                    }
                }
                if(!message.deleted) ReactionPicker(message.reactions[repo.identity.id]) { emoji -> action { repo.react(message,emoji) }; messageMenu=null }
                if(!message.deleted) {
                    val chatId=message.base.chatId
                    val active=state.chatPins[chatId]?.get(message.base.id)?.active==true
                    val favorite=message.base.id in state.chatFavorites[chatId].orEmpty()
                    QuickCommand(if(favorite) "Убрать из избранного" else "В избранное",Icons.Outlined.Star) {
                        messageMenu=null
                        action { repo.favoriteMessage(chatId,message.base.id,!favorite) }
                    }
                    PinQuickAction(active) { messageMenu=null; action { repo.pinMessage(chatId,message.base.id,!active) } }
                }
                if(!message.deleted) CopyMessageLinkCommand(message.text) { showNotice ->
                    messageMenu=null
                    if(showNotice) action { snack.showSnackbar("Ссылка скопирована") }
                }
                if(!message.deleted && message.base.attachment?.canSaveFromQuickMenu()==true)
                    QuickCommand(if(message.base.attachment.isGif && state.saveGifInCache) stringResource(LocalizedStrings.gif_library_save)
                        else if(message.base.attachment.isGif) "Скачать GIF" else "Сохранить",Icons.Outlined.SaveAlt) { messageMenu=null;requestSave(message) }
                if(state.extraQuickActions || messageZoom?.focused==message.base.id) {
                    QuickCommand(stringResource(LocalizedStrings.ui_answer_2),Icons.AutoMirrored.Outlined.Reply) { composer.startReply(message); messageMenu = null }
                    QuickCommand(stringResource(LocalizedStrings.ui_select),Icons.Outlined.CheckCircle) { selectedMessages = setOf(message.base.id); messageMenu = null }
                    QuickCommand(stringResource(LocalizedStrings.ui_delete_2),Icons.Outlined.DeleteOutline,danger=true) { confirmDelete = listOf(message); messageMenu = null }
                    QuickCommand(stringResource(LocalizedStrings.ui_forward),Icons.AutoMirrored.Outlined.Forward) { beginForward(listOf(message)); messageMenu = null }
                    if(message.base.origin == repo.identity.id && !message.deleted && message.base.attachment?.isVideoCircle!=true) {
                        QuickCommand(stringResource(LocalizedStrings.ui_edit),Icons.Outlined.Edit) { composer.startEdit(message); messageMenu = null }
                        
                    }
                }
            }
        }
        clearChat?.let { id -> key(id) {
            ActionConfirmationDialog(title=stringResource(LocalizedStrings.ui_clear_the_story),
                confirmLabel=stringResource(LocalizedStrings.ui_clean_your_own_house),enabled=true,destructive=true,
                close={clearChat=null},delaySeconds=DESTRUCTIVE_CONFIRMATION_SECONDS,backdrop=menuHistoryBackdrop,
                countdownLabel=LocalizedStrings.clear_history_countdown,confirm={
                    action {
                        repo.clearHistory(id)
                        selectedMessages=emptySet()
                        composer.cancelEdit()
                        replyReference=null
                        normalDraft.value=""
                    }
                }) {
                Text(stringResource(LocalizedStrings.ui_all_of_the_messages_in_this_dialog))
            }
        } }
        confirmDelete?.let { chosen ->
            val group=state.groups.firstOrNull { it.id==chosen.firstOrNull()?.base?.chatId }
            fun author(message:Message)=group?.lines?.firstOrNull { it.id==message.base.id }?.author ?: message.base.origin
            suspend fun delete(everyone:Boolean) {
                if(group==null) repo.deleteMessages(chosen,everyone)
                else repo.removeGroupLines(group.id,chosen.mapTo(hashSetOf()) { it.base.id },everyone)
                confirmDelete=null
                selectedMessages=emptySet()
            }
            FrostedAlertDialog(onDismissRequest = { confirmDelete = null },title = { Text(stringResource(LocalizedStrings.ui_delete_messages_1_s, chosen.size)) },text = { Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(stringResource(LocalizedStrings.ui_deleting_itself_hides_messages_only_on_this))
            DialogAction(stringResource(LocalizedStrings.extra_it_s_mine),Icons.Outlined.DeleteOutline,
                popupButtonColors()) { action { delete(false) } }
            if(chosen.all { author(it)==repo.identity.id && !it.deleted } && chosen.any { it.base.chatId != repo.identity.id }) {
                DialogAction(stringResource(LocalizedStrings.extra_everyone),Icons.Outlined.DeleteForever,
                    ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.errorContainer,
                        contentColor=MaterialTheme.colorScheme.onErrorContainer)) {
                    action { delete(true); snack.showSnackbar("Удаление добавлено в очередь") }
                }
                Text(stringResource(LocalizedStrings.ui_the_request_will_come_back_when_you),style = MaterialTheme.typography.bodySmall)
            } else if(chosen.any { author(it)!=repo.identity.id }) Text(stringResource(LocalizedStrings.ui_everyone_can_only_delete_their_messages),style = MaterialTheme.typography.bodySmall)
        } },confirmButton = { FilledTonalButton(onClick = { confirmDelete = null }) { Text(stringResource(LocalizedStrings.ui_cancellation)) } }) }

        if(saveChoice.isNotEmpty()) FrostedAlertDialog(onDismissRequest = { saveChoice = emptyList(); saveCurrent = null },title = { Text(stringResource(LocalizedStrings.ui_save_the_photo)) },text = {
            Column {
                DialogAction(stringResource(LocalizedStrings.extra_all_photos_1_s_pcs, saveChoice.size),Icons.Outlined.Collections) { exportAlbum = saveChoice; saveChoice = emptyList(); saveCurrent = null; albumSaver.launch(null) }
                DialogAction(stringResource(LocalizedStrings.extra_just_this_photo),Icons.Outlined.Image) { val item = saveCurrent; saveChoice = emptyList(); saveCurrent = null; if(item != null) saveOne(item) }
            }
        },confirmButton = { TextButton(onClick = { saveChoice = emptyList(); saveCurrent = null }) { Text(stringResource(LocalizedStrings.ui_cancellation)) } },shape = RoundedCornerShape(24.dp))
        media?.let { message -> val file = message.base.attachment
            val album=remember(state.events,state.hiddenMessages,state.groups,message.base.albumId,message.base.chatId,message.base.origin) { albumPhotosForSaving(state,message,repo.identity.id) }
            val group=state.groups.firstOrNull { it.id==message.base.chatId }
            fun author(photo:Message)=group?.lines?.firstOrNull { it.id==photo.base.id }?.author ?: photo.base.origin
            if(file?.mime?.startsWith("video/")==true && message.base.chatId!=(groupPage ?: chat)) { LaunchedEffect(message) { media=null } }
            else if(file!=null && !file.mime.startsWith("video/")) MediaViewer(repo,message,close=::closeMedia,
                pages=mediaLibraryPhotos.ifEmpty { album },save=::requestSave,
                author=::author,allowSave={photo -> photo.base.attachment?.mime!="image/gif" || author(photo)!=repo.identity.id},
                forward={ attachmentLibrary=null; beginForward(listOf(it)) },jump={ photo ->
                    attachmentLibrary=null
                    attachmentJump=photo.base.chatId to photo.base.id
                    if(group!=null) groupPage=group.id else { tab="chats"; openChat(photo.base.chatId) }
                },delete={ confirmDelete=listOf(it) },external={ photo -> action {
                    photo.base.attachment?.let { openAttachmentExternally(context,repo,photo.base.origin,it) }
                } })
        }
        }
        BezelOverflowOverlay(
            activeAnchor=portholeBounds,visible=state.contactSubmarineTimer && entryTransition.targetState=="app" &&
                tab=="chats" && chat==null && groupPage==null && callState==null,
            uptime=submarineApp.connectionUptime,resetAt=submarineApp.connectionBezelResetAt,
            range=state.connectionBezelRange,modifier=Modifier.matchParentSize().zIndex(20f),riseSpeed=1.5f,extraShoals=true
        )
        val petOpacity by animateFloatAsState(if(media==null) 1f else 0f,tween(220),label="Pets over media")
        Box(Modifier.matchParentSize().zIndex(21f).graphicsLayer { alpha=petOpacity }
            .layout { measurable,constraints ->
                val child=measurable.measure(constraints)
                layout(child.width,child.height) { if(petOpacity>0f) child.placeRelative(0,0) }
            }) { ConversationPets(visiblePets,petTaps) }
        }
        if(groupPage==null) MessageZoomOverlay()
        }
        }
    }
}

}

@Composable private fun Caption(text:String,color:Color=MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text,color=color,fontSize=10.sp,letterSpacing=2.sp)
}
private val avatarImages=object:android.util.LruCache<Pair<String,Int>,android.graphics.Bitmap>(3*1024*1024) {
    override fun sizeOf(key:Pair<String,Int>,value:android.graphics.Bitmap)=value.allocationByteCount
}
private val avatarDecoder=Dispatchers.Default.limitedParallelism(1)

@Composable private fun rememberAvatarImage(photo:String,maxDimension:Int,load:Boolean=true) = key(photo,maxDimension) {
    val cacheKey=remember(photo,maxDimension) { photo to maxDimension }
    produceState(avatarImages.get(cacheKey)?.asImageBitmap(),load) {
        if(load && value==null && photo.length in 1..65_536) value=withContext(avatarDecoder) {
            (avatarImages.get(cacheKey) ?: runCatching {
                app.submarine.net.smallLinkBitmap(android.util.Base64.decode(photo,android.util.Base64.NO_WRAP),maxDimension)
            }.getOrNull()?.also { avatarImages.put(cacheKey,it) })?.asImageBitmap()
        }
    }.value
}

private data class DiskSignInSnackbarVisuals(
    override val message:String,
    override val actionLabel:String
):SnackbarVisuals {
    override val withDismissAction=true
    override val duration=SnackbarDuration.Long
}

@Composable private fun DiskSignInSnackbar(data:SnackbarData) {
    val colors=MaterialTheme.colorScheme
    val background=colors.surfaceContainerHigh
    Surface(
        modifier=Modifier.padding(horizontal=16.dp,vertical=8.dp).widthIn(max=420.dp),
        shape=RoundedCornerShape(20.dp),
        color=background,
        contentColor=colors.onSurface,
        shadowElevation=6.dp
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            Row(verticalAlignment=Alignment.Top,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(data.visuals.message,Modifier.weight(1f).padding(start=4.dp,top=6.dp),
                    style=MaterialTheme.typography.bodyMedium)
                FilledTonalIconButton(
                    onClick=data::dismiss,
                    colors=IconButtonDefaults.filledTonalIconButtonColors(
                        containerColor=popupControlFill(background,colors.onSurface),
                        contentColor=colors.onSurface
                    )
                ) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close),Modifier.size(18.dp)) }
            }
            Button(onClick=data::performAction,modifier=Modifier.align(Alignment.End)) {
                Text(checkNotNull(data.visuals.actionLabel))
            }
        }
    }
}

@Composable private fun ContactProfileContent(
    peer:Peer,status:RenderedMacroText,presence:String,link:LinkState?,
    inspect:()->Unit,pinCount:Int,bookmarkCount:Int,showMarks:(Boolean)->Unit,
    attachments:()->Unit,close:()->Unit
) {
    val colors=MaterialTheme.colorScheme
    val identityBackground=lerp(colors.surfaceContainerHigh,colors.primary,.12f)
    val scroll=rememberScrollState()
    Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
        Text(stringResource(LocalizedStrings.ui_contact_information),style=MaterialTheme.typography.titleLarge)
        Column(
            Modifier.weight(1f,fill=false).verticalEdgeFade(scroll).verticalScroll(scroll),
            verticalArrangement=Arrangement.spacedBy(12.dp)
        ) {
            Surface(shape=RoundedCornerShape(22.dp),color=identityBackground,contentColor=colors.onSurface) {
                Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                        Avatar(peer.displayName,photo=peer.avatar,size=62.dp,actor=peer.id,
                            directLink=link.confirmedDirect())
                        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                            Text(peer.displayName,Modifier.nickShimmer(peer.id,identityBackground),
                                color=nickColor(peer.id,identityBackground),style=MaterialTheme.typography.headlineSmall)
                            if(presence.isNotEmpty()) Text(presence,style=MaterialTheme.typography.labelMedium,
                                color=colors.onSurfaceVariant)
                        }
                    }
                    if(macroStatusLabel(status).isNotBlank()) {
                        HorizontalDivider(color=colors.outlineVariant)
                        MacroStatusPreview(status)
                    }
                }
            }
            if(link!=null) {
                var expanded by remember(peer.id) { mutableStateOf(false) }
                PopupControlTheme(colors.surfaceContainerHigh) {
                    ConnectionInformation(link,expanded,onToggle={ expanded=!expanded },refresh=inspect)
                }
            }
            if(pinCount>0 || bookmarkCount>0) {
                Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    if(pinCount>0) ContactProfileMarkButton(
                        stringResource(LocalizedStrings.ui_fixtures),pinCount,Icons.Outlined.PushPin
                    ) { showMarks(false) }
                    if(bookmarkCount>0) ContactProfileMarkButton(
                        stringResource(LocalizedStrings.contact_profile_bookmarks),bookmarkCount,Icons.Outlined.StarOutline
                    ) { showMarks(true) }
                }
            }
            Surface(shape=RoundedCornerShape(18.dp),color=colors.surfaceContainer,contentColor=colors.onSurface) {
                Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Outlined.Key,null,Modifier.size(18.dp),tint=colors.primary)
                        Text(stringResource(LocalizedStrings.ui_contact_key),style=MaterialTheme.typography.titleSmall)
                    }
                    androidx.compose.foundation.text.selection.SelectionContainer {
                        Text(peer.id.chunked(8).joinToString(" "),style=MaterialTheme.typography.bodySmall,
                            fontFamily=androidx.compose.ui.text.font.FontFamily.Monospace)
                    }
                    Text(stringResource(LocalizedStrings.ui_check_this_key_with_the_interlocutor_through),
                        style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                }
            }
        }
        HorizontalDivider(color=colors.outlineVariant)
        Button(onClick=attachments,modifier=Modifier.fillMaxWidth().heightIn(min=48.dp)) {
            Icon(Icons.Outlined.FolderOpen,null,Modifier.size(20.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(LocalizedStrings.conversation_attachments))
        }
        OutlinedButton(
            onClick=close,modifier=Modifier.align(Alignment.End),
            colors=ButtonDefaults.outlinedButtonColors(
                containerColor=popupControlFill(colors.surfaceContainerHigh,colors.onSurface),
                contentColor=colors.onSurface
            ),
            border=BorderStroke(1.dp,colors.outline)
        ) { Text(stringResource(LocalizedStrings.ui_close)) }
    }
}

@Composable private fun ContactProfileMarkButton(label:String,count:Int,icon:ImageVector,open:()->Unit) {
    FilledTonalButton(
        onClick=open,modifier=Modifier.fillMaxWidth(),
        contentPadding=PaddingValues(horizontal=14.dp,vertical=8.dp),
        colors=popupButtonColors()
    ) {
        Icon(icon,null,Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(label,Modifier.weight(1f))
        Text(count.toString(),style=MaterialTheme.typography.labelMedium)
        Spacer(Modifier.width(8.dp))
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight,null,Modifier.size(18.dp))
    }
}

@Composable internal fun Avatar(name: String,saved: Boolean = false,photo: String = "",size: androidx.compose.ui.unit.Dp = 50.dp, actor:String?=null,previewEnabled:Boolean=false,alert:ConversationAlert?=null,
    animateActivityChanges:Boolean=true,directLink:Boolean=false,activityTime:Long?=null,callOnline:Boolean=false) {
    var expanded by remember(photo) { mutableStateOf(false) }
    val thumbnailSize=with(androidx.compose.ui.platform.LocalDensity.current) { size.roundToPx() }
    val image=rememberAvatarImage(photo,if(thumbnailSize<=192) 192 else 384,!saved)
    if(expanded && image!=null) androidx.compose.ui.window.Dialog(onDismissRequest={expanded=false}) {
        val fullImage=rememberAvatarImage(photo,512) ?: image
        val scale = remember { androidx.compose.animation.core.Animatable(.88f) }
        LaunchedEffect(Unit) { scale.animateTo(1f,tween(200)) }
        Box(Modifier.graphicsLayer { scaleX=scale.value; scaleY=scale.value }.clip(RoundedCornerShape(24.dp))) {
            Image(androidx.compose.ui.graphics.painter.BitmapPainter(fullImage,filterQuality=androidx.compose.ui.graphics.FilterQuality.High),name,Modifier.fillMaxWidth().aspectRatio(fullImage.width.toFloat()/fullImage.height),contentScale=androidx.compose.ui.layout.ContentScale.Fit)
            IconButton(onClick={expanded=false},modifier=Modifier.align(Alignment.TopEnd).padding(2.dp)) {
                Box(Modifier.size(28.dp).background(Color.Black.copy(alpha=.52f),androidx.compose.foundation.shape.CircleShape),contentAlignment=Alignment.Center) {
                    Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close_the_avatar),Modifier.size(16.dp),tint=Color.White)
                }
            }
        }
    }
    Box(Modifier.size(size).then(if(previewEnabled && image!=null) Modifier.clickable(onClickLabel="Посмотреть аватар") { expanded=true } else Modifier)) {
    Box(Modifier.size(size).clip(LocalAvatarShape.current).then(if(!saved && image!=null) Modifier else Modifier.background(MaterialTheme.colorScheme.secondaryContainer)),contentAlignment = Alignment.Center) {
        if(!saved && image != null) Image(image,if(previewEnabled) "Аватар контакта" else null,Modifier.fillMaxSize(),contentScale = androidx.compose.ui.layout.ContentScale.Crop)
        else if(saved) Icon(Icons.Outlined.BookmarkBorder,null,tint = MaterialTheme.colorScheme.primary) else Text(name.take(1).uppercase(),fontSize = 21.sp,color = MaterialTheme.colorScheme.primary)
    }
        DirectAvatarRing(directLink && !saved)
        val activity=LocalActivityTimes.current
        val hasActivityDot=actor!=null && (activity!=null || directLink || activityTime!=null || callOnline)
        if(hasActivityDot) ActivityDot(activityTime ?: activity?.get(actor) ?: 0L,Modifier.align(Alignment.BottomEnd),animateActivityChanges,directLink,callOnline)
        ConversationAlertIcon(alert,Modifier.align(if(hasActivityDot) Alignment.BottomStart else Alignment.BottomEnd),badge=true)
    }
}
@Composable private fun ContactPaneWallpaper(wallpaper:LoadedWallpaper?,brightness:Float,oceanBase:Boolean,
    backdrop:WallpaperBackdrop?,blurRadius:Float) {
    SceneWallpaper(wallpaper,brightness=brightness,regions=backdrop,blurRadius=blurRadius,oceanBase=oceanBase,
        wallpaperBlur=5.dp,wallpaperTint=MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha=.12f))
}

@Composable private fun HomeFloatingButton(wallpaper:WallpaperBackdrop?,scroll:ScrolledBackdrop?,blur:Float,
    onClick:()->Unit,content:@Composable ()->Unit) {
    val colors=MaterialTheme.colorScheme
    val glass=blur>0f
    val glassTint=androidx.compose.ui.graphics.lerp(colors.surfaceContainerHigh,colors.primary,.22f)
    CompositionLocalProvider(LocalCardBackdrop provides wallpaper.takeIf { glass },
        LocalBlurRadius provides blur,LocalScrolledBackdrop provides scroll) {
        FloatingActionButton(onClick=onClick,modifier=Modifier.size(56.dp).floatingExtraGlassShadow(CircleShape)
            .cardBackdrop(CircleShape),
            shape=CircleShape,
            containerColor=if(glass) frostedTint(glassTint,.38f) else colors.primary,
            contentColor=if(glass) colors.onSurface else colors.onPrimary,
            elevation=if(glass) FloatingActionButtonDefaults.elevation(0.dp,0.dp,0.dp,0.dp) else FloatingActionButtonDefaults.elevation(),
            content=content)
    }
}

@Composable private fun HomeFloatingBadge(count:Int,red:Boolean,content:@Composable ()->Unit) {
    var lastCount by remember { mutableIntStateOf(count) }
    SideEffect { if(count>0) lastCount=count }
    Box(Modifier.padding(top=1.dp,bottom=8.dp)) {
        Box(Modifier.padding(top=5.dp,end=5.dp)) { content() }
        val displayed=count.takeIf { it>0 } ?: lastCount
        if(displayed>0) UnreadBadge(displayed,red,modifier=Modifier.align(Alignment.TopEnd))
    }
}

private class UnreadChatJump {
    var count by mutableIntStateOf(0)
    var next:(()->Unit)?=null
}

private class UnreadChatDestination(val chat:String,val folder:String?)

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun ChatsScreen(repo: Repository,state: VaultState,links: Map<String,LinkState>,serviceAccess: ServiceAccess,networkStatus: app.submarine.net.NetworkStatus,onChat: (String)->Unit,forwarding: List<Message>?,forwardingBusy: Boolean,cancelForward: ()->Unit,add: (String?)->Unit,openGroup:(String)->Unit,dive: ()->Unit,network: ()->Unit,listContentBackdrop:ScrolledBackdrop?,contactHistories:androidx.compose.runtime.State<Map<String,ContactHistorySummary>?>,navigationInset:androidx.compose.ui.unit.Dp,unreadJump:UnreadChatJump,
    notificationFolderTarget:String?,consumeFolderTarget:()->Unit,openPublicApplications:(String)->Unit,openSidebarGroup:String?,audioHeaderActive:Boolean,onPortholeBounds:(Rect?)->Unit,scrollState:LazyListState?=null) {
    val orderScope=rememberCoroutineScope()
    var ordering by remember { mutableStateOf(false) }
    var ordered by remember { mutableStateOf(emptyList<String>()) }
    val groups=remember(state.groups) { state.groups.filterNot { it.closed }.associateBy { "group-"+it.id } }
    val contacts=remember(state.peers) { state.peers.associateBy { it.id } }
    var searchingContacts by rememberSaveable { mutableStateOf(false) }
    if (searchingContacts && forwarding == null) {
        ContactSearchDialog(state.peers, close = { searchingContacts = false }) { contact ->
            searchingContacts = false
            onChat(contact.id)
        }
    }

    val lastCalls=remember(state.callHistory) { state.callHistory.groupBy { it.peer }.mapValues { (_,calls) -> calls.maxBy { it.timestamp } } }
    val available=remember(groups,contacts,forwarding) {
        val groupKeys=when {
            forwarding==null -> groups.keys
            forwarding.any { contactCard(it.text)!=null } -> emptySet()
            else -> groups.filterValues { !it.invited }.keys
        }
        groupKeys.toList()+contacts.keys
    }
    val bannerContextForFolders=LocalContext.current
    var selectedFolder by rememberSaveable { mutableStateOf<String?>(null) }
    var folderEditor by rememberSaveable { mutableStateOf<String?>(null) }
    val showFolders=state.showContactFolders && forwarding==null
    LaunchedEffect(notificationFolderTarget,showFolders) {
        val target=notificationFolderTarget ?: return@LaunchedEffect
        if(showFolders) selectedFolder=state.contactFolders.firstOrNull { target in it.members }?.id
        consumeFolderTarget()
    }
    val currentFolder=state.contactFolders.firstOrNull { it.id==selectedFolder }
    val assigned=remember(state.contactFolders) { state.contactFolders.flatMap { it.members }.toSet() }
    val visibleChats=when {
        !showFolders -> available
        currentFolder!=null -> available.filter { it in currentFolder.members }
        else -> available.filterNot { it in assigned }
    }
    fun folderChange(block:suspend ()->Unit) { orderScope.launch {
        try { block() } catch(e:CancellationException) { throw e } catch(e:Exception) {
            android.widget.Toast.makeText(bannerContextForFolders,e.localizedMessage
                ?: bannerContextForFolders.getString(LocalizedStrings.ui_contact_category_change_failed),android.widget.Toast.LENGTH_SHORT).show()
        }
    } }
    val baseOrder=if(showFolders && currentFolder!=null) currentFolder.order+state.chatOrder else state.chatOrder
    val keys=remember(visibleChats,baseOrder,ordered,ordering) { orderedChatKeys(visibleChats,if(ordering) ordered else baseOrder) }
    val histories=contactHistories.value
    val groupRequests=remember(groups) { groups.mapValues { (_,group) -> group.pendingContactApplicants() } }
    val publicApplications by (bannerContextForFolders.applicationContext as SubmarineApp)
        .publicGroupJoin.pending.collectAsStateWithLifecycle()
    val openGroupUnread=openSidebarGroup?.let { groups["group-"+it] }?.let { state.unreadGroupLines(it).size } ?: 0
    val settledOpenGroupUnread=rememberOpenGroupSidebarUnread(openSidebarGroup,openGroupUnread)
    val unreadCounts=remember(available,histories,groups,state.groupUnread,groupRequests,publicApplications,openSidebarGroup,settledOpenGroupUnread) {
        available.associateWith { key ->
            groups[key]?.let {
                val messageUnread=if(it.id==openSidebarGroup) settledOpenGroupUnread else state.unreadGroupLines(it).size
                messageUnread + groupRequests.getValue(key).size +
                    publicApplications[it.id].orEmpty().size + it.pendingInviteProposalCount(repo.identity.id)
            } ?: (histories?.get(key)?.unread ?: 0)
        }
    }
    val folderUnread=remember(state.contactFolders,unreadCounts,assigned) {
        state.contactFolders.associate { folder ->
            folder.id to folder.members.sumOf { unreadCounts[it] ?: 0 }
        }+(null to unreadCounts.entries.sumOf { (key,count) -> if(key in assigned) 0 else count })
    }
    var pendingUnread by remember { mutableStateOf<UnreadChatDestination?>(null) }
    var lastUnreadJump by rememberSaveable { mutableStateOf<String?>(null) }
    val unreadOrder=remember(available,state.chatOrder,state.contactFolders,showFolders) {
        unreadChatNavigationOrder(available,state.chatOrder,if(showFolders) state.contactFolders else emptyList())
    }
    val folderPage=currentFolder?.id.takeIf { showFolders }
    val chatsScroll=scrollState ?: rememberLazyListState()
    val categoryOpacity=remember { Animatable(1f) }
    val cardReveal=remember { Animatable(1f) }
    var swipeProgress by remember { mutableFloatStateOf(0f) }
    var categorySwipeHighlight by remember { mutableLongStateOf(0L) }
    var categoryTransition by remember { mutableStateOf<Job?>(null) }
    fun applyFolder(folder:String?,keepHeaderOffset:Boolean=false) {
        val index=chatsScroll.firstVisibleItemIndex
        if(keepHeaderOffset && index>=2) chatsScroll.requestScrollToItem(2)
        else if(!keepHeaderOffset && (index!=0 || chatsScroll.firstVisibleItemScrollOffset!=0)) chatsScroll.requestScrollToItem(0)
        selectedFolder=folder
    }
    fun selectFolder(folder:String?) {
        if(folder==selectedFolder && categoryTransition==null) return
        categorySwipeHighlight=0L
        categoryTransition?.cancel()
        swipeProgress=0f
        categoryTransition=orderScope.launch {
            if(folder!=selectedFolder) {
                categoryOpacity.animateTo(0f,tween(85))
                cardReveal.snapTo(0f)
                applyFolder(folder)
                withFrameNanos { }
            }
            coroutineScope {
                launch { categoryOpacity.animateTo(1f,tween(135)) }
                cardReveal.animateTo(1f,tween(245,easing=androidx.compose.animation.core.LinearEasing))
            }
            categoryTransition=null
        }
    }
    val foldersForSwipe=remember(state.contactFolders) { listOf(null)+state.contactFolders.map { it.id } }
    val folderIndex=foldersForSwipe.indexOf(selectedFolder).coerceAtLeast(0)
    val rtl=androidx.compose.ui.platform.LocalLayoutDirection.current==androidx.compose.ui.unit.LayoutDirection.Rtl
    val nextDirection=if(rtl) 1 else -1
    val limitSwipe by rememberUpdatedState<(Float)->Float>({ distance ->
        if(categoryTransition!=null) 0f else {
            val delta=if(distance*nextDirection>0) 1 else -1
            if(folderIndex+delta in foldersForSwipe.indices) distance.coerceIn(-1f,1f) else 0f
        }
    })
    val finishSwipe by rememberUpdatedState<(Boolean)->Unit>({ accept ->
        val from=swipeProgress
        if(from!=0f && categoryTransition==null) {
            val direction=if(from>0f) 1 else -1
            val index=folderIndex+direction*nextDirection
            val commit=accept && kotlin.math.abs(from)>=.28f && index in foldersForSwipe.indices
            categoryTransition=orderScope.launch {
                androidx.compose.animation.core.animate(from,if(commit) direction.toFloat() else 0f,
                    animationSpec=tween(165)) { value,_ -> swipeProgress=value }
                if(commit) {
                    pendingUnread=null
                    applyFolder(foldersForSwipe[index],keepHeaderOffset=true)
                    categorySwipeHighlight=android.os.SystemClock.elapsedRealtimeNanos()
                }
                swipeProgress=0f
                categoryTransition=null
            }
        }
    })
    val categorySwipe=if(showFolders && !ordering && foldersForSwipe.size>1) Modifier.pointerInput(Unit) {
        var distance=0f
        detectHorizontalDragGestures(onDragStart={ distance=0f },onDragEnd={ finishSwipe(true) },
            onDragCancel={ finishSwipe(false) }) { _,delta ->
            distance+=delta/size.width.coerceAtLeast(1)
            swipeProgress=limitSwipe(distance)
        }
    } else Modifier
    val previewIndex by remember(showFolders,foldersForSwipe,folderIndex,nextDirection) { derivedStateOf {
        when {
            swipeProgress>0f -> folderIndex+nextDirection
            swipeProgress<0f -> folderIndex-nextDirection
            else -> -1
        }.takeIf { showFolders && it in foldersForSwipe.indices }
    } }
    var measuredPorthole by remember { mutableStateOf<Rect?>(null) }
    var listBounds by remember { mutableStateOf<Rect?>(null) }
    val fadeDepth=with(LocalDensity.current) { 48.dp.toPx() }
    val bubbleOrigin=measuredPorthole?.takeIf { anchor ->
        listBounds?.let { viewport ->
            val fade=if(chatsScroll.canScrollBackward) minOf(fadeDepth,viewport.height/4f) else 0f
            anchor.top>=viewport.top+fade && anchor.bottom<=viewport.bottom
        }==true
    }
    val latestPortholeCallback by rememberUpdatedState(onPortholeBounds)
    LaunchedEffect(bubbleOrigin) { latestPortholeCallback(bubbleOrigin) }
    DisposableEffect(Unit) { onDispose { latestPortholeCallback(null) } }
    val visibleKeys by remember(chatsScroll) { derivedStateOf {
        val layout=chatsScroll.layoutInfo
        layout.visibleItemsInfo.filter { item ->
            item.offset+item.size>layout.viewportStartOffset && item.offset<layout.viewportEndOffset
        }.mapTo(hashSetOf()) { it.key }
    } }
    val waterEnabled=state.unreadCardWater && state.showContactRowBackground && forwarding==null
    val waitingForWater=if(waterEnabled) {
        val pending by (bannerContextForFolders.applicationContext as SubmarineApp).pendingIncoming.items.collectAsStateWithLifecycle()
        remember(pending,groups) { pending.filter { !it.failed && !it.confirmed }.mapTo(hashSetOf()) {
            if(groups.containsKey("group-${it.chat}")) "group-${it.chat}" else it.chat
        } }
    } else emptySet()
    val water=rememberUnreadWaterMotion(waterEnabled && visibleKeys.any { it in waitingForWater || (unreadCounts[it] ?: 0)>0 })
    val unreadKeys=remember(unreadOrder,unreadCounts) {
        unreadOrder.filter { key -> (unreadCounts[key] ?: 0)>0 }
    }
    val offscreenUnread by remember(chatsScroll,unreadKeys) { derivedStateOf {
        val visible=visibleKeys
        unreadKeys.filterTo(hashSetOf()) { it !in visible }
    } }
    val jumpToUnread by rememberUpdatedState<()->Unit>({
        nextUnreadChat(unreadOrder,offscreenUnread,lastUnreadJump)?.let { next ->
            val folder=if(showFolders) state.contactFolders.firstOrNull { next in it.members }?.id else null
            val active=pendingUnread
            if(active==null || active.chat!=next || active.folder!=folder) {
                lastUnreadJump=next
                pendingUnread=UnreadChatDestination(next,folder)
                if(showFolders) selectFolder(folder)
            }
        }
    })
    SideEffect {
        unreadJump.count=if(!ordering && forwarding==null) offscreenUnread.sumOf { unreadCounts[it] ?: 0 } else 0
    }
    DisposableEffect(unreadJump) {
        val next={jumpToUnread()}
        unreadJump.next=next
        onDispose {
            if(unreadJump.next===next) { unreadJump.count=0; unreadJump.next=null }
        }
    }
    val saveVisible=state.showSavedChat && (!showFolders || currentFolder==null)
    val showContactBackground=state.showContactRowBackground
    val compactContactRow=state.compactChatList || !state.showContactRowBackground
    LaunchedEffect(pendingUnread,chatsScroll,keys,saveVisible,folderPage) {
        val target=pendingUnread?.takeIf { it.folder==folderPage } ?: return@LaunchedEffect
        try {
            val index=keys.indexOf(target.chat)
            if(index<0 || target.chat in visibleKeys) return@LaunchedEffect
            val prefix=3+(if(saveVisible) 1 else 0)+(if(currentFolder==null) 1 else 0)
            val position=prefix+index
            val laidOut=withTimeoutOrNull(1_000) {
                snapshotFlow { chatsScroll.layoutInfo.totalItemsCount }.first { it>position }
            }
            if(laidOut!=null && target.chat !in visibleKeys) chatsScroll.animateNearbyHistoryJump(position)
        } finally {
            if(pendingUnread===target) pendingUnread=null
        }
    }
    fun order() {
        if(ordering) {
            val ids=keys
            val folder=if(showFolders) currentFolder?.id else null
            folderChange {
                if(folder!=null) repo.orderContactFolder(folder,ids)
                else {
                    val full=orderedChatKeys(available,state.chatOrder)
                    val selectedKeys=ids.toSet()
                    val replacement=ids.iterator()
                    repo.orderChats(full.map { if(it in selectedKeys) replacement.next() else it })
                }
                ordering=false
            }
        } else { ordered=keys; ordering=true }
    }
    val currentKeys by rememberUpdatedState(keys)
    val bannerContext = LocalContext.current
    val submarineApp=bannerContext.applicationContext as SubmarineApp
    val uptime=submarineApp.connectionUptime
    val bannerPreferences = remember { bannerContext.getSharedPreferences("ui_preferences",android.content.Context.MODE_PRIVATE) }
    var showWelcome by remember { mutableStateOf(!bannerPreferences.getBoolean("welcome_dismissed",false)) }
    var scene by remember { mutableStateOf(false) }
    if(scene) {
        val sceneScroll=rememberScrollState()
        var consecutiveTaps by remember { mutableIntStateOf(0) }
        var lastTapAt by remember { mutableLongStateOf(-1L) }
        var dialogPortholeBounds by remember { mutableStateOf<Rect?>(null) }
        val shape=RoundedCornerShape(28.dp)
        val useGlass=LocalBlurRadius.current>0f && (LocalCardBackdrop.current!=null || listContentBackdrop!=null)
        val overflow=Modifier.bezelOverflow(dialogPortholeBounds.takeIf { state.contactSubmarineTimer },
            uptime,submarineApp.connectionBezelResetAt,state.connectionBezelRange)
        FrostedAlertDialog(onDismissRequest = { scene = false },title = {
            var requested by remember { mutableStateOf<Long?>(null) }
            LaunchedEffect(requested) {
                val previous=requested ?: return@LaunchedEffect
                val result=kotlinx.coroutines.withTimeoutOrNull(15000L) {
                    val current=BackgroundConnection.reachability
                    val snapshot=app.submarine.net.ServiceReachability(submarineApp).snapshot(previous)
                    val old=current.value
                    if(snapshot!=null && old.generation==previous && old.network==snapshot.network &&
                        current.compareAndSet(old,snapshot)) snapshot else null
                }
                android.widget.Toast.makeText(submarineApp,if(result==null) "Не удалось обновить статус сети" else "Статус сети обновлён",android.widget.Toast.LENGTH_SHORT).show()
                requested=null
            }
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(stringResource(LocalizedStrings.ui_status_of_the_network),Modifier.weight(1f))
                FilledTonalIconButton(enabled=requested==null,onClick={
                    requested=BackgroundConnection.reachability.value.generation
                }) {
                    if(requested!=null) CircularProgressIndicator(Modifier.size(20.dp),strokeWidth=2.dp)
                    else Icon(Icons.Outlined.Refresh,"Обновить статус сети")
                }
            }
        },
        shape=shape,modifier=overflow.then(
            if(useGlass) Modifier.cardBackdrop(shape,listContentBackdrop,minimumBlur=10.dp) else Modifier),
        minimumContainerOpacity=if(useGlass) .80f else .96f,useWindowFrost=false,
        text = { Column(Modifier.fillMaxWidth().verticalEdgeFade(sceneScroll).verticalScroll(sceneScroll),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(24.dp)) {
            val resetOnTap=if(state.contactSubmarineTimer) Modifier.clickable(
                interactionSource=null,indication=null
            ) {
                val now=android.os.SystemClock.elapsedRealtime()
                if(uptime.elapsed(now)==null) return@clickable
                consecutiveTaps=if(lastTapAt>=0 && now-lastTapAt<=450L) consecutiveTaps+1 else 1
                lastTapAt=now
                if(consecutiveTaps==5) {
                    submarineApp.connectionBezelResetAt=now
                    consecutiveTaps=0
                }
            } else Modifier
            ConnectionSubmarine(serviceAccess,Modifier.size(220.dp).onGloballyPositioned {
                dialogPortholeBounds=Rect(it.positionInRoot(),Size(it.size.width.toFloat(),it.size.height.toFloat()))
            }.then(resetOnTap),rounded=state.roundedSubmarine,
                portholeStyle=state.videoPorthole.takeUnless { state.contactSubmarineTimer },shine=state.contactSubmarineShine,
                relief=state.contactSubmarineRelief,
                bezelUptime=uptime.takeIf { state.contactSubmarineTimer },bezelRange=state.connectionBezelRange,
                bezelResetAt=submarineApp.connectionBezelResetAt)
            ConnectionDuration(uptime)
            NetworkStatusRow(stringResource(LocalizedStrings.ui_access_to_the_global_network),networkStatus.google)
            NetworkStatusRow(stringResource(LocalizedStrings.ui_access_to_the_yandex_disk_api),networkStatus.disk)
            MobileDataRecovery(networkStatus)
        } },confirmButton = {
            FilledTonalButton(onClick={scene=false},shape=RoundedCornerShape(16.dp),modifier=Modifier.heightIn(min=48.dp),
                colors=ButtonDefaults.filledTonalButtonColors(containerColor=MaterialTheme.colorScheme.surfaceVariant,
                    contentColor=MaterialTheme.colorScheme.onSurfaceVariant)) {
                Text(stringResource(LocalizedStrings.ui_close))
            }
        })
    }
    folderEditor?.let { id ->
        val index=state.contactFolders.indexOfFirst { it.id==id }
        ContactFolderEditor(state.contactFolders.firstOrNull { it.id==id },state.peers,groups.mapValues { it.value.title },close={folderEditor=null},
            backdrop=listContentBackdrop,
            moveEarlier=if(index>0) { { folderChange { repo.moveContactFolder(id,-1) } } } else null,
            moveLater=if(index in 0 until state.contactFolders.lastIndex) { { folderChange { repo.moveContactFolder(id,1) } } } else null,
            save={ folder -> folderChange { repo.saveContactFolder(folder); selectedFolder=folder.id; folderEditor=null } },
            delete={ folder -> folderChange { repo.deleteContactFolder(folder); selectedFolder=null; folderEditor=null } })
    }
    val density=androidx.compose.ui.platform.LocalDensity.current
    var draggedChat by remember { mutableStateOf<String?>(null) }
    var draggedTop by remember { mutableFloatStateOf(0f) }
    var grabbedAt by remember { mutableFloatStateOf(0f) }
    var draggedHeight by remember { mutableIntStateOf(0) }
    fun reorderDraggedChat() {
        val key=draggedChat ?: return
        val draft=currentKeys
        val from=draft.indexOf(key)
        if(from<0) return
        val center=draggedTop+draggedHeight/2f
        val target=chatsScroll.layoutInfo.visibleItemsInfo.firstOrNull {
            it.key!=key && it.key in draft && center>=it.offset && center<it.offset+it.size
        } ?: return
        val to=draft.indexOf(target.key as? String ?: return)
        val midpoint=target.offset+target.size/2f
        if(to>from && center>=midpoint || to<from && center<=midpoint)
            ordered=draft.toMutableList().apply { add(to,removeAt(from)) }
    }
    LaunchedEffect(draggedChat) {
        if(draggedChat==null) return@LaunchedEffect
        val edge=with(density) { 56.dp.toPx() }
        val maxStep=with(density) { 9.dp.toPx() }
        while(true) {
            withFrameNanos { }
            val layout=chatsScroll.layoutInfo
            val finger=draggedTop+grabbedAt
            val direction=when {
                finger<layout.viewportStartOffset+edge -> (finger-layout.viewportStartOffset-edge)/edge
                finger>layout.viewportEndOffset-edge -> (finger-layout.viewportEndOffset+edge)/edge
                else -> 0f
            }
            if(direction!=0f) {
                chatsScroll.scrollBy(direction.coerceIn(-1f,1f)*maxStep)
                reorderDraggedChat()
            }
        }
    }
    val listInk=if(state.effectiveListWallpaper.isOceanWallpaper && resolvedDark(state)) Color(0xffedf5f5) else LocalContentColor.current
    val forwardingReveal=remember { androidx.compose.animation.core.MutableTransitionState(false) }
    var forwardingPreview by remember { mutableStateOf(emptyList<Message>()) }
    SideEffect {
        if(forwarding!=null) forwardingPreview=forwarding
        forwardingReveal.targetState=forwarding!=null
    }
    val forwardingGlass=listContentBackdrop.takeIf { forwardingReveal.targetState || forwardingReveal.currentState }
    val overscroll=rememberBackdropOverscroll(listContentBackdrop)
    fun LazyListScope.categoryItems(displayFolder:ContactFolder?,pageKeys:List<String>,pageSaved:Boolean,isPreview:Boolean) {
        val placement=if(isPreview) null else androidx.compose.animation.core.spring<IntOffset>()
        val fadeCategory=if(isPreview) Modifier else Modifier.graphicsLayer {
            translationX=chatsScroll.layoutInfo.viewportSize.width*swipeProgress
            alpha=categoryOpacity.value
        }
        val headingMotion=fadeCategory.graphicsLayer {
            val reveal=kotlin.math.abs(swipeProgress)
            alpha=if(isPreview) reveal else 1f-reveal
        }
        fun rowMotion(index:Int)=if(isPreview) Modifier else Modifier.graphicsLayer {
            translationX=chatsScroll.layoutInfo.viewportSize.width*swipeProgress
            val start=index.coerceAtMost(7)*.07f
            val reveal=((cardReveal.value-start)/.51f).coerceIn(0f,1f)
            translationY=(1f-reveal)*5.dp.toPx()
            alpha=minOf(categoryOpacity.value,reveal)
        }
        if(displayFolder!=null && showFolders && !ordering && pageKeys.isEmpty()) item("add-to-empty-category") {
            val shape=androidx.compose.foundation.shape.CircleShape
            val blurred=LocalBlurRadius.current>0f
            val base=MaterialTheme.colorScheme.secondaryContainer
            Surface(onClick={if(!isPreview) folderEditor=displayFolder.id},shape=shape,
                // This item is part of the captured list and can sample only the wallpaper.
                modifier=fadeCategory
                    .padding(horizontal=24.dp).clip(shape).cardBackdrop(shape,scroll=null),
                color=if(blurred) frostedTint(base) else base,
                contentColor=MaterialTheme.colorScheme.onSecondaryContainer) {
                Box(Modifier.heightIn(min=48.dp).padding(horizontal=24.dp,vertical=10.dp),contentAlignment=Alignment.Center) {
                    Text(stringResource(LocalizedStrings.ui_add_contacts_to_the_folder),style=MaterialTheme.typography.labelLarge)
                }
            }
        }
        if(forwarding == null) item("contact-list-title") {
            CompositionLocalProvider(LocalContentColor provides listInk) {
            Row(headingMotion.fillMaxWidth().padding(start=24.dp,end=16.dp,top=18.dp),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.SpaceBetween) {
                Text(displayFolder?.name ?: stringResource(LocalizedStrings.chat_list_default_title),Modifier.weight(1f),
                    style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                Row {
                    IconButton(onClick = { if (!isPreview) searchingContacts = true }, enabled = !ordering && contacts.isNotEmpty()) {
                        Icon(Icons.Outlined.Search, stringResource(LocalizedStrings.search_contacts))
                    }
                    if(ordering || pageKeys.size>1) IconButton(onClick={ if(!isPreview) order() }) {
                        androidx.compose.animation.Crossfade(ordering,label="order") { edit ->
                            Icon(if(edit) Icons.Outlined.Check else Icons.Outlined.Edit,if(edit) "Сохранить порядок" else "Изменить порядок")
                        }
                    }
                    IconButton(onClick={ if(!isPreview) add(if(showFolders) displayFolder?.id else null) },enabled=!ordering) {
                        Icon(Icons.Outlined.Add,if(showFolders && displayFolder!=null)
                            stringResource(LocalizedStrings.ui_add_contact_to_category) else "Добавить")
                    }
                }
            }
            }
        }
        if(pageSaved) item("contact-list-saved") { Box(
            Modifier.animateItem(fadeInSpec=null,placementSpec=placement,fadeOutSpec=null).then(fadeCategory)
        ) {
            val last=contactHistories.value?.get(repo.identity.id)?.last
            val preview=last?.let { if(it.deleted) "Сообщение удалено" else chatPreview(it.text,it.base.attachment) }
                ?: stringResource(LocalizedStrings.chat_list_saved_preview)
            ChatRow(stringResource(LocalizedStrings.chat_list_saved_messages),preview,true,false,
                opacity=state.chatCardOpacity,compact=compactContactRow,showBackground=showContactBackground) {
                if(!isPreview && !ordering) onChat(repo.identity.id)
            }
        } }
        if(forwarding==null && displayFolder==null) item(key="empty-contact-list") {
            EmptyHistoryNotice(pageKeys.isEmpty(),stringResource(LocalizedStrings.chat_list_empty_contacts),
                fadeCategory.padding(vertical=12.dp))
        }
        itemsIndexed(pageKeys,key={_,key -> key}) { rowIndex,key ->
            val group=groups[key]
            val peer=contacts[key]
            val dragging=draggedChat==key
            Row(Modifier.fillMaxWidth().animateItem(fadeInSpec=null,
                placementSpec=placement.takeUnless { dragging },fadeOutSpec=null).then(rowMotion(rowIndex))
                .zIndex(if(dragging) 1f else 0f).graphicsLayer {
                    if(dragging) chatsScroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key==key }?.let {
                        translationY=draggedTop-it.offset
                    }
                },verticalAlignment=Alignment.CenterVertically) { Box(Modifier.weight(1f)) {
                if(group!=null) {
                    val requests=groupRequests.getValue(key)
                    val linkRequests=publicApplications[group.id].orEmpty().size + group.pendingInviteProposalCount(repo.identity.id)
                    val last=group.lines.lastOrNull { it.id !in group.hiddenLines }
                    val preview=when {
                        group.invited -> "Приглашение в группу · "+group.title
                        linkRequests>0 -> "Заявки по ссылке · $linkRequests"
                        requests.size==1 -> stringResource(LocalizedStrings.group_contact_request_from,group.contactApplicantName(requests.single()))
                        requests.isNotEmpty() -> stringResource(LocalizedStrings.group_contact_requests_count,requests.size)
                        else -> last?.let { chatPreview(it.text,it.attachment,incoming=it.author!=repo.identity.id) } ?: "Групповой чат"
                    }
                    ChatRow(group.title,preview,false,false,photo=rememberGroupAvatar(repo,group),unread=unreadCounts[key] ?: 0,
                        opacity=state.chatCardOpacity,eventPreview=group.invited || linkRequests>0 || requests.isNotEmpty() ||
                            last?.text?.let(::groupInvitationPreview)!=null,compact=compactContactRow,redBadge=state.redUnreadBadges,
                        alert=state.conversationAlerts[group.id],showBackground=showContactBackground,
                        water=water.takeIf { waterEnabled },waterPending=key in waitingForWater) {
                        if(!isPreview && !ordering && !forwardingBusy) {
                            when {
                                forwarding!=null -> onChat(group.id)
                                linkRequests>0 -> openPublicApplications(group.id)
                                else -> openGroup(group.id)
                            }
                        }
                    }
                } else if(peer!=null) {
                    val history=contactHistories.value?.get(peer.id)
                    val unread=history?.unread ?: 0
                    val last=history?.last
                    val lastCall=lastCalls[peer.id]
            val peerStatus=macroStatusLabel(state.peerMacroStatus(peer,macroClock(state.macroProfiles[peer.id]?.text?.isNotEmpty()==true)))
            val directLink=links[peer.id].confirmedDirect()
            ChatRow(peer.displayName + remember(peerStatus) { statusEmoji(peerStatus) },if(lastCall != null && lastCall.timestamp > (last?.timelineTime ?: 0)) callDescription(lastCall) else last?.let { if(it.deleted) "Сообщение удалено" else chatPreview(it.text,it.base.attachment,incoming=it.base.origin!=repo.identity.id) } ?: peerStatus.ifBlank { stringResource(LocalizedStrings.chat_list_empty_preview) },false,directLink,unread,peer.avatar,peer.id,
                opacity=state.chatCardOpacity,eventPreview=(lastCall!=null && lastCall.timestamp>(last?.timelineTime ?: 0)) || last?.text?.let(::groupInvitationPreview)!=null,
                compact=compactContactRow,redBadge=state.redUnreadBadges,
                alert=state.conversationAlerts[peer.id],showBackground=showContactBackground,
                water=water.takeIf { waterEnabled },waterPending=key in waitingForWater) {
                if(!isPreview && !ordering) onChat(peer.id)
            }
                }
            }; AnimatedVisibility(ordering) { Icon(Icons.Outlined.Menu,stringResource(LocalizedStrings.ui_drag)+(group?.title ?: peer?.displayName.orEmpty()),Modifier.size(48.dp).pointerInput(key) {
                detectDragGestures(onDragStart={ touch ->
                    chatsScroll.layoutInfo.visibleItemsInfo.firstOrNull { it.key==key }?.let {
                        draggedTop=it.offset.toFloat()
                        draggedHeight=it.size
                        grabbedAt=(it.size-size.height)/2f+touch.y
                        draggedChat=key
                    }
                },onDragEnd={draggedChat=null},onDragCancel={draggedChat=null}) { change,delta ->
                    change.consume()
                    if(draggedChat==key) {
                        draggedTop+=delta.y
                        reorderDraggedChat()
                    }
                }
            }.padding(10.dp),tint=listInk) } }
        }
        if(showWelcome && forwarding == null && displayFolder==null) item("contact-list-welcome") { Surface(color = frostedTint(MaterialTheme.colorScheme.surfaceContainer),shape = RoundedCornerShape(22.dp),modifier = fadeCategory.padding(24.dp).fillMaxWidth().cardBackdrop()) {
            Column(Modifier.padding(22.dp),verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Caption(stringResource(LocalizedStrings.ui_your_circle_of_communication)); Text(stringResource(LocalizedStrings.ui_closer_together),style = MaterialTheme.typography.titleLarge) }
                    IconButton(onClick = { showWelcome = false; bannerPreferences.edit().putBoolean("welcome_dismissed",true).apply() }) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_hide_the_dating_tip)) }
                }
                Text(stringResource(LocalizedStrings.ui_exchange_invitations_via_qr_or_through_links),style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { add(if(showFolders) displayFolder?.id else null) },contentPadding = PaddingValues(0.dp)) { Text(stringResource(LocalizedStrings.ui_add_a_friend)); Icon(Icons.Outlined.NorthEast,null,Modifier.padding(start = 8.dp).size(16.dp)) }
            }
        } }
    }
    Column(Modifier.fillMaxSize()) {
        if(forwarding!=null || forwardingReveal.currentState || !forwardingReveal.isIdle) {
            val selection=forwarding ?: forwardingPreview
            AnimatedVisibility(visibleState=forwardingReveal,modifier=Modifier.zIndex(1f),
                enter=fadeIn()+androidx.compose.animation.expandVertically(expandFrom=Alignment.Top),
                exit=fadeOut()+androidx.compose.animation.shrinkVertically(shrinkTowards=Alignment.Top)) {
            val shape=RoundedCornerShape(24.dp)
            Surface(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=5.dp).clip(shape).cardBackdrop(shape,forwardingGlass),
                color=frostedTint(MaterialTheme.colorScheme.floatingSurface),shape=shape) {
                Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.AutoMirrored.Outlined.Forward,null)
                        Text(stringResource(LocalizedStrings.ui_select_the_recipient),Modifier.weight(1f).padding(horizontal = 12.dp),style = MaterialTheme.typography.titleLarge)
                        IconButton(enabled = !forwardingBusy,onClick = cancelForward) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_cancel_transfer)) }
                    }
                    Text(selection.singleOrNull()?.let { chatPreview(it.text,it.base.attachment).ifBlank { "Сообщение" } } ?: "Выбрано сообщений: ${selection.size}",maxLines = 2,overflow = TextOverflow.Ellipsis)
                    Text(stringResource(LocalizedStrings.ui_click_on_the_chat_to_forward_the),style = MaterialTheme.typography.bodySmall)
                    if(forwardingBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
        }
    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
    Box(Modifier.matchParentSize().underlapScrollPanels(forwardingGlass,bottom=false)
        .captureScrolledBackdrop(listContentBackdrop)) {
    LazyColumn(Modifier.fillMaxSize().then(categorySwipe)
        .onGloballyPositioned { listBounds=Rect(it.positionInRoot(),Size(it.size.width.toFloat(),it.size.height.toFloat())) }
        .scrollDecoration(chatsScroll,transparentEdges=state.effectiveListWallpaper.isNotEmpty(),bottomFade=10.dp,bottomStrength=.28f,
            topFade=48.dp,topFadePlateau=.06f,topFadeRamp=48.dp)
        .placeBackdropOverscroll(overscroll),
        state=chatsScroll,overscrollEffect=overscroll,contentPadding=PaddingValues(top=forwardingGlass.overlap,bottom=104.dp+navigationInset)) {
        if(forwarding == null) item("contact-list-header") { Box {
        HeaderAudioSpectrum(audioHeaderActive && state.showHeaderEqualizer,state.headerEqualizerColor,
            state.headerEqualizerIntensity,state.headerEqualizerBlur,state.headerEqualizerEffect,Modifier.matchParentSize())
        HolidaySnow(state.holiday,Modifier.matchParentSize())
        Row(Modifier.fillMaxWidth().padding(24.dp),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.SpaceBetween) {
            CompositionLocalProvider(LocalContentColor provides listInk) {
                Column(Modifier.weight(1f).padding(end=8.dp)) {
                    Caption(stringResource(LocalizedStrings.ui_on_his_own_free),if(state.effectiveListWallpaper.isOceanWallpaper) listInk.copy(alpha=.78f) else MaterialTheme.colorScheme.onSurfaceVariant)
                    ConnectionWordmark(serviceAccess,state.wordmarkMode,state.wordmarkSeconds)
                    HeaderTrackDetails(audioHeaderActive && state.showHeaderTrackDetails,state.showHeaderTrackBitrate)
                }
            }
            Box(Modifier.size(96.dp,72.dp),contentAlignment=Alignment.Center) {
                DisposableEffect(Unit) { onDispose { measuredPorthole=null } }
                IconButton(onClick={scene=true},modifier=Modifier.matchParentSize()) {
                    ConnectionSubmarine(serviceAccess,Modifier.size(72.dp).onGloballyPositioned {
                        measuredPorthole=Rect(it.positionInRoot(),Size(it.size.width.toFloat(),it.size.height.toFloat()))
                    },compact=true,rounded=state.roundedSubmarine,
                        portholeStyle=state.videoPorthole.takeIf { state.contactSubmarineRim && state.contactSubmarinePorthole },
                        thinRim=state.contactSubmarineRim && !state.contactSubmarinePorthole,shine=state.contactSubmarineShine,
                        relief=state.contactSubmarineRelief,
                        bezelUptime=uptime.takeIf { state.contactSubmarineTimer },bezelRange=state.connectionBezelRange,
                        animateCompact=state.animateCompactSubmarine,bezelResetAt=submarineApp.connectionBezelResetAt)
                }
                SantaSubmarineHat(state.holiday,Modifier.align(Alignment.TopEnd).offset(x=(-5).dp,y=(-20).dp).size(48.dp,43.dp))
            }
        }
        } }
        item("contact-folders") {
            androidx.compose.animation.AnimatedVisibility(showFolders) {
                ContactFolderBar(state.contactFolders,currentFolder?.id,folderUnread,state.redUnreadBadges,
                    showChatsLabel=state.showChatsCategoryLabel,showCustomLabels=state.showCustomCategoryLabels,
                    swipeHighlight=categorySwipeHighlight,select={ folder ->
                    if(folder!=currentFolder?.id) {
                        pendingUnread=null
                        ordering=false
                        draggedChat=null
                        selectFolder(folder)
                    }
                },create={folderEditor="new"},edit={folderEditor=it.id})
            }
        }
        categoryItems(currentFolder,keys,saveVisible,isPreview=false)
    }
    previewIndex?.let { index ->
        val id=foldersForSwipe[index]
        val folder=state.contactFolders.firstOrNull { it.id==id }
        val previewKeys=remember(folder,available,assigned,state.chatOrder) {
            val members=if(folder==null) available.filterNot { it in assigned } else available.filter { it in folder.members }
            orderedChatKeys(members,folder?.order.orEmpty()+state.chatOrder)
        }
        val previewTop=chatsScroll.layoutInfo.let { layout ->
            val start=layout.visibleItemsInfo.firstOrNull { it.key=="add-to-empty-category" || it.key=="contact-list-title" }
            ((start?.offset ?: layout.viewportStartOffset)-layout.viewportStartOffset).coerceAtLeast(0)
        }
        key(id) {
            LazyColumn(Modifier.fillMaxSize().offset { IntOffset(0,previewTop) }.graphicsLayer {
                translationX=size.width*(swipeProgress+if(swipeProgress<0f) 1f else -1f)
            }.clearAndSetSemantics { },userScrollEnabled=false,
                contentPadding=PaddingValues(bottom=104.dp+navigationInset)) {
                categoryItems(folder,previewKeys,state.showSavedChat && folder==null,isPreview=true)
            }
        }
    }
    }
    if(forwarding==null) ContactsGarland(state.holiday,chatsScroll,Modifier.align(Alignment.TopCenter))
    }
    }
}
@Composable internal fun ChatRow(name: String,preview: String,saved: Boolean,online: Boolean,unread: Int = 0,photo: String = "",actor:String?=null,eventPreview:Boolean=false,opacity:Float=.70f,compact:Boolean=false,redBadge:Boolean=false,alert:ConversationAlert?=null,showBackground:Boolean=true,water:UnreadWaterMotion?=null,waterPending:Boolean=false,click: ()->Unit) {
    val shape = androidx.compose.foundation.shape.CircleShape
    val avatarSize=if(compact) 46.dp else 60.dp
    val rowGap by animateDpAsState(if(showBackground) 4.dp else 0.dp,tween(200),label="contact row spacing")
    val avatarInset by animateDpAsState(when {
        !showBackground -> 4.dp
        compact -> 7.dp
        else -> 9.dp
    },tween(200),label="contact avatar inset")
    val endInset by animateDpAsState(if(showBackground) 16.dp else 4.dp,tween(200),label="contact row end inset")
    val colors=MaterialTheme.colorScheme
    Surface(onClick=click,shape=shape,color=Color.Transparent,contentColor=colors.onSurface,
        modifier=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=rowGap)) {
    Box {
    AnimatedVisibility(showBackground,modifier=Modifier.matchParentSize(),
        enter=fadeIn(tween(200)),exit=fadeOut(tween(200))) {
        Box(Modifier.fillMaxSize().cardBackdrop(shape)
            .background(paletteGlassColor(colors.surfaceContainer).copy(alpha=opacity),shape)
            .border(1.dp,colors.outline.copy(alpha=.12f),shape))
    }
    if(water!=null) UnreadCardWater(water,unread>0 || waterPending,(actor ?: name).hashCode(),colors.primary,Modifier.matchParentSize().clip(shape))
    Row(Modifier.fillMaxWidth().animateContentSize().padding(start=avatarInset,end=endInset,top=avatarInset,bottom=avatarInset),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(if(compact) 10.dp else 14.dp)) {
        Avatar(name,saved,photo,size=avatarSize,actor=actor,animateActivityChanges=false,directLink=online)
        Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(if(compact) 1.dp else 5.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                Text(name,color=nickColor(actor,MaterialTheme.colorScheme.surfaceContainer),
                    modifier=Modifier.weight(1f,fill=false).nickShimmer(actor,MaterialTheme.colorScheme.surfaceContainer),
                    fontWeight=FontWeight.SemiBold,maxLines=if(compact) 1 else Int.MAX_VALUE,overflow=TextOverflow.Ellipsis)
                ConversationAlertIcon(alert)
            }
            if(eventPreview) ContactSubtitle(preview,MaterialTheme.typography.bodySmall,MaterialTheme.colorScheme.onSurfaceVariant)
            else Text(preview,softWrap=false,maxLines=1,overflow=TextOverflow.Ellipsis,
                style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if(unread>0) UnreadBadge(unread,redBadge)

    }
    }
    }
}

@Composable internal fun UnreadBadge(count:Int,red:Boolean,modifier:Modifier=Modifier,compact:Boolean=false) {
    val colors=MaterialTheme.colorScheme
    Surface(modifier,shape=androidx.compose.foundation.shape.CircleShape,
        color=if(red) colors.error else colors.primary,contentColor=if(red) colors.onError else colors.onPrimary) {
        val diameter=if(compact) { if(count>99) 26.dp else 20.dp } else { if(count>99) 30.dp else 24.dp }
        Box(Modifier.size(diameter),contentAlignment=Alignment.Center) {
            Text(if(count>99) "99+" else count.toString(),style=MaterialTheme.typography.labelSmall,maxLines=1)
        }
    }
}

@Composable private fun NetworkScreen(repo: Repository,transport: DirectTransport,state: VaultState,links: Map<String,LinkState>,add: ()->Unit,edit: (Peer)->Unit,dive: ()->Unit) {
    val disk = (LocalContext.current.applicationContext as SubmarineApp).disk
    val uploaded by disk.uploaded.collectAsStateWithLifecycle()
    val pending = remember(state.events, state.outbox) { state.outbox.mapNotNull { state.events.eventById(it) } }
    val awaitingReceipt = pending.count { it.id in uploaded }
    val waiting = pending.size - awaitingReceipt
    var showDetails by rememberSaveable { mutableStateOf(false) }
    val networkScroll = rememberScrollState()
    Column(Modifier.fillMaxSize().scrollDecoration(networkScroll).verticalScroll(networkScroll).padding(24.dp),verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Caption(stringResource(LocalizedStrings.ui_stay_connected)); Text(stringResource(LocalizedStrings.ui_connection_2),style = MaterialTheme.typography.headlineLarge)
        Surface(color = MaterialTheme.colorScheme.surfaceContainer,shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(LocalizedStrings.ui_outgoing_queue), style = MaterialTheme.typography.titleMedium)
                if (waiting > 0) QueueCount(stringResource(LocalizedStrings.ui_waiting_to_send), waiting)
                if (awaitingReceipt > 0) QueueCount(stringResource(LocalizedStrings.ui_waiting_for_delivery), awaitingReceipt)
                if (pending.isEmpty()) Text(stringResource(LocalizedStrings.ui_the_queue_is_empty), style = MaterialTheme.typography.headlineSmall)
                if (state.diskUrl.isEmpty())
                    Text(stringResource(LocalizedStrings.ui_connect_yandex_disk_to_exchange_messages), style = MaterialTheme.typography.bodyMedium)
                SettingsActionButton(stringResource(LocalizedStrings.ui_exchange_details)) { showDetails = true }
            }
        }

        val diagnosticScope=rememberCoroutineScope()
        var cancelId by remember { mutableStateOf<String?>(null) }
        cancelId?.let { id -> FrostedAlertDialog(onDismissRequest={cancelId=null},title={Text(stringResource(LocalizedStrings.ui_cancel_any_further_shipment))},text={Text(stringResource(LocalizedStrings.ui_the_already_transmitted_copy_can_reach_the))},confirmButton={TextButton(onClick={cancelId=null;diagnosticScope.launch { disk.cancelEvent(id) }}){Text(stringResource(LocalizedStrings.ui_cancel_shipment))}},dismissButton={TextButton(onClick={cancelId=null}){Text(stringResource(LocalizedStrings.ui_get_back))}}) }
        if (showDetails) {
            ExchangeDetails(state, pending, uploaded, disk,
                onClose = { showDetails = false },
                onRetry = { id -> diagnosticScope.launch { disk.retryEvent(id) } },
                onCancel = { id -> cancelId = id; showDetails = false })
        }
        YandexSetup()
        DiskHistoryRestoreSettings()
        OutlinedButton(onClick = add,modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_invitations_and_qr_codes)) }
    }
}

@Composable private fun ProfileScreen(repo: Repository,state: VaultState,invite: ()->Unit,signOut:()->Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    var editingProfile by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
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
            Column(Modifier.weight(1f)) { Caption(stringResource(LocalizedStrings.ui_your_part_of_the_ocean_2)); Text(stringResource(LocalizedStrings.ui_profile),style = MaterialTheme.typography.headlineLarge) }
            IconButton(enabled = !saving,onClick = { editingProfile = !editingProfile; name = state.name; status = state.status; if(!editingProfile) { focus.clearFocus(); keyboard?.hide() } }) { Icon(if(editingProfile) Icons.Outlined.Close else Icons.Outlined.Edit,if(editingProfile) "Отменить редактирование профиля" else "Редактировать профиль") }
        }
        ExpandableSetting(editingProfile,spacing=18.dp,header={ Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally) {
            Avatar(state.name,photo=state.avatar,size=96.dp)
            if(state.nickTints[repo.identity.id]?.mode?.let { it!=WordmarkMode.PLAIN }==true) Text(state.name,Modifier.nickShimmer(repo.identity.id),style=MaterialTheme.typography.titleMedium)
        } }) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp,Alignment.CenterHorizontally)) {
            TextButton(enabled = editingProfile && !saving,onClick = { avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) { Text(stringResource(LocalizedStrings.ui_change_the_photo)) }
            if(state.avatar.isNotEmpty()) TextButton(enabled = editingProfile && !saving,onClick = { savePhoto(null) }) { Text(stringResource(LocalizedStrings.ui_delete_the_photo)) }
        }
        }
        OutlinedTextField(name,{ if(it.length <= 32) name = it },textStyle=LocalTextStyle.current.copy(color=nickColor(repo.identity.id)),enabled = editingProfile && !saving,label = { Text(stringResource(LocalizedStrings.ui_nick)) },singleLine = true,modifier = Modifier.fillMaxWidth(),shape = RoundedCornerShape(14.dp))
        if(editingProfile) {
            OutlinedTextField(status,{ if(it.length <= 80) status = it },enabled=!saving,label={ Text(stringResource(LocalizedStrings.ui_status)) },modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(14.dp))
            MacroVariablePicker(state,enabled=!saving) { status=status.appendMacroToken(it,80) }
        } else {
            val now=macroClock(state.status.macroNames().isNotEmpty())
            MacroStatusPreview(state.renderLegacyStatus(state.status).renderMacros(state.localMacroValues(),now))
        }
        Button(onClick = {
            focus.clearFocus(); keyboard?.hide()
            scope.launch { saving = true; try { repo.profile(name,status); editingProfile = false; feedback("Профиль сохранён",true) } catch(e: Exception) { feedback(e.message ?: "Не удалось сохранить профиль",false) } finally { saving = false } }
        },enabled = editingProfile && !saving && name.isNotBlank(),modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_save)) }
        OutlinedButton(onClick = invite,modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_my_invitation)) }
        ProfileTransferButton(repo)
        Text(stringResource(LocalizedStrings.ui_my_key),style = MaterialTheme.typography.labelLarge)
        Text(repo.identity.id.chunked(8).joinToString(" "),style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick={confirmSignOut=true},enabled=!saving,modifier=Modifier.fillMaxWidth(),
            colors=ButtonDefaults.buttonColors(containerColor=MaterialTheme.colorScheme.error,
                contentColor=MaterialTheme.colorScheme.onError)) {
            Text(stringResource(LocalizedStrings.profile_sign_out))
        }
        OutlinedButton(onClick = { confirmForget = true }, enabled = !saving, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(LocalizedStrings.profile_forget))
        }
    }
    if(confirmSignOut) ProfileSignOutDialog(close={confirmSignOut=false},signOut=signOut)
    if (confirmForget) ProfileSignOutDialog(close = { confirmForget = false }, forget = true, signOut = {
        val manager = context.getSystemService(android.app.ActivityManager::class.java)
        if (manager?.clearApplicationUserData() != true) feedback(context.getString(LocalizedStrings.profile_forget_failed), false)
    })
}
@Composable private fun DialogAction(label:String,icon:ImageVector,colors:ButtonColors=ButtonDefaults.textButtonColors(),action:()->Unit) {
    TextButton(onClick=action,modifier=Modifier.fillMaxWidth(),colors=colors) {
        Icon(icon,null,Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(label,Modifier.weight(1f))
    }
}

private data class InvitationQrFrame(val link:String,val postQuantum:Boolean,val image:androidx.compose.ui.graphics.ImageBitmap?)

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun InviteDialog(repo: Repository,initialInvitation:String?,shareFirst:Boolean,onClose: ()->Unit,copy: (String)->Unit,share: ()->Unit,
    add:suspend (Invitation,String)->Unit,requestViaGroup:suspend (String,String,Boolean)->Unit,openGroupLink:((String)->Unit)?=null,openDiskSetup:(()->Unit)?=null) {
    val inviteShareContext=LocalContext.current
    val diskAccount=remember(inviteShareContext) { app.submarine.net.YandexAccount(inviteShareContext) }
    var diskWarning by remember { mutableStateOf<Int?>(null) }
    val inviteState by repo.state.collectAsStateWithLifecycle()
    var showBidirectionalInvitation by remember { mutableStateOf(false) }
    val inviteClient=(LocalContext.current.applicationContext as SubmarineApp).publicGroupJoin
    val hosting=inviteState.invitationHosting
    val bidirectionalAvailable by produceState(false,hosting?.origin,hosting?.contactsEnabled) {
        value=hosting?.takeIf { it.contactsEnabled && it.origin.isNotBlank() }?.let {
            runCatching { inviteClient.checkContactReceiver(it.origin) }.isSuccess
        }==true
    }
    if(showBidirectionalInvitation) ContactInvitationsDialog(inviteState,inviteClient,close={showBidirectionalInvitation=false})
    var input by remember { mutableStateOf(initialInvitation.orEmpty()) }
    var parsed by remember { mutableStateOf<Invitation?>(null) }
    var host by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var shareTab by remember { mutableStateOf(initialInvitation==null && shareFirst) }
    var manual by remember { mutableStateOf(initialInvitation!=null) }
    var largeQr by remember { mutableStateOf(false) }
    val scope=rememberCoroutineScope()
    var secureInvitation by remember(inviteState.diskUrl,inviteState.name) { mutableStateOf<String?>(null) }
    var generatingSecure by remember { mutableStateOf(false) }
    var checkingInvitation by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var feedback by remember { mutableIntStateOf(0) }
    LaunchedEffect(feedback) {
        if(feedback!=0) { kotlinx.coroutines.delay(4_000); feedback=0 }
    }
    fun complete(success:Int,work:suspend ()->Unit) {
        if(saving) return
        saving=true
        error=null
        scope.launch {
            try {
                diskWarning=diskExchangeWarning(diskAccount,inviteState.diskUrl.isNotEmpty())
                work()
                parsed=null
                input=""
                host=""
                manual=false
                feedback=success
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) { error=e.message ?: inviteShareContext.getString(LocalizedStrings.invitation_add_failed) }
            finally { saving=false }
        }
    }
    var directInvitation by rememberSaveable { mutableStateOf(false) }
    val canCheckXWing=!BuildConfig.GROUP_BOT && !directInvitation && shareTab && inviteState.diskUrl.isNotEmpty()
    val supportsXWing by produceState(false,repo,canCheckXWing) {
        value=canCheckXWing && withContext(Dispatchers.IO) { repo.supportsPostQuantumInvitation() }
    }
    val yggInvitationHost by repo.yggdrasilInvitationHost.collectAsStateWithLifecycle()
    val normalInvitation = remember(inviteState.diskUrl,inviteState.name,inviteState.yggdrasilEnabled,directInvitation,yggInvitationHost) {
        repo.invitation(direct=directInvitation)
    }
    val invitation=secureInvitation ?: normalInvitation
    val postQuantum=secureInvitation!=null
    val qr by produceState<InvitationQrFrame?>(null,invitation,postQuantum,shareTab) {
        if(shareTab) value=withContext(Dispatchers.Default) {
            val image=runCatching { invitationQrBitmap(invitation,postQuantum).asImageBitmap() }.getOrNull()
            InvitationQrFrame(invitation,postQuantum,image)
        }
    }
    val qrReady=qr?.link==invitation
    val bitmap=qr?.takeIf { qrReady }?.image
    val shownPostQuantum=qr?.postQuantum==true
    val switchingInvitation=generatingSecure || !qrReady
    suspend fun readInvitation(value:String,scanned:Boolean=false) {
        if(checkingInvitation) return
        if(openGroupLink!=null && (groupJoinAddress(value)!=null || contactJoinAddress(value)!=null)) {
            openGroupLink(value)
            return
        }
        input=value
        shareTab=false
        checkingInvitation=true
        error=null
        feedback=0
        try {
            parsed=withContext(Dispatchers.Default) {
                repo.parseInvitation(value.trim(),requireSupportedTransport=true).also {
                    if(BuildConfig.GROUP_BOT) require(it.version==2) { "Нужно обычное приглашение Submarine с Яндекс Диском" }
                }
            }
            host=parsed?.hosts?.firstOrNull().orEmpty()
            if(scanned) feedback=LocalizedStrings.invitation_scan_success
        } catch(e:CancellationException) {
            throw e
        } catch(e:Exception) {
            parsed=null
            error=e.message ?: "Не удалось открыть приглашение Submarine"
        } finally { checkingInvitation=false }
    }
    LaunchedEffect(repo,initialInvitation) { initialInvitation?.let { readInvitation(it) } }
    val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
        result.contents?.let { value -> scope.launch { readInvitation(value,scanned=true) } }
    }
    if(largeQr && bitmap != null) androidx.compose.ui.window.Dialog(onDismissRequest = { largeQr = false },properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = Color.White,modifier = Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().systemBarsPadding(),horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp),verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(LocalizedStrings.ui_qr_invitations),Modifier.weight(1f),color = Color.Black)
                    IconButton(onClick = { largeQr = false }) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close_the_qr),tint = Color.Black) }
                }
                InvitationQrImage(bitmap,stringResource(LocalizedStrings.ui_qr_invitations),
                    Modifier.weight(1f).fillMaxWidth().windowInsetsPadding(WindowInsets.displayCutout))
                Text(stringResource(LocalizedStrings.ui_hold_the_second_phone_a_little_further),Modifier.padding(12.dp),color = Color.Black,style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    val inviteScroll = rememberScrollState()
    LaunchedEffect(diskWarning) { if(diskWarning!=null) inviteScroll.animateScrollTo(0) }
    val showingQr=shareTab && (!BuildConfig.GROUP_BOT || inviteState.diskUrl.isNotEmpty())
    val controlsPadding=if(showingQr) Modifier.padding(horizontal=16.dp) else Modifier
    val sheetContent=if(showingQr) Modifier.fillMaxHeight() else Modifier
    ModalBottomSheet(onDismissRequest={if(!saving) onClose()},sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(sheetContent.fillMaxWidth().scrollDecoration(inviteScroll).verticalScroll(inviteScroll).padding(horizontal = if(showingQr) 6.dp else 24.dp).padding(bottom = 28.dp),verticalArrangement = Arrangement.spacedBy(20.dp),horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth().then(controlsPadding),verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Caption(stringResource(LocalizedStrings.ui_your_circle)); Text(stringResource(LocalizedStrings.ui_exchange_of_contacts),style = MaterialTheme.typography.headlineSmall) }
                IconButton(onClick=onClose,enabled=!saving) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close)) }
            }
            Row(Modifier.fillMaxWidth().then(controlsPadding),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilterChip(selected=shareTab,onClick={shareTab=true},enabled=!saving,label={Text(stringResource(LocalizedStrings.ui_my_qr))},modifier=Modifier.weight(1f))
                FilterChip(selected=!shareTab,onClick={shareTab=false},enabled=!saving,label={Text(stringResource(LocalizedStrings.ui_add_a_friend))},modifier=Modifier.weight(1f))
            }
            if(!shareTab) diskWarning?.let { warning ->
                Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp),
                    color=MaterialTheme.colorScheme.errorContainer,contentColor=MaterialTheme.colorScheme.onErrorContainer) {
                    Column(Modifier.padding(12.dp).semantics { liveRegion=LiveRegionMode.Polite }) {
                        Text(stringResource(warning),style=MaterialTheme.typography.bodyMedium)
                        openDiskSetup?.let { open ->
                            TextButton(onClick={onClose(); open()},enabled=!saving) {
                                Text(stringResource(if(warning==LocalizedStrings.disk_sign_in_missing_notice)
                                    LocalizedStrings.disk_sign_in_open_action else LocalizedStrings.disk_exchange_setup_open_action))
                            }
                        }
                    }
                }
            }
            if(!shareTab) AnimatedContent(feedback,transitionSpec={(fadeIn(tween(190)) togetherWith fadeOut(tween(150)))},
                label="Invitation feedback") { message ->
                if(message!=0) Surface(Modifier.fillMaxWidth(),shape=RoundedCornerShape(18.dp),
                    color=MaterialTheme.colorScheme.primaryContainer,contentColor=MaterialTheme.colorScheme.onPrimaryContainer) {
                    Row(Modifier.padding(12.dp).semantics { liveRegion=LiveRegionMode.Polite },
                        horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
                        Icon(Icons.Outlined.CheckCircle,null)
                        Text(stringResource(message),style=MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if(!shareTab && feedback==LocalizedStrings.invitation_contact_added && !BuildConfig.GROUP_BOT) {
                SettingsHint("Если собеседник ещё не добавил вас, ожидаем ответного приглашения. Покажите свою облачную ссылку для двусторонней связи.")
                FilledTonalButton(onClick={shareTab=true},modifier=Modifier.fillMaxWidth()) { Text("Показать своё приглашение") }
            }
            if(shareTab && !showingQr) {
                Icon(Icons.Outlined.CloudQueue,null,Modifier.size(56.dp),tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(LocalizedStrings.ui_first_connect_the_exchange_via_disk),style = MaterialTheme.typography.titleMedium)
                Text(stringResource(LocalizedStrings.ui_in_the_connection_section_log_in_to))
            } else if(shareTab) {
                Text("Прокрутите вниз, чтобы изменить тип приглашения и поделиться ссылкой",
                    Modifier.then(controlsPadding),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                Avatar(inviteState.name,photo = inviteState.avatar)
                Text(inviteState.name,style = MaterialTheme.typography.titleLarge)
                Surface(color = Color.White,shape = RoundedCornerShape(8.dp)) {
                    AnimatedContent(qr,Modifier.fillMaxWidth().padding(vertical=12.dp).aspectRatio(1f),
                        contentAlignment=Alignment.Center,transitionSpec={
                            (fadeIn(tween(200,delayMillis=70))+scaleIn(tween(200),initialScale=.97f)) togetherWith fadeOut(tween(110))
                        },label="Invitation QR") { frame ->
                        when {
                            frame?.image!=null -> InvitationQrImage(frame.image,"QR приглашения Submarine — увеличить",
                                Modifier.fillMaxSize().clickable(enabled=qrReady && frame==qr) { largeQr=true })
                            frame==null -> CircularProgressIndicator(Modifier.size(32.dp))
                            else -> Text(stringResource(LocalizedStrings.ui_failed_to_create_a_qr),color=Color.Black)
                        }
                    }
                }
                TextButton(onClick={largeQr=true},enabled=qrReady && bitmap!=null,modifier=controlsPadding) {
                    Text(stringResource(LocalizedStrings.ui_open_qr_full_screen))
                }
                Text(stringResource(LocalizedStrings.ui_share_your_contact_by_qr_or_link),modifier=controlsPadding,style = MaterialTheme.typography.bodyMedium,color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Для двусторонней связи по обычной ссылке обменяйтесь ответными приглашениями.",
                    modifier=controlsPadding,style=MaterialTheme.typography.bodySmall)
                if(bidirectionalAvailable && inviteState.diskUrl.isNotEmpty() && !BuildConfig.GROUP_BOT) {
                    FilledTonalButton(onClick={showBidirectionalInvitation=true},modifier=Modifier.fillMaxWidth().then(controlsPadding)) {
                        Text("Создать двустороннее облачное приглашение")
                    }
                }
                if (!BuildConfig.GROUP_BOT && inviteState.diskUrl.isNotEmpty()) {
                    Toggle(stringResource(LocalizedStrings.invite_direct_offline), directInvitation, !generatingSecure) {
                        secureInvitation = null
                        directInvitation = it
                    }
                }
                Text("Прямое приглашение работает в общей сети или через Yggdrasil, если он доступен обоим. "
                    + "Для обмена без облака оба импортируют прямые приглашения. Если общего маршрута нет, сообщения дождутся подключения.",
                    Modifier.then(controlsPadding),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                if(canCheckXWing && supportsXWing) {
                    FilledTonalButton(modifier=Modifier.fillMaxWidth().then(controlsPadding),enabled=qr!=null,onClick={
                        if(!switchingInvitation) {
                            if(shownPostQuantum) secureInvitation=null
                            else {
                                generatingSecure=true
                                error=null
                                scope.launch {
                                    try { secureInvitation=withContext(Dispatchers.IO) { repo.invitation(postQuantum=true) } }
                                    catch(e:CancellationException) { throw e }
                                    catch(e:Exception) { error=e.message ?: "Не удалось создать приглашение X-Wing" }
                                    finally { generatingSecure=false }
                                }
                            }
                        }
                    }) {
                        Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
                            AnimatedContent(shownPostQuantum,Modifier.padding(horizontal=22.dp),
                                transitionSpec={fadeIn(tween(180,delayMillis=50)) togetherWith fadeOut(tween(100))},
                                contentAlignment=Alignment.Center,label="Invitation type") { secure ->
                                Text(stringResource(if(secure) LocalizedStrings.ui_opening_a_regular_invitation else LocalizedStrings.ui_post_quantum_invitation),
                                    textAlign=androidx.compose.ui.text.style.TextAlign.Center)
                            }
                            androidx.compose.animation.AnimatedVisibility(switchingInvitation,Modifier.align(Alignment.CenterEnd),
                                enter=fadeIn(tween(160,delayMillis=150)),exit=fadeOut(tween(150))) {
                                CircularProgressIndicator(Modifier.size(16.dp),strokeWidth=2.dp)
                            }
                        }
                    }
                }
                Row(controlsPadding,horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    FilledTonalButton(enabled=qr!=null,onClick = { qr?.let { copy(it.link) } },modifier = Modifier.weight(1f)) { Text(stringResource(LocalizedStrings.ui_copy)) }
                    Button(enabled=qr!=null,onClick = {
                        qr?.let { displayed ->
                            val intent=Intent(Intent.ACTION_SEND).apply { type="text/plain"; putExtra(Intent.EXTRA_TEXT,displayed.link) }
                            inviteShareContext.startActivity(Intent.createChooser(intent,null))
                        }
                    },modifier = Modifier.weight(1f)) { Text(stringResource(LocalizedStrings.ui_share_the_contact)) }
                }
                AnimatedVisibility(shownPostQuantum && canCheckXWing && supportsXWing,controlsPadding,
                    enter=fadeIn(tween(220))+androidx.compose.animation.expandVertically(tween(240)),
                    exit=fadeOut(tween(160))+androidx.compose.animation.shrinkVertically(tween(220))) {
                    SettingsHint(stringResource(LocalizedStrings.ui_incoming_messages_through_the_disc_will_use))
                }
            } else if(parsed == null) {
                Icon(Icons.Outlined.QrCodeScanner,null,Modifier.size(56.dp),tint = MaterialTheme.colorScheme.primary)
                Text(stringResource(LocalizedStrings.ui_closer_to_one_scan),style = MaterialTheme.typography.titleMedium)
                Button(onClick = { scan.launch(ScanOptions().setCaptureActivity(SubmarineQrActivity::class.java).setDesiredBarcodeFormats(ScanOptions.QR_CODE).setPrompt("Наведите камеру на QR Submarine").setBeepEnabled(false).setOrientationLocked(false)) },enabled=!checkingInvitation,modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_open_the_camera)) }
                TextButton(onClick = { manual = !manual }) { Text(stringResource(LocalizedStrings.ui_i_have_an_invitation_link)) }
                if(manual) {
                    OutlinedTextField(input,{ input = it; error = null },label = { Text(stringResource(LocalizedStrings.ui_insert_the_invitation)) },modifier = Modifier.fillMaxWidth(),maxLines = 4,shape = RoundedCornerShape(16.dp),enabled=!checkingInvitation)
                    FilledTonalButton(enabled=!checkingInvitation,onClick = { scope.launch { readInvitation(input) } },modifier = Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_continue)) }
                }
            } else {
                Avatar(parsed!!.name)
                Text(parsed!!.name,style = MaterialTheme.typography.titleLarge)
                Surface(color = MaterialTheme.colorScheme.surfaceVariant,shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(LocalizedStrings.ui_key_of_the_interlocutor),style = MaterialTheme.typography.labelLarge)
                        Text(parsed!!.fingerprint.chunked(8).joinToString(" "),fontSize = 12.sp)
                        Text(stringResource(LocalizedStrings.ui_verify_the_key_through_a_trusted_channel),style = MaterialTheme.typography.bodySmall)
                    }
                }
                if(parsed?.version == 1 && parsed?.hosts.isNullOrEmpty()) {
                    OutlinedTextField(host,{ host = it },label = { Text(stringResource(LocalizedStrings.invitation_address_optional)) },singleLine = true)
                    if (parsed?.signature?.isNotEmpty() == true && host.isBlank()) {
                        SettingsHint(stringResource(LocalizedStrings.invitation_without_route))
                    }
                }
                Button(onClick={parsed?.let { invitation -> complete(LocalizedStrings.invitation_contact_added) { add(invitation,host.trim()) } }},
                    enabled=!saving && (host.isNotBlank() || (parsed?.version ?: 0)>=2 || parsed?.signature?.isNotEmpty()==true),modifier=Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_confirm_and_add)) }
                val target = parsed!!.fingerprint
                val sharedGroups=inviteState.groups.filter {
                    !it.closed && !it.invited && repo.identity.id in it.members && target in it.members && target!=it.admin &&
                        inviteState.peers.none { peer -> peer.id==target }
                }
                sharedGroups.forEach { group ->
                    val incoming=target in group.contactRequests
                    val success=if(incoming) LocalizedStrings.invitation_request_accepted else LocalizedStrings.invitation_request_sent
                    FilledTonalButton(onClick={complete(success) { requestViaGroup(group.id,target,incoming) }},
                        enabled=!saving && (incoming || target !in group.requestedContacts),modifier=Modifier.fillMaxWidth()) {
                        Text(when {
                            incoming -> "Принять заявку · ${group.title}"
                            target in group.requestedContacts -> "Заявка отправлена · ${group.title}"
                            else -> "Запросить через группу «${group.title}»"
                        })
                    }
                }
                if(inviteState.diskUrl.isNotEmpty() || repo.addresses().isNotEmpty()) {
                    FilledTonalButton(onClick=share,modifier=Modifier.fillMaxWidth()) { Text(stringResource(LocalizedStrings.ui_send_your_invitation)) }
                }
                TextButton(onClick={parsed=null; feedback=0},enabled=!saving) { Text(stringResource(LocalizedStrings.ui_another_invitation)) }
            }
            error?.let { Text(it,color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable internal fun DiveScreen(rounded:Boolean,showEntryBackdrop:Boolean,close:()->Unit) {
    LaunchedEffect(Unit) { delay(2400); close() }
    Surface(Modifier.fillMaxSize(),color=if(showEntryBackdrop) Color.Transparent else MaterialTheme.colorScheme.surface, contentColor=MaterialTheme.colorScheme.onSurface) {
            Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.Center) {
                Caption("SUBMARINE")
                Spacer(Modifier.height(12.dp))
                Text(stringResource(LocalizedStrings.ui_on_your_own_wavelength),style = MaterialTheme.typography.headlineLarge)

                Spacer(Modifier.height(36.dp))
                ConnectionSubmarine(ServiceAccess.GOOGLE,
                    Modifier.sizeIn(maxWidth=260.dp,maxHeight=260.dp).aspectRatio(1f),rounded=rounded)
                Spacer(Modifier.height(28.dp))
                Text(stringResource(LocalizedStrings.app_slogan),modifier = Modifier.fillMaxWidth(),style=androidx.compose.material3.Typography().bodyLarge,textAlign = androidx.compose.ui.text.style.TextAlign.Center,color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(16.dp))

            }
        }
}

/** Fade and scale overlays without expanding or shrinking the surrounding layout. */
@Composable internal fun FloatingControlVisibility(visible: Boolean,modifier: Modifier = Modifier,content: @Composable () -> Unit) {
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
    val displayName=file.name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "Вложение" }
    val target=withContext(Dispatchers.IO) {
        val dir=File(context.cacheDir,"exports").apply { mkdirs() }
        val extension=displayName.substringAfterLast('.',"").takeIf { it.length in 1..16 && it.all(Char::isLetterOrDigit) }
            ?: android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(file.mime) ?: "bin"
        File.createTempFile("attachment-",".$extension",dir).apply { writeBytes(bytes) }
    }
    val uri=FileProvider.getUriForFile(context,context.packageName+".files",target,displayName)
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri,if(file.isVideoCircle) "video/mp4" else file.mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION); clipData = ClipData.newRawUri("Submarine",uri) },"Открыть вложение"))
}
