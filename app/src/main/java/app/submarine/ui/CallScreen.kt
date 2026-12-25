package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.animation.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import android.view.WindowManager
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll


import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.submarine.core.Peer
import app.submarine.FLOATING_CALL_TRANSITION_MS
import app.submarine.SubmarineApp
import app.submarine.net.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalSharedTransitionApi::class,ExperimentalLayoutApi::class)
@Composable fun CallScreen(call: CallState,peer: Peer?,controller: CallController,recordingEnabled:Boolean,videoEnabled:Boolean,openDiskSignIn:(()->Unit)?=null,
    minimized:Boolean=false,onMinimize:(()->Unit)?=null,links:Map<String,LinkState> = emptyMap(),showActivity:Boolean=true,
    contactPresence:Map<String,Long> = emptyMap(),avatar: (@Composable ()->Unit)?=null) {
    fun contact(id:String)=peer?.takeIf { it.id==id } ?: controller.contacts.find { it.id==id }
    fun name(member:RoomMember)=contact(member.id)?.displayName ?: member.name.ifBlank { "Собеседник" }
    val latestCall by rememberUpdatedState(call)
    val latestLinks by rememberUpdatedState(links)
    val latestContactPresence by rememberUpdatedState(contactPresence)
    val latestShowActivity by rememberUpdatedState(showActivity)
    val participantAvatar:@Composable (CallState,RoomMember,androidx.compose.ui.unit.Dp)->Unit = { state,member,size ->
        if(avatar!=null && member.id==state.peer && state.continuingWith==null && state.member==null) avatar()
        else key(member.id) {
            val link=latestLinks[member.id]
            val presence=callPresence(state,member.id,link.confirmedDirectForCall())
            val last=maxOf(LocalActivityTimes.current?.get(member.id) ?: 0L,latestContactPresence[member.id] ?: 0L)
            app.submarine.Avatar(name(member),photo=contact(member.id)?.avatar.orEmpty(),size=size,
                actor=member.id.takeIf { latestShowActivity },directLink=latestShowActivity && presence.direct,
                activityTime=last.takeIf { latestShowActivity },callOnline=latestShowActivity && presence.online)
        }
    }
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var requested by remember(call.id) { mutableStateOf(false) }
    var denied by remember(call.id) { mutableStateOf(false) }
    fun hasMicPermission() = ContextCompat.checkSelfPermission(context,Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    var micGranted by remember(call.id,call.phase) { mutableStateOf(hasMicPermission()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        micGranted = allowed
        denied = !allowed
        if(allowed) controller.microphoneGranted() else controller.microphoneDenied()
    }
    fun requestMic() {
        micGranted = hasMicPermission()
        if(micGranted) controller.microphoneGranted() else launcher.launch(Manifest.permission.RECORD_AUDIO)
    }
    DisposableEffect(lifecycle,call.id,call.phase) {
        val observer = LifecycleEventObserver { _,event ->
            if(event == Lifecycle.Event.ON_RESUME && call.phase == CallPhase.PERMISSION) {
                micGranted = hasMicPermission()
                if(micGranted) controller.microphoneGranted()
                else if(!requested) { requested = true; requestMic() }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var inviting by remember(call.id) { mutableStateOf(false) }
    val camera=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if(granted && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) controller.startCamera(call.id)
        else if(!granted) android.widget.Toast.makeText(context,"Для передачи видео разрешите доступ к камере",android.widget.Toast.LENGTH_SHORT).show()
    }
    var videoHelp by remember(call.id) { mutableStateOf(false) }
    val showVideoButton=videoEnabled && call.phase==CallPhase.ACTIVE && (!call.conferenceInvite || call.videoAvailable || call.continuingWith!=null) && call.member==null && !call.inviting
    fun enableCamera() {
        if(!call.videoAvailable) { videoHelp=true; return }
        if(ContextCompat.checkSelfPermission(context,Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED) controller.startCamera(call.id)
        else camera.launch(Manifest.permission.CAMERA)
    }
    var autoAttempt by androidx.compose.runtime.saveable.rememberSaveable(call.id) { mutableStateOf(false) }
    val autoAnswer=(context.applicationContext as app.submarine.SubmarineApp).repository.state.collectAsState().value.answerWithCamera
    LaunchedEffect(call.id,call.phase,call.videoAvailable) {
        if(videoEnabled && !autoAttempt && call.videoRequest && call.phase==CallPhase.ACTIVE && call.videoAvailable && (!call.incoming || autoAnswer) && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            autoAttempt=true; enableCamera()
        }
    }
    DisposableEffect(lifecycle,call.id) {
        val floating=(context.applicationContext as SubmarineApp).floatingCall
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_STOP && (floating.hiddenCallId.value!=call.id || !controller.cameraRetainedForFloatingCall)) controller.stopCamera()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); controller.stopCamera() }
    }
    val showingVideo=call.phase==CallPhase.ACTIVE && (call.localVideo || call.remoteVideo)
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(call.phase) { while(call.phase == CallPhase.ACTIVE) { now = android.os.SystemClock.elapsedRealtime(); delay(1000) } }
    var closing by remember(call.id) { mutableStateOf(false) }
    val closeScope = rememberCoroutineScope()
    val fade by androidx.compose.animation.core.animateFloatAsState(if(closing || minimized) 0f else 1f,
        androidx.compose.animation.core.tween(if(closing) 300 else FLOATING_CALL_TRANSITION_MS.toInt()),label = "callVisibility")
    var showDialog by remember(call.id) { mutableStateOf(!minimized) }
    var askOverlayPermission by remember(call.id) { mutableStateOf(false) }
    val minimizeAction=onMinimize?.takeIf { call.phase==CallPhase.ACTIVE && !minimized && !closing }?.let { action ->
        {
            if(android.provider.Settings.canDrawOverlays(context)) action() else askOverlayPermission=true
        }
    }
    LaunchedEffect(minimized) {
        if(minimized) {
            inviting=false
            videoHelp=false
            askOverlayPermission=false
            delay(FLOATING_CALL_TRANSITION_MS)
        }
        showDialog=!minimized
    }
    fun closeAnimated() { if(!closing) { closing = true; closeScope.launch { delay(300); controller.dismiss() } } }
    LaunchedEffect(call.id,call.phase,call.turnFailure) { if(call.phase == CallPhase.ENDED && !call.turnFailure) { delay(3000); closeAnimated() } }
    if(!showDialog) return
    Dialog(onDismissRequest = { if(call.phase == CallPhase.ENDED) closeAnimated() else minimizeAction?.invoke() },
        properties = DialogProperties(usePlatformDefaultWidth = false,decorFitsSystemWindows = false)) {
        CallFeedbackHost {
        val feedback=LocalSettingsFeedback.current
        val remindDiskSignIn=rememberDiskSignInReminder(openDiskSignIn?.let { open -> {
            val current=controller.state.value
            if(current?.id==call.id && current.phase!=CallPhase.ACTIVE) {
                controller.end()
                controller.dismiss()
            }
            open()
        } })
        LaunchedEffect(call.id) {
            if(!call.incoming && call.phase in setOf(CallPhase.PERMISSION,CallPhase.OUTGOING)) remindDiskSignIn()
        }
        val vkReadyMessage=stringResource(LocalizedStrings.vk_turn_ready)
        val vkSignedIn=stringResource(LocalizedStrings.vk_sign_in_success)
        val attempt=call.authorizationAttempt
        var launchedLogin by androidx.compose.runtime.saveable.rememberSaveable(call.id) { mutableStateOf<String?>(null) }
        val vkLogin=rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val loginAttempt=launchedLogin ?: return@rememberLauncherForActivityResult
            launchedLogin=null
            val signedIn=result.resultCode==android.app.Activity.RESULT_OK && VkWebSession.refresh()
            if(controller.completeVkLogin(call.id,loginAttempt,signedIn)) feedback(vkSignedIn,true)
        }
        if(attempt!=null && call.needsVkLogin) {
            LaunchedEffect(attempt) {
                if(launchedLogin!=attempt) {
                    launchedLogin=attempt
                    try {
                        val activity=if(call.vkLoginSilently) VkSilentAuthActivity::class.java else VkAuthActivity::class.java
                        vkLogin.launch(Intent(context,activity)
                            .putExtra(VkAuthActivity.EXTRA_URL,call.verificationPage ?: VK_MOBILE_LOGIN))
                    } catch(_:android.content.ActivityNotFoundException) {
                        launchedLogin=null
                        controller.completeVkLogin(call.id,attempt,false)
                    }
                }
            }
        } else if(attempt!=null && call.verificationPage!=null) {
            key(attempt) { VkTurnSettings(authorizationPage=call.verificationPage,
                openAuthorizationPage=call.vkAuthorizationInteractive,
                onAuthorized={
                    controller.authorizationSucceeded(call.id,attempt,it)
                    feedback(vkReadyMessage,true)
                },
                onAuthorizationError={ controller.authorizationFailed(call.id,attempt,it) },
                onLoginRequired={ controller.authorizationNeedsVkLogin(call.id, attempt, it) },
                onClose={ controller.cancelAuthorization(call.id,attempt) }) }
        }
        val dialogWindow = (androidx.compose.ui.platform.LocalView.current.parent as? androidx.compose.ui.window.DialogWindowProvider)?.window
        val lightBars=!showingVideo && MaterialTheme.colorScheme.surface.luminance() > .5f
        DisposableEffect(dialogWindow,lightBars) {
            dialogWindow?.let { window ->
                androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window,false)
                window.statusBarColor=android.graphics.Color.TRANSPARENT
                if(android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced=false
                androidx.core.view.WindowCompat.getInsetsController(window,window.decorView).isAppearanceLightStatusBars=lightBars
            }
            onDispose {}
        }
        DisposableEffect(dialogWindow,showingVideo) {
            val flag=WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
            val owned=showingVideo && dialogWindow!=null && (dialogWindow.attributes.flags and flag)==0
            if(owned) dialogWindow?.addFlags(flag)
            onDispose { if(owned) dialogWindow?.clearFlags(flag) }
        }
        DisposableEffect(dialogWindow,call.phase) {
            val window = dialogWindow?.takeIf { call.phase == CallPhase.INCOMING && app.submarine.AlertSettings.maxCallBrightness(context) }
            val previous = window?.attributes?.screenBrightness
            if(window != null) window.attributes = window.attributes.apply { screenBrightness = 1f }
            onDispose {
                if(window != null && previous != null) window.attributes = window.attributes.apply { screenBrightness = previous }
            }
        }
        Surface(Modifier.fillMaxSize().graphicsLayer {
            alpha = fade
            scaleX = 0.93f+fade*0.07f
            scaleY = scaleX
            if(call.phase==CallPhase.ACTIVE) transformOrigin=androidx.compose.ui.graphics.TransformOrigin(0.92f,0.07f)
        }) {
            SharedTransitionLayout {
            AnimatedContent(showingVideo,Modifier.fillMaxSize(),transitionSpec={fadeIn() togetherWith fadeOut()},label="videoMode") { video ->
            val call=latestCall
            val primary=call.primaryMember()
            val pingModifier=Modifier.sharedBounds(rememberSharedContentState("callPing"),this)
            if(call.turnFailure) {
                val reveal = remember(call.id) { androidx.compose.animation.core.MutableTransitionState(false).apply { targetState = true } }
                androidx.compose.animation.AnimatedVisibility(visibleState = reveal, enter = fadeIn() + slideInVertically { it / 24 }) {
                    TurnRecoveryScreen(call,peer?.displayName.orEmpty(),::closeAnimated,{ controller.start(call.peer,call.videoRequest) })
                }
            } else if(video) {
                var lastVideo by remember(call.id) { mutableStateOf(call) }
                SideEffect { if(showingVideo) lastVideo=call }
                val videoCall=if(showingVideo) call else lastVideo
                val videoMember=videoCall.primaryMember()
                VideoCallScreen(videoCall,name(videoMember),controller,::enableCamera,{inviting=true},pingModifier) {
                    participantAvatar(videoCall,videoMember,96.dp)
                }
            } else BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                val panelHeight=maxHeight
                val compactLandscape=maxWidth>panelHeight
                val headingContent: @Composable ()->Unit = {
                val heading=when(call.phase) { CallPhase.INCOMING -> if(call.videoRequest) "Входящий видеовызов" else "Входящий звонок"; CallPhase.OUTGOING -> if(call.videoRequest) "Исходящий видеовызов" else "Исходящий звонок"; CallPhase.ACTIVE -> "На связи"; CallPhase.ENDED -> "Звонок завершён"; else -> "Подключение" }
                AnimatedContent(
                    heading,Modifier.fillMaxWidth().padding(top=8.dp),contentAlignment=Alignment.Center,
                    transitionSpec={
                        (fadeIn() + slideInVertically { it/3 }) togetherWith
                            (fadeOut() + slideOutVertically { -it/3 })
                    },label="callHeading"
                ) { title ->
                    Text(title,Modifier.fillMaxWidth(),textAlign=TextAlign.Center,style=MaterialTheme.typography.titleLarge)
                }
                }
                val detailContent: @Composable ()->Unit = {
                val detail=when {
                    !call.awaitingVk && (call.phase==CallPhase.INCOMING && !call.conferenceInvite ||
                        call.phase==CallPhase.CONNECTING && call.connectedAt==0L) ->
                        stringResource(LocalizedStrings.call_establishing_connection)
                    call.phase==CallPhase.PERMISSION && micGranted && !call.awaitingVk ->
                        stringResource(LocalizedStrings.ui_preparing_the_connection)
                    else -> call.detail.replace(Regex("""(\d+)\s+(секунд[ау]?|seconds?)\b""",RegexOption.IGNORE_CASE),"$1\u00A0$2")
                }
                AnimatedContent(detail to (call.awaitingVk && attempt==null),contentAlignment=Alignment.Center,
                    transitionSpec={ fadeIn() togetherWith fadeOut() },label="Call progress") { (text,showNotice) ->
                    if(showNotice) {
                        Surface(shape=RoundedCornerShape(18.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                            Text(text,Modifier.padding(horizontal=16.dp,vertical=12.dp),textAlign=TextAlign.Center,
                                style=MaterialTheme.typography.bodyMedium.copy(lineBreak=androidx.compose.ui.text.style.LineBreak.Paragraph))
                        }
                    } else Text(text,style=MaterialTheme.typography.bodyMedium,textAlign=TextAlign.Center)
                }
                }
                val participantContent: @Composable ()->Unit = {
                Column(horizontalAlignment=Alignment.CenterHorizontally,
                    verticalArrangement=Arrangement.spacedBy(if(compactLandscape) 12.dp else 22.dp)) {
                if(call.member!=null) {
                    Row(horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                        Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                            app.submarine.Avatar("Вы",size=48.dp)
                            Text("Вы",style=MaterialTheme.typography.labelSmall)
                        }
                        listOf(primary,call.member).forEach { member ->
                            Column(Modifier.weight(1f),horizontalAlignment=Alignment.CenterHorizontally) {
                                participantAvatar(call,member,48.dp)
                                Text(name(member),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                } else Box(Modifier.size(if(compactLandscape) 88.dp else 100.dp),contentAlignment = Alignment.Center) {
                    CallSonar(call,controller,if(compactLandscape) 112.dp else 140.dp)
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant,LocalAvatarShape.current),contentAlignment = Alignment.Center) {
                        participantAvatar(call,primary,if(compactLandscape) 76.dp else if(call.continuingWith==null) 96.dp else 84.dp)
                    }
                }
                Text(if(call.member!=null) stringResource(LocalizedStrings.ui_group_call) else name(primary),Modifier.nickShimmer(primary.id.takeIf {call.member==null}),color=nickColor(primary.id.takeIf {call.member==null}),
                    style = if(compactLandscape) MaterialTheme.typography.titleLarge else MaterialTheme.typography.headlineMedium,
                    textAlign=TextAlign.Center,maxLines=if(compactLandscape) 2 else Int.MAX_VALUE,overflow=TextOverflow.Ellipsis)
                if(!compactLandscape) detailContent()
                }
                }
                val optionsContent: @Composable ()->Unit = {
                Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                androidx.compose.animation.AnimatedVisibility(call.phase==CallPhase.ACTIVE,
                    enter=expandVertically(animationSpec=androidx.compose.animation.core.tween(340),expandFrom=Alignment.Top)+fadeIn(),
                    exit=shrinkVertically(animationSpec=androidx.compose.animation.core.tween(260),shrinkTowards=Alignment.Top)+fadeOut()) {
                    Column(horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(22.dp)) {
                    val seconds = ((now-call.connectedAt)/1000).coerceAtLeast(0)
                    Text("%02d:%02d".format(seconds/60,seconds%60),style = MaterialTheme.typography.headlineLarge)
                    Row(pingModifier.align(Alignment.CenterHorizontally),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                        CallRouteIcon(call.viaRelay,16.dp,yggdrasil=call.viaYggdrasil)
                        Text(stringResource(LocalizedStrings.ui_delay),maxLines=1,softWrap=false)
                        Text(call.rttMs?.let { "$it мс" } ?: "—",Modifier.wrapContentWidth(),maxLines=1,softWrap=false,fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
                        Box(Modifier.size(9.dp).background(when { call.rttMs == null -> Color.Gray; call.rttMs < 200 -> Color(0xFF56C98B); call.rttMs < 700 -> Color(0xFFFFBF57); else -> Color(0xFFEF6B73) },CircleShape))
                    }
                    call.iceRoute?.let { CallRouteDetails(it) }
                    if(call.inviting) Text(stringResource(LocalizedStrings.ui_we_re_waiting_for_a_participant))
                    if(recordingEnabled || call.recording) OutlinedButton(onClick=controller::toggleRecording) {
                        Text(if(call.recording) stringResource(LocalizedStrings.ui_stop_recording) else stringResource(LocalizedStrings.ui_record_the_conversation))
                    }
                    BoxWithConstraints(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) {
                        val showInvite=call.member==null
                        val count=2+(if(showInvite) 1 else 0)+(if(showVideoButton) 1 else 0)
                        val diameter by androidx.compose.animation.core.animateDpAsState(
                            minOf(64.dp,(maxWidth-6.dp*(count-1))/count),label="callButtonSize")
                        val button=Modifier.size(diameter)
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            androidx.compose.animation.AnimatedVisibility(showInvite,enter=expandHorizontally()+fadeIn(),exit=shrinkHorizontally()+fadeOut()) {
                                FilledTonalIconButton(onClick={ inviting=true },enabled=call.canInvite && !call.inviting,modifier=Modifier.padding(end=6.dp).then(button)) {
                                    Icon(Icons.Outlined.PersonAdd,stringResource(LocalizedStrings.ui_invite_a_participant))
                                }
                            }
                            androidx.compose.animation.AnimatedVisibility(showVideoButton,enter=expandHorizontally()+fadeIn(),exit=shrinkHorizontally()+fadeOut()) {
                                FilledTonalIconButton(onClick=::enableCamera,modifier=Modifier.padding(end=6.dp).then(button)) {
                                    Icon(Icons.Outlined.Videocam,stringResource(LocalizedStrings.ui_turn_on_the_video))
                                }
                            }
                            FilledTonalIconButton(onClick=controller::toggleMute,modifier=button) { Icon(if(call.muted) Icons.Outlined.MicOff else Icons.Outlined.Mic,if(call.muted) stringResource(LocalizedStrings.ui_turn_on_the_microphone) else stringResource(LocalizedStrings.ui_turn_off_the_microphone)) }
                            Spacer(Modifier.width(6.dp))
                            FilledTonalIconButton(onClick=controller::toggleSpeaker,modifier=button) { Icon(if(call.speaker) Icons.Outlined.VolumeUp else Icons.Outlined.Hearing,if(call.speaker) stringResource(LocalizedStrings.ui_turn_off_speakerphone) else stringResource(LocalizedStrings.ui_high_pitched)) }
                        }
                    }
                    }
                }
                if(call.awaitingVk && attempt==null) {
                    val directRestricted by app.submarine.BackgroundConnection.directRestricted.collectAsState(initial=true)
                    if(call.needsVkLogin) {
                        FilledTonalButton(onClick={ controller.openAuthorization(call.id, call.verificationPage ?: app.submarine.net.VK_MOBILE_LOGIN) }) { Text(stringResource(LocalizedStrings.ui_vk_sign_in)) }
                    } else if(call.needsVkSetup && call.verificationPage==null) {
                        val status by (context.applicationContext as app.submarine.SubmarineApp).vkTurn.state.collectAsState()
                        var edit by remember(call.id) { mutableStateOf(false) }
                        var link by remember(call.id,status.link) { mutableStateOf(status.link) }
                        FilledTonalButton(onClick={ if(app.submarine.core.validVkCallLink(link) && status.message!=VK_LINK_EXPIRED) controller.openAuthorization(call.id,link) else edit=true }) { Text(stringResource(LocalizedStrings.ui_open_the_invitation_to_vk)) }
                        if(edit) FrostedAlertDialog(onDismissRequest={edit=false},title={Text(stringResource(LocalizedStrings.ui_link_to_vk_call))},
                            text={OutlinedTextField(link,{link=it.trim()},singleLine=true)},
                            confirmButton={TextButton(enabled=app.submarine.core.validVkCallLink(link),onClick={edit=false; controller.openAuthorization(call.id,link)}) {Text(stringResource(LocalizedStrings.ui_open))}})
                    } else call.verificationPage?.let { page ->
                        FilledTonalButton(onClick={controller.openAuthorization(call.id,page)}) { Text(stringResource(LocalizedStrings.ui_open_the_vk_check)) }
                    }
                    if(!directRestricted) OutlinedButton(onClick={controller.resumeAfterVk(call.id,direct=true)}) {
                        Text(stringResource(LocalizedStrings.ui_call_directly))
                    }
                }
                if(call.phase == CallPhase.PERMISSION && !micGranted) {
                    Button(onClick = { requestMic() }) { Text(stringResource(LocalizedStrings.ui_allow_the_microphone)) }
                    if(denied) TextButton(onClick = { context.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:${context.packageName}"))) }) { Text(stringResource(LocalizedStrings.ui_permit_settings)) }
                }
                }
                }
                val answerButton: @Composable (Modifier)->Unit = { modifier ->
                    Button(onClick=controller::accept,modifier=modifier) {
                        Icon(Icons.Outlined.Call,null)
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(LocalizedStrings.ui_answer_2))
                    }
                }
                val finishLabel=when {
                    call.phase==CallPhase.ENDED -> LocalizedStrings.ui_close
                    call.phase==CallPhase.INCOMING -> LocalizedStrings.ui_reject
                    call.phase==CallPhase.OUTGOING || call.phase==CallPhase.PERMISSION ||
                        call.phase==CallPhase.CONNECTING && call.connectedAt==0L -> LocalizedStrings.ui_cancellation
                    else -> LocalizedStrings.ui_complete
                }
                val finishButton: @Composable (Modifier)->Unit = { modifier ->
                    val ended=call.phase==CallPhase.ENDED
                    val colors=MaterialTheme.colorScheme
                    val fill by animateColorAsState(if(ended) colors.primary else Color(0xFFD95060),
                        label="callActionFill")
                    val ink by animateColorAsState(if(ended) colors.onPrimary else Color(0xFF201016),
                        label="callActionText")
                    Button(onClick=if(ended) ::closeAnimated else controller::end,modifier=modifier,
                        colors=ButtonDefaults.buttonColors(containerColor=fill,contentColor=ink)) {
                        AnimatedContent(finishLabel,contentAlignment=Alignment.Center,transitionSpec={
                            (fadeIn(androidx.compose.animation.core.tween(160,delayMillis=50)) togetherWith
                                fadeOut(androidx.compose.animation.core.tween(110)))
                                .using(SizeTransform(clip=false))
                        },label="callActionLabel") { label ->
                            Row(verticalAlignment=Alignment.CenterVertically) {
                                if(label!=LocalizedStrings.ui_close) {
                                    Icon(Icons.Outlined.CallEnd,null)
                                    Spacer(Modifier.width(8.dp))
                                }
                                Text(stringResource(label))
                            }
                        }
                    }
                }
                val warnAboutVpn=call.phase!=CallPhase.ACTIVE && call.phase!=CallPhase.ENDED
                if(compactLandscape) {
                    Row(Modifier.fillMaxSize().padding(horizontal=24.dp,vertical=12.dp),
                        horizontalArrangement=Arrangement.spacedBy(20.dp)) {
                        Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState())
                            .heightIn(min=(panelHeight-24.dp).coerceAtLeast(0.dp)),
                            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.Center) {
                            headingContent()
                            Spacer(Modifier.height(8.dp))
                            participantContent()
                        }
                        Column(Modifier.weight(1f).fillMaxHeight(),
                            horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            CallVpnNoticePane(call.id,warnAboutVpn,Modifier.weight(1f).fillMaxWidth()) { inset ->
                                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).then(inset),
                                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                                    detailContent()
                                    optionsContent()
                                }
                            }
                            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp,Alignment.CenterHorizontally),
                                verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                AnimatedVisibility(call.phase==CallPhase.INCOMING,
                                    enter=fadeIn(androidx.compose.animation.core.tween(160)),
                                    exit=fadeOut(androidx.compose.animation.core.tween(160))) {
                                    answerButton(Modifier)
                                }
                                finishButton(Modifier)
                            }
                        }
                    }
                } else {
                    Column(
                        Modifier.fillMaxSize().padding(horizontal=28.dp,vertical=12.dp),
                        horizontalAlignment=Alignment.CenterHorizontally
                    ) {
                        headingContent()
                        CallVpnNoticePane(call.id,warnAboutVpn,Modifier.weight(1f).fillMaxWidth().padding(top=12.dp)) { inset ->
                            BoxWithConstraints(Modifier.fillMaxSize()) {
                                Column(
                                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min=maxHeight)
                                        .then(inset).padding(bottom=12.dp),
                                    horizontalAlignment=Alignment.CenterHorizontally,
                                    verticalArrangement=Arrangement.spacedBy(22.dp)
                                ) {
                                    Spacer(Modifier.weight(1f))
                                    participantContent()
                                    optionsContent()
                                    Spacer(Modifier.weight(1f))
                                }
                            }
                        }
                        val action=Modifier.fillMaxWidth(0.78f).widthIn(max=320.dp)
                        // Fade the full button before reclaiming its space in the action row.
                        AnimatedVisibility(call.phase==CallPhase.INCOMING,
                            enter=fadeIn()+expandVertically(clip=false),
                            exit=fadeOut(androidx.compose.animation.core.tween(150))+
                                shrinkVertically(androidx.compose.animation.core.tween(150,delayMillis=150),clip=false)) {
                            Column(horizontalAlignment=Alignment.CenterHorizontally) {
                                answerButton(action)
                                Spacer(Modifier.height(8.dp))
                            }
                        }
                        finishButton(action)
                    }
                }
            }
            }
            }
        }
        if(videoHelp && showVideoButton && !call.videoAvailable) {
            FrostedAlertDialog(onDismissRequest={videoHelp=false},icon={Icon(Icons.Outlined.Videocam,null)},
                title={Text(stringResource(LocalizedStrings.ui_video_still_unavailable))},
                text={Text(if(call.canInvite) stringResource(LocalizedStrings.ui_for_this_call_the_video_channel_is)
                    else stringResource(LocalizedStrings.ui_if_the_button_does_not_start_the))},
                confirmButton={TextButton(onClick={videoHelp=false}) {Text(stringResource(LocalizedStrings.ui_i_understand))}})
        }
        LaunchedEffect(showVideoButton,call.videoAvailable) { if(!showVideoButton || call.videoAvailable) videoHelp=false }
        if(askOverlayPermission && call.phase==CallPhase.ACTIVE) {
            FrostedAlertDialog(
                onDismissRequest={ askOverlayPermission=false },
                title={ Text(stringResource(LocalizedStrings.call_floating_permission_title)) },
                text={ Text(stringResource(LocalizedStrings.call_floating_permission_body)) },
                confirmButton={
                    FilledTonalButton(onClick={ askOverlayPermission=false; onMinimize?.invoke() }) {
                        Text(stringResource(LocalizedStrings.call_floating_permission_action))
                    }
                },
                dismissButton={
                    TextButton(onClick={ askOverlayPermission=false }) { Text(stringResource(LocalizedStrings.ui_cancel)) }
                }
            )
        }
        if(inviting && call.phase==CallPhase.ACTIVE && call.member==null && !call.inviting) {
            CallInviteSheet(controller.contacts.filter { it.id!=(call.continuingWith?.id ?: call.peer) },onDismiss={ inviting=false }) { id ->
                inviting=false
                controller.invite(id)
            }
        }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun CallInviteSheet(contacts:List<Peer>,onDismiss:()->Unit,onInvite:(String)->Unit) {
    val colors=MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest=onDismiss,
        sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
        shape=RoundedCornerShape(topStart=28.dp,topEnd=28.dp)
    ) {
        Column(Modifier.fillMaxWidth().padding(start=20.dp,end=20.dp,bottom=20.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                GroupIcon(48)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(LocalizedStrings.ui_invite_in_the_bell),style=MaterialTheme.typography.titleLarge)
                    Text(stringResource(LocalizedStrings.ui_choose_a_contact),style=MaterialTheme.typography.bodyMedium,color=colors.onSurfaceVariant)
                }
                IconButton(onClick=onDismiss) { Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close)) }
            }
            Spacer(Modifier.height(16.dp))
            if(contacts.isEmpty()) {
                Surface(shape=RoundedCornerShape(20.dp),color=colors.surfaceContainerHigh) {
                    Text(stringResource(LocalizedStrings.ui_there_are_no_other_contacts_for_the),Modifier.fillMaxWidth().padding(20.dp),color=colors.onSurfaceVariant)
                }
            } else LazyColumn(Modifier.fillMaxWidth().heightIn(max=480.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                items(contacts,key={it.id}) { person ->
                    Surface(onClick={onInvite(person.id)},shape=RoundedCornerShape(18.dp),color=colors.surfaceContainerHigh) {
                        Row(Modifier.fillMaxWidth().padding(horizontal=14.dp,vertical=10.dp),
                            horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
                            app.submarine.Avatar(person.displayName,photo=person.avatar,size=44.dp)
                            Column(Modifier.weight(1f)) {
                                Text(person.displayName,Modifier.nickShimmer(person.id,colors.surfaceContainerHigh),color=nickColor(person.id,colors.surfaceContainerHigh),style=MaterialTheme.typography.titleMedium,maxLines=1,overflow=TextOverflow.Ellipsis)
                                if(person.status.isNotBlank()) Text(person.status,style=MaterialTheme.typography.bodySmall,
                                    color=colors.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
                            }
                            Icon(Icons.Outlined.PersonAdd,null,Modifier.size(21.dp),tint=colors.primary)
                        }
                    }
                }
            }
        }
    }
}
